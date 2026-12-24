#!/usr/bin/env node
// 隔离进程验证 Direct 对 Node 接口的适配。测试替身只返回收到的参数，不运行客体命令。
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const preload = fileURLToPath(new URL('../app/src/main/assets/direct.cjs', import.meta.url));

function check(t, code, executable = 'proot', dsh = false) {
  const base = fs.realpathSync(fs.mkdtempSync(join(tmpdir(), 'douya-direct-')));
  t.after(() => fs.rmSync(base, {recursive: true, force: true}));
  const root = join(base, 'ubuntu');
  const guestEnv = {HOME: '/home/tanuki', DSH_HOME: '/dsh-data', PATH: '/opt/node/bin:/bin', TMPDIR: '/tmp'};
  const mounts = Object.entries({
    home: guestEnv.HOME, profiles: guestEnv.DSH_HOME, workspace: '/workspaces',
    engine: '/opt/engines', tmp: '/tmp', '/dev': '/dev', shm: '/dev/shm'
  }).map(([name, guest]) => ({host: name === '/dev' ? '/dev' : join(base, name), guest}));
  const to = name => join(base, name);
  for (const dir of [root, ...mounts.filter(m => m.guest !== '/dev').map(m => m.host), to('engine/node_modules/node-pty'),
    to('profiles/node_modules/test-plugin'), to('ubuntu/etc'), to('workspace/子目录')]) {
    fs.mkdirSync(dir, { recursive: true });
  }
  fs.writeFileSync(to('ubuntu/etc/hosts'), '127.0.0.1 localhost\n::1 localhost\n192.0.2.43 example.invalid\n');
  fs.writeFileSync(to('profiles/node_modules/test-plugin/index.js'), 'module.exports = 83');
  fs.writeFileSync(to('profiles/input.mjs'), 'export const profile = 16');
  fs.writeFileSync(to('engine/node_modules/node-pty/index.js'),
    'exports.spawn = (file, args, options) => ({file, args, options});');
  const main = dsh ? 'engine/1.0.0/node_modules/@deepseek-ai/dsh/lib/bin.js' : 'engine/entry.mjs';
  const inner = 'engine/1.0.0/node_modules/@deepseek-ai/dsh-agent-preset';
  for (const dir of [dirname(to(main)), to(inner), to('profiles/profiles/web')]) fs.mkdirSync(dir, {recursive: true});
  fs.writeFileSync(to(inner + '/package.json'), JSON.stringify({name: '@deepseek-ai/dsh-agent-preset'}));
  fs.writeFileSync(to(main), "import assert from 'node:assert/strict';\n"+code);
  fs.writeFileSync(to('shm/douya-direct-marker'), 'isolated');
  fs.writeFileSync(to('private'), 'sentinel');
  fs.symlinkSync(to('private'), to('workspace/escape'));
  fs.symlinkSync(to('missing'), to('workspace/dangling'));
  fs.symlinkSync('.', to('workspace/link'));
  fs.mkdirSync(dirname(to(executable)), {recursive: true});
  fs.writeFileSync(to(executable), '#!/bin/sh\nprintf "%s\\n" "$PROOT_LOADER" "$@"\n', {mode: 0o700});
  const cfg = {root, mounts, guestEnv, proot: [to(executable), '-r', root],
    prootEnv: {PROOT_LOADER: to('loader'), PROOT_TMP_DIR: to('tmp'), PROOT_L2S_DIR: to('links')},
    dns: ['192.0.2.1']};
  const result = spawnSync(process.execPath, ['--require', preload, to(main)], {
    cwd: to('workspace'), encoding: 'utf8', timeout: 10000, env: {
      HOME: to('home'), DSH_HOME: to('profiles'), TMPDIR: to('tmp'), TANUKI_DIRECT: JSON.stringify(cfg)
    }
  });
  assert.ifError(result.error);
  assert.equal(result.status, 0, result.stderr);
  assert.equal(fs.readFileSync(to('private'), 'utf8'), 'sentinel');
  assert.ok(!fs.existsSync(to('missing')));
  return to;
}

test('Direct 从配置目录查找官方预设，只对 DSH 恢复缺失的清单，工作区和显式搜索路径不受影响', t => {
  check(t, `
    import {createRequire} from 'node:module';
    import {readFileSync} from 'node:fs';
    const name = '@deepseek-ai/dsh-agent-preset/package.json';
    for (const key of ['/dsh-data/profiles/web/', 'file:///dsh-data/profiles/web/', new URL('file:///dsh-data/profiles/web/')]) {
      const local = createRequire(key);
      assert.equal(JSON.parse(readFileSync(local.resolve(name))).name, '@deepseek-ai/dsh-agent-preset');
      assert.equal(typeof local.resolve.paths, 'function');
      assert.throws(() => local.resolve(name, {paths: []}));
      assert.throws(() => local.resolve('@deepseek-ai/dsh-agent-preset/lib/index.js'));
      assert.throws(() => local.resolve('node-pty'));
    }
    assert.throws(() => createRequire('/workspaces/test.js').resolve(name));
    assert.throws(() => createRequire('/dsh-data/profiles-other/test.js').resolve(name));
    assert.equal(process.env.NODE_PATH, undefined);
  `, 'proot', true);
});

test('普通 Direct 入口不借用 DSH 预设', t => {
  check(t, `
    import {createRequire} from 'node:module';
    assert.throws(() => createRequire('/dsh-data/profiles/web/').resolve('@deepseek-ai/dsh-agent-preset/package.json'));
  `);
});

test('会话、工作区、重叠绑定和模块加载使用同一套目录', t => {
  const to = check(t, `
    import {readFileSync, realpathSync, mkdirSync, mkdtempSync, rmSync} from 'node:fs';
    import {writeFile, readFile, rename, realpath, readdir} from 'node:fs/promises';
    import {createRequire} from 'node:module';
    import {DatabaseSync} from 'node:sqlite';
    import {homedir} from 'node:os';
    assert.equal(process.cwd(), '/workspaces');
    assert.equal(process.env.DSH_HOME, '/dsh-data');
    assert.equal(homedir(), '/home/tanuki');
    assert.equal(process.env.TANUKI_DIRECT, undefined);
    mkdirSync('/dsh-data/profiles/web', {recursive: true});
    await writeFile('./文件.txt', 'hello');
    assert.equal(readFileSync('/dev/shm/douya-direct-marker', 'utf8'), 'isolated');
    await rename(new URL('file:///workspaces/文件.txt'), '/dev/shm/out');
    assert.equal(readFileSync('/dev/shm/out', 'utf8'), 'hello');
    const shared = mkdtempSync('/dev/shm/probe-');
    assert.match(shared, /^\\/dev\\/shm\\/probe-/);
    await writeFile(shared + '/tmp', 'tmp');
    rmSync(shared, {recursive:true, force:true});
    assert.equal(realpathSync.native('/workspaces/link'), '/workspaces');
    assert.equal(await realpath('/workspaces/link'), '/workspaces');
    process.chdir('/workspaces/子目录');
    await writeFile('note', process.cwd());
    assert.equal(await readFile('note','utf8'), '/workspaces/子目录');
    const [entry] = await readdir('/workspaces/子目录', {withFileTypes:true});
    assert.equal(entry.parentPath, '/workspaces/子目录');
    assert.equal((await import('/dsh-data/input.mjs')).profile, 16);
    assert.equal(createRequire('/dsh-data/file.js')('test-plugin'), 83);
    const db = new DatabaseSync('/dsh-data/index.sqlite');
    db.exec('CREATE TABLE t(value TEXT)');
    db.close();
  `);
  assert.ok(fs.existsSync(to('profiles/index.sqlite')));
  assert.ok(fs.existsSync(to('profiles/profiles/web')));
  assert.ok(fs.existsSync(to('shm/out')));
});

test('不跟随指向应用其他私有目录的外逃链接，不能经 .. 写出绑定目录', t => {
  check(t, `
    import fs from 'node:fs';
    import fsp from 'node:fs/promises';
    assert.equal(fs.lstatSync('escape').isSymbolicLink(), true);
    assert.throws(() => fs.readFileSync('escape'));
    assert.throws(() => fs.writeFileSync('/workspaces/escape', 'bad'));
    await assert.rejects(fsp.writeFile('dangling', 'bad'));
    await assert.rejects(fsp.writeFile('/workspaces/../private', 'bad'));
    assert.throws(() => fs.writeFileSync(Buffer.from('/workspaces/escape'), 'bad'));
    assert.throws(() => fs.mkdtempSync('/workspaces'));
    assert.throws(() => fs.readFileSync(process.execArgv[1]));
    assert.throws(() => fs.lstatSync('/workspaces/..'));
  `);
});

// Android 将本机库放在带有 Base64 填充字符的随机目录中。实际执行替身，防止仅校验参数末尾漏掉重复包装。
function checkCommands(t, executable) {
  check(t, `
    import cp from 'node:child_process';
    import {createRequire} from 'node:module';
    import {promisify} from 'node:util';
    import {once} from 'node:events';
    const args = ['a b', '$(ignore)', '引号"'];
    const options = {cwd:'/workspaces/子目录', encoding:'utf8'};
    function verify(out, expected) {
      const argv = out.trim().split('\\n');
      assert.ok(argv[0].endsWith('/loader'));
      assert.equal(argv[1], '-r');
      assert.ok(argv[2].endsWith('/ubuntu'));
      assert.deepEqual(argv.slice(3), ['-w', options.cwd, '/usr/bin/env',
        '-u', 'PROOT_LOADER', '-u', 'PROOT_TMP_DIR', '-u', 'PROOT_L2S_DIR',
        '-u', 'LD_PRELOAD', '-u', 'LD_LIBRARY_PATH', '--', 'PWD=' + options.cwd, ...expected]);
    }
    async function output(child) {
      let out = '';
      child.stdout.setEncoding('utf8').on('data', data => { out += data; });
      assert.deepEqual(await once(child, 'close'), [0, null]);
      return out;
    }
    verify(cp.spawnSync('/bin/sh', args, options).stdout, ['/bin/sh', ...args]);
    verify(cp.execFileSync('/bin/bash', args, options), ['/bin/bash', ...args]);
    verify(cp.execSync('echo hello', options), ['/bin/sh', '-c', 'echo hello']);
    verify(cp.execSync('pwd', {...options, shell:'/bin/bash'}), ['/bin/bash', '-c', 'pwd']);
    verify(await output(cp.spawn('/bin/sh', args, options)), ['/bin/sh', ...args]);
    verify((await promisify(cp.exec)('echo hello', options)).stdout, ['/bin/sh', '-c', 'echo hello']);
    const result = await promisify(cp.execFile)('/bin/bash', args, options);
    verify(result.stdout, ['/bin/bash', ...args]);
    verify(await output(cp.fork('/workspaces/child.cjs', args, {...options, silent:true})),
      ['/opt/node/bin/node', '/workspaces/child.cjs', ...args]);
    const pty = createRequire(import.meta.url)('node-pty').spawn('/bin/bash', args, options);
    assert.ok(pty.file.endsWith('/${executable}'));
    assert.ok(pty.options.cwd.endsWith('/workspace/子目录'));
    verify([pty.options.env.PROOT_LOADER, ...pty.args].join('\\n'), ['/bin/bash', ...args]);
  `, executable);
}
for (const executable of ['proot', 'data/app/~~AbCdEf==/com.tanuki-xyZ_12==/lib/arm64/libproot.so']) {
  test(`同步与异步命令、PTY 仅经一次 PRoot 启动 · ${executable}`, t => checkCommands(t, executable));
}

test('DNS 同时支持回调、Promise、hosts 和 IPv6 字面量', t => {
  check(t, `
    import dns from 'node:dns';
    import {createSocket} from 'node:dgram';
    import {once} from 'node:events';
    import {lookup} from 'node:dns/promises';
    assert.deepEqual(dns.getServers(), ['192.0.2.1']);
    assert.deepEqual(await lookup('localhost', {all:true}), [
      {address:'127.0.0.1',family:4},{address:'::1',family:6}]);
    assert.deepEqual(await lookup('::1'), {address:'::1',family:6});
    const records = await new Promise((resolve,reject) =>
      dns.lookup('EXAMPLE.invalid', (e,address,family) => e ? reject(e) : resolve([address,family])));
    assert.deepEqual(records,['192.0.2.43',4]);
    // 只响应本地测试请求。IPv6 返回空结果时，IPv4 仍需可用。
    const server = createSocket('udp4');
    server.on('message', (q, peer) => {
      const end = q.indexOf(0, 12) + 5;
      const reply = Buffer.from(q.subarray(0,end));
      reply.writeUInt16BE(0x8180,2);
      reply.writeUInt16BE(0,10);
      const ipv4 = q.readUInt16BE(end-4) === 1;
      reply.writeUInt16BE(ipv4 ? 1 : 0,6);
      const answer = ipv4 ? Buffer.from('c00c00010001000000010004c0000204','hex') : Buffer.alloc(0);
      server.send(Buffer.concat([reply,answer]),peer.port,peer.address);
    });
    server.bind(0, '127.0.0.1');
    await once(server,'listening');
    try {
      dns.setServers(['127.0.0.1:' + server.address().port]);
      assert.deepEqual(await lookup('douya.invalid', {all:true}), [{address:'192.0.2.4',family:4}]);
      await assert.rejects(lookup('douya.invalid', {family:6}));
    } finally { server.close(); }
  `);
});

test('后台会话校验 Worker 的独立 execArgv 仍能访问同一份数据', t => {
  check(t, `
    import fs from 'node:fs';
    import {Worker} from 'node:worker_threads';
    import {once} from 'node:events';
    fs.writeFileSync('/dsh-data/check', 'worker');
    const worker = new Worker("require('node:worker_threads').parentPort.postMessage(require('node:fs').readFileSync('/dsh-data/check','utf8'))",
      {eval: true,execArgv: []});
    assert.deepEqual(await once(worker,'message'), ['worker']);
  `);
});
