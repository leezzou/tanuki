// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const vm = require('node:vm');
const { PassThrough } = require('node:stream');
const { EventEmitter } = require('node:events');

// 在真实临时文件系统上切换安装布局。仅拦截启动边界，不执行模拟的 PE、脚本或命令文件。
const source = vm.compileFunction(fs.readFileSync(path.join(__dirname, '..', 'adapters.cjs'), 'utf8'),
  ['module', 'require', 'process']);
const packages = {
  claude: '@anthropic-ai/claude-code', pi: '@earendil-works/pi-coding-agent', codex: '@openai/codex',
};
const native = Buffer.alloc(128);
native.write('MZ');
native.writeUInt32LE(64, 60);
native.write('PE\0\0', 64);

function write(file, content = 'synthetic') {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, content, { mode: 0o700 });
  return fs.realpathSync.native(file);
}

function fixture(t, platform = 'win32', nodeVersion = process.versions.node, finish = setImmediate) {
  const root = fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(), 'dy-cli-')));
  t.after(() => fs.rmSync(root, { recursive: true, force: true, maxRetries: 3 }));
  const dir = (...parts) => {
    const folder = path.join(root, ...parts);
    fs.mkdirSync(folder, { recursive: true });
    return folder;
  };
  const cwd = dir('project');
  const bin = dir('test bin (A) & B');
  const home = dir('profile');
  const env = { HOME: home, USERPROFILE: home, LOCALAPPDATA: dir('local'), APPDATA: dir('roaming'),
    DOUYA_ANTHROPIC_API_KEY: 'synthetic-claude-service-key',
    PATH: bin, NODE_OPTIONS: '--no-warnings', DOUYA_FIXTURE_SENTINEL: 'synthetic' };
  const starts = [];
  function spawn(file, args, options) {
    starts.push({ file, args: Array.from(args), options });
    const proc = Object.assign(new EventEmitter(), { stdout: new PassThrough(), stdin: new PassThrough() });
    proc.stdin.resume();
    finish(() => {
      const text = args.includes('--version') ?
        (options.env.CLAUDE_CONFIG_DIR ? '2.1.358 (Claude Code)\n' : '1.12.0\n') : '';
      proc.stdout.end(text);
      proc.emit('exit', 0);
      proc.emit('close', 0);
    });
    return proc;
  }
  const mod = { exports: {} };
  const local = require('node:module').createRequire(path.join(__dirname, '..', 'adapters.cjs'));
  source(mod, key => key === 'node:child_process' ? { spawn } : local(key),
    { env, platform, execPath: process.execPath, arch: process.arch, versions: { node: nodeVersion } });
  const show = (...agents) => mod.exports.discover({ agents, cwd });
  const start = id => mod.exports.launch({ cwd, workspaceId: 'synthetic', sessionId: 'fixture',
    agentId: id, permissions: ['chat'], emit: async () => {} });
  function npm(command, entry, name = packages[command], folder = bin, content = 'synthetic') {
    write(path.join(folder, command + '.cmd'), 'exit /b 41\r\n');
    const base = path.join(folder, 'node_modules', name);
    write(path.join(base, 'package.json'), JSON.stringify({ name, bin: { [command]: './' + entry } }));
    return write(path.join(base, entry), content);
  }
  function managed() {
    const agent = path.join(home, '.pi', 'agent');
    const launcher = write(path.join(agent, 'bin', platform === 'win32' ? 'pi.cmd' : 'pi'), 'exit 41\n');
    const install = path.join(agent, 'install');
    const marker = write(path.join(install, 'managed-install.json'), JSON.stringify({
      kind: 'pi-managed-install', schemaVersion: 1, layout: 'releases-v1',
      entrypoint: { type: 'script', path: launcher },
    }));
    const version = write(path.join(install, 'current-version'), '1.12.0\r\n');
    const base = path.join(install, 'releases', '1.12.0', 'node_modules', packages.pi);
    const entry = 'dist/bundle/cli.js';
    const pkg = write(path.join(base, 'package.json'), JSON.stringify({
      name: packages.pi, version: '1.12.0', bin: { pi: entry },
    }));
    return { launcher, marker, version, pkg, target: write(path.join(base, entry)) };
  }
  return { cwd, bin, home, env, starts, show, start, npm, managed };
}

function checks(record, file, args) {
  assert.equal(record.file, file);
  assert.deepEqual(record.args.slice(0, args.length), args);
  assert.equal(record.options.shell, false);
  assert.equal(record.options.env.NODE_OPTIONS, undefined);
  assert.equal(record.options.env.DOUYA_FIXTURE_SENTINEL, undefined);
  assert.ok(!JSON.stringify(record).includes('synthetic-claude-service-key'));
  assert.equal(record.options.env.DOUYA_ANTHROPIC_API_KEY, undefined);
  if (record.args.includes('--version')) assert.equal(record.options.env.ANTHROPIC_API_KEY, undefined);
  assert.ok(![record.file, ...record.args].some(v => /\.(?:cmd|bat|ps1)$/i.test(v)));
}

test('Windows 权限助手使用路径白名单，不继承独立密钥、其他登录或代理设置', () => {
  const file = path.join(__dirname, '..', 'identity.cjs');
  const local = require('node:module').createRequire(file);
  const loader = vm.compileFunction(fs.readFileSync(file, 'utf8'), ['module', 'require', 'process']);
  const mod = { exports: {} };
  let child;
  const env = { SystemRoot: 'C:\\Windows', DOUYA_ANTHROPIC_API_KEY: 'synthetic', HTTPS_PROXY: 'synthetic',
    ANTHROPIC_API_KEY: 'synthetic', CLAUDE_CODE_OAUTH_TOKEN: 'synthetic' };
  loader(mod, key => key === 'node:child_process' ? {
    execFileSync(_, args, options) { child = { args, ...options }; return 'False'; },
  } : local(key), { env, platform: 'win32' });
  mod.exports.standardUser();
  assert.ok(child.env.SystemRoot === env.SystemRoot);
  assert.ok(!JSON.stringify(child).includes('synthetic'));
});

test('Windows 官方默认目录和 WinGet 链接不依赖用户重开终端刷新 PATH', async t => {
  const f = fixture(t);
  const claude = write(path.join(f.home, '.local', 'bin', 'claude.exe'), native);
  const codex = write(path.join(f.env.LOCALAPPDATA, 'Programs', 'OpenAI', 'Codex', 'bin', 'codex.exe'), native);
  const rows = await f.show('CLAUDE', 'CODEX');
  assert.ok(rows.every(row => row.available));
  assert.deepEqual(rows.map(row => row.inheritsExtensions), [false, true]);
  checks(f.starts[0], claude, ['--version']);
  checks(f.starts[1], codex, ['--version']);
  fs.unlinkSync(claude);
  const winget = write(path.join(f.env.LOCALAPPDATA, 'Microsoft', 'WinGet', 'Links', 'claude.exe'), native);
  assert.equal((await f.show('CLAUDE'))[0].available, true);
  checks(f.starts.at(-1), winget, ['--version']);
});

test('Windows 新版 npm 原生 Claude、打包 Pi 和 Codex 的探测与正式启动入口一致', async t => {
  const f = fixture(t);
  const prefix = path.join(f.env.APPDATA, 'npm');
  const claude = f.npm('claude', 'bin/claude.exe', packages.claude, prefix, native);
  const pi = f.npm('pi', 'dist/bundle/cli.js', packages.pi, prefix);
  const codex = f.npm('codex', 'bin/codex.js', packages.codex, prefix);
  const rows = await f.show('CLAUDE', 'PI', 'CODEX');
  assert.ok(rows.every(row => row.available));
  checks(f.starts[0], claude, ['--version']);
  checks(f.starts[1], process.execPath, [pi, '--version']);
  checks(f.starts[2], process.execPath, [codex, '--version']);
  for (const [agent, file, args] of [
    ['CLAUDE', claude, ['--print']], ['PI', process.execPath, [pi, '--print']],
    ['CODEX', process.execPath, [codex, 'app-server', '--listen', 'stdio://']],
  ]) {
    const client = await f.start(agent);
    await client.send({ taskId: 'round', text: 'private synthetic text' });
    const record = f.starts.at(-1);
    checks(record, file, args);
    assert.ok(!record.args.includes('private synthetic text'));
    if (agent === 'CLAUDE') assert.ok(record.args.includes('--strict-mcp-config'));
    if (agent === 'PI') assert.ok(record.args.includes('--no-approve'));
    await client.close();
  }
});

test('Windows 旧版 JS 入口不执行 npm 命令脚本，PATH 优先于默认目录', async t => {
  const f = fixture(t);
  write(path.join(f.home, '.local', 'bin', 'claude.exe'), native);
  const claude = f.npm('claude', 'cli.js');
  const old = f.npm('pi', 'dist/cli.js', '@mariozechner/pi-coding-agent');
  const codex = f.npm('codex', 'bin/codex.js');
  assert.ok((await f.show('CLAUDE', 'PI', 'CODEX')).every(row => row.available));
  checks(f.starts[0], process.execPath, [claude, '--version']);
  checks(f.starts[1], process.execPath, [old, '--version']);
  checks(f.starts[2], process.execPath, [codex, '--version']);
  const pi = f.npm('pi', 'dist/cli.js');
  await f.show('PI');
  checks(f.starts.at(-1), process.execPath, [pi, '--version']);
});

test('Windows 不运行同名 cmd、非官方包、改写 bin 的包或未安装成功的原生占位文件', async t => {
  const f = fixture(t);
  write(path.join(f.bin, 'codex.cmd'), 'exit /b 41');
  f.npm('pi', 'dist/bundle/other.js');
  f.npm('claude', 'bin/claude.exe', packages.claude, f.bin, 'echo not installed\nexit 126');
  await f.show('CLAUDE', 'PI', 'CODEX');
  assert.equal(f.starts.length, 0);
  const pi = f.npm('pi', 'dist/bundle/cli.js');
  write(path.join(f.bin, 'node_modules', packages.pi, 'package.json'),
    JSON.stringify({ name: 'unrelated', bin: { pi: 'dist/bundle/cli.js' } }));
  assert.ok(fs.existsSync(pi));
  await assert.rejects(f.start('PI'), { code: 'unavailable' });
  await assert.rejects(f.start('CODEX'), { code: 'unavailable' });
  await assert.rejects(f.start('CLAUDE'), { code: 'unavailable' });
  assert.equal(f.starts.length, 0);
});

for (const platform of ['win32', 'linux', 'darwin']) {
  test(platform + ' 官方 Pi 托管版依据当前发布号定位固定 JS，不执行启动脚本', async t => {
    const f = fixture(t, platform);
    const install = f.managed();
    assert.ok((await f.show('PI'))[0].available);
    checks(f.starts[0], process.execPath, [install.target, '--version']);
    write(install.version, '../release');
    await assert.rejects(f.start('PI'), { code: 'unavailable' });
    write(install.version, '1.12.0');
    write(install.pkg, JSON.stringify({ name: packages.pi, version: '1.11.0', bin: { pi: 'dist/bundle/cli.js' } }));
    await assert.rejects(f.start('PI'), { code: 'unavailable' });
    write(install.marker, '{}');
    await assert.rejects(f.start('PI'), { code: 'unavailable' });
    assert.equal(f.starts.length, 1);
  });
}

test('Unix 默认目录仍可找到本地安装，优先采用环境中已有的路径', async t => {
  const f = fixture(t, 'linux');
  const first = write(path.join(f.home, '.local', 'bin', 'claude'), '#!/bin/sh\nexit 41\n');
  const second = write(path.join(f.home, '.local', 'bin', 'codex'), '#!/bin/sh\nexit 41\n');
  await f.show('CLAUDE', 'CODEX');
  checks(f.starts[0], first, ['--version']);
  checks(f.starts[1], second, ['--version']);
  const existing = write(path.join(f.bin, 'codex'), '#!/bin/sh\nexit 41\n');
  await f.show('CODEX');
  checks(f.starts.at(-1), existing, ['--version']);
});

test('初始 PATH 和默认目录都不能把正在分享的项目当成安装目录', async t => {
  const f = fixture(t);
  f.env.APPDATA = f.cwd;
  f.env.USERPROFILE = f.cwd;
  f.env.LOCALAPPDATA = f.cwd;
  f.env.PATH = ['.', path.join(f.cwd, 'bin')].join(path.delimiter);
  write(path.join(f.cwd, '.local', 'bin', 'claude.exe'), native);
  write(path.join(f.cwd, 'bin', 'codex.exe'), native);
  f.npm('pi', 'dist/bundle/cli.js', packages.pi, path.join(f.cwd, 'npm'));
  const rows = await f.show('CLAUDE', 'CODEX', 'PI');
  assert.ok(rows.every(row => !row.available));
  for (const id of ['CLAUDE', 'CODEX', 'PI']) {
    await assert.rejects(f.start(id), { code: 'unavailable' });
  }
  assert.equal(f.starts.length, 0);
});

if (process.platform !== 'win32') {
  test('Unix npm 链接使用当前 Node 直接启动，识别新旧 Pi 入口且不执行同名 cmd', async t => {
    const f = fixture(t, 'darwin');
    for (const entry of ['dist/cli.js', 'dist/bundle/cli.js']) {
      const real = f.npm('pi', entry);
      const command = path.join(f.bin, 'pi');
      fs.symlinkSync(real, command);
      await f.show('PI');
      checks(f.starts.at(-1), process.execPath, [real, '--version']);
      fs.unlinkSync(command);
    }
    fs.symlinkSync(write(path.join(f.bin, 'payload.cmd'), '#!/bin/sh\nexit 41\n'), path.join(f.bin, 'claude'));
    await assert.rejects(f.start('CLAUDE'), { code: 'unavailable' });
  });

  test('拒绝项目内目录别名、外部包入口跳回项目和包清单链接', async t => {
    const f = fixture(t);
    const target = write(path.join(f.cwd, 'claude.exe'), native);
    fs.symlinkSync(target, path.join(f.bin, 'claude.exe'));
    const pkg = f.npm('pi', 'dist/bundle/cli.js');
    fs.unlinkSync(pkg);
    fs.symlinkSync(write(path.join(f.cwd, 'cli.js')), pkg);
    const cmd = f.npm('codex', 'bin/codex.js');
    const manifest = path.join(path.dirname(cmd), '..', 'package.json');
    fs.renameSync(manifest, path.join(f.cwd, 'outside.json'));
    fs.symlinkSync(path.join(f.cwd, 'outside.json'), manifest);
    assert.ok((await f.show('CLAUDE', 'PI', 'CODEX')).every(row => !row.available));
    const alias = path.join(f.cwd, 'alias');
    fs.symlinkSync(f.bin, alias);
    f.env.PATH = alias;
    fs.unlinkSync(path.join(f.bin, 'claude.exe'));
    write(path.join(f.bin, 'claude.exe'), native);
    assert.equal((await f.show('CLAUDE'))[0].available, false);
    assert.equal(f.starts.length, 0);
  });

  test('创建会话和首次发消息之间替换程序不会启动项目内目标', async t => {
    const f = fixture(t, 'linux');
    const link = write(path.join(f.bin, 'pi'), '#!/bin/sh\nexit 41\n');
    const client = await f.start('PI');
    fs.unlinkSync(link);
    fs.symlinkSync(write(path.join(f.cwd, 'pi'), '#!/bin/sh\nexit 41\n'), link);
    await client.send({ taskId: 'one', text: 'synthetic' });
    await client.close();
    assert.equal(f.starts.length, 0);
  });
}

test('Windows 主机运行时较旧时，Pi 仅从官方托管路径使用配套 Node 并复查替换', async t => {
  const f = fixture(t, 'win32', '22.13.1');
  const install = f.managed();
  const pkg = JSON.parse(fs.readFileSync(install.pkg));
  pkg.engines = { node: '>=22.19.0' };
  write(install.pkg, JSON.stringify(pkg));
  assert.equal((await f.show('PI'))[0].available, false);
  assert.equal(f.starts.length, 0);
  const runtime = write(path.join(f.env.LOCALAPPDATA, 'pi-node', 'current', 'node.exe'), native);
  assert.equal((await f.show('PI'))[0].available, true);
  checks(f.starts[0], runtime, [install.target, '--version']);
  const client = await f.start('PI');
  write(runtime, 'echo not executable\n');
  await client.send({ taskId: 'round', text: 'synthetic' });
  await client.close();
  assert.equal(f.starts.length, 1);
});

test('只有版本号而缺少原生会话或工具隔离参数的旧版 Pi 不声明可用', async t => {
  const f = fixture(t);
  for (const version of ['0.73.1', '0.99.2', '1.0.3']) {
    const name = version === '0.73.1' ? '@mariozechner/pi-coding-agent' : packages.pi;
    const entry = version === '0.73.1' ? 'dist/cli.js' : 'dist/bundle/cli.js';
    f.npm('pi', entry, name);
    write(path.join(f.bin, 'node_modules', name, 'package.json'),
      JSON.stringify({ name, bin: { pi: entry }, version }));
    assert.equal((await f.show('PI'))[0].available, false);
    await assert.rejects(f.start('PI'), { code: 'unavailable' });
  }
  assert.equal(f.starts.length, 0);
});

test('Pi 旧版无内置 MCP，保留项目、扩展及工具禁用；新版始终关闭 MCP', async t => {
  for (const [version, entry] of [['0.81.0', 'dist/cli.js'], ['1.12.0', 'dist/bundle/cli.js']]) {
    const f = fixture(t);
    f.npm('pi', entry);
    write(path.join(f.bin, 'node_modules', packages.pi, 'package.json'),
      JSON.stringify({ name: packages.pi, version, bin: { pi: entry } }));
    const client = await f.start('PI');
    await client.send({ taskId: 'round', text: 'synthetic' });
    const args = f.starts[0].args;
    for (const flag of ['--no-tools', '--no-extensions', '--no-approve', '--no-context-files', '--offline', '--session-id'])
      assert.ok(args.includes(flag));
    assert.equal(args.includes('--no-mcp'), version === '1.12.0');
    await client.close();
  }
});

if (process.platform !== 'win32') {
  test('目录别名展开后包含 PATH 分隔符不会多引入程序目录', async t => {
    const f = fixture(t, 'linux');
    const existing = path.join(f.home, 'existing');
    write(path.join(existing, 'codex'), '#!/bin/sh\nexit 41\n');
    const confusing = existing + path.delimiter + 'tail';
    fs.mkdirSync(confusing);
    const alias = path.join(f.home, 'alias');
    fs.symlinkSync(confusing, alias);
    f.env.PATH = alias;
    assert.equal((await f.show('CODEX'))[0].available, false);
    assert.equal(f.starts.length, 0);
  });
}

test('并发检测共用三个名额，乱序结束保持选择顺序且单个异常不拖累其他助手', async t => {
  const pending = [];
  const f = fixture(t, 'win32', process.versions.node, done => pending.push(done));
  f.npm('codex', 'bin/codex.js');
  f.npm('pi', 'dist/bundle/cli.js');
  f.npm('claude', 'bin/claude.exe', packages.claude, f.bin, native);
  const first = f.show('CLAUDE', 'PI', 'CODEX', 'PI', '未知');
  const second = f.show('CODEX', 'QWEN', 'PI');
  const tick = () => new Promise(resolve => setImmediate(resolve));
  await tick();
  assert.equal(pending.length, 3);
  assert.equal(f.starts.length, 3);
  // 第一个检查一直未完成时，其他检查仍能按队列补位。
  for (const expected of [4, 5]) {
    pending.pop()();
    await tick();
    assert.equal(f.starts.length, expected);
    assert.equal(pending.length, 3);
  }
  while (pending.length) pending.pop()();
  assert.deepEqual((await first).map(row => row.id), ['CLAUDE', 'PI', 'CODEX']);
  assert.deepEqual((await second).map(row => [row.id, row.available]), [
    ['CODEX', true], ['QWEN', false], ['PI', true],
  ]);
  assert.equal(f.starts.length, 5);
});
