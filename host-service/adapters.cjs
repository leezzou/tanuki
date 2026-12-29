// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// 仅在电脑上运行已经安装的固定程序。手机不提供命令、路径、环境、凭据或原生会话号。
const fs = require('node:fs');
const path = require('node:path');
const { spawn } = require('node:child_process');
const { randomUUID } = require('node:crypto');
const { setTimeout: delay } = require('node:timers/promises');

// 仅靠 Codex 的只读策略无法停用电脑原有 MCP，查询服务状态本身就可能启动它。
// 这些程序须由电脑操作者确认沿用原有配置后，才能放入授权清单。
const programs = new Map([
  ['CODEX', { name: 'Codex', inheritsExtensions: true, command: 'codex', packages: [['@openai/codex', 'bin/codex.js']] }],
  ['CLAUDE', { name: 'Claude Code', inheritsExtensions: false, command: 'claude', packages: [['@anthropic-ai/claude-code', 'cli.js', 'bin/claude.exe']] }],
  ['GEMINI', { name: 'Gemini CLI', inheritsExtensions: false, command: 'gemini',
    version: '0.74.1', packages: [['@google/gemini-cli', 'bundle/gemini.js']] }],
  ['PI', { name: 'Pi', command: 'pi', packages: [
    ['@earendil-works/pi-coding-agent', 'dist/cli.js', 'dist/bundle/cli.js'], ['@mariozechner/pi-coding-agent', 'dist/cli.js'],
  ] }],
  // 原生确认帧和工具注册表会随版本变化。新版本通过真实回环后再加入。
  ['QWEN', { name: 'Qwen Code', command: 'qwen', inheritsExtensions: true,
    version: '0.32.0', packages: [['@qwen-code/qwen-code', 'cli-entry.js']] }],
  ['OPENCODE', { name: 'OpenCode', command: 'opencode', inheritsExtensions: true,
    version: '2.6.7', packages: [['@opencode/cli', 'bin/opencode.exe']] }],
  // 尚未核实其原生工具与审批边界，不以普通 shell 对话代替。
  ['ANTIGRAVITY', { name: 'Antigravity' }],
  ['GOOSE', { name: 'Goose' }],
]);
const gemini = require('./gemini-assistant.cjs');
const windows = process.platform === 'win32';
const MAX_LINE = 2 * 1024 * 1024;
const safeId = value => typeof value === 'string' && /^[a-zA-Z0-9._-]{1,128}$/.test(value);
const nativeId = value => safeId(value) && /^[a-zA-Z0-9]/.test(value);
const fail = code => Object.assign(new Error(code), { code });
function requireValue(condition, code = 'invalid_request') {
  if (!condition) throw fail(code);
}
function workspace(cwd) {
  requireValue(typeof cwd === 'string' && path.isAbsolute(cwd));
  try {
    const dir = fs.realpathSync.native(cwd);
    if (fs.statSync(dir).isDirectory()) return dir;
  } catch { /* 不返回系统路径或异常原文。 */ }
  throw fail('unavailable');
}

function workspaceIdentity(cwd) {
  try {
    const stat = fs.statSync(cwd, { bigint: true });
    if (stat.isDirectory() && fs.realpathSync.native(cwd) === cwd) return stat.dev + ':' + stat.ino;
  } catch { /* 已移除或无法再访问原目录。 */ }
  throw fail('stale');
}

function isInside(dir, file) {
  const relative = path.relative(dir, file);
  return !path.isAbsolute(relative) && relative !== '..' && !relative.startsWith('..' + path.sep);
}

function childEnvironment(cwd) {
  const env = { NO_COLOR: '1', TERM: 'dumb', DISABLE_AUTOUPDATER: '1', DISABLE_TELEMETRY: '1',
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: '1', PI_OFFLINE: '1' };
  // 仅保留必要路径和语言，不转交宿主服务变量、注入选项或密钥。Claude 再替换为独立目录。
  for (const key of ['HOME', 'USERPROFILE', 'APPDATA', 'LOCALAPPDATA', 'SystemRoot', 'WINDIR',
    'ProgramFiles', 'TMP', 'TEMP', 'TMPDIR', 'CODEX_HOME', 'XDG_CONFIG_HOME', 'XDG_DATA_HOME',
    'XDG_CACHE_HOME', 'XDG_STATE_HOME', 'LANG', 'LC_ALL', 'LC_CTYPE']) {
    if (process.env[key]) env[key] = process.env[key];
  }
  const dirs = new Set();
  for (const entry of (process.env.PATH || '').split(path.delimiter)) {
    const raw = windows ? entry.replace(/^"(.+)"$/, '$1') : entry;
    if (!path.isAbsolute(raw)) continue;
    try {
      const dir = canonical(raw, cwd);
      if (!dir.includes(path.delimiter) && fs.statSync(dir).isDirectory()) dirs.add(dir);
    } catch { /* 跳过已失效的目录。 */ }
  }
  env.PATH = [...dirs].join(path.delimiter);
  return env;
}

// 只在电脑已经信任的程序搜索路径和各工具的固定安装位置查找。
// 既核对输入路径，也核对符号链接或 Windows 目录联接解析后的真实位置。
function external(file, cwd) {
  requireValue(path.isAbsolute(file) && !/^[\\/]{2}/.test(file) &&
    (path.sep !== '\\' || /^[a-z]:[\\/]/i.test(file)) && !isInside(cwd, file), 'unavailable');
}
function canonical(file, cwd) {
  external(file, cwd);
  const real = fs.realpathSync.native(file);
  external(real, cwd);
  return real;
}

function regular(file, cwd) {
  const real = canonical(file, cwd);
  requireValue(!path.relative(file, real), 'unavailable');
  const stat = fs.lstatSync(real, { bigint: true });
  requireValue(stat.isFile(), 'unavailable');
  return stat;
}

function metadata(file, cwd, maximum = 256 * 1024) {
  requireValue(regular(file, cwd).size <= maximum, 'unavailable');
  return fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, '');
}

// 新版 Claude 和 OpenCode 的 npm 原生入口在所有平台都以 .exe 结尾。未装完整时同名文件
// 只是给用户看的脚本文字，不能用 Node 或系统 shell 执行它来判断是否可用。
function nativeImage(file) {
  const fd = fs.openSync(file, 'r');
  try {
    const head = Buffer.alloc(64);
    if (fs.readSync(fd, head, 0, head.length, 0) !== head.length) return false;
    if (!windows) {
      const magic = head.readUInt32BE();
      if (process.platform === 'linux') return magic === 0x7f454c46;
      return process.platform === 'darwin' &&
        [0xfeedfacf, 0xcffaedfe, 0xcafebabe, 0xbebafeca, 0xcafebabf, 0xbfbafeca].includes(magic);
    }
    const at = head.readUInt32LE(60);
    return head.readUInt16LE() === 0x5a4d && at >= 64 && at <= 1024 * 1024 &&
      fs.readSync(fd, head, 0, 4, at) === 4 && head.readUInt32LE() === 0x4550;
  } finally { fs.closeSync(fd); }
}

function executable(file, cwd) {
  const real = canonical(file, cwd);
  regular(real, cwd);
  requireValue(!/\.(?:bat|cmd|com|ps1)$/i.test(real), 'unavailable');
  if (windows || /\.exe$/i.test(real)) {
    requireValue(/\.exe$/i.test(real) && nativeImage(real), 'unavailable');
  }
  fs.accessSync(real, fs.constants.X_OK);
  return { file: real, args: [] };
}

// Pi 0.79 才支持拒绝项目配置，0.99 引入内置 MCP，1.0.4 才提供逐次关闭开关。
// 只有已核对包名与版本、且尚无内置 MCP 的旧包可省略当时不存在的参数。
function piMode(version) {
  if (typeof version !== 'string' || !/^\d{1,4}\.\d{1,5}\.\d{1,5}$/.test(version)) return;
  const [major, minor, patch] = version.split('.').map(Number);
  if (major === 0 && minor >= 79 && minor < 99) return 'classic';
  if (major > 1 || (major === 1 && (minor > 0 || patch >= 4))) return 'current';
}

function piRuntime(pkg, cwd, managedEnv) {
  const minimum = /^>=(\d+)\.(\d+)\.(\d+)$/.exec(pkg.engines?.node || '');
  if (!minimum) return process.execPath;
  const running = process.versions.node.split('.').map(Number);
  const delta = running.map((n, i) => n - Number(minimum[i + 1])).find(n => n !== 0);
  if (!(delta < 0)) return process.execPath;

  // 官方安装器会为 Pi 单独放置较新的 Node。不能从项目、任意 PATH 或手机参数选解释器。
  requireValue(managedEnv, 'unsupported');
  const data = windows ? managedEnv.LOCALAPPDATA :
    managedEnv.XDG_DATA_HOME || path.join(managedEnv.HOME, '.local', 'share');
  const root = canonical(path.join(data, 'pi-node'), cwd);
  const file = path.join(root, 'current', windows ? 'node.exe' : 'bin/node');
  const runtime = executable(file, cwd);
  requireValue(isInside(root, runtime.file) && (windows || nativeImage(runtime.file)), 'unavailable');
  return runtime.file;
}

// 不执行 npm 生成的 .cmd/.ps1。只认指定包、声明的固定入口和可校验的普通文件。
function packaged(modules, program, cwd, { target, version, managedEnv } = {}) {
  for (const [name, ...entries] of program.packages) {
    try {
      const base = canonical(path.join(modules, name), cwd);
      if (managedEnv && (!isInside(modules, base) || name !== '@earendil-works/pi-coding-agent')) continue;
      const pkg = JSON.parse(metadata(path.join(base, 'package.json'), cwd));
      const bin = typeof pkg.bin === 'string' ? pkg.bin : pkg.bin?.[program.command];
      if (pkg.name !== name || typeof bin !== 'string' || (version && pkg.version !== version)) continue;
      const relative = bin.replace(/^\.\//, '');
      if (!entries.includes(relative)) continue;
      if (program.version && program.version !== pkg.version) continue;
      const entry = path.join(base, relative);
      if (target && path.relative(entry, target)) continue;
      regular(entry, cwd);
      if (relative === 'bin/claude.exe') return executable(entry, cwd);
      if (relative === 'bin/opencode.exe') return { ...executable(entry, cwd), version: pkg.version };
      if (program.command === 'pi') {
        const mode = pkg.version === undefined ? 'current' : piMode(pkg.version);
        if (!mode || (mode === 'classic' && name !== '@earendil-works/pi-coding-agent')) continue;
        return { file: piRuntime(pkg, cwd, managedEnv), args: [entry], piMode: mode };
      }
      return { file: process.execPath, args: [entry], ...(program.version ? { version: pkg.version } : {}) };
    } catch { /* 跳过缺失、错配或链接到包外的入口。 */ }
  }
}

// Pi 官方安装器使用 agent/bin/pi[.cmd] 加 install/releases/<版本>。
// 不解释启动脚本，不枚举旧版本，也不从项目配置或手机参数选择安装根。
function piRelease(launcher, program, cwd, env) {
  const agent = path.dirname(path.dirname(launcher));
  const root = path.join(agent, 'install');
  const manifest = path.join(root, 'managed-install.json');
  if (!fs.existsSync(manifest)) return;
  regular(launcher, cwd);
  const marker = JSON.parse(metadata(manifest, cwd, 8192));
  requireValue(marker.kind === 'pi-managed-install' && marker.schemaVersion === 1 &&
    marker.layout === 'releases-v1' && ['script', 'symlink'].includes(marker.entrypoint?.type) &&
    !path.relative(canonical(marker.entrypoint.path, cwd), launcher), 'unavailable');
  const version = metadata(path.join(root, 'current-version'), cwd, 128).trim();
  requireValue(/^\d+\.\d+\.\d+(?:[-+][0-9A-Za-z.+-]+)?$/.test(version), 'unavailable');
  const folder = path.join(root, 'releases', version, 'node_modules');
  requireValue(!path.relative(canonical(folder, cwd), folder), 'unavailable');
  const bin = packaged(folder, program, cwd, { version, managedEnv: env });
  requireValue(bin, 'unavailable');
  return bin;
}

function installed(dir, program, cwd, managedOnly, env) {
  const command = program.command;
  if (!managedOnly) {
    try {
      const file = canonical(path.join(dir, command + (windows ? '.exe' : '')), cwd);
      if (!windows && command === 'pi') {
        const bin = piRelease(file, program, cwd, env);
        if (bin) return bin;
      }
      const modules = path.sep + 'node_modules' + path.sep;
      const at = file.lastIndexOf(modules);
      if (at !== -1) return packaged(file.slice(0, at + modules.length), program, cwd, { target: file });
      if (command === 'opencode') {
        const bin = executable(file, cwd);
        if (windows || nativeImage(bin.file)) return { ...bin, version: program.version };
      }
      if (program.version) return;
      return executable(file, cwd);
    } catch { /* Windows 同目录可能还有 npm 的正式入口。 */ }
    if (!windows) return;
  }
  const marker = path.join(dir, command + (windows ? '.cmd' : ''));
  regular(marker, cwd);
  if (command === 'pi') {
    const bin = piRelease(marker, program, cwd, env);
    if (bin) return bin;
  }
  if (windows && !managedOnly) return packaged(path.join(dir, 'node_modules'), program, cwd);
}

function locate(program, cwd, env) {
  const candidates = new Map(env.PATH.split(path.delimiter).filter(Boolean).map(dir => [dir, false]));
  function add(dir, managedOnly = false) {
    if (!dir) return;
    try {
      const real = canonical(dir, cwd);
      if (!candidates.has(real)) candidates.set(real, managedOnly);
    } catch { /* 已删除或在项目内的目录不可用。 */ }
  }
  const home = windows ? env.USERPROFILE : env.HOME;
  if (home) add(path.join(home, '.local', 'bin'));
  if (home && program.command === 'opencode') add(path.join(home, '.opencode', 'bin'));
  if (windows && env.LOCALAPPDATA) {
    if (program.command === 'codex') add(path.join(env.LOCALAPPDATA, 'Programs', 'OpenAI', 'Codex', 'bin'));
    add(path.join(env.LOCALAPPDATA, 'Microsoft', 'WinGet', 'Links'));
  }
  if (windows && env.APPDATA) add(path.join(env.APPDATA, 'npm'));
  if (program.command === 'pi' && home) add(path.join(home, '.pi', 'agent', 'bin'), true);
  for (const [dir, managedOnly] of candidates) {
    try {
      const bin = installed(dir, program, cwd, managedOnly, env);
      if (bin) return { ...bin, identity: commandIdentity(bin, cwd) };
    } catch { /* 继续尝试其他固定安装位置。 */ }
  }
  throw fail('unavailable');
}

function commandIdentity(bin, cwd) {
  return [bin.file, ...bin.args].map(file => {
    const stat = regular(file, cwd);
    return [stat.dev, stat.ino, stat.size, stat.ctimeNs].join(':');
  }).join(',');
}

// root 仅由电脑服务在进程内传入。已启用的私有副本一旦损坏，禁止换到其他位置或配置。
function selectBin(id, program, cwd, env, root) {
  if (id === 'QWEN') require('./native-assistants.cjs').qwenPolicy(cwd, regular);
  // 不忽略操作者另选的账号库或配置后默默改用默认账号。
  if (id === 'OPENCODE') requireValue(!['OPENCODE_DB', 'OPENCODE_CONFIG_CONTENT',
    'OPENCODE_CONFIG', 'OPENCODE_CONFIG_DIR'].some(key => process.env[key]), 'unavailable');
  if (root === undefined) return locate(program, cwd, env);
  const bin = require('./maintenance.cjs').managedBin(root, id);
  if (bin === null) return locate(program, cwd, env);
  requireValue(!program.version || bin.version === program.version, 'unavailable');
  if (bin.args.length) {
    requireValue(bin.file === process.execPath && bin.args.length === 1 &&
      bin.args[0].endsWith('.js'), 'unavailable');
  } else {
    requireValue(id === 'CLAUDE' && executable(bin.file, cwd).file === bin.file &&
      (windows || nativeImage(bin.file)), 'unavailable');
  }
  const mode = id === 'PI' ? piMode(bin.version) : null;
  requireValue(id !== 'PI' || mode, 'unavailable');
  return { ...bin, identity: commandIdentity(bin, cwd), ...(mode ? { piMode: mode } : {}) };
}

function openChild(spec, args) {
  requireValue(!spec.permit?.signal.aborted, 'unavailable');
  const { bin, cwd, env } = spec;
  let child;
  try {
    // 选择程序与真正启动之间可能经历安装更新或链接置换。旧会话禁止改投新入口。
    requireValue(bin.identity === commandIdentity(bin, cwd), 'stale');
    child = spawn(bin.file, [...bin.args, ...args], {
      cwd, env, shell: false, windowsHide: true, detached: !windows, stdio: ['pipe', 'pipe', 'ignore'],
    });
  } catch { throw fail('unavailable'); }
  // stdin 写入和进程退出可能并行。以进程及协议的终态判定结果，不透传系统错误。
  child.stdin.on('error', () => {});
  let exited = false;
  const exit = new Promise(resolve => {
    const done = code => { exited = true; resolve(code); };
    child.once('error', () => done(null));
    child.once('exit', done);
  });
  // 进程退出后管道可能还有最后一帧。等待 close 排空，避免继承管道的子进程无限占用。
  let drainTimer;
  const closed = new Promise(resolve => child.once('close', code => {
    clearTimeout(drainTimer);
    resolve(code);
  }));
  exit.then(() => {
    if (!child.stdout.destroyed && !child.stdout.readableEnded) {
      drainTimer = setTimeout(() => child.stdout.destroy(), 5000);
      drainTimer.unref();
    }
  });
  let stopping;
  async function stop() {
    if (exited || !child.pid) return;
    // Qwen 将等待确认时的 EOF 当成拒绝，随后可能继续请求模型。先发原生中断，
    // 保持输入管道直到进程退出或被回收。撤销配对、关页和异常也经过同一路径。
    if (spec.agentId === 'QWEN' && child.stdin.writable) {
      child.stdin.write(JSON.stringify({ type: 'control_request', request_id: randomUUID(),
        request: { subtype: 'interrupt' } }) + '\n');
    } else child.stdin.end();
    await Promise.race([exit, delay(180, null, { ref: false })]);
    if (exited) return;
    if (windows && env.SystemRoot) {
      const killer = path.join(env.SystemRoot, 'System32', 'taskkill.exe');
      await new Promise(resolve => {
        const task = spawn(killer, ['/PID', String(child.pid), '/T', '/F'], {
          shell: false, windowsHide: true, env: { SystemRoot: env.SystemRoot }, stdio: 'ignore', timeout: 2000,
        });
        task.once('error', resolve);
        task.once('exit', resolve);
      });
    } else if (!windows) {
      try { process.kill(-child.pid, 'SIGTERM'); } catch { child.kill('SIGTERM'); }
      await Promise.race([exit, delay(600, null, { ref: false })]);
    }
    if (!exited) {
      if (windows) child.kill('SIGKILL');
      else try { process.kill(-child.pid, 'SIGKILL'); } catch { child.kill('SIGKILL'); }
      await exit;
    }
  }
  return { child, exit, closed, stop: () => stopping ??= stop() };
}

async function readVersion(id, bin, cwd, env, root) {
  if (id === 'GEMINI') return gemini.version(bin, cwd, root, openChild);
  if (id === 'CLAUDE') return claudeVersion(bin, cwd, env);
  const proc = openChild({ bin, cwd, env }, ['--version']);
  try {
    let output = '';
    proc.child.stdin.end();
    proc.child.stdout.on('error', () => {}).setEncoding('utf8').on('data', chunk => {
      if (output.length < 512) output += chunk.slice(0, 512 - output.length);
    });
    // 新装 Codex 的官方启动器和平台程序首次运行明显慢于再次查询。
    const timeout = id === 'CODEX' ? 12_000 : 3500;
    const code = await Promise.race([proc.closed, delay(timeout, null, { ref: false })]);
    if (code !== 0) return '';
    // 仅按已验收版本的完整版本行匹配，不接受碰巧具有相同数字前缀的预览版或诊断信息。
    if (id === 'QWEN' || id === 'OPENCODE')
      return output.trim() === (id === 'OPENCODE' ? 'opencode v' : '') + bin.version ? bin.version : '';
    const version = output.match(/\b[vV]?(\d{1,4}\.\d{1,5}\.\d{1,5})\b/)?.[1] || '';
    if (bin.version && version !== bin.version) return '';
    if (id === 'PI' && piMode(version) !== (bin.piMode || 'current')) return '';
    return version;
  } finally { await proc.stop(); }
}

// 所有清单请求、重新检测与会话启动共用三个版本探测名额。一个慢程序只占自己的名额。
// 交接名额时直接唤醒队首，避免同时进来的请求插队。
const pendingVersions = [];
let activeVersions = 0;
async function versionSlot(run) {
  if (activeVersions < 3) activeVersions++;
  else await new Promise(resolve => pendingVersions.push(resolve));
  try { return await run(); }
  finally {
    if (pendingVersions.length) pendingVersions.shift()();
    else activeVersions--;
  }
}

async function discover({ cwd, agents }, root) {
  requireValue(Array.isArray(agents));
  const dir = workspace(cwd);
  const env = childEnvironment(dir);
  const ids = [...new Set(agents)].filter(id => programs.has(id));
  // 保留用户给出的顺序。缺少密钥、缺少程序或单个版本查询失败都只影响对应助手。
  return Promise.all(ids.map(async id => {
    const program = programs.get(id);
    if (id === 'GEMINI' && !gemini.configured()) {
      return { id, name: 'Gemini CLI · 需电脑 API Key 和模型', available: false, version: '', inheritsExtensions: false };
    }
    if (id === 'CLAUDE' && !claudeConfigured()) {
      return { id, name: 'Claude Code · 需电脑 API Key', available: false, version: '', inheritsExtensions: false };
    }
    let version = '';
    if (program.command) {
      try {
        version = await versionSlot(() => {
          const bin = selectBin(id, program, dir, env, root);
          return readVersion(id, bin, dir, env, root);
        });
      } catch { /* 获取不到版本不算可用。 */ }
    }
    return { id, name: program.name, version, available: Boolean(version),
      ...(typeof program.inheritsExtensions === 'boolean' ? { inheritsExtensions: program.inheritsExtensions } : {}) };
  }));
}

// 固定分帧上限，按顺序等待落盘，不能把任意诊断行当作助手回复。
async function* messages(stream) {
  let pending = '';
  stream.setEncoding('utf8');
  for await (const chunk of stream) {
    pending += chunk;
    let start = 0, end;
    while ((end = pending.indexOf('\n', start)) !== -1) {
      const line = pending.slice(start, end);
      start = end + 1;
      requireValue(Buffer.byteLength(line) <= MAX_LINE, 'capacity');
      if (line.trim()) yield JSON.parse(line);
    }
    pending = pending.slice(start);
    requireValue(pending.length <= MAX_LINE, 'capacity');
  }
  if (pending.trim()) {
    requireValue(Buffer.byteLength(pending) <= MAX_LINE, 'capacity');
    yield JSON.parse(pending);
  }
}

function projectFile(cwd, file) {
  if (typeof file !== 'string' || !file || /[\x00-\x1f\x7f]/.test(file)) return;
  const full = path.resolve(cwd, file);
  if (!isInside(cwd, full)) return;
  const parts = path.relative(cwd, full).split(path.sep);
  const relative = parts.join('/');
  if (!relative || Buffer.byteLength(relative) > 1024) return;
  let current = cwd;
  for (const [i, part] of parts.entries()) {
    if (!part || part.startsWith('.') || /[\\:]/.test(part)) return;
    current = path.join(current, part);
    try {
      const stat = fs.lstatSync(current, { throwIfNoEntry: false });
      if (stat?.isSymbolicLink() || (stat?.isFile() && stat.nlink !== 1)) return;
      if (i < parts.length - 1 ? !stat?.isDirectory() : stat && !stat.isFile()) return;
    } catch { return; }
  }
  return relative;
}

function patchFiles(cwd, changes) {
  if (!Array.isArray(changes) || !changes.length || changes.length > 16) return;
  const result = [];
  for (const change of changes) {
    const file = projectFile(cwd, change?.path);
    const action = change?.kind?.type;
    if (!file || !['add', 'update', 'delete'].includes(action) || change.kind.move_path || change.kind.movePath) return;
    result.push({ path: file, action });
  }
  return result;
}

function fileIdentity(file) {
  const stat = fs.lstatSync(file, { bigint: true, throwIfNoEntry: false });
  if (!stat) return '';
  if (stat.isFile() && stat.nlink === 1n) return [stat.dev, stat.ino, stat.ctimeNs].join(':');
}

// 手机等待确认期间目标可能已变。复核每一项，变化时整批拒绝。
function patchIdentity(cwd, files) {
  const ids = [];
  for (const file of files) {
    if (projectFile(cwd, file.path) !== file.path) return;
    const identity = fileIdentity(path.join(cwd, file.path));
    if (file.action === 'add' ? identity !== '' : !identity) return;
    ids.push(identity);
  }
  return ids.join(',');
}

// 只接受本轮内对已存在的单一普通文件的访问。不要直接回送服务端的权限对象。
function filePermission(spec, params) {
  const request = params.permissions;
  const files = request?.fileSystem;
  if (!files || request.network != null || params.cwd !== spec.cwd ||
      (params.environmentId && params.environmentId !== 'local') ||
      !Array.isArray(files.entries) || files.entries.length !== 1) return;
  const entry = files.entries[0];
  const access = entry?.access;
  const absolute = entry?.path?.path;
  if (entry?.path?.type !== 'path' || !['read', 'write'].includes(access) ||
      !spec.permissions.has('files.' + access) || typeof absolute !== 'string' ||
      !path.isAbsolute(absolute) || path.resolve(absolute) !== absolute) return;
  for (const key of ['read', 'write']) {
    const paths = files[key];
    if (paths == null) continue;
    if (!Array.isArray(paths) || (paths.length &&
        (access !== key || paths.length !== 1 || paths[0] !== absolute))) return;
  }
  const relative = projectFile(spec.cwd, absolute);
  if (!relative) return;
  const identity = fileIdentity(absolute);
  if (identity) return { absolute, relative, access, identity };
}

// 只接收本次电脑端进程专用的配置。启动时即从可继承环境移除，不回退到通用变量或系统登录。
const { store: keyStore, supported: keyAgent } = require('./key-store.cjs');
function claudeApi() {
  return keyStore(process.env, 'CLAUDE').current();
}
function claudeConfigured() {
  return Boolean(claudeApi());
}

// 配置和会话只写入电脑服务的私有目录。探测、不同项目、会话和计费来源各自隔离。
// 旧个人会话没有这个私有目录，不能让 --resume 去检索个人登录或借别人的会话续接。
function claudeEnvironment(env, cwd, session, api = claudeApi()) {
  try {
    requireValue(api && !api.signal.aborted);
    const parent = canonical(windows ? env.LOCALAPPDATA : env.HOME, cwd);
    const root = path.join(parent, windows ? 'DouyaHost' : '.douya-host');
    external(root, cwd);
    requireValue(!isInside(root, cwd));
    const { privateDir } = require('./identity.cjs');
    const storage = privateDir(root);
    requireValue(fs.realpathSync.native(storage) === root);
    const host = require('node:process');
    function child(dir, name, existing = false) {
      const file = path.join(dir, name);
      if (!existing && !fs.existsSync(file)) fs.mkdirSync(file, { mode: 0o700 });
      const st = fs.lstatSync(file);
      requireValue(st.isDirectory() && fs.realpathSync.native(file) === file &&
        (host.platform === 'win32' || st.uid === host.getuid() && !(st.mode & 0o077)));
      return file;
    }
    const dir = child(storage, 'claude-api');
    const id = session ? require('node:crypto').createHmac('sha256', api.key)
      .update(JSON.stringify([api.base, cwd, session.workspaceId, session.sessionId, ...(api.model ? [api.model] : [])])).digest('hex') : 'probe';
    const home = child(dir, id, Boolean(session?.resumeId));
    const config = child(home, 'config', Boolean(session?.resumeId));
    const tmp = child(home, 'tmp');
    const isolated = { ...env, CLAUDE_CONFIG_DIR: config, CLAUDE_CODE_SIMPLE: '1',
      CLAUDE_CODE_DISABLE_BACKGROUND_TASKS: '1',
      DISABLE_ERROR_REPORTING: '1', API_MAX_RETRIES: '0', HOME: home, USERPROFILE: home,
      APPDATA: home, LOCALAPPDATA: home, XDG_CONFIG_HOME: home, XDG_STATE_HOME: home,
      XDG_DATA_HOME: home, XDG_CACHE_HOME: home, TMP: tmp, TEMP: tmp, TMPDIR: tmp };
    // Linux 上额外启用环境清理会强制要求 bubblewrap。只继承明确的启用意愿，绝不强制关闭。
    if (host.platform === 'darwin' || /^(1|true|yes|on)$/i.test(host.env.CLAUDE_CODE_SUBPROCESS_ENV_SCRUB || ''))
      isolated.CLAUDE_CODE_SUBPROCESS_ENV_SCRUB = '1';
    delete isolated.CODEX_HOME;
    return isolated;
  } catch { throw fail('unavailable'); }
}

async function claudeVersion(bin, cwd, env) {
  const clean = claudeEnvironment(env, cwd);
  const proc = openChild({ bin, cwd: clean.HOME, env: clean }, ['--version', '--bare']);
  try {
    let output = '';
    proc.child.stdin.end();
    proc.child.stdout.on('error', () => {}).setEncoding('utf8').on('data', chunk => {
      if (output.length < 128) output += chunk.slice(0, 128 - output.length);
    });
    const code = await Promise.race([proc.closed, delay(12_000, null, { ref: false })]);
    const match = /^(\d{1,4})\.(\d{1,5})\.(\d{1,5}) \(Claude Code\)$/.exec(output.trim());
    if (code !== 0 || !match) return '';
    const [major, minor, patch] = match.slice(1).map(Number);
    // 官方 2.1.81 才引入 --bare，明确关闭 OAuth 和钥匙串认证。
    if (major < 2 || major === 2 && (minor < 1 || minor === 1 && patch < 81)) return '';
    const version = [major, minor, patch].join('.');
    return bin.version && version !== bin.version ? '' : version;
  } finally { await proc.stop(); }
}

// 即使自定义端点错误地在响应正文中回显密钥，也不能落入 CLI 自身会话或手机。
// 只保留可能被下一块补全的尾部；完整的 SSE 行应当立即写出。
function withoutSecret(secret) {
  const key = Buffer.from(secret);
  let tail = Buffer.alloc(0);
  return new (require('node:stream').Transform)({
    transform(chunk, _, done) {
      const bytes = tail.length ? Buffer.concat([tail, chunk]) : chunk;
      if (bytes.includes(key)) return done(fail('unavailable'));
      let end = bytes.length;
      if (bytes.at(-1) !== 10) {
        for (let n = Math.min(key.length - 1, bytes.length); n > 0; n--) {
          if (bytes[bytes.length - n] === key[0] && bytes.subarray(-n).equals(key.subarray(0, n))) {
            end -= n;
            break;
          }
        }
      }
      tail = bytes.subarray(end);
      done(null, bytes.subarray(0, end));
    },
    flush(done) { done(null, tail); },
  });
}

// 官方 --bare 支持 ANTHROPIC_BASE_URL。CLI 只获得本轮回环票据，不接触真实密钥。
// 仅允许一次 Messages 请求和必要的计数；禁重定向、代理环境和自动重投，任何异常均关闭。
async function claudeBridge(turn, api) {
  requireValue(api && !api.signal.aborted, 'unavailable');
  const http = require('node:http');
  const { pipeline } = require('node:stream/promises');
  const controller = new AbortController();
  const ticket = require('node:crypto').randomBytes(32).toString('hex');
  let address, sent = false, counted = false, confirmed = false;
  const server = http.createServer({ maxHeaderSize: 32 * 1024 }, async (req, res) => {
    function reject(status = 403) {
      if (res.headersSent || res.destroyed) return res.destroy();
      res.writeHead(status, { 'content-type': 'application/json', 'x-should-retry': 'false', connection: 'close' });
      res.end('{"type":"error","error":{"type":"api_error","message":"API unavailable"}}');
    }
    req.on('error', () => {});
    res.on('error', () => {});
    const h = req.headers;
    const path = /^\/v1\/messages(\/count_tokens)?(?:\?beta=true)?$/.exec(req.url);
    if (!path || !address || api.signal.aborted || controller.signal.aborted || req.method !== 'POST' || h.host !== address ||
        h.origin || h.authorization || h['x-api-key'] !== ticket || h['content-encoding'] ||
        !/^application\/json(?:;|$)/i.test(h['content-type'] || '') || sent || (path[1] && counted)) return reject();
    if (path[1]) counted = true;
    else sent = true;
    const local = new AbortController();
    const signal = AbortSignal.any([controller.signal, local.signal, api.signal]);
    res.once('close', () => { if (!res.writableFinished) local.abort(); });
    let status = 502;
    try {
      const chunks = [];
      let size = 0;
      for await (const chunk of req) {
        size += chunk.length;
        requireValue(size <= 32 * 1024 * 1024);
        chunks.push(chunk);
      }
      requireValue(size > 0 && !signal.aborted);
      const body = Buffer.concat(chunks, size);
      // 指定模型时，只有原生 CLI 实际请求的模型与授权一致，才能发送到计费端。
      if (api.model) requireValue(JSON.parse(body.toString('utf8')).model === api.model, 'forbidden');
      const headers = { 'content-type': 'application/json', 'content-length': size, 'x-api-key': api.key,
        'anthropic-version': '2023-06-01', 'accept-encoding': 'identity' };
      if (h['anthropic-beta'] && /^[a-zA-Z0-9,_. -]{1,8192}$/.test(h['anthropic-beta'])) {
        headers['anthropic-beta'] = h['anthropic-beta'];
      }
      const transport = api.base.startsWith('https:') ? require('node:https') : http;
      const upstream = await new Promise((resolve, rejectRequest) => {
        const out = transport.request(api.base + req.url, { method: 'POST', headers, agent: false,
          rejectUnauthorized: true, signal, timeout: 300_000 }, resolve);
        out.once('error', rejectRequest);
        out.once('timeout', () => out.destroy(fail('unavailable')));
        out.end(body);
      });
      const type = upstream.headers['content-type']?.split(';')[0]?.trim().toLowerCase();
      if (upstream.statusCode !== 200 || !['application/json', 'text/event-stream'].includes(type) ||
          !['identity', undefined].includes(upstream.headers['content-encoding'])) {
        if (upstream.statusCode >= 400 && upstream.statusCode <= 599) status = upstream.statusCode;
        upstream.destroy();
        throw fail('unavailable');
      }
      if (!path[1]) confirmed = true;
      res.writeHead(200, { 'content-type': type, 'cache-control': 'no-store' });
      await pipeline(upstream, withoutSecret(api.key), res, { signal });
    } catch {
      if (!path[1]) turn.failed = true;
      reject(status);
    }
  });
  server.maxConnections = 4;
  let closing;
  const close = () => closing ??= new Promise(resolve => {
    controller.abort();
    server.close(() => resolve());
    server.closeAllConnections();
  });
  try {
    await new Promise((resolve, reject) => {
      server.once('error', reject);
      server.listen(0, '127.0.0.1', resolve);
    });
    address = '127.0.0.1:' + server.address().port;
    return { close, confirmed: () => confirmed,
      env: { ANTHROPIC_BASE_URL: 'http://' + address, ANTHROPIC_API_KEY: ticket } };
  } catch {
    await close();
    throw fail('unavailable');
  }
}

// 若用户恰在本机监听建立期间撤权，关闭操作同样要等到入口和在途连接已释放。
async function stopBridge(turn) {
  const bridge = turn.bridge || await turn.opening.catch(() => null);
  await bridge?.close();
}

const codexOptions = [
  'app-server', '--listen', 'stdio://',
  ...['check_for_update_on_startup=false', 'analytics.enabled=false', 'feedback.enabled=false',
    'features.plugins=false', 'features.apps=false', 'features.shell_tool=false', 'features.unified_exec=false',
    'features.multi_agent=false', 'features.hooks=false', 'features.view_image=false', 'features.goals=false',
    'features.image_generation=false', 'features.computer_use=false', 'features.browser_use=false',
    'features.skill_mcp_dependency_install=false', 'features.remote_plugin=false', 'web_search="disabled"',
    'sandbox_mode="read-only"', 'approval_policy="on-request"', 'approvals_reviewer="user"']
    .flatMap(setting => ['-c', setting]),
];

class Adapter {
  constructor(spec) {
    this.spec = spec;
    this.native = spec.resumeId;
    this.counter = 0;
    this.closed = false;
    const helpers = { regular, projectFile, workspaceIdentity, fileIdentity };
    if (spec.agentId === 'GEMINI') this.driver = gemini.driver(this, helpers);
    if (spec.agentId === 'QWEN') this.driver = require('./native-assistants.cjs').qwen(this, helpers);
    if (spec.agentId === 'OPENCODE') this.driver = require('./opencode-assistant.cjs').opencode(this, helpers);
  }

  async send({ taskId, text }) {
    requireValue(safeId(taskId) && typeof text === 'string' && text.trim() &&
      Buffer.byteLength(text) <= 65536 && !text.includes('\0'));
    requireValue(!this.closed && !this.spec.permit?.signal.aborted, 'unavailable');
    requireValue(!this.turn, 'busy');
    requireValue(workspaceIdentity(this.spec.cwd) === this.spec.identity, 'stale');
    const turn = this.turn = {
      taskId, text, patches: new Map(), content: new Map(), bytes: 0, early: [], earlySize: 0,
    };
    try {
      if (this.driver) { await this.driver.start(turn); return; }
      if (this.spec.agentId === 'CLAUDE') {
        turn.opening = claudeBridge(turn, this.spec.permit);
        const bridge = await turn.opening;
        if (this.closed || turn.finishing || this.turn !== turn) return bridge.close();
        turn.bridge = bridge;
        requireValue(workspaceIdentity(this.spec.cwd) === this.spec.identity, 'stale');
        turn.claude = claudeEnvironment(this.spec.env, this.spec.cwd, this.spec.claude, this.spec.permit);
      }
      if (this.spec.agentId !== 'CODEX') return this.print(turn);
      if (this.proc) return this.startTurn(turn);
      const grant = this.spec.permissions;
      const files = grant.has('files.read') || grant.has('files.write');
      this.start([...codexOptions, '-c', 'features.request_permissions_tool=' + files]);
      this.request(turn, 'initialize', {
        clientInfo: { name: 'douya_host', version: '1.0.0' }, capabilities: { experimentalApi: false },
      });
    } catch {
      await this.finish(turn, 'error', { code: 'unavailable' });
    }
  }

  start(args, isolated) {
    const turn = this.turn;
    const proc = this.proc = openChild(isolated ? { ...this.spec, ...isolated } : turn?.bridge ?
      { ...this.spec, env: { ...turn.claude, ...turn.bridge.env } } : this.spec, args);
    this.read(proc).catch(() => this.close());
  }

  async read(proc) {
    try {
      for await (const frame of messages(proc.child.stdout)) {
        if (this.closed || this.proc !== proc) return;
        const turn = this.turn;
        if (!turn || turn.finishing) continue;
        if (this.spec.agentId === 'CODEX') await this.codex(turn, frame);
        else if (this.driver && !turn.cancelling) await this.driver.frame(turn, frame);
        else if (!turn.cancelling) await this.printEvent(turn, frame);
      }
      if (this.proc !== proc || this.closed) return;
      const code = await Promise.race([proc.exit, delay(1500, null, { ref: false })]);
      if (this.proc !== proc || this.closed) return;
      const turn = this.turn;
      if (code === 0 && turn?.complete && !turn.failed) {
        if (this.driver?.commit) {
          await this.driver.commit(turn);
          if (this.closed || this.proc !== proc || this.turn !== turn) return;
        }
        this.proc = undefined;
        await this.finish(turn, turn.interrupted ? 'cancelled' : 'complete');
      } else if (turn) {
        await this.finish(turn, 'error', { code: 'unavailable' });
      } else {
        this.proc = undefined;
        await proc.stop();
      }
    } catch (error) {
      if (this.proc === proc && this.turn) {
        const code = ['forbidden', 'capacity', 'stale', 'unsupported'].includes(error.code) ? error.code : 'unavailable';
        await this.finish(this.turn, 'error', { code });
      } else if (this.proc === proc) {
        this.proc = undefined;
        await proc.stop();
      }
    }
  }

  async publish(turn, type, data) {
    if (this.turn !== turn || turn.cancelling || turn.finishing || this.closed) return;
    const accepted = await this.spec.emit({ taskId: turn.taskId, type, data });
    requireValue(accepted !== false, 'stale');
  }

  async model(turn, name) {
    if (typeof name !== 'string' || !/^[a-zA-Z0-9][a-zA-Z0-9._:/+-]{0,127}$/.test(name) ||
        name.includes('://') || name === turn.model) return;
    turn.model = name;
    await this.publish(turn, 'native.model', { name });
  }

  async finish(turn, type, data = {}) {
    if (this.turn !== turn || turn.finishing || this.closed) return;
    turn.finishing = true;
    if (turn.opening) await stopBridge(turn);
    clearTimeout(turn.timer);
    if (turn.cancelling) { type = 'cancelled'; data = {}; }
    if (type !== 'complete') {
      const proc = this.proc;
      await this.driver?.shutdown?.(turn);
      await proc?.stop();
      if (this.proc === proc) this.proc = undefined;
    }
    this.driver?.cleanup?.(turn);
    this.turn = undefined;
    if (!this.closed) await this.spec.emit({ taskId: turn.taskId, type, data });
  }

  close() {
    return this.closing ??= this.disconnect();
  }

  async disconnect() {
    this.closed = true;
    const turn = this.turn;
    if (turn?.opening) await stopBridge(turn);
    // 中断流会唤醒读循环并清空 this.proc。先保留句柄，所有关闭者都等同一次回收结束。
    const proc = this.proc;
    clearTimeout(turn?.timer);
    this.turn = undefined;
    try {
      if (turn) await this.driver?.shutdown?.(turn);
    } finally {
      await proc?.stop();
      if (this.proc === proc) this.proc = undefined;
      this.driver?.cleanup?.(turn);
    }
  }

  async cancel(taskId) {
    const turn = this.turn;
    requireValue(turn && !turn.finishing && turn.taskId === taskId, 'stale');
    if (turn.cancelling) return;
    turn.cancelling = true;
    clearTimeout(turn.timer);
    if (this.spec.agentId === 'CODEX' && turn.nativeTurn && this.proc?.child.stdin.writable) {
      this.write({ id: ++this.counter, method: 'turn/interrupt',
        params: { threadId: this.native, turnId: turn.nativeTurn } });
      turn.timer = setTimeout(() => this.finish(turn, 'cancelled').catch(() => this.close()), 1800);
      turn.timer.unref();
    } else {
      await this.finish(turn, 'cancelled');
    }
  }

  write(value) {
    requireValue(this.proc?.child.stdin.writable, 'unavailable');
    this.proc.child.stdin.write(JSON.stringify(value) + '\n');
  }

  request(turn, method, params) {
    if (turn !== this.turn || turn.cancelling || turn.finishing) return;
    const id = ++this.counter;
    turn.request = { id, method };
    clearTimeout(turn.timer);
    turn.timer = setTimeout(() => this.finish(turn, 'error', { code: 'unavailable' })
      .catch(() => this.close()), 30_000);
    turn.timer.unref();
    this.write({ id, method, params });
  }

  startTurn(turn) {
    this.request(turn, 'turn/start', {
      threadId: this.native, cwd: this.spec.cwd, input: [{ type: 'text', text: turn.text, text_elements: [] }],
      approvalPolicy: 'on-request', approvalsReviewer: 'user',
      sandboxPolicy: { type: 'readOnly', networkAccess: false },
    });
    turn.text = undefined;
  }

  async append(turn, key, text, snapshot = false) {
    if (typeof text !== 'string' || !text) return;
    const prior = turn.content.get(key) || '';
    if (snapshot && prior) {
      if (this.driver) requireValue(text.startsWith(prior), 'stale');
      if (!text.startsWith(prior)) return;
      text = text.slice(prior.length);
    }
    turn.bytes += Buffer.byteLength(text);
    requireValue(turn.bytes <= 4 * 1024 * 1024, 'capacity');
    turn.content.set(key, prior + text);
    // 按 UTF-16 安全边界切片，每条 UTF-8 正文均小于 64 KiB。
    for (let start = 0; start < text.length;) {
      let end = Math.min(start + 16000, text.length);
      if (end < text.length && /[\ud800-\udbff]/.test(text[end - 1])) end--;
      await this.publish(turn, 'delta', { text: text.slice(start, end) });
      start = end;
    }
  }

  async codex(turn, frame) {
    const { id, method, params, result, error } = frame;
    if (turn.cancelling) {
      if (method === 'turn/completed' && params?.threadId === this.native && params.turn?.id === turn.nativeTurn)
        await this.finish(turn, 'cancelled');
      return;
    }
    if (!method) {
      if (!turn.request || turn.request.id !== id) return;
      clearTimeout(turn.timer);
      const request = turn.request.method;
      turn.request = undefined;
      requireValue(!error && result, 'unavailable');
      if (request === 'initialize') {
        this.write({ method: 'initialized', params: {} });
        this.request(turn, this.native ? 'thread/resume' : 'thread/start', {
          ...(this.native ? { threadId: this.native, excludeTurns: true } : { ephemeral: false }),
          cwd: this.spec.cwd, sandbox: 'read-only', approvalPolicy: 'on-request', approvalsReviewer: 'user',
        });
      } else if (request === 'thread/start' || request === 'thread/resume') {
        const threadId = result.thread?.id;
        requireValue(nativeId(threadId) && (!this.native || this.native === threadId), 'stale');
        requireValue(result.sandbox?.type === 'readOnly' && result.sandbox.networkAccess === false &&
          result.approvalsReviewer === 'user' && result.approvalPolicy === 'on-request' &&
          workspace(result.cwd) === this.spec.cwd &&
          (!result.thread.cwd || workspace(result.thread.cwd) === this.spec.cwd), 'forbidden');
        this.native = threadId;
        await this.publish(turn, 'native.session', { id: threadId });
        await this.model(turn, result.model);
        this.startTurn(turn);
      } else if (request === 'turn/start') {
        requireValue(nativeId(result.turn?.id), 'unsupported');
        turn.nativeTurn = result.turn.id;
        for (const event of turn.early.splice(0)) {
          if (this.turn !== turn || turn.finishing) break;
          await this.codex(turn, event);
        }
      }
      return;
    }

    // 仅 turn/start 回执能指定本轮。早到的通知先限量暂存，不能用上轮的结束通知抢占绑定。
    if (turn.request?.method === 'turn/start' && params?.threadId === this.native) {
      turn.earlySize += Buffer.byteLength(JSON.stringify(frame));
      requireValue(turn.early.length < 64 && turn.earlySize < MAX_LINE, 'capacity');
      turn.early.push(frame);
      return;
    }
    const sameTurn = turn.nativeTurn && params?.threadId === this.native &&
      (params.turnId ?? params.turn?.id) === turn.nativeTurn;
    if (id != null) {
      if (!sameTurn) return this.rejectRequest(id);
      return this.approval(turn, frame);
    }
    if (!sameTurn) return;
    switch (method) {
      case 'model/rerouted':
        return this.model(turn, params.toModel);
      case 'turn/started':
        return this.publish(turn, 'progress', { label: '正在处理' });
      case 'item/agentMessage/delta':
        return this.append(turn, params.itemId, params.delta);
      case 'item/started':
      case 'item/completed':
        return this.item(turn, params.item, method === 'item/completed');
      case 'error':
        if (params.willRetry === true) return this.publish(turn, 'progress', { label: '正在重试' });
        return this.finish(turn, 'error', { code: 'unavailable' });
      case 'turn/completed':
        if (params.turn?.status === 'interrupted') return this.finish(turn, 'cancelled');
        if (params.turn?.status === 'completed' && !turn.approval) return this.finish(turn, 'complete');
        return this.finish(turn, 'error', { code: 'unavailable' });
    }
  }

  async item(turn, item, done) {
    if (item?.type === 'agentMessage') {
      if (done) await this.append(turn, item.id, item.text, true);
      return;
    }
    const name = new Map([
      ['commandExecution', '命令'], ['fileChange', '文件修改'], ['mcpToolCall', 'MCP'],
      ['webSearch', '搜索'], ['dynamicToolCall', '工具'], ['imageView', '查看图片'],
    ]).get(item?.type);
    if (!name) return;
    let status = 'started';
    if (done) {
      status = item.status ?? 'completed';
      if (!['completed', 'declined', 'failed'].includes(status)) return;
    }
    await this.publish(turn, done ? 'tool.result' : 'tool', { name, status });
    if (item.type === 'fileChange' && safeId(item.id)) {
      const files = patchFiles(this.spec.cwd, item.changes);
      if (done) {
        turn.patches.delete(item.id);
        if (item.status === 'completed' && files) {
          for (const file of files) await this.publish(turn, 'file', file);
        }
      } else if (files && turn.patches.size < 16) {
        turn.patches.set(item.id, files);
      }
    }
  }

  rejectRequest(id) {
    this.write({ id, error: { code: -32601, message: 'Unsupported request' } });
  }

  async approval(turn, { id, method, params }) {
    requireValue(Number.isSafeInteger(id) || safeId(id), 'unsupported');
    if (method === 'item/permissions/requestApproval') {
      const file = !turn.approval && filePermission(this.spec, params);
      if (!file) {
        this.write({ id, result: { permissions: {}, scope: 'turn' } });
        return this.publish(turn, 'progress', { label: '已拒绝超出授权范围的请求' });
      }
      const approvalId = randomUUID();
      turn.approval = { id, approvalId, file };
      return this.publish(turn, 'approval', {
        approvalId, title: file.access === 'write' ? '允许本轮写入这个文件？' : '允许本轮读取这个文件？',
        detail: file.relative,
      });
    }
    if (method !== 'item/fileChange/requestApproval' && method !== 'item/commandExecution/requestApproval')
      return this.rejectRequest(id);

    // 不允许借审批取得 shell、网络、整个目录或持续授权。仅可逐次确认已列明的工作区文件。
    const files = method === 'item/fileChange/requestApproval' && !params.grantRoot &&
      this.spec.permissions.has('files.write') && turn.patches.get(params.itemId);
    const identity = files && patchIdentity(this.spec.cwd, files);
    const detail = files && files.map(row => row.action + ' ' + row.path).join('\n');
    if (!files || identity === undefined || turn.approval || Buffer.byteLength(detail) > 2048) {
      this.write({ id, result: { decision: 'decline' } });
      return this.publish(turn, 'progress', { label: '已拒绝超出授权范围的请求' });
    }
    const approvalId = randomUUID();
    turn.approval = { id, approvalId, files, identity, itemId: params.itemId };
    await this.publish(turn, 'approval', { approvalId, title: '允许本次文件修改？', detail });
  }

  async answer({ taskId, approvalId, decision }) {
    const turn = this.turn;
    const request = turn?.approval;
    requireValue(request && !turn.finishing && !turn.cancelling && turn.taskId === taskId &&
      request.approvalId === approvalId, 'stale');
    requireValue(decision === 'allow' || decision === 'deny');
    if (this.driver) return this.driver.answer(turn, request, decision);
    const sameProject = decision === 'allow' && workspaceIdentity(this.spec.cwd) === this.spec.identity;
    if (request.file) {
      const { access, absolute, identity } = request.file;
      const entry = { access, path: { type: 'path', path: absolute } };
      const fileSystem = { entries: [entry], [access]: [absolute] };
      const unchanged = filePermission(this.spec, {
        permissions: { fileSystem }, cwd: this.spec.cwd,
      })?.identity === identity;
      turn.approval = undefined;
      const permissions = sameProject && unchanged ? { fileSystem } : {};
      this.write({ id: request.id, result: { permissions, scope: 'turn' } });
      if (decision === 'allow' && !(sameProject && unchanged))
        await this.publish(turn, 'progress', { label: '文件已变化，未授予访问权限' });
      return;
    }
    const unchanged = sameProject && turn.patches.get(request.itemId) === request.files &&
      patchIdentity(this.spec.cwd, request.files) === request.identity;
    turn.approval = undefined;
    this.write({ id: request.id, result: {
      decision: unchanged ? 'accept' : 'decline',
    } });
    if (decision === 'allow' && !unchanged)
      await this.publish(turn, 'progress', { label: '文件已变化，已拒绝这次修改' });
  }

  // 非交互式打印接口没有可信审批通道，显式关闭工具与扩展，不允许直接执行电脑命令。
  print(turn) {
    const claude = this.spec.agentId === 'CLAUDE';
    if (!claude) turn.expectedSession = this.native || randomUUID();
    const args = claude ? [
      '--print', '--bare', '--verbose', '--output-format', 'stream-json', '--include-partial-messages',
      '--tools', '', '--permission-mode', 'dontAsk', '--disable-slash-commands', '--setting-sources', '',
      ...(this.spec.permit.model ? ['--model', this.spec.permit.model] : []),
      '--strict-mcp-config', '--mcp-config', '{"mcpServers":{}}',
      ...(this.native ? ['--resume', this.native] : []),
    ] : [
      '--print', '--mode', 'json', '--offline', '--no-approve', '--no-tools', '--no-extensions',
      ...(this.spec.bin.piMode === 'classic' ? [] : ['--no-mcp']),
      '--no-skills', '--no-prompt-templates', '--no-themes', '--no-context-files',
      ...(this.native ? ['--session', this.native] : ['--session-id', turn.expectedSession]),
    ];
    this.start(args);
    this.proc.child.stdin.end(turn.text);
    turn.text = undefined;
    turn.message = 0;
  }

  async printEvent(turn, frame) {
    if (turn.complete || turn.failed) return;
    const claude = this.spec.agentId === 'CLAUDE';
    const type = frame.type;
    const id = claude ? frame.session_id : type === 'session' ? frame.id : null;
    if (id != null) {
      const expected = turn.expectedSession || this.native;
      requireValue(nativeId(id) && (!expected || id === expected), 'stale');
      if (!turn.verified) {
        if (!claude && frame.cwd) requireValue(workspace(frame.cwd) === this.spec.cwd, 'forbidden');
        turn.verified = true;
        this.native = id;
        await this.publish(turn, 'native.session', { id });
      }
    }
    if (frame.error || frame.isApiErrorMessage || frame.is_error || type === 'error') {
      turn.failed = true;
      return;
    }
    if (!turn.verified) return;
    if (claude) {
      // 电脑指定的 API 未返回成功之前，不能把别的来源或 CLI 诊断当成助手答复。
      if (['assistant', 'stream_event', 'result'].includes(type) && !turn.bridge.confirmed()) {
        turn.failed = true;
        return;
      }
      if (type === 'system' && frame.subtype === 'init') await this.model(turn, frame.model);
      if (type === 'stream_event') {
        const event = frame.event;
        if (event?.type === 'message_start') turn.message++;
        if (event?.type === 'content_block_delta' && event.delta?.type === 'text_delta') {
          await this.append(turn, turn.message + '.' + event.index, event.delta.text);
        }
      } else if (type === 'assistant') {
        await this.model(turn, frame.message?.model);
        await this.textBlocks(turn, frame.message);
      } else if (type === 'result' && frame.subtype === 'success') {
        if (!turn.bytes) await this.append(turn, 'final', frame.result);
        turn.complete = true;
      }
    } else {
      if (type === 'message_start' && frame.message?.role === 'assistant') {
        turn.message++;
        await this.model(turn, frame.message.model);
      }
      if (type === 'message_update' && frame.assistantMessageEvent?.type === 'text_delta') {
        const event = frame.assistantMessageEvent;
        await this.append(turn, turn.message + '.' + event.contentIndex, event.delta);
      }
      if (type === 'message_end' && frame.message?.role === 'assistant') {
        await this.model(turn, frame.message.model);
        if (['error', 'aborted'].includes(frame.message.stopReason)) turn.failed = true;
        else await this.textBlocks(turn, frame.message);
      }
      if (type === 'agent_end' && turn.bytes > 0) turn.complete = true;
    }
  }

  async textBlocks(turn, message) {
    if (message?.role !== 'assistant' || !Array.isArray(message.content)) return;
    for (const [index, block] of message.content.entries()) {
      if (block?.type === 'text') await this.append(turn, turn.message + '.' + index, block.text, true);
    }
  }
}

async function launch({ agentId, cwd, emit, sessionId, workspaceId, deviceId, resumeId, permissions = ['chat'] }, root) {
  const program = programs.get(agentId);
  requireValue(program?.command, 'unsupported');
  requireValue(typeof emit === 'function' && safeId(sessionId) &&
    typeof workspaceId === 'string' && workspaceId.length > 0);
  requireValue(!resumeId || nativeId(resumeId));
  requireValue(Array.isArray(permissions) && permissions.includes('chat'), 'forbidden');
  // 发现、启动和后续每轮都绑定同一授权。切换过程中不能拾取另一渠道。
  const permit = keyAgent(agentId) ? keyStore(process.env, agentId).current() : undefined;
  requireValue(permit !== null, 'unavailable');
  const dir = workspace(cwd);
  const identity = workspaceIdentity(dir);
  const env = childEnvironment(dir);
  const bin = selectBin(agentId, program, dir, env, root);
  // 单独调用 launch 时也要检查实际原生程序版本，不能信任上次发现的缓存或安装目录标签。
  if (program.version) {
    const version = await versionSlot(() => readVersion(agentId, bin, dir, env, root));
    requireValue(version === program.version, 'unavailable');
    requireValue(workspaceIdentity(dir) === identity && commandIdentity(bin, dir) === bin.identity, 'stale');
  }
  requireValue(!permit?.signal.aborted, 'unavailable');
  const adapter = new Adapter({ agentId, permit, sessionId, workspaceId, cwd: dir, identity,
    bin, env, emit, resumeId, root, deviceId, permissions: new Set(permissions) });
  if (agentId === 'CLAUDE') {
    requireValue(await versionSlot(() => claudeVersion(bin, dir, env)), 'unavailable');
    requireValue(workspaceIdentity(dir) === adapter.spec.identity && commandIdentity(bin, dir) === bin.identity, 'stale');
    adapter.spec.claude = { sessionId, workspaceId, resumeId };
    requireValue(!permit.signal.aborted, 'unavailable');
    claudeEnvironment(env, dir, adapter.spec.claude, permit);
  }
  return {
    send: event => adapter.send(event), cancel: taskId => adapter.cancel(taskId),
    close: () => adapter.close(), answer: event => adapter.answer(event),
  };
}

module.exports = { launch, discover, claudeConfigured, geminiConfigured: gemini.configured };
