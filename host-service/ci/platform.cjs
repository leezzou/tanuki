// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// 此脚本只验证桌面端。每次使用私有安装前缀、空配置、全新的 HOME 和合成回环。
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { join } = path;
const windows = process.platform === 'win32';
const version = '0.180.0';
const repo = path.resolve(__dirname, '..');
const phases = [
  'Node 22.13+ or SQLite', 'standard user', 'private directory',
  'npm installation', 'package layout', 'CLI discovery', 'adapter tests',
  'real Codex coverage', 'session tests', 'host service tests', 'cleanup',
  'native turns', 'native permissions', 'native interrupt', 'native discovery', 'engine resume',
  'npm timeout',
  'service pairing', 'service parallel hosts', 'service console', 'service TLS', 'service file access', 'service policy', 'service timeout', 'service display name',
  'Windows identity generation', 'TLS context', 'HTTPS peer verification',
  'PTY test installation', 'native PTY', 'PTY HTTPS approval', 'PTY installer tests', 'synthetic nearby announcements', 'synthetic desktop updates', 'synthetic first connection',
];
const required = [
  '官方 Codex app-server', '官方 Codex 生成原生本轮审批', '官方 Codex 中止',
  '官方 Codex 探测', '同一临时主机内的真实 Codex、会话引擎',
];
let phase = 0;
function verify(value) {
  if (!value) throw new Error('check failed');
}

function directory(parent, name) {
  const dir = join(parent, name);
  fs.mkdirSync(dir, { mode: 0o700 });
  return dir;
}

// 不复用电脑的 PATH、npmrc、代理、登录、配置或任何 Actions 凭据。
function environment(root) {
  const home = directory(root, 'home');
  const tmp = directory(root, 'tmp');
  const env = {
    HOME: home, USERPROFILE: home, CODEX_HOME: directory(home, '.codex'),
    APPDATA: home, LOCALAPPDATA: home, LANG: 'en_US.UTF-8',
    TEMP: tmp, TMP: tmp, TMPDIR: tmp, CI: 'true', PATH: '/usr/bin:/bin',
  };
  if (windows) {
    const win = process.env.SystemRoot;
    verify(win && path.isAbsolute(win));
    Object.assign(env, {
      SystemRoot: win, WINDIR: win, ComSpec: join(win, 'System32', 'cmd.exe'),
      PATH: [join(win, 'System32'), win].join(';'),
    });
  }
  return env;
}

function tools() {
  const node = path.isAbsolute(process.argv0) ? process.argv0 : process.execPath;
  verify(fs.realpathSync.native(node) === fs.realpathSync.native(process.execPath));
  const modules = windows ? path.dirname(node) : path.resolve(path.dirname(node), '..', 'lib');
  const npm = join(modules, 'node_modules', 'npm', 'bin', 'npm-cli.js');
  verify(fs.statSync(npm).isFile());
  return {node,npm};
}
function install(root, env) {
  const prefix = directory(root, 'cli');
  const user = join(root, 'user.npmrc'), global = join(root, 'global.npmrc');
  for (const file of [user, global]) fs.writeFileSync(file, '', { flag: 'wx', mode: 0o600 });
  const {npm} = tools();
  // 官方包把平台二进制列为可选依赖。显式安装当前平台的固定别名，避免下载失败仍报告安装成功。
  const platform = process.platform + '-' + process.arch;
  verify(['win32-x64', 'linux-x64', 'darwin-x64', 'darwin-arm64'].includes(platform));
  const alias = '@openai/codex-' + platform;
  const source = 'npm:@openai/codex@' + version + '-' + platform;
  const result = spawnSync(process.execPath, [
    npm, 'install', '--global', '--prefix', prefix, '--ignore-scripts', '--omit=optional',
    '--no-audit', '--no-fund', '--no-update-notifier', '--logs-max=0', '--fetch-retries=2',
    '--fetch-timeout=420000',
    '--registry=https://registry.npmjs.org/', '--cache', directory(root, 'cache'),
    '--userconfig', user, '--globalconfig', global, '@openai/codex@' + version, alias + '@' + source,
  ], { cwd: root, env, shell: false, windowsHide: true, timeout: 480_000, killSignal: 'SIGKILL', stdio: 'ignore' });
  if (result.error?.code === 'ETIMEDOUT') phase = 16;
  verify(!result.error && result.status === 0);
  phase = 4;
  const bin = windows ? prefix : join(prefix, 'bin');
  const installed = join(windows ? prefix : join(prefix, 'lib'), 'node_modules');
  const pkg = join(installed, '@openai', 'codex');
  const info = JSON.parse(fs.readFileSync(join(pkg, 'package.json'), 'utf8'));
  const native = JSON.parse(fs.readFileSync(join(installed, alias, 'package.json'), 'utf8'));
  verify(native.name === '@openai/codex' && native.version === version + '-' + platform);
  verify(info.optionalDependencies[alias] === source);
  verify(info.name === '@openai/codex' && info.version === version && info.bin.codex === 'bin/codex.js');
  const entry = join(pkg, 'bin', 'codex.js');
  verify(fs.lstatSync(entry).isFile());
  if (windows) {
    verify(fs.lstatSync(join(bin, 'codex.cmd')).isFile());
  } else {
    verify(fs.realpathSync.native(join(bin, 'codex')) === fs.realpathSync.native(entry));
    fs.symlinkSync(process.execPath, join(bin, 'node'));
  }
  env.PATH = bin + path.delimiter + env.PATH;
}

// 只报告固定的失败阶段，不把 CLI 输出、进程参数、原始异常或临时目录交给 Actions。
function tests(env, file) {
  const result = spawnSync(process.execPath, [
    '--test', '--test-concurrency=1', '--test-reporter=tap', 'test/' + file + '.test.cjs',
  ], {
    cwd: repo, env, shell: false, windowsHide: true, timeout: 300_000,
    stdio: ['ignore', 'pipe', 'ignore'], maxBuffer: 4 * 1024 * 1024, encoding: 'utf8',
  });
  const tap = (result.stdout || '').replaceAll('\r', '');
  const passed = [...tap.matchAll(/^ok \d+ - (.+)$/gm)].map(row => row[1]);
  if (file === 'adapters' && result.status !== 0) {
    const failed = tap.match(/^not ok \d+ - (.+)$/m)?.[1];
    const index = required.findIndex(prefix => failed?.startsWith(prefix));
    if (index >= 0) phase = 11 + index;
  }
  if (file === 'service' && (result.error || result.status !== 0)) {
    // 仅报告固定错误类别、用例编号与本仓库中的行号，避免泄露临时路径和请求内容。
    const failures = [...tap.matchAll(/^not ok (\d+) - /gm)].map(m => Number(m[1])).filter(n => n >= 1 && n <= 4);
    const source = [...tap.matchAll(/[\\/](identity|service(?:\.test)?|host|access|sessions|protocol|session-store)\.cjs:(\d{1,4}):\d+/g)]
      .slice(0, 12).map(m => m[1] + ':' + Number(m[2]));
    const codes = ['ERR_ASSERTION','ECONNRESET','ECONNREFUSED','ERR_SQLITE_ERROR','EBUSY',
      'ENOTEMPTY','EINVAL','EADDRINUSE','EEXIST','EACCES','EPERM','ENOENT','ERR_TEST_FAILURE',
      'unavailable','stale','forbidden','invalid_request','wrong identity','socket hang up',
      'Command failed','SyntaxError','TypeError','RangeError','AbortError','AssertionError'];
    const kinds = codes.filter(code => tap.includes(code)).map(code => codes.indexOf(code) + 1);
    const statuses = [...tap.matchAll(/^\s+(?:actual|expected): (200|400|403|404|409|410|422|429|500|503)$/gm)]
      .slice(0, 8).map(row => Number(row[1]));
    if (failures.length) phase = failures[0] === 4 ? 24 : 16 + failures[0];
    if (/ERR_(?:SSL|TLS|OSSL)|CERT_|certificate|openssl/i.test(tap)) phase = 20;
    if (/EACCES|EPERM|ENOENT/.test(tap)) phase = 21;
    if (/code: .forbidden.|code: .invalid_request./.test(tap)) phase = 22;
    if (/timed out|timeout/i.test(tap) || result.error?.code === 'ETIMEDOUT') phase = 23;
    if (windows && /Command failed/.test(tap) && /makeIdentity /.test(tap)) phase = 25;
    if (/createSecureContext|configSecureContext/.test(tap)) phase = 26;
    if (/CERT_|UNABLE_TO_VERIFY|SELF_SIGNED|self-signed/i.test(tap)) phase = 27;
    console.error('Service checks ' + failures.join(',') + ' at ' + source.join(',') +
      ' kinds ' + kinds.join(',') + ' HTTP ' + statuses.join(','));
  }
  verify(!result.error && result.status === 0 && passed.length > 0);
  for (const field of ['skipped', 'fail', 'cancelled', 'todo']) {
    verify(tap.includes('\n# ' + field + ' 0\n'));
  }
  verify(tap.includes('\n# pass ' + passed.length + '\n'));
  console.log(file + ' passed ' + passed.length);
  return passed;
}

async function run() {
  const pty=process.argv.length===3 && process.argv[2]==='--pty';
  verify(pty || process.argv.length===2);
  const [major, minor] = process.versions.node.split('.').map(Number);
  verify(major > 22 || (major === 22 && minor >= 13));
  const { DatabaseSync } = require('node:sqlite');
  const sqlite = new DatabaseSync(':memory:');
  try { verify([...sqlite.prepare('SELECT 1 AS n').iterate()][0].n === 1); } finally { sqlite.close(); }
  phase = 1;
  require('../identity.cjs').standardUser();
  phase = 2;
  if (!windows) process.umask(0o077);
  const root = fs.mkdtempSync(join(os.tmpdir(), pty?'dy-pty-':'dy-cli-'));
  try {
    const env = environment(root);
    if (pty) {
      phase = 28;
      // os.homedir() 读取进程的原生环境。替换整个 JS 对象不会切换它看到的用户目录。
      Object.assign(process.env,env);
      const fixture=await require('./pty.cjs').installPty(env,verify);
      const isolated={...env,DOUYA_TEST_PTY:'isolated',DOUYA_TEST_PTY_DIR:fixture};
      phase = 31;
      tests(env,'terminal-install');
      // 每组都必须包含真实 PTY 验证。遗漏显式开关时即使模拟用例全过也算失败。
      phase = 29;
      verify(tests(isolated,'terminal').some(name=>name.startsWith('官方 node-pty 合成工作区真实终端')));
      phase = 30;
      verify(tests(isolated,'terminal-wire').some(name=>name.startsWith('官方 node-pty 经实际 HTTPS 配对')));
      return;
    }
    // 先验证独立服务，不让安装 CLI 改变服务的运行环境。
    phase = 9;
    tests(env, 'service');
    phase = 32;
    tests(env, 'lan-presence');
    phase = 33;
    tests(env, 'desktop-update');
    phase = 34;
    tests(env, 'first-connect');
    phase = 3;
    install(root, env);
    phase = 5;
    process.env = env;
    const { discover } = require('../adapters.cjs');
    const [row] = await discover({ cwd: directory(root, 'work'), agents: ['CODEX'] });
    verify(row?.available === true && row.version === version && row.inheritsExtensions === true);
    console.log('Codex ' + version + ' discovered');
    phase = 6;
    tests(env, 'discovery');
    const passed = tests({ ...env, DOUYA_TEST_CODEX: '1', DOUYA_TEST_CODEX_ENGINE: '1' }, 'adapters');
    phase = 7;
    for (const prefix of required) {
      verify(passed.some(name => name.startsWith(prefix)));
    }
    phase = 8;
    tests(env, 'sessions');
  } finally {
    try { fs.rmSync(root, { recursive: true, force: true, maxRetries: 5, retryDelay: 250 }); }
    catch (error) { phase = 10; throw error; }
  }
}

run().catch(() => {
  console.error('Host platform failed at ' + phases[phase]);
  process.exitCode = 20 + phase;
});
