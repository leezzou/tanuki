'use strict';

// 仅接受宿主枚举。npm 的输出、主机路径和用户环境均不返回界面。
// 旧版 Node 也要能加载脚本并报告版本不足。
const fs = require('fs');
const path = require('path');
const cp = require('child_process');
const {join} = path;
const registry = 'https://registry.npmjs.org';
const say = value => fs.writeSync(1, value + '\n');

// 核对官方 registry 的版本元数据后，连同启动所需的原生包和传递依赖一起固定。
// 所需软件均在同一私有 node_modules 下，安装时不在线解析版本范围。
const pins = {
  '@agentclientprotocol/sdk': ['0.17.0', 'sha512-inBMYAEd9t4E+ULZK2os9kmLG5jbPvMLbPvY71XDDem1YteW/uDwkahg6OwsGR3tvvgVhYbRJ9mJCp2VXqG4xQ=='],
  '@anthropic-ai/claude-agent-sdk': ['0.2.83', 'sha512-O8g56htGMxrwbjCbqUqRBMNC0O98B7SkPnfQC7vmo3w2DVnUrBj3qat/IBLB8SI4sjVSZHeJrcK7+ozsCzStSw=='],
  '@google/gemini-cli': ['0.74.1', 'sha512-QeBEtT+qh/1nqv+MxV6gGlGNzitJ0X5B2cy77vmAz35vlcwxYYGua1H7KsSn38MUsEceL7IqV7Ok/kgoAb/ZJg=='],
  '@zed-industries/claude-agent-acp': ['0.23.1', 'sha512-aQ1gAm1MBalwEgE/VB/m4z6sXw/fRccNOW268pNLXnWV704ZuLbbm0N+oEv8KTmd53dJ6YzMhMpD8p5ig6C+sA=='],
  '@zed-industries/codex-acp': ['0.16.0', 'sha512-XKzqztT5R8Wg1BVFnk6/U4JVx5GNUaZgxpf9gP2Cw6BsknvJWh3aefcAGZQljgdMivRqczjNKYL4F6H65dc5vA=='],
  '@zed-industries/codex-acp-darwin-arm64': ['0.16.0', 'sha512-2AmbWsc/+Mpn6U8UOIlPLvgwGsGOr/LFpgcvrnjcCT9V1yY92MLrqzjMX82+VjTrRLRuXvc25SB5Z1++4Pw29g=='],
  '@zed-industries/codex-acp-darwin-x64': ['0.16.0', 'sha512-QCWggk0s4GTPLCR7eznyx29Dls4gzUKvp4MjZ4nzPX5gDL/02PGY+oCV1WsQOsnzWRK0RxM+GlK19rG1qzqplw=='],
  '@zed-industries/codex-acp-linux-arm64': ['0.16.0', 'sha512-8HaZGWVPVs1N6yqImLCKlnlcYTYc9BMCEhaVJk0ON9lyofhK9mOBBAHQndKC4Scqq5JLUHQIOyb8+jwHUe3hSQ=='],
  '@zed-industries/codex-acp-linux-x64': ['0.16.0', 'sha512-xs5zZBLpJuciEbZNx6ZSNL0qCa9h3i/zWpj40sp6QtF+L4Ow/7qzHdBzboGhHdcz1jrLedfZeRFDA2Elj8TLMA=='],
  'opencode-ai': ['1.19.6', 'sha512-x0yTvlq3Cyhp3z1IhsNlktLa9M/FSbpMWiDlcGljKMTlBKdHM/um/03JedJa71N2yNlHkOvOPI0H4tbyXuuGwA=='],
  'opencode-darwin-arm64': ['1.19.6', 'sha512-GZjEsOTlr/e8fUF+lsFtTJGNIyHfUZcN9+iN6uXAbsH6t1PJABZrWE+5Lu2raX7g/EUXXCCB9NJ9L0AyMcWkKA=='],
  'opencode-darwin-x64-baseline': ['1.19.6', 'sha512-UkAI+p9HgDEnAlCOBLTAIqN4gW2+7yBEJxlNeioI1393n9RuMpJlHcOscvJG6yZn+wRRaFlSN2ct4sSLHGMhBQ=='],
  'opencode-linux-arm64': ['1.19.6', 'sha512-WnlZe6BgxKMeauniWrfiKNSq2tkz4FGwAdsBMeN5WPwsxURVu6Qm2eQuv1SvmJYGEmNKxyVfX3m1worvcP+c9Q=='],
  'opencode-linux-arm64-musl': ['1.19.6', 'sha512-mEKapEaz3mYXj27b2qXQT0da7whVAMr0hojM1EO7O4wo63XiJnTUVnMj6C3B6vh8yo5Y7ONFwpFq/264+4FCyQ=='],
  'opencode-linux-x64-baseline': ['1.19.6', 'sha512-514i1cj8ZGcgQKXg3EqAe2YVV5ID7EK3u6LuIqsSPhpVnWDwWjiJejYzhOWHbRMYpfbVbt6DHabs9BUbwHn7zg=='],
  'opencode-linux-x64-baseline-musl': ['1.19.6', 'sha512-qCdyZ7YMqwQ2KD7o9usUqA1B8B7pp4w/JozlN7NvVKHBIKE4t/hSYzVsovnsJK1zHkPY+yYa4qK5YQH333/+Yw=='],
  'zod': ['4.6.7', 'sha512-g8W2D2kU6a8untc053fX1uVBKzM7yqAxW/3zwk83+6RyF2+SKOuV+c0wBDhUwzV1PaGapmZH+rmcUzPf+3CGwg=='],
};

const platform = process.platform + '-' + process.arch;
const codexBinary = '@zed-industries/codex-acp-' + platform;
// x64 使用兼容不具备 AVX2 指令集的官方构建。只下载目标平台对应的一份原生文件。
const musl = process.platform === 'linux' && (fs.existsSync('/etc/alpine-release') ||
  fs.existsSync(process.arch === 'arm64' ? '/lib/ld-musl-aarch64.so.1' : '/lib/ld-musl-x86_64.so.1'));
const openBinary = 'opencode-' + platform + (process.arch === 'x64' ? '-baseline' : '') + (musl ? '-musl' : '');
const programs = {
  CODEX: {
    command:'codex-acp', main:'@zed-industries/codex-acp', extra:[codexBinary],
    entry:'@zed-industries/codex-acp/bin/codex-acp.js', executable:codexBinary + '/bin/codex-acp'
  },
  CLAUDE: {
    command:'claude-agent-acp', main:'@zed-industries/claude-agent-acp',
    extra:['@agentclientprotocol/sdk','@anthropic-ai/claude-agent-sdk','zod'],
    entry:'@zed-industries/claude-agent-acp/dist/index.js', companion:'@anthropic-ai/claude-agent-sdk/cli.js'
  },
  GEMINI: {command:'gemini', main:'@google/gemini-cli', extra:[], entry:'@google/gemini-cli/bundle/gemini.js'},
  // 不调用 opencode-ai 的安装脚本。直接链接同版本官方平台包，避免指向未替换的占位文件。
  OPENCODE: {command:'opencode', main:'opencode-ai', extra:[openBinary], entry:openBinary + '/bin/opencode'},
  CUSTOM: {command:'tanuki-acp'}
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
function makeLock(project,packages) {
  const dependencies = {};
  const root = {name:'douya-acp',version:'1.0.0',private:true,dependencies};
  const lock = {name:root.name,version:root.version,lockfileVersion:3,requires:true,packages:{'':root}};
  for (const name of packages) {
    const [version,integrity] = pins[name];
    const resolved = registry + '/' + name + '/-/' + path.basename(name) + '-' + version + '.tgz';
    dependencies[name] = version;
    lock.packages['node_modules/' + name] = {version,resolved,integrity};
  }
  for (const [name,doc] of [['package.json',root],['package-lock.json',lock]]) {
    fs.writeFileSync(join(project,name),JSON.stringify(doc),{flag:'wx',mode:0o600});
  }
}
function verify(project,program,write) {
  requireValid(directory(project,false));
  const modules = join(project,'node_modules');
  requireValid(directory(modules,false));
  for (const name of [program.main, ...program.extra]) {
    const meta = metadata(modules,name+'/package.json');
    requireValid(meta.name === name && meta.version === pins[name][0]);
  }
  if (program.companion) fileInside(modules,program.companion);
  const entry = fileInside(modules,program.entry);
  const files = [entry];
  if (program.executable) files.push(fileInside(modules,program.executable));
  for (const file of files) {
    if (write) fs.chmodSync(file,0o700);
    requireValid(executable(file));
  }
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
  requireValid(/^\d+\.\d+\.\d+$/.test(version) && directory(join(base,version),false));
  return version;
}
function install(base,program,npm) {
  const version = pins[program.main][0];
  const target = join(base,version);
  const staging = fs.mkdtempSync(join(base,'.setup-'));
  try {
    if (!stat(target)) {
      const project = join(staging,'package');
      const scratch = join(staging,'scratch');
      directory(project,true);
      directory(scratch,true);
      makeLock(project,[program.main,...program.extra]);
      // 使用全新的 HOME、缓存和配置路径。用户工作区的 .npmrc、凭据与生命周期脚本均不参与安装。
      say('DOWNLOAD');
      const download = cp.spawnSync(npm, [
        'ci','--ignore-scripts','--no-bin-links','--omit=optional','--no-audit','--no-fund',
        '--no-progress','--no-update-notifier','--strict-ssl=true','--registry=' + registry,
        '--userconfig=' + join(scratch,'user.npmrc'),'--globalconfig=' + join(scratch,'global.npmrc'),
        '--cache=' + join(scratch,'cache'),'--prefix',project,'--fetch-retries=2','--fetch-timeout=120000'
      ], {
        env:{HOME:scratch,PATH:search.join(':'),TMPDIR:scratch,LANG:'C.UTF-8'},
        stdio:'ignore',cwd:project,timeout:600000,killSignal:'SIGKILL'
      });
      requireValid(download.status === 0 && !download.error);
      say('VERIFY');
      verify(project,program,true);
      requireValid(!stat(target));
      fs.renameSync(project,target);
    } else {
      // 允许恢复上次安装已校验完成但还没切换的版本，不替换同名未知目录。
      say('VERIFY');
      verify(target,program,false);
    }
    currentVersion(base);
    const next = join(staging,'next');
    fs.symlinkSync(version,next);
    fs.renameSync(next,join(base,'current'));
  } finally {
    // 只清理本次独占的暂存区。激活已成功时，缓存清理失败不应误报为安装失败。
    try { fs.rmSync(staging,{recursive:true,force:true,maxRetries:2}); } catch {}
  }
}
function run(args) {
  const [action,key] = args;
  if (args.length !== 2 || !['CHECK','INSTALL'].includes(action) ||
      !Object.prototype.hasOwnProperty.call(programs,key)) return 'UNSUPPORTED';
  const program = programs[key];
  const create = action === 'INSTALL';
  if (create && !program.main) return 'UNSUPPORTED';
  if (!program.main) return lookup(program.command) ? 'AVAILABLE' : 'MISSING';
  if (Number(process.versions.node.split('.')[0]) < 20) return 'OLD_NODE';
  if (!['darwin','linux'].includes(process.platform) || !['x64','arm64'].includes(process.arch)) return 'UNSUPPORTED';
  requireValid(path.isAbsolute(process.env.HOME));
  const home = fs.realpathSync(process.env.HOME);
  requireValid(home !== '/' && stat(home).isDirectory());
  const pieces = ['.local','share','douya-agents',key];
  const base = join(home,...pieces);
  let dir = home;
  let present = true;
  for (const part of pieces) {
    dir = join(dir,part);
    if (!directory(dir,false)) { present = false; break; }
  }
  const installed = present ? currentVersion(base) : null;
  if (installed === pins[program.main][0]) {
    verify(join(base,installed),program,false);
    return 'INSTALLED';
  }
  if (!create) return lookup(program.command,base) ? 'AVAILABLE' : 'MISSING';
  const npm = lookup('npm',base);
  if (!npm) return 'NO_NPM';
  dir = home;
  for (const part of pieces) {
    dir = join(dir,part);
    directory(dir,true);
  }
  install(base,program,npm);
  return 'INSTALLED';
}

say('START');
// SSH 可将脚本送入 node - 的标准输入，本机使用 node -e。两者只接受同一对枚举参数。
const args = process.argv.slice(1);
if (args[0] === '-') {
  args.shift();
  if (args[0] === '--') args.shift();
}
try {
  const status = run(args);
  say(status);
  // 只有本机的专用请求会附上登录处理函数。常规检测和 SSH 不会发起登录。
  if (status === 'INSTALLED' && args[0] === 'CHECK' && args[1] === 'CODEX' && typeof loginCodex === 'function') {
    loginCodex().catch(() => say('FAILED'));
  }
}
catch { say('FAILED'); }
