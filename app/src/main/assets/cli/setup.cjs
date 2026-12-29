'use strict';

// 仅接受宿主枚举。npm 的输出、主机路径和用户环境均不返回界面。
// 旧版 Node 也要能加载脚本并报告版本不足。
const fs = require('fs');
const path = require('path');
const cp = require('child_process');
const {join} = path;
const registry = 'https://registry.npmjs.org';
const say = value => fs.writeSync(1, value + '\n');
const crypto = require('crypto');
const platform = process.platform + '-' + process.arch;
const musl = process.platform === 'linux' && (fs.existsSync('/etc/alpine-release') ||
  fs.existsSync(process.arch === 'arm64' ? '/lib/ld-musl-aarch64.so.1' : '/lib/ld-musl-x86_64.so.1'));
const system = platform + (musl ? '-musl' : '');
const triple = (process.arch === 'arm64' ? 'aarch64' : 'x86_64') +
  (process.platform === 'darwin' ? '-apple-darwin' : '-unknown-linux-musl');

// 只下载当前平台的 npm 发行包。禁止安装脚本和动态可选依赖。
const pins = {
  '@google/gemini-cli': ['0.74.1', 'sha512-QeBEtT+qh/1nqv+MxV6gGlGNzitJ0X5B2cy77vmAz35vlcwxYYGua1H7KsSn38MUsEceL7IqV7Ok/kgoAb/ZJg=='],
  '@qwen-code/qwen-code': ['0.31.1', 'sha512-8pJ7lhaeu+T/1uMYBtdOqYoozdyFFnoicKNDKqcmq6X1UWhvuAmO/X0h0ZMVmOL34EHnMlmcbvfkii8IJJ9luw=='],
  '@openai/codex-linux-arm64': ['0.180.0-linux-arm64', 'sha512-8biBqj5XLrjfB1PKB5/WlZjKUGhQ8koRBVi5CIRwg97ZXlcd039vizJ3gOfr/3z/0sUaI+9Rx8GVEtS+fsQ5sA=='],
  '@anthropic-ai/claude-code-linux-arm64': ['2.1.358', 'sha512-Ygp6cwBQruDgABJMGuNqU9vzBke06TY2XnS6TWr+7LgQfiKSBwqrrTFmKCICdVQRZIw1+Z8OToxAMqvUq+caEg=='],
  'opencode-linux-arm64': ['1.19.6', 'sha512-WnlZe6BgxKMeauniWrfiKNSq2tkz4FGwAdsBMeN5WPwsxURVu6Qm2eQuv1SvmJYGEmNKxyVfX3m1worvcP+c9Q=='],
  '@anthropic-ai/claude-code-linux-arm64-musl': ['2.1.358', 'sha512-5Pep2fW9+VIUCm02ZZGPMealGtbLFRvCQQFboxEml0q3SxGb4UXFzBtRb5LKW27aqBVRjmW40K/06P6ADmOGdA=='],
  'opencode-linux-arm64-musl': ['1.19.6', 'sha512-mEKapEaz3mYXj27b2qXQT0da7whVAMr0hojM1EO7O4wo63XiJnTUVnMj6C3B6vh8yo5Y7ONFwpFq/264+4FCyQ=='],
  '@openai/codex-linux-x64': ['0.180.0-linux-x64', 'sha512-J4NDVus5omTCK+onN+a8KFUcXmP2ddc3FB/FPikrGQfIU5eJyMZ/5gu5bvp49+9pbbvx2YwO6VDMqmT+arcyQg=='],
  '@anthropic-ai/claude-code-linux-x64': ['2.1.358', 'sha512-hJzq7K+oWwLZAe6VlpCAvk2WE3ZQKybzSveBE3a+9VD5ICQHkoc+J5wu1aiabJuTafMImHES9i9CQYI6LfF1KA=='],
  'opencode-linux-x64-baseline': ['1.19.6', 'sha512-514i1cj8ZGcgQKXg3EqAe2YVV5ID7EK3u6LuIqsSPhpVnWDwWjiJejYzhOWHbRMYpfbVbt6DHabs9BUbwHn7zg=='],
  '@anthropic-ai/claude-code-linux-x64-musl': ['2.1.358', 'sha512-4tCEWyxuCRkLzTjMtkGpLcbHZPBKBbZ0Wv/EgXGQEln1CGYOmo1Vv6lJ50dzXUAMryX0qF7YQp/BMDDna7eqxA=='],
  'opencode-linux-x64-baseline-musl': ['1.19.6', 'sha512-qCdyZ7YMqwQ2KD7o9usUqA1B8B7pp4w/JozlN7NvVKHBIKE4t/hSYzVsovnsJK1zHkPY+yYa4qK5YQH333/+Yw=='],
  '@openai/codex-darwin-arm64': ['0.180.0-darwin-arm64', 'sha512-19IG8fNGmwNPqdkP9EusfDJKCP1iexr+WqpgUMSBD5fSstK25p4G+g4w43G1Mlu286PI+nFEDWyA1bjVSTxAJA=='],
  '@anthropic-ai/claude-code-darwin-arm64': ['2.1.358', 'sha512-ygAGn2BPSlrr3kACiuPG5P3keIb4MEJaUFVWIdquH2Y+3cTrIwWKCowp1HqBfQi3UUS+q0YCMK0v3LqucM0Q2A=='],
  'opencode-darwin-arm64': ['1.19.6', 'sha512-GZjEsOTlr/e8fUF+lsFtTJGNIyHfUZcN9+iN6uXAbsH6t1PJABZrWE+5Lu2raX7g/EUXXCCB9NJ9L0AyMcWkKA=='],
  '@openai/codex-darwin-x64': ['0.180.0-darwin-x64', 'sha512-ActayWiZ1sOVQCZkZEMFzRB5eEYi8Baiesav+QLZSkwjH8ZTPMRVVM/9mRkHRXv0LYdsjYrEr8okKSPNiqmHCA=='],
  '@anthropic-ai/claude-code-darwin-x64': ['2.1.358', 'sha512-4+KFh39Rxp5rUTftGUZS4abMb0rtfyhvRVd/6NWoktIBsE+lmfMMVMmGipq1NKS+oUIRRyvpqfkBM54PYA9quw=='],
  'opencode-darwin-x64-baseline': ['1.19.6', 'sha512-UkAI+p9HgDEnAlCOBLTAIqN4gW2+7yBEJxlNeioI1393n9RuMpJlHcOscvJG6yZn+wRRaFlSN2ct4sSLHGMhBQ=='],
};

// 来自官方 GitHub Releases 与 Google 发布清单。
const archives = {
  GOOSE: {
    'linux-arm64': ['https://github.com/aaif-goose/goose/releases/download/v1.64.0/goose-aarch64-unknown-linux-gnu.tar.gz', 'a07eded07570c758fa02942dadbdb86a2496c9361fad800a51eeae352fe657e3'],
    'linux-x64': ['https://github.com/aaif-goose/goose/releases/download/v1.64.0/goose-x86_64-unknown-linux-gnu.tar.gz', 'a0a1f491f9adf74ed78ba81c0b75465aac3d7ff41dade4ff38c818336ad36b00'],
    'darwin-arm64': ['https://github.com/aaif-goose/goose/releases/download/v1.64.0/goose-aarch64-apple-darwin.tar.gz', 'ac65eeffd92a30e0efe35bcf49455ca62335d3e3b4c0e599ed985c4ee1889568'],
    'darwin-x64': ['https://github.com/aaif-goose/goose/releases/download/v1.64.0/goose-x86_64-apple-darwin.tar.gz', '431ab2fd814a02ea1d238618689edf884691c5e781766d627e5695f0f7bb8312'],
    'linux-arm64-musl': ['https://github.com/aaif-goose/goose/releases/download/v1.64.0/goose-aarch64-unknown-linux-musl.tar.gz', 'be89e888a0bdf0ec098246b33a3ba35acc5dc96b09b78f109340d1f1796e0775'],
    'linux-x64-musl': ['https://github.com/aaif-goose/goose/releases/download/v1.64.0/goose-x86_64-unknown-linux-musl.tar.gz', 'b5e60faa5ba4a90d146ecd2dd49d10a4d87155a0ef87bf12e0069ddae095e5f2'],
  },
  PI: {
    'linux-arm64': ['https://github.com/earendil-works/pi/releases/download/v1.11.0/pi-linux-arm64.tar.gz', 'd13dfb0ea87bbac2b740b7a290e44aeded314aef8376a709cb01254528186ca9'],
    'linux-x64': ['https://github.com/earendil-works/pi/releases/download/v1.11.0/pi-linux-x64.tar.gz', '347e2f9f2a33eca08b60587e227ea9262772bf1f344708a9b7fc31f7d2bcb6ba'],
    'darwin-arm64': ['https://github.com/earendil-works/pi/releases/download/v1.11.0/pi-darwin-arm64.tar.gz', '44628583b354ea6ed3652befc8fbedffdea637086cd845d2e10e8347f2436621'],
    'darwin-x64': ['https://github.com/earendil-works/pi/releases/download/v1.11.0/pi-darwin-x64.tar.gz', '7a3dd4a2cc6ff92cca33553004b7137ed085c014eb6df0e902f9d0fe046f72ef'],
  },
  ANTIGRAVITY: {
    'linux-arm64': ['https://storage.googleapis.com/antigravity-public/antigravity-cli/1.6.4-4620199824064512/linux-arm/cli_linux_arm64.tar.gz', '4ccca64dd7eb8aafcc0513350f4d7f3b46c71c2a71751eca329a0c492b4c59fe627d9e741786dcba0fb02c70143747392eb1380573ce0629690868afee409265'],
    'linux-x64': ['https://storage.googleapis.com/antigravity-public/antigravity-cli/1.6.4-4620199824064512/linux-x64/cli_linux_x64.tar.gz', 'ec5844c3130cd78b9ccdb10ec9bf6f6ec960933b4cc3efe7c23c6a80b4635591d2a4b3cc9d8e25c5afe0b60adddca3452cbea67112bade42f09240ad5e1d3272'],
    'darwin-arm64': ['https://storage.googleapis.com/antigravity-public/antigravity-cli/1.6.4-4620199824064512/darwin-arm/cli_mac_arm64.tar.gz', 'e250fdfbb7203499e66f1516668378a42695ce4500808cfc2bed571579c0f567d66fd7918c60782021685642cf4ac1ccb371f8785e5b3c69b6ea97b6b43c31e9'],
    'darwin-x64': ['https://storage.googleapis.com/antigravity-public/antigravity-cli/1.6.4-4620199824064512/darwin-x64/cli_mac_x64.tar.gz', '722eef2cb110c311eda0ea161cc87234d87591f52c3af3c87f4f1c64071fd4cbcf273ac4f4670f06d2f17dfc2dfaa493c0eccf3b672d58e97453da4eddc68d3e'],
  },
};
const openBinary = 'opencode-' + platform + (process.arch === 'x64' ? '-baseline' : '') + (musl ? '-musl' : '');
const claudeBinary = '@anthropic-ai/claude-code-' + system;
const programs = {
  CODEX: {
    command:'codex', version:'0.180.0', main:'@openai/codex', pin:'@openai/codex-' + platform,
    entry:'@openai/codex/vendor/' + triple + '/bin/codex'
  },
  CLAUDE: {command:'claude', main:claudeBinary, entry:claudeBinary + '/claude'},
  GEMINI: {command:'gemini', main:'@google/gemini-cli', entry:'@google/gemini-cli/bundle/gemini.js'},
  OPENCODE: {command:'opencode', main:openBinary, entry:openBinary + '/bin/opencode'},
  QWEN: {command:'qwen', main:'@qwen-code/qwen-code', entry:'@qwen-code/qwen-code/cli-entry.js'},
  ANTIGRAVITY: {command:'agy', archive:archives.ANTIGRAVITY, version:'1.6.4', entry:'antigravity'},
  GOOSE: {command:'goose', archive:archives.GOOSE, version:'1.64.0', entry:'goose'},
  PI: {command:'pi', archive:archives.PI, version:'1.11.0', entry:'pi/pi'},
  CUSTOM: {command:'douya-agent'}
};

const search = (process.env.PATH || '').split(':').filter(p => path.isAbsolute(p));
function stat(file) { return fs.lstatSync(file, {throwIfNoEntry:false}); }
function requireValid(ok) { if (!ok) throw new Error('校验未通过'); }
function executable(file) {
  try {
    fs.accessSync(file, fs.constants.X_OK);
    return fs.statSync(file).isFile();
  } catch { return false; }
}
function lookup(command, base) {
  for (const dir of search) {
    const file = join(dir,command);
    if (!executable(file)) continue;
    if (!base || !fs.realpathSync(file).startsWith(base + '/')) return file;
  }
}
function directory(dir, create) {
  let info = stat(dir);
  if (!info && create) {
    try { fs.mkdirSync(dir, {mode:0o700}); }
    catch (e) { if (e.code !== 'EEXIST') throw e; }
    info = stat(dir);
  }
  if (!info) return false;
  requireValid(info.isDirectory() && fs.realpathSync(dir) === dir);
  return true;
}
function fileInside(dir,name) {
  const file = join(dir,name);
  const info = stat(file);
  requireValid(info && info.isFile() && info.size > 0 && info.nlink === 1 && fs.realpathSync(file) === file);
  return file;
}
function metadata(dir,name) {
  const file = fileInside(dir,name);
  requireValid(fs.statSync(file).size < 1024*1024);
  return JSON.parse(fs.readFileSync(file,'utf8'));
}
function makeLock(project,program) {
  const name = program.main;
  const [version,integrity] = program.lock || pins[program.pin || name];
  const resolved = registry + '/' + name + '/-/' + path.basename(name) + '-' + version + '.tgz';
  const root = {name:'douya-cli',version:'1.0.0',private:true,dependencies:{[name]:version}};
  const lock = {name:root.name,version:root.version,lockfileVersion:3,requires:true,
    packages:{'':root,['node_modules/' + name]:{version,resolved,integrity}}};
  for (const [name,doc] of [['package.json',root],['package-lock.json',lock]]) {
    fs.writeFileSync(join(project,name),JSON.stringify(doc),{flag:'wx',mode:0o600});
  }
}
function verify(project,program,write,version = releaseVersion(program)) {
  requireValid(directory(project,false));
  const modules = join(project,'node_modules');
  requireValid(directory(modules,false));
  if (program.main) {
    const meta = metadata(modules,program.main+'/package.json');
    requireValid(meta.name === program.main && meta.version === (program.pin ? version+'-'+platform : version));
  }
  const entry = fileInside(modules,program.entry);
  if (write) fs.chmodSync(entry,0o700);
  requireValid(executable(entry));
  const bin = join(modules,'.bin');
  requireValid(directory(bin,write));
  const cli = join(bin,program.command);
  const link = path.relative(bin,entry);
  if (write) fs.symlinkSync(link,cli);
  requireValid(fs.readlinkSync(cli) === link && fs.realpathSync(cli) === entry);
}
function currentVersion(base) {
  const current = join(base,'current');
  if (!stat(current)) return null;
  const version = fs.readlinkSync(current);
  requireValid(validVersion(version) && directory(join(base,version),false));
  return version;
}
// 下载或解包异常只回传固定分类，服务响应和临时签名地址不进入界面。
class SetupFailure extends Error {
  constructor(code, transient = false) {
    super(code);
    this.transient = transient;
  }
}
function downloadFailure(error) {
  if (error instanceof SetupFailure) return error;
  const code = String(error?.cause?.code || error?.code || '');
  if (code === 'ENOSPC' || code === 'EDQUOT') return new SetupFailure('NO_SPACE');
  if (/CERT|TLS|SSL|UNABLE_TO_VERIFY|SELF_SIGNED/.test(code)) return new SetupFailure('TLS_ERROR');
  if (error?.name === 'TimeoutError' || /TIMEOUT|TIMEDOUT/.test(code))
    return new SetupFailure('DOWNLOAD_TIMEOUT',true);
  if (/^E(ACCES|PERM|ROFS|EXIST|ISDIR|NOTDIR)$/.test(code)) return new SetupFailure('FAILED');
  return new SetupFailure('NETWORK_ERROR',true);
}

async function downloadFile(url,archive,expected,signal) {
  const hash = crypto.createHash(expected.length === 128 ? 'sha512' : 'sha256');
  const reply = await fetch(url,{signal,redirect:'follow'});
  if (!reply.ok || !reply.url.startsWith('https://') || !reply.body) {
    await reply.body?.cancel?.().catch(() => {});
    throw new SetupFailure('SERVER_ERROR',reply.status >= 500 || reply.status === 408 || reply.status === 429);
  }
  const limit = 512 * 1024 * 1024;
  const length = Number(reply.headers?.get('content-length'));
  const total = !reply.headers?.get('content-encoding') && Number.isSafeInteger(length) && length > 0 ? length : 0;
  if (total > limit) {
    await reply.body?.cancel?.().catch(() => {});
    throw new SetupFailure('SERVER_ERROR');
  }
  let bytes = 0, percent = -1;
  await require('stream/promises').pipeline(reply.body, async function* (body) {
    for await (const part of body) {
      bytes += part.length;
      if (bytes > (total || limit)) throw new SetupFailure('SERVER_ERROR');
      hash.update(part);
      // 至多每个整数百分比发一次。解压和校验仍以各自阶段为准。
      if (total && Math.floor(bytes * 100 / total) > percent) {
        percent = Math.floor(bytes * 100 / total);
        say('BYTES ' + bytes + ' ' + total);
      }
      yield part;
    }
  },fs.createWriteStream(archive,{flags:'wx',mode:0o600}),{signal});
  if (total && total !== bytes) throw new SetupFailure('NETWORK_ERROR',true);
  say('VERIFY');
  if (hash.digest('hex') !== expected) throw new SetupFailure('HASH_MISMATCH');
}

async function unpackArchive(project,scratch,program) {
  const [url,expected] = program.archive[system];
  const archive = join(scratch,'package.tar.gz');
  const signal = AbortSignal.timeout(600000);
  // 瞬时断网只重试下载，绝不在完整性失败后继续解包或激活。
  for (let attempt = 0; ; attempt++) {
    try {
      await downloadFile(url,archive,expected,signal);
      break;
    } catch (error) {
      if (signal.aborted) throw new SetupFailure('DOWNLOAD_TIMEOUT');
      const reason = downloadFailure(error);
      if (!reason.transient || attempt >= 2) throw reason;
      fs.rmSync(archive,{force:true});
      say('RETRY');
      await new Promise(resolve => setTimeout(resolve,1000 * (attempt + 1)));
    }
  }
  const modules = join(project,'node_modules');
  directory(modules,true);
  const tar = executable('/usr/bin/tar') ? '/usr/bin/tar' : '/bin/tar';
  const unpack = cp.spawnSync(tar,['-xzf',archive,'--no-same-owner'],{
    cwd:modules, env:{HOME:scratch,PATH:'/usr/bin:/bin',LANG:'C'},stdio:'ignore',timeout:120000
  });
  if (unpack.status !== 0 || unpack.error) throw new SetupFailure('UNPACK_FAILED');
}

// 三段纯数字版本同时用于目录名和跨端确认。比较时禁止字符串排序或降级。
const validVersion = value => typeof value === 'string' &&
  /^(?:0|[1-9]\d{0,5})(?:\.(?:0|[1-9]\d{0,5})){2}$/.test(value);
function newer(a,b) {
  const lhs = a.split('.').map(Number), rhs = b.split('.').map(Number);
  for (let i=0;i<3;i++) if (lhs[i] !== rhs[i]) return lhs[i] > rhs[i];
  return false;
}
function authentic(test) { if (!test) throw new SetupFailure('HASH_MISMATCH'); }

// 只访问内建的官方发布地址。点击检查更新时才联网，未安装的程序不发请求。
async function manifest(url) {
  try {
    const reply = await fetch(url, {signal:AbortSignal.timeout(12000),redirect:'error'});
    if (!reply.ok || !reply.body) {
      await reply.body?.cancel?.().catch(() => {});
      throw new SetupFailure('SERVER_ERROR');
    }
    const parts = [];
    let bytes = 0;
    for await (const part of reply.body) {
      bytes += part.length;
      authentic(bytes <= 1024*1024);
      parts.push(part);
    }
    const result = JSON.parse(Buffer.concat(parts).toString('utf8'));
    authentic(result && typeof result === 'object');
    return result;
  } catch (e) { throw downloadFailure(e); }
}

// npm 公开的 ECDSA 注册表签名公钥。更换密钥前拒绝新包，不回退到无签名安装。
// https://registry.npmjs.org/-/npm/v1/keys
const npmKey = 'MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEY6Ya7W++7aUPzvMTrezH6Ycx3c+HOKYCcNGybJZSCJq/fd7Qa8uuAKtdIkUQtQiEKERhAmE5lMMJhP8OkDOa2g==';
async function signedPackage(name,tag) {
  const record = await manifest(registry+'/'+name+'/'+tag);
  const {version,dist} = record;
  authentic(record.name === name && (tag === 'latest' ? validVersion(version) : version === tag));
  authentic(dist && dist.tarball === registry+'/'+name+'/-/'+path.basename(name)+'-'+version+'.tgz' &&
    typeof dist.integrity === 'string' && /^sha512-[A-Za-z0-9+/]{86}==$/.test(dist.integrity));
  const key = {key:Buffer.from(npmKey,'base64'),format:'der',type:'spki'};
  authentic(Array.isArray(dist.signatures) && dist.signatures.length <= 8 &&
    dist.signatures.some(row => typeof row?.sig === 'string' && row.sig.length <= 180 &&
      crypto.verify('sha256', Buffer.from(name+'@'+version+':'+dist.integrity),key,Buffer.from(row.sig,'base64'))));
  return record;
}
async function official(key,program) {
  if (program.main) {
    const name = program.main;
    let data = await signedPackage(name,'latest');
    const version = data.version;
    if (key === 'CODEX') {
      const tag = version+'-'+platform;
      authentic(data.optionalDependencies?.[program.pin] === 'npm:'+name+'@'+tag);
      data = await signedPackage(name,tag);
    }
    return {...program,version,lock:[data.version,data.dist.integrity]};
  }
  const [pinnedUrl] = program.archive[system];
  if (key === 'ANTIGRAVITY') {
    const ident = process.platform+'_'+(process.arch === 'x64' ? 'amd64' : 'arm64');
    const data = await manifest('https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/'+ident+'.json');
    const {version,url,sha512} = data;
    authentic(validVersion(version) && typeof url === 'string' && typeof sha512 === 'string' && /^[a-f0-9]{128}$/.test(sha512));
    const prefix = 'https://storage.googleapis.com/antigravity-public/antigravity-cli/'+version+'-';
    const suffix = pinnedUrl.slice(pinnedUrl.indexOf('/',pinnedUrl.indexOf('/antigravity-cli/')+'/antigravity-cli/'.length));
    authentic(url.startsWith(prefix) && url.endsWith(suffix) && /^\d{1,24}$/.test(url.slice(prefix.length,-suffix.length)));
    return {...program,version,archive:{[system]:[url,sha512]}};
  }
  const repo = key === 'PI' ? 'earendil-works/pi' : 'aaif-goose/goose';
  const data = await manifest('https://api.github.com/repos/'+repo+'/releases/latest');
  const version = data.tag_name?.slice(1);
  authentic(validVersion(version) && data.tag_name === 'v'+version && data.draft === false && data.prerelease === false);
  const name = path.basename(pinnedUrl);
  const url = 'https://github.com/'+repo+'/releases/download/v'+version+'/'+name;
  const asset = data.assets?.find(item=>item.name === name);
  authentic(asset?.browser_download_url === url && typeof asset.digest === 'string' && /^sha256:[a-f0-9]{64}$/.test(asset.digest));
  return {...program,version,archive:{[system]:[url,asset.digest.slice(7)]}};
}

async function inventoryItem(key,online) {
  const info = {};
  const state = await run(['CHECK',key],info).catch(() => 'FAILED');
  if (state !== 'INSTALLED') return key+' '+state;
  const program = programs[key];
  const bundled = releaseVersion(program);
  let target = newer(bundled,info.version) ? bundled : info.version;
  let source = 'LOCAL';
  if (online) {
    try {
      const latest = await official(key,program);
      if (newer(latest.version,target)) target = latest.version;
      source = 'ONLINE';
    } catch { source = 'OFFLINE'; }
  }
  return [key,state,info.version,target,source].join(' ');
}

function releaseVersion(program) {
  return program.version || pins[program.main][0];
}
async function install(base,program,npm,expected) {
  const version = releaseVersion(program);
  const target = join(base,version);
  const staging = fs.mkdtempSync(join(base,'.setup-'));
  try {
    if (!stat(target)) {
      const project = join(staging,'package');
      const scratch = join(staging,'scratch');
      directory(project,true);
      directory(scratch,true);
      say('DOWNLOAD');
      if (program.archive) {
        await unpackArchive(project,scratch,program);
      } else {
        makeLock(project,program);
        // 使用全新的 HOME、缓存和配置路径。用户工作区的 .npmrc、凭据与生命周期脚本均不参与安装。
        const download = cp.spawnSync(npm, [
          'ci','--ignore-scripts','--no-bin-links','--omit=optional','--no-audit','--no-fund',
          '--no-progress','--no-update-notifier','--strict-ssl=true','--registry=' + registry,
          '--userconfig=' + join(scratch,'user.npmrc'),'--globalconfig=' + join(scratch,'global.npmrc'),
          '--cache=' + join(scratch,'cache'),'--prefix',project,'--fetch-retries=2','--fetch-timeout=120000'
        ], {
          env:{HOME:scratch,PATH:search.join(':'),TMPDIR:scratch,LANG:'C.UTF-8'},
          stdio:'ignore',cwd:project,timeout:600000,killSignal:'SIGKILL'
        });
        if (download.status !== 0 || download.error) throw new SetupFailure('NPM_FAILED');
        say('VERIFY');
      }
      verify(project,program,true);
      requireValid(!stat(target));
      fs.renameSync(project,target);
    } else {
      // 允许恢复上次安装已校验完成但还没切换的版本，不替换同名未知目录。
      say('VERIFY');
      verify(target,program,false);
    }
    // 下载期间可能有另一个窗口或 SSH 客户端更新，旧确认不能覆盖新版本。
    if (currentVersion(base) !== expected) throw new SetupFailure('CHANGED');
    const next = join(staging,'next');
    fs.symlinkSync(version,next);
    fs.renameSync(next,join(base,'current'));
  } finally {
    // 只清理本次独占的暂存区。激活已成功时，缓存清理失败不应误报为安装失败。
    try { fs.rmSync(staging,{recursive:true,force:true,maxRetries:2}); } catch {}
  }
}
async function run(args,info = {}) {
  if (args[0] === 'INVENTORY' || args[0] === 'UPDATES') {
    const online = args[0] === 'UPDATES';
    const only = args[1];
    if (args.length !== 1 && (!online || args.length !== 2 || only === 'CUSTOM' ||
        !Object.prototype.hasOwnProperty.call(programs,only))) return 'UNSUPPORTED';
    const rows = await Promise.all(Object.keys(programs).map(key=>inventoryItem(key,online && (!only || key === only))));
    for (const row of rows) say(typeof douyaSshChannel==='undefined' ? row : douyaSshChannel.inventory(row));
    return 'DONE';
  }
  const [action,key,from,to] = args;
  const updating = action === 'UPDATE';
  if (!Object.prototype.hasOwnProperty.call(programs,key)) return 'UNSUPPORTED';
  if (updating) {
    if (args.length !== 4 || key === 'CUSTOM' || !validVersion(from) || !validVersion(to)) return 'UNSUPPORTED';
    if (!newer(to,from)) return 'CHANGED';
  } else if (args.length !== 2 || !['CHECK','INSTALL'].includes(action)) return 'UNSUPPORTED';
  let program = programs[key];
  const create = updating || action === 'INSTALL';
  if (create && key === 'CUSTOM') return 'UNSUPPORTED';
  if (key === 'CUSTOM') return lookup(program.command) ? 'AVAILABLE' : 'MISSING';
  if (Number(process.versions.node.split('.')[0]) < (key === 'QWEN' ? 22 : 20)) return 'OLD_NODE';
  if (!['darwin','linux'].includes(process.platform) || !['x64','arm64'].includes(process.arch)) return 'UNSUPPORTED';
  if (program.archive && !program.archive[system]) return !create && lookup(program.command) ? 'AVAILABLE' : 'UNSUPPORTED';
  requireValid(path.isAbsolute(process.env.HOME));
  const home = fs.realpathSync(process.env.HOME);
  requireValid(home !== '/' && stat(home).isDirectory());
  const pieces = ['.local','share','douya-cli',key];
  const base = join(home,...pieces);
  let dir = home;
  let present = true;
  for (const part of pieces) {
    dir = join(dir,part);
    if (!directory(dir,false)) { present = false; break; }
  }
  const installed = present ? currentVersion(base) : null;
  if (updating) {
    if (installed !== from || newer(releaseVersion(program),to)) return 'CHANGED';
    verify(join(base,installed),program,false,installed);
    // 不接受界面提供的下载地址或校验值。在线更新重新取官方元数据并核对确认的精确版本。
    if (to !== releaseVersion(program)) {
      program = await official(key,program);
      if (program.version !== to) return 'CHANGED';
    }
  } else if (installed && (!create || !newer(releaseVersion(program),installed))) {
    verify(join(base,installed),program,false,installed);
    info.version = installed;
    return 'INSTALLED';
  }
  if (!create) return lookup(program.command,base) ? 'AVAILABLE' : 'MISSING';
  const npm = program.main && lookup('npm',base);
  if (program.main && !npm) return 'NO_NPM';
  dir = home;
  for (const part of pieces) {
    dir = join(dir,part);
    directory(dir,true);
  }
  await install(base,program,npm,installed);
  return 'INSTALLED';
}

say('START');
// SSH 可将脚本送入 node - 的标准输入，本机使用 node -e。动作、程序及确认的纯数字版本均须通过白名单。
const args = process.argv.slice(1);
if (args[0] === '-') {
  args.shift();
  if (args[0] === '--') args.shift();
}
const checked = {};
run(args,checked).then(async status => {
  say(status);
  // 登录仅由本机专用请求拼入，普通检查及远程检测均无登录代码。
  if (status === 'INSTALLED' && args[0] === 'CHECK' && args[1] === 'CODEX' && typeof loginCodex === 'function') {
    const dir = join(fs.realpathSync(process.env.HOME),'.local/share/douya-cli/CODEX',checked.version,'node_modules');
    await loginCodex(fileInside(dir,programs.CODEX.entry));
  }
}).catch(error => say(error instanceof SetupFailure ? error.message :
  (error?.code === 'ENOSPC' || error?.code === 'EDQUOT') ? 'NO_SPACE' : 'FAILED'));
