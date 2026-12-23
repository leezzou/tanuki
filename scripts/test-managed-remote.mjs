// 只在临时家目录运行合成主机，校验托管服务与 SSH 连接是不同的生命周期。
import assert from 'node:assert/strict'
import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { chmod, mkdtemp, mkdir, rm, symlink, writeFile, readdir, readFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import test from 'node:test'
import { EventEmitter } from 'node:events'
import { createRequire } from 'node:module'
import { runInNewContext } from 'node:vm'

const run = promisify(execFile)
const helper = fileURLToPath(new URL('../app/src/main/assets/remote/managed-dsh.cjs', import.meta.url))
const script = await readFile(helper)
const fixture = `#!/usr/bin/env node
const http = require('node:http')
if (process.argv.slice(2).join(' ') !== 'web --host 127.0.0.1 --port 0 --no-open') process.exit(2)
if (process.env.BAD_URL) {
  console.log('dsh web: http://127.0.0.1:3000.evil.test/?token=synthetic')
  process.exit(1)
}
const server = http.createServer((request, response) => response.end('synthetic'))
server.listen(0, '127.0.0.1', () => {
  const url='http://127.0.0.1:' + server.address().port + '/?token=synthetic'
  process.stdout.write('dsh w')
  setTimeout(() => console.log('eb: ' + url), 10)
})
`
async function setup(t) {
  const home = await mkdtemp('/tmp/tanuki-host-')
  const env = { HOME: home, PATH: home + ':' + process.env.PATH }
  await writeFile(join(home, 'dsh'), fixture, { mode: 0o700 })
  t.after(() => rm(home, { recursive: true, force: true }))
  return { home, exec: async (command, extra = {}) => {
    const child = run(process.execPath, ['--input-type=commonjs', '-', ...command.split(' ')],
      { cwd: home, env: { ...env, ...extra }, timeout: 12000 })
    child.child.stdin.end(script)
    const result = await child
    assert.equal(result.stderr, '')
    return result.stdout.trim()
  } }
}

test('并发启动、复用、代次校验与正常停止', async t => {
  const { home, exec } = await setup(t)
  const [first, second] = await Promise.all([exec('start'), exec('start')])
  assert.match(first, /^READY [a-f0-9]{32} [0-9]+ synthetic$/)
  const [, generation, port] = first.split(' ')
  try {
    assert.equal(second, first)
    assert.equal(await exec('start'), first)
    assert.equal(await exec('stop ' + '0'.repeat(32)), 'ERROR stale')
    assert.equal(await (await fetch('http://127.0.0.1:' + port)).text(), 'synthetic')
    assert.deepEqual(await readdir(join(home, '.tanuki-remote')), ['dsh-v1.sock'])
  } finally {
    assert.equal(await exec('stop ' + generation), 'STOPPED')
  }
  assert.equal(await exec('stop ' + generation), 'ERROR stale')
  const next = await exec('start')
  const nextId = next.split(' ')[1]
  try {
    assert.notEqual(nextId, generation)
    assert.equal(await exec('stop ' + generation), 'ERROR stale')
  } finally {
    assert.equal(await exec('stop ' + nextId), 'STOPPED')
  }
})

test('拒绝异常地址、越界参数和不可用的私有目录', async t => {
  const { home, exec } = await setup(t)
  assert.equal(await exec('stop invalid'), 'ERROR request')
  assert.equal(await exec('start', { BAD_URL: '1' }), 'ERROR startup')
  await chmod(join(home, '.tanuki-remote'), 0o755)
  assert.equal(await exec('start'), 'ERROR directory')
})

test('拒绝符号链接目录和未知操作', async t => {
  const { home, exec } = await setup(t)
  await mkdir(join(home, 'elsewhere'), { mode: 0o700 })
  await symlink(join(home, 'elsewhere'), join(home, '.tanuki-remote'))
  assert.equal(await exec('start'), 'ERROR directory')
  assert.equal(await exec('restart'), 'ERROR request')
})

test('托管进程在接入后、查询送达前退出也会应答', async () => {
  // 确定性复现客户端已连上但 GET 仅收到首字节时的退出，避免依赖调度速度。
  const localRequire = createRequire(import.meta.url)
  const child = Object.assign(new EventEmitter(), { stdout: new EventEmitter(), stderr: new EventEmitter() })
  let accept
  const server = Object.assign(new EventEmitter(), {
    listen(_, ready) { ready() },
    close() {}
  })
  const require = name => {
    if (name === 'node:child_process') return { spawn: () => child }
    if (name === 'node:net') return { createServer(callback) { accept = callback; return server } }
    return localRequire(name)
  }
  const supervise = runInNewContext(script.toString().replace(/\nmain\(\)\s*$/, '\nsupervise'),
    { require, setTimeout, clearTimeout })
  supervise('/synthetic')
  const replies = []
  const client = Object.assign(new EventEmitter(), {
    setTimeout() {}, pause() {}, end(message) { replies.push(message) }
  })
  accept(client)
  client.emit('data', Buffer.from('G'))
  child.emit('close', 1)
  client.emit('data', Buffer.from('ET\n'))
  assert.deepEqual(replies, ['ERROR startup\n'])
})
