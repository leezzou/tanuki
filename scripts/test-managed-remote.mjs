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
  // 合成环境只允许测试目录里的命令，避免缺失命令时命中宿主同名程序。
  await symlink(process.execPath, join(home, 'node'))
  const env = { HOME: home, PATH: home }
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
  assert.equal(await exec('check'), 'ERROR directory')
  assert.equal(await exec('latest'), 'ERROR directory')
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

// npm 由合成程序替代，测试决不能下载包、调用真实 npm 或使用宿主账号。
async function installHost(t) {
  const host = await setup(t)
  const { home } = host
  const log = join(home, 'calls')
  const version = join(home, 'latest')
  await rm(join(home, 'dsh'))
  await writeFile(log, '')
  await writeFile(version, '0.3.0-rc.4')
  await writeFile(join(home, 'npm'), `#!/usr/bin/env node
const fs = require('node:fs')
const path = require('node:path')
const [command, target, ...args] = process.argv.slice(2)
const ver = fs.readFileSync(path.join(__dirname, 'latest'), 'utf8')
function requireFlag(condition) { if (!condition) process.exit(7) }
fs.appendFileSync(path.join(__dirname, 'calls'), command + '\\n')
requireFlag(!process.env.NPM_TOKEN && !process.env.NODE_TLS_REJECT_UNAUTHORIZED)
requireFlag(args.includes('--registry=https://registry.npmjs.org/') && args.includes('--strict-ssl=true'))
requireFlag(process.cwd().startsWith(fs.realpathSync(__dirname) + '/.tanuki-remote/'))
requireFlag(process.env.HOME !== __dirname && !args.includes('-g'))
if (command === 'view') {
  requireFlag(target === '@deepseek-ai/dsh@latest' && args.includes('version') && args.includes('--json'))
  console.log(JSON.stringify(ver))
} else if (command === 'install') {
  requireFlag(args.includes('--ignore-scripts') && args.includes('--global=false') && args.includes('--engine-strict'))
  requireFlag(target === '@deepseek-ai/dsh@' + ver)
  if (ver === '1.2.2') { console.error('EBADENGINE synthetic-sensitive'); process.exit(1) }
  if (ver === '1.2.0') { console.error('synthetic-sensitive'); process.exit(2) }
  const dir = path.join(process.cwd(), 'node_modules/@deepseek-ai/dsh')
  fs.mkdirSync(path.join(dir, 'lib'), { recursive: true })
  fs.writeFileSync(path.join(dir, 'package.json'), JSON.stringify({ name: '@deepseek-ai/dsh', version: ver, bin: { dsh: 'lib/bin.js' } }))
  if (ver === '1.2.1') fs.symlinkSync(process.execPath, path.join(dir,'lib/bin.js'))
  else fs.writeFileSync(path.join(dir, 'lib/bin.js'), ${JSON.stringify(fixture)})
} else process.exit(4)
`, { mode: 0o700 })
  return { ...host, version, calls: () => readFile(log, 'utf8') }
}

test('自动准备的测试仅核对环境，不启动、不联网、不创建安装目录', async t => {
  const { home, exec, calls } = await installHost(t)
  assert.equal(await exec('check'), 'CHECKED')
  assert.equal(await calls(), '')
  assert.ok(!(await readdir(home)).includes('.tanuki-remote'))
  assert.equal(await exec('check latest'), 'ERROR request')
  assert.equal(await exec('check', { PATH: home + '/missing' }), 'ERROR npm')
  assert.equal(await exec('start'), 'ERROR startup')
  assert.equal(await calls(), '')
})

test('私有安装跟随 latest，运行时复用，停止后检查新版本且不重复安装', async t => {
  const { exec, version, calls } = await installHost(t)
  const start = async () => {
    const result = await exec('latest', { NPM_TOKEN: 'synthetic', NODE_TLS_REJECT_UNAUTHORIZED: '0' })
    const last = result.split('\n').at(-1)
    if (last.startsWith('READY ')) await exec('stop ' + last.split(' ')[1])
    assert.match(last, /^READY [a-f0-9]{32} [0-9]+ synthetic$/)
    return result
  }
  const [one, two] = await Promise.all([exec('latest'), exec('latest')])
  const ready = one.split('\n').at(-1)
  try {
    assert.match(ready, /^READY [a-f0-9]{32} [0-9]+ synthetic$/)
    assert.equal(two.split('\n').at(-1), ready)
    assert.match(one + two, /STEP install\n/)
    assert.equal(await exec('latest'), ready)
    assert.equal(await exec('start'), ready)
    assert.equal(await calls(), 'view\ninstall\n')
  } finally {
    if (ready.startsWith('READY ')) assert.equal(await exec('stop ' + ready.split(' ')[1]), 'STOPPED')
  }
  assert.doesNotMatch(await start(), /STEP install/)
  await writeFile(version, '0.4.1')
  assert.match(await start(), /STEP install/)
  assert.equal(await calls(), 'view\ninstall\nview\nview\ninstall\n')
})

test('已有服务不触发安装，测试与连接都不改动现有服务', async t => {
  const { exec, home, calls } = await installHost(t)
  await writeFile(join(home, 'dsh'), fixture, { mode: 0o700 })
  const ready = await exec('start')
  try {
    assert.equal(await exec('latest'), ready)
    assert.equal(await exec('check'), 'CHECKED')
    assert.equal(await calls(), '')
  } finally { await exec('stop ' + ready.split(' ')[1]) }
})

test('拒绝异常版本、安装失败与入口符号链接，清理临时目录并可重试', async t => {
  const { home, exec, version, calls } = await installHost(t)
  for (const [value, error] of [['../../bad;echo synthetic', 'registry'], ['1.2.0', 'install'], ['1.2.1', 'package'], ['1.2.2', 'engine']]) {
    await writeFile(version, value)
    const reply = await exec('latest')
    assert.equal(reply.split('\n').at(-1), 'ERROR ' + error)
    assert.doesNotMatch(reply, /synthetic/)
    assert.deepEqual(await readdir(join(home, '.tanuki-remote')), [])
  }
  assert.equal(await calls(), 'view\nview\ninstall\nview\ninstall\nview\ninstall\n')
  await writeFile(version, '1.3.0')
  await symlink(home, join(home, '.tanuki-remote', 'dsh-1.3.0'))
  assert.match(await exec('latest'), /ERROR package$/)
  assert.equal(await calls(), 'view\nview\ninstall\nview\ninstall\nview\ninstall\nview\n')
})
