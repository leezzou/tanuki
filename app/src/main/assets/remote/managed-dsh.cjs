'use strict'
// SSH 经标准输入将本脚本交给 Node.js，以 CommonJS 运行 start 或 stop <实例代次>。
// 每个 Unix 用户最多一个实例。令牌只在监督进程内存与已认证的 SSH 通道中传递。
const fs = require('node:fs')
const net = require('node:net')
const { spawn } = require('node:child_process')
const { join } = require('node:path')
const { homedir } = require('node:os')

function supervise(path) {
  const { spawn } = require('node:child_process')
  const net = require('node:net')
  const id = require('node:crypto').randomBytes(16).toString('hex')
  const clients = new Set()
  let instance, reply, stopping = false, finished = false
  const server = net.createServer(socket => {
    socket.on('error', () => socket.destroy())
    socket.setTimeout(95000, () => socket.destroy())
    socket.once('close', () => clients.delete(socket))
    let input = ''
    socket.on('data', bytes => {
      input += bytes.toString('ascii')
      if (input.length > 64) return socket.destroy()
      if (!input.includes('\n')) return
      socket.pause()
      // close 停止接收新连接，但已接入的套接字仍可能在子进程退出后才交付完整请求。
      if (finished) return socket.end(input === 'GET\n' ? 'ERROR startup\n' : 'ERROR stale\n')
      if (input === 'GET\n') {
        if (stopping) return socket.end('ERROR stopping\n')
        if (reply) return socket.end(reply)
        clients.add(socket)
        return
      }
      // 只有同一监督者仍持有该子进程且代次完全相符时才尝试停止。
      if (input !== 'STOP ' + id + '\n' || !reply || stopping || instance.exitCode !== null || instance.signalCode !== null) {
        return socket.end('ERROR stale\n')
      }
      if (!instance.kill('SIGTERM')) return socket.end('ERROR stop\n')
      stopping = true
      clients.add(socket)
    })
  })
  function shutdown() {
    finished = true
    server.close()
    for (const client of clients) client.end(stopping ? 'STOPPED\n' : 'ERROR startup\n')
    clients.clear()
  }
  // 套接字是唯一的所有权锁。并发输家不启动程序，也不删除其他进程的套接字。
  server.on('error', () => process.exit(1))
  server.listen(path, () => {
    instance = spawn('dsh', ['web', '--host', '127.0.0.1', '--port', '0', '--no-open'],
      { stdio: ['ignore', 'pipe', 'pipe'], shell: false })
    const timeout = setTimeout(() => {
      if (!reply) instance.kill('SIGTERM')
    }, 80000)
    instance.on('error', () => {})
    instance.once('close', () => {
      clearTimeout(timeout)
      shutdown()
    })
    function reader() {
      let tail = ''
      return bytes => {
        if (reply) return
        const lines = (tail + bytes).split('\n')
        tail = lines.pop().slice(-8192)
        for (const line of lines) {
          const match = /^dsh web: http:\/\/127\.0\.0\.1:([1-9][0-9]{0,4})\/\?token=([a-zA-Z0-9._~-]{1,4096})$/.exec(line.trim())
          if (!match || Number(match[1]) > 65535) continue
          clearTimeout(timeout)
          reply = 'READY ' + id + ' ' + match[1] + ' ' + match[2] + '\n'
          for (const client of clients) client.end(reply)
          clients.clear()
          return
        }
      }
    }
    // 两个管道始终消费，避免大量输出卡住后台程序，且绝不持久化原始输出。
    instance.stdout.on('data', reader())
    instance.stderr.on('data', reader())
  })
}

function main() {
  const [action, expected] = process.argv.slice(2)
  const start = action === 'start' && process.argv.length === 3
  if (!start && !(action === 'stop' && process.argv.length === 4 && /^[0-9a-f]{32}$/.test(expected))) {
    return console.log('ERROR request')
  }
  if (process.platform === 'win32') return console.log('ERROR platform')
  process.umask(0o077)
  const dir = join(homedir(), '.tanuki-remote')
  const path = join(dir, 'dsh-v1.sock')
  try {
    if (start) fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
    const stat = fs.lstatSync(dir)
    if (!stat.isDirectory() || stat.uid !== process.getuid() || (stat.mode & 0o077) ||
        Buffer.byteLength(path) >= 103) return console.log('ERROR directory')
  } catch {
    return console.log(start ? 'ERROR directory' : 'ERROR stale')
  }

  let launched = false, tries = 0
  function connect() {
    try {
      if (!fs.lstatSync(path).isSocket()) return console.log('ERROR directory')
    } catch (error) {
      if (error.code !== 'ENOENT') return console.log('ERROR directory')
    }
    const socket = net.createConnection(path)
    let data = '', connected = false
    socket.setTimeout(start ? 89000 : 12000, () => socket.destroy(new Error('timeout')))
    socket.once('connect', () => {
      connected = true
      socket.write(start ? 'GET\n' : 'STOP ' + expected + '\n')
    })
    socket.on('data', bytes => {
      data += bytes.toString('ascii')
      if (data.length > 8192) socket.destroy(new Error('invalid'))
    })
    socket.once('end', () => {
      if (/^(?:READY [a-f0-9]{32} [0-9]{1,5} [a-zA-Z0-9._~-]{1,4096}|STOPPED|ERROR [a-z]+)\n$/.test(data)) {
        process.stdout.write(data)
      } else console.log('ERROR reply')
    })
    socket.once('error', error => {
      if (connected) return console.log('ERROR timeout')
      if (!start) return console.log('ERROR stale')
      if (error.code !== 'ENOENT' || tries++ > 40) {
        return console.log(launched ? 'ERROR startup' : 'ERROR socket')
      }
      if (!launched) {
        launched = true
        // 不在电脑落地程序或登录 URL。父 SSH 通道关闭后监督进程继续持有 DSH。
        const worker = spawn(process.execPath, ['--input-type=commonjs', '-e', '(' + supervise.toString() + ')(process.argv[1])', path],
          { detached: true, stdio: 'ignore' })
        worker.on('error', () => {})
        worker.unref()
      }
      setTimeout(connect, 50)
    })
  }
  connect()
}

main()
