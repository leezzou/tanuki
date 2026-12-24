'use strict'
// SSH 经标准输入将本脚本交给 Node.js，只接受 check、start、latest 或 stop <实例代次>。
// 每个 Unix 用户最多一个实例。令牌只在监督进程内存与已认证的 SSH 通道中传递。
const fs = require('node:fs')
const net = require('node:net')
const { spawn } = require('node:child_process')
const { join } = require('node:path')
const { homedir } = require('node:os')

// 仅由拿到控制套接字的监督者调用。安装目录和 npm 配置不与主机的全局环境混用。
async function prepare(dir, phase) {
  const fs = require('node:fs')
  const { join } = require('node:path')
  const run = require('node:util').promisify(require('node:child_process').execFile)
  let work
  function verify(file, directory) {
    const stat = fs.lstatSync(file)
    if (stat.uid !== process.getuid() || (stat.mode & 0o022) ||
        !(directory ? stat.isDirectory() : stat.isFile())) throw Error('package')
  }
  function executable(root, version) {
    let path = root
    verify(path, true)
    for (const part of ['node_modules', '@deepseek-ai', 'dsh']) {
      path = join(path, part)
      verify(path, true)
    }
    const file = join(path, 'package.json')
    verify(file, false)
    if (fs.statSync(file).size > 262144) throw Error('package')
    const pkg = JSON.parse(fs.readFileSync(file, 'utf8'))
    const bin = typeof pkg.bin === 'string' ? pkg.bin : pkg.bin?.dsh
    if (pkg.name !== '@deepseek-ai/dsh' || pkg.version !== version ||
        typeof bin !== 'string' || bin.length > 256) throw Error('package')
    const parts = bin.replace(/^\.\//, '').split('/')
    for (let i = 0; i < parts.length; i++) {
      if (!/^[\w-][\w.-]*$/.test(parts[i])) throw Error('package')
      path = join(path, parts[i])
      verify(path, i < parts.length - 1)
    }
    return path
  }
  async function npm(args, timeout, failure) {
    try {
      const result = await run('npm', [...args, '--registry=https://registry.npmjs.org/',
        '--strict-ssl=true', '--ignore-scripts', '--global=false', '--prefix=' + work,
        '--cache=' + join(work, '.npm-cache'), '--userconfig=' + join(work, '.userconfig'),
        '--globalconfig=' + join(work, '.globalconfig'), '--prefer-online', '--fetch-retries=1',
        '--no-audit', '--no-fund', '--no-progress', '--loglevel=error', '--logs-max=0'], {
        cwd: work, shell: false, timeout, killSignal: 'SIGKILL', maxBuffer: 65536,
        env: { HOME: work, TMPDIR: work, PATH: process.env.PATH }
      })
      return result.stdout
    } catch (error) {
      if (error.code === 'ENOENT') throw Error('npm')
      if (error.killed) throw Error('timeout')
      if (/EBADENGINE/.test(error.stderr || '')) throw Error('engine')
      throw Error(failure)
    }
  }
  try {
    phase('resolve')
    work = fs.mkdtempSync(join(dir, 'prepare-'))
    fs.writeFileSync(join(work, 'package.json'), '{"private":true}', { flag: 'wx' })
    const data = await npm(['view', '@deepseek-ai/dsh@latest', 'version', '--json'], 30000, 'registry')
    let version
    try { version = JSON.parse(data) } catch { throw Error('registry') }
    if (typeof version !== 'string' || version.length > 100 ||
        !/^\d+\.\d+\.\d+(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$/.test(version)) throw Error('registry')
    const target = join(dir, 'dsh-' + version)
    if (!fs.lstatSync(target, { throwIfNoEntry: false })) {
      phase('install')
      await npm(['install', '@deepseek-ai/dsh@' + version, '--no-save', '--package-lock=false',
        '--engine-strict', '--no-bin-links'], 210000, 'install')
      executable(work, version)
      // 只移动完整验证过的安装结果，失败、取消不覆盖任何已安装版本。
      fs.rmSync(join(work, '.npm-cache'), { recursive: true, force: true })
      if (fs.lstatSync(target, { throwIfNoEntry: false })) throw Error('package')
      fs.renameSync(work, target)
      work = null
    }
    return executable(target, version)
  } finally {
    if (work) fs.rmSync(work, { recursive: true, force: true })
  }
}

function supervise(path, latest = false) {
  const { spawn } = require('node:child_process')
  const net = require('node:net')
  const id = require('node:crypto').randomBytes(16).toString('hex')
  const clients = new Set()
  let instance, reply, phase, waiting, stopping = false, finished = false
  const server = net.createServer(socket => {
    socket.on('error', () => socket.destroy())
    socket.setTimeout(latest ? 360000 : 95000, () => socket.destroy())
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
        if (phase) socket.write(phase)
        if (waiting) {
          clearTimeout(waiting)
          waiting = null
          prepare(require('node:path').dirname(path), report).then(start).catch(error => {
            const reason = ['engine', 'install', 'npm', 'timeout', 'registry'].includes(error.message)
              ? error.message : 'package'
            shutdown(reason)
          })
        }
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
  function report(step) {
    phase = 'STEP ' + step + '\n'
    for (const client of clients) client.write(phase)
  }
  function shutdown(reason = 'startup') {
    finished = true
    server.close()
    for (const client of clients) client.end(stopping ? 'STOPPED\n' : 'ERROR ' + reason + '\n')
    clients.clear()
  }
  // 套接字是唯一的所有权锁。并发输家不启动程序，也不删除其他进程的套接字。
  server.on('error', () => process.exit(1))
  server.listen(path, () => {
    // 等到已认证请求接入再下载。若 SSH 已中断，释放无人使用的锁。
    if (latest) waiting = setTimeout(() => shutdown(), 10000)
    else start()
  })
  function start(bin) {
    if (bin) report('start')
    const args = ['web', '--host', '127.0.0.1', '--port', '0', '--no-open']
    instance = spawn(bin ? process.execPath : 'dsh', bin ? [bin, ...args] : args,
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
  }
}

function main() {
  const [action, expected] = process.argv.slice(2)
  const latest = action === 'latest'
  const start = (action === 'start' || latest) && process.argv.length === 3
  const check = action === 'check' && process.argv.length === 3
  if (!start && !check && !(action === 'stop' && process.argv.length === 4 && /^[0-9a-f]{32}$/.test(expected))) {
    return console.log('ERROR request')
  }
  if (process.platform === 'win32') return console.log('ERROR platform')
  process.umask(0o077)
  const dir = join(homedir(), '.tanuki-remote')
  const path = join(dir, 'dsh-v1.sock')
  try {
    if (start) fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
    const stat = fs.lstatSync(dir, { throwIfNoEntry: !check })
    if (Buffer.byteLength(path) >= 103 ||
        (stat && (!stat.isDirectory() || stat.uid !== process.getuid() || (stat.mode & 0o077)))) {
      return console.log('ERROR directory')
    }
    if (check) fs.accessSync(stat ? dir : homedir(), fs.constants.X_OK | fs.constants.W_OK)
  } catch {
    return console.log(start || check ? 'ERROR directory' : 'ERROR stale')
  }
  if (check) {
    // 检查 PATH 即可。不能调用 npm、访问注册表或写入主机。
    const present = (process.env.PATH || '').split(':').some(part => {
      if (!part) return false
      try {
        const file = join(part, 'npm')
        fs.accessSync(file, fs.constants.X_OK)
        return fs.statSync(file).isFile()
      } catch { return false }
    })
    return console.log(present ? 'CHECKED' : 'ERROR npm')
  }

  let launched = false, tries = 0
  function connect() {
    try {
      if (!fs.lstatSync(path).isSocket()) return console.log('ERROR directory')
    } catch (error) {
      if (error.code !== 'ENOENT') return console.log('ERROR directory')
    }
    const socket = net.createConnection(path)
    let data = '', connected = false, count = 0
    socket.setTimeout(latest ? 350000 : start ? 89000 : 12000, () => socket.destroy(new Error('timeout')))
    socket.once('connect', () => {
      connected = true
      socket.write(start ? 'GET\n' : 'STOP ' + expected + '\n')
    })
    socket.on('data', bytes => {
      data += bytes.toString('ascii')
      count += bytes.length
      if (count > 8192) return socket.destroy(new Error('invalid'))
      // 仅转发固定阶段，服务启动地址与令牌仍走原来的单行响应校验。
      let step
      while ((step = /^STEP (resolve|install|start)\n/.exec(data))) {
        if (latest) process.stdout.write(step[0])
        data = data.slice(step[0].length)
      }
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
        // 不保存引导脚本或登录 URL。只有显式 latest 请求能启用私有安装。
        const code = prepare.toString() + ';(' + supervise.toString() + ')(process.argv[1],process.argv[2]==="latest")'
        const worker = spawn(process.execPath, ['--input-type=commonjs', '-e', code, path, action],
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
