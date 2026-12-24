'use strict';
// Direct 仅让主 Node 进程直接使用 glibc。模块使用真实文件名，工作区和会话继续使用客体名。
// 这些转换服务于启动兼容性，无法隔离具有同一 UID 或原生扩展权限的恶意代码。
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path').posix;
const os = require('node:os');
const {fileURLToPath, pathToFileURL} = require('node:url');
const Module = require('node:module');
const threads = require('node:worker_threads');
const cp = require('node:child_process');
const dns = require('node:dns');
const net = require('node:net');

const KEY = 'TANUKI_DIRECT';
const cfg = threads.isMainThread ? JSON.parse(process.env[KEY]) : threads.getEnvironmentData(KEY);
delete process.env[KEY];
const {root, mounts, proot, prootEnv, guestEnv} = cfg;
const absolute = p => typeof p === 'string' && p.startsWith('/') && p !== '/' &&
  p.split('/').slice(1).every(name => name && name !== '.' && name !== '..' && !name.includes('\0'));
if (!absolute(root) || !absolute(proot[0]) || mounts.some(m => !absolute(m.host) || !absolute(m.guest))) {
  throw new Error('Direct 启动参数无效');
}
// Worker 不一定继承 execArgv。只通过进程内的线程数据传递配置，不把绑定参数写入配置文件或子命令环境。
if (threads.isMainThread) threads.setEnvironmentData(KEY, cfg);
const byGuest = [...mounts].sort((a,b) => b.guest.length - a.guest.length);
const byHost = [...mounts, {host: root, guest: ''}].sort((a,b) => b.host.length - a.host.length);
const inside = (value, prefix) => value === prefix || value.startsWith(prefix + '/');
const binding = value => byHost.find(m => inside(value, m.host));
const native = {realpath: fs.realpathSync.native, lstat: fs.lstatSync, cwd: process.cwd, chdir: process.chdir};
function guest(value) {
  if (typeof value !== 'string') return value;
  const m = binding(value);
  return m ? (m.guest + value.slice(m.host.length) || '/') : value;
}
function host(value) {
  const physical = binding(value);
  // /dev 原位绑定下还有单独的 /dev/shm，必须让更具体的绑定先命中。
  if (physical && physical.host !== physical.guest) return value;
  const m = byGuest.find(m => inside(value, m.guest));
  return m ? m.host + value.slice(m.guest.length) : root + (value === '/' ? '' : value);
}
function denied() {
  throw Object.assign(new Error('Direct 不支持此文件路径，请切换至 PRoot'), {code: 'EACCES'});
}
// 保留 link/.. 的内核解析顺序。递归创建时也校验最近的已存在父目录，拒绝悬空链接后写入。
function checked(file, noFollow) {
  const leaf = noFollow && !file.endsWith('/') && !['.', '..'].includes(path.basename(file));
  let cursor = leaf && !byHost.some(m => m.host === file) ? path.dirname(file) : file;
  for (;;) {
    if (!binding(cursor)) denied();
    try {
      const physical = native.realpath(cursor);
      if (!binding(physical) || host(guest(physical)) !== physical) denied();
      return file;
    } catch (err) {
      if (err.code !== 'ENOENT' && err.code !== 'ENOTDIR') throw err;
      if (path.basename(cursor) === '..' || native.lstat(cursor, {throwIfNoEntry: false})?.isSymbolicLink()) denied();
      const parent = path.dirname(cursor);
      if (cursor === parent) denied();
      cursor = parent;
    }
  }
}
function stringPath(value) {
  if (value instanceof URL) return fileURLToPath(value);
  if (Buffer.isBuffer(value)) {
    const decoded = value.toString();
    if (!Buffer.from(decoded).equals(value)) denied();
    return decoded;
  }
  return value;
}
function mapped(value, noFollow = false) {
  const input = stringPath(value);
  if (typeof input !== 'string' || !input) return value;
  const file = host(input.startsWith('/') ? input : process.cwd() + '/' + input);
  return checked(file, noFollow);
}

process.cwd = () => guest(native.cwd());
if (threads.isMainThread) process.chdir = value => native.chdir(mapped(value));
for (const key of ['HOME', 'TMPDIR', 'DSH_HOME', 'NODE_COMPILE_CACHE', 'TANUKI_PHONE_FILES']) {
  if (guestEnv[key] !== undefined) process.env[key] = guestEnv[key];
}
process.env.SHELL ||= '/bin/bash';
process.execPath = process.argv[0] = '/opt/node/bin/node';
// Android 分配的 UID 在 glibc 的 passwd 数据库中没有条目。保留实际 uid/gid，不冒充 root。
const userInfo = os.userInfo;
os.userInfo = function(options) {
  try { return userInfo(options); }
  catch (e) {
    if (e.code !== 'ERR_SYSTEM_ERROR' && e.code !== 'ENOENT') throw e;
    const encode = s => options?.encoding === 'buffer' ? Buffer.from(s) : s;
    return {uid: process.getuid(), gid: process.getgid(), username: encode('tanuki'),
      homedir: encode(process.env.HOME), shell: encode(process.env.SHELL)};
  }
};

// 只翻译路径参数，不处理文件内容、文件描述符或任意字符串。返回给客体的目标标识与旧会话一致。
const names = [
  'access', 'appendFile', 'chmod', 'chown', 'copyFile', 'cp', 'createReadStream', 'createWriteStream',
  'exists', 'lchown', 'link', 'lstat', 'lutimes', 'mkdir', 'mkdtemp', 'open', 'openAsBlob', 'opendir',
  'readFile', 'readdir', 'readlink', 'realpath', 'rename', 'rm', 'rmdir', 'stat', 'statfs', 'symlink',
  'truncate', 'unlink', 'unwatchFile', 'utimes', 'watch', 'watchFile', 'writeFile'
];
const leaves = new Set(['lchown','lstat','lutimes','readlink','rename','rm','rmdir','unlink','link']);
const two = new Set(['copyFile', 'cp', 'rename', 'link']);
const returnsPath = new Set(['realpath', 'readlink', 'mkdir', 'mkdtemp', 'readdir']);
function project(value) {
  if (Array.isArray(value)) {
    for (const item of value) {
      if (item instanceof fs.Dirent) item.parentPath = project(item.parentPath);
    }
    return value;
  }
  return Buffer.isBuffer(value) ? Buffer.from(guest(value.toString())) : guest(value);
}
function adaptFs(api, name, key, sync) {
  const fn = api[key];
  if (typeof fn !== 'function') return;
  function mappedCall(...args) {
    const input = stringPath(args[0]);
    const convert = returnsPath.has(name) && typeof input === 'string' && host(input) !== input;
    if (name === 'symlink') {
      args[1] = mapped(args[1], true);
      // 相对链接按原文保存，绝对目标只允许同一绑定内可迁移的相对拼法。
      if (typeof input === 'string' && input.startsWith('/')) {
        const to = mapped(input);
        if (binding(to) !== binding(args[1])) denied();
        args[0] = path.relative(path.dirname(args[1]), to) || '.';
      }
    } else {
      args[0] = mapped(args[0], leaves.has(name));
      // mkdtemp 在前缀后直接追加随机字符，不能在绑定目录的同级创建文件。
      if (name === 'mkdtemp' && byHost.some(m => m.host === args[0])) denied();
      if (two.has(name)) args[1] = mapped(args[1], leaves.has(name));
    }
    if (convert && !sync && api !== fsp && typeof args.at(-1) === 'function') {
      const callback = args.pop();
      args.push((error, result) => callback(error, project(result)));
    }
    const result = Reflect.apply(fn, this, args);
    if (!convert) return result;
    return api === fsp ? result.then(project) : sync ? project(result) : result;
  }
  api[key] = api === fsp && name !== 'watch' ? async function(...args) {
    return mappedCall.apply(this, args);
  } : mappedCall;
  if (fn.native) {
    api[key].native = fn.native;
    adaptFs(api[key], name, 'native', sync);
  }
}
for (const name of names) {
  adaptFs(fs, name, name, false);
  adaptFs(fs, name, name + 'Sync', true);
  adaptFs(fsp, name, name, false);
}

// DSH 查询索引和 JSONL 校验 Worker 不通过 node:fs 打开全部文件。
const sqlite = require('node:sqlite');
sqlite.DatabaseSync = class extends sqlite.DatabaseSync {
  constructor(file, ...rest) { super(file === ':memory:' ? file : mapped(file), ...rest); }
};
threads.Worker = class extends threads.Worker {
  constructor(filename, options = {}) {
    const opts = {...options};
    if (opts.execArgv && !opts.execArgv.includes(__filename)) {
      opts.execArgv = ['--require', __filename, ...opts.execArgv];
    }
    const local = !opts.eval && (typeof filename === 'string' || filename?.protocol === 'file:');
    super(local ? mapped(filename) : filename, opts);
  }
};
function modulePath(value) {
  if (value instanceof URL || value.startsWith('file:')) {
    const url = new URL(value);
    if (url.protocol !== 'file:') return value;
    const physical = pathToFileURL(mapped(url));
    physical.search = url.search;
    physical.hash = url.hash;
    return physical.href;
  }
  return value.startsWith('/') ? mapped(value) : value;
}
const createRequire = Module.createRequire;
// DSH 会从空的配置目录查找内置预设的清单。Direct 的 Node 不使用客体的全局搜索路径。
// 只在当前 DSH 入口下解析缺失的官方清单，不给工作区、CLI 或外部进程增加 NODE_PATH。
const engine = process.argv[1];
const fromEngine = engine && /^\/opt\/engines\/[^/]+\/node_modules\/@deepseek-ai\/dsh\/lib\/bin\.js$/.test(guest(engine))
  ? createRequire(mapped(engine)) : null;
Module.createRequire = filename => {
  const location = modulePath(filename);
  const local = createRequire(location);
  if (!fromEngine || !process.env.DSH_HOME) return local;
  const directory = guest(location.startsWith('file:') ? fileURLToPath(location) : location);
  if (!inside(directory, process.env.DSH_HOME + '/profiles')) return local;
  const resolve = local.resolve;
  local.resolve = function(name, options) {
    try { return resolve(name, options); }
    catch (error) {
      if (error.code !== 'MODULE_NOT_FOUND' || options !== undefined ||
          !/^@deepseek-ai\/dsh-[a-z0-9-]+\/package\.json$/.test(name)) throw error;
      const found = checked(fromEngine.resolve(name));
      if (!inside(native.realpath(found), path.resolve(path.dirname(engine), '../../..'))) denied();
      return found;
    }
  };
  local.resolve.paths = resolve.paths;
  return local;
};
Module.registerHooks({
  resolve(specifier, context, nextResolve) {
    const result = nextResolve(modulePath(specifier), context);
    if (result.url.startsWith('file:')) checked(fileURLToPath(result.url));
    return result;
  }
});

// 不编写可执行脚本，不拼接 shell 命令。stdio、IPC、信号、超时与退出码仍由 Node 自身处理。
const cleanKeys = ['PROOT_LOADER', 'PROOT_TMP_DIR', 'PROOT_L2S_DIR', 'LD_PRELOAD', 'LD_LIBRARY_PATH'];
function plan(file, argv, cwd, originalEnv) {
  if (!file || typeof file !== 'string' || file.includes('=') || file.includes('\0')) throw new TypeError('无效的客体命令');
  const dir = mapped(cwd ?? process.cwd());
  const env = {...originalEnv};
  delete env[KEY];
  delete env.TANUKI_DSH_PATH_CACHE_ROOTS;
  for (const k of cleanKeys) delete env[k];
  for (const k of ['HOME', 'TMPDIR', 'DSH_HOME', 'NODE_COMPILE_CACHE', 'PWD']) {
    if (env[k] !== undefined) env[k] = guest(env[k]);
  }
  const cmd = guest(file);
  const args = [];
  for (let i = 0; i < argv.length; i++) {
    // fork 默认继承主进程的 --require 参数。PRoot 中无需 Direct 桥接。
    if (cmd === '/opt/node/bin/node' && argv[i] === '--require' && argv[i+1] === __filename) { i++; continue; }
    args.push(guest(argv[i]));
  }
  return {file: proot[0], args: [...proot.slice(1), '-w', guest(dir), '/usr/bin/env',
    ...cleanKeys.flatMap(k => ['-u',k]), '--', 'PWD=' + guest(dir), cmd, ...args],
    cwd: dir, env: {...env, ...prootEnv}};
}
const launch = cp.ChildProcess.prototype.spawn;
cp.ChildProcess.prototype.spawn = function(options) {
  // 这里的参数已经经过 Node 的 exec、fork、spawn、shell 与 argv0 重载处理。
  const env = Object.create(null);
  for (const pair of options.envPairs ?? []) {
    const i = pair.indexOf('=');
    if (i > 0) env[pair.slice(0,i)] = pair.slice(i+1);
  }
  const p = plan(options.file, options.args.slice(1), options.cwd, env);
  return launch.call(this, {...options, cwd: p.cwd, file: p.file, args: [p.file, ...p.args],
    envPairs: Object.entries(p.env).map(([k,v]) => k + '=' + v)});
};
// 先保留原始入口。execSync 已显式构造 shell 参数，必须直接调用未包装的 execFileSync。
const {spawnSync, execFileSync} = cp;
for (const [name, original] of Object.entries({spawnSync, execFileSync, execSync: execFileSync})) {
  cp[name] = function(file, args, options) {
    if (!Array.isArray(args)) { options = args ?? options; args = []; }
    const opts = {...options};
    if (name === 'execSync' || opts.shell) {
      // 与 Node 在 POSIX 上显式选择 shell 的参数语义一致。
      args = ['-c', [file, ...args].join(' ')];
      file = typeof opts.shell === 'string' ? opts.shell : '/bin/sh';
      opts.shell = false;
    }
    const p = plan(file, args, opts.cwd, opts.env ?? process.env);
    return original(p.file, p.args, {...opts, env: p.env, cwd: p.cwd});
  };
}
// node-pty 直接调用原生 fork，不经过 ChildProcess。只适配它的公开 spawn 参数。
const load = Module._load;
const adapted = new WeakMap();
Module._load = function(request, ...rest) {
  const mod = load.call(this, request, ...rest);
  if (request !== 'node-pty' || typeof mod?.spawn !== 'function') return mod;
  if (!adapted.has(mod)) adapted.set(mod, {...mod, spawn(file, args = [], options = {}) {
    const p = plan(file, args, options.cwd, options.env ?? process.env);
    return mod.spawn(p.file, p.args, {...options, cwd: p.cwd, env: p.env});
  }});
  return adapted.get(mod);
};

// 直接使用 Android 当前网络的解析器。保留回环主机、IP 字面量、地址族及 Node 的两种 lookup 接口。
const servers = cfg.dns.filter(s => net.isIP(s));
if (servers.length) dns.setServers(servers);
const hosts = new Map();
try {
  for (const line of fs.readFileSync('/etc/hosts', 'utf8').split('\n')) {
    const [address, ...names] = line.split('#')[0].trim().split(/\s+/);
    const family = net.isIP(address);
    if (!family) continue;
    for (const name of names) {
      const key = name.toLowerCase();
      if (!hosts.has(key)) hosts.set(key, []);
      hosts.get(key).push({address, family});
    }
  }
} catch {}
if (!hosts.has('localhost')) hosts.set('localhost', [{address:'127.0.0.1', family:4}, {address:'::1', family:6}]);
const lookup = dns.promises.lookup.bind(dns.promises);
dns.promises.lookup = async function(hostname, options = {}) {
  if (typeof options === 'number') options = {family: options};
  if (!hostname || net.isIP(hostname) || typeof hostname !== 'string') return lookup(hostname, options);
  const family = {IPv4:4, IPv6:6}[options.family] ?? options.family ?? 0;
  if (![0,4,6].includes(family)) throw new TypeError('无效的 DNS 地址族');
  const preferV6 = options.order === 'ipv6first';
  const families = family ? [family] : preferV6 ? [6,4] : [4,6];
  const local = hosts.get(hostname.toLowerCase());
  let records;
  if (local) {
    records = families.flatMap(f => local.filter(r => r.family === f));
  } else if (servers.length) {
    const result = await Promise.allSettled(families.map(f => f === 4 ?
      dns.promises.resolve4(hostname) : dns.promises.resolve6(hostname)));
    records = result.flatMap((r,i) => r.status === 'fulfilled' ?
      r.value.map(address => ({address, family:families[i]})) : []);
    if (!records.length && result[0].reason) throw result[0].reason;
  } else {
    return lookup(hostname, options);
  }
  if (!records.length) throw Object.assign(new Error('无法解析主机'), {code:'ENOTFOUND', hostname});
  return options.all ? records : records[0];
};
dns.lookup = function(hostname, options, callback) {
  if (typeof options === 'function') {callback = options; options = {};}
  if (typeof callback !== 'function') throw new TypeError('缺少 DNS 回调');
  dns.promises.lookup(hostname, options).then(result => {
    if (Array.isArray(result)) callback(null, result); else callback(null, result.address, result.family);
  }, callback);
};

Module.syncBuiltinESMExports();
