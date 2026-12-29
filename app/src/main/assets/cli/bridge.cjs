'use strict';

// 每条连接只服务一个固定程序。宿主的凭据仅经 stdin 进入本进程，按程序注入子进程；
// 不把原始命令、诊断、工具参数、用户回显或推理过程交给聊天窗口。
const fs = require('node:fs');
const path = require('node:path');
const {spawn} = require('node:child_process');
const {randomUUID} = require('node:crypto');
const http = require('node:http');
const https = require('node:https');
const commands = {
  CODEX:'codex', CLAUDE:'claude', GEMINI:'gemini', OPENCODE:'opencode',
  ANTIGRAVITY:'agy', QWEN:'qwen', GOOSE:'goose', PI:'pi', CUSTOM:'douya-agent'
};
const program = process.argv[1];
const apiOnly = program === 'CLAUDE' || program === 'GEMINI';
const sshKeyOnly = typeof douyaSshChannel!=='undefined';
let sshRevision;
// 本机 Goose 会把 --with-extension 写入会话，并在 --resume 时自动重启旧命令。
// 只由豆芽持久化已确认的文字上下文。SSH 没有本机工具，继续使用官方命名会话。
const localGoose = program === 'GOOSE' && typeof douyaToolHost !== 'undefined';
const providerKeys = {
  openai:'OPENAI_API_KEY', anthropic:'ANTHROPIC_API_KEY', google:'GEMINI_API_KEY',
  deepseek:'DEEPSEEK_API_KEY', openrouter:'OPENROUTER_API_KEY', groq:'GROQ_API_KEY', mistral:'MISTRAL_API_KEY'
};
const maxHistory = 128 * 1024;
const failure = '运行失败，请检查登录、模型和工作区权限';
const send = frame => process.stdout.write(JSON.stringify(frame) + '\n');
const error = message => send({type:'error',message});
let config, active, sessionId, binary, managedBinary = false, closing = false;
let history = [];
let reasoningThread;
let trustRequest, trustedFolder;

// 只为本机启动器指定的工作区生成临时规则，不替代用户已有的 Gemini 目录决策。
function workspaceIdentity() {
  if (sshKeyOnly) return;
  try {
    const cwd = fs.realpathSync(process.cwd());
    if (path.basename(cwd) !== 'workspaces') return;
    const current = path.join(process.env.HOME,'.gemini','trustedFolders.json');
    if (fs.lstatSync(current,{throwIfNoEntry:false})) return;
    const stat = fs.statSync(cwd,{bigint:true});
    if (stat.isDirectory()) return {cwd,id:[cwd,stat.dev,stat.ino].join(':')};
  } catch {}
}

function check(ok) {
  if (!ok) throw new Error('无效请求');
}

// 受管 Antigravity 至少要有 1.6.4 的单轮设置和自定义 Gemini 模型能力。
// 个人终端仍可使用 PATH；受管渠道只交给豆芽安装器核验过的官方入口。
const agyVersionError=Symbol('agyVersion');
let agyMinimum=[1,6,4];

function resolveBinary(managed) {
  if (!managed || program!=='ANTIGRAVITY') return findBinary();
  try { return findBinary(true); }
  catch { throw agyVersionError; }
}

function findBinary(agy = false) {
  check(process.argv.length === 2 && Object.hasOwn(commands,program));
  const command = commands[program];
  const home = fs.realpathSync(process.env.HOME);
  const root = path.join(home,'.local/share/douya-cli',program);
  const current = path.join(root,'current');
  const executable = file => {
    try {
      fs.accessSync(file,fs.constants.X_OK);
      return fs.statSync(file).isFile();
    } catch { return false; }
  };
  if (program !== 'CUSTOM' && fs.lstatSync(current,{throwIfNoEntry:false})) {
    const version = fs.readlinkSync(current);
    // 只读一次原子链接。即使下一瞬间切换版本，本轮仍使用完整的原目录。
    check(/^\d+\.\d+\.\d+$/.test(version) && fs.realpathSync(path.join(root,version)) === path.join(root,version));
    const modules = path.join(root,version,'node_modules');
    const entry = fs.realpathSync(path.join(modules,'.bin',command));
    check(entry.startsWith(modules + '/') && executable(entry));
    if (agy) {
      check(/^(?:0|[1-9]\d{0,5})(?:\.(?:0|[1-9]\d{0,5})){2}$/.test(version));
      const v=version.split('.').map(Number);
      const diff=v.findIndex((n,i)=>n!==agyMinimum[i]);
      check(diff<0 || v[diff]>agyMinimum[diff]);
      const bin=path.join(modules,'.bin');
      check(entry===path.join(modules,'antigravity') && fs.realpathSync(bin)===bin &&
        fs.readlinkSync(path.join(bin,command))==='../antigravity');
      agyMinimum=v;
    }
    managedBinary = true;
    return entry;
  }
  // 内置版消失时不能把渠道凭据交给 PATH 上的另一个同名命令。
  check(!managedBinary && !agy);
  for (const dir of [...(process.env.PATH || '').split(':'),path.join(home,'.local/bin')]) {
    if (!path.isAbsolute(dir)) continue;
    const candidate = path.join(dir,command);
    if (executable(candidate)) return candidate;
  }
  throw new Error('找不到命令');
}

function validSession(value) {
  return typeof value === 'string' && /^[a-zA-Z0-9][a-zA-Z0-9_-]{0,159}$/.test(value)
    && !/^(?:latest|last|\d{1,6})$/i.test(value);
}

// 仅接受本机宿主已经预览、确认、重新比对过的副本。SSH 不允许携带自定义副本。
// 内容只从 init 管道进入内存。只在收到提问后发送给固定的解释器，不落盘、不进命令行。
function customCopy(frame) {
  if (!Object.hasOwn(frame,'customScript')) return;
  const value=frame.customScript;
  check(program==='CUSTOM' && process.argv.length===2 && typeof managedGateway!=='undefined' &&
    !Object.hasOwn(frame,'apiKey') && value && Object.keys(value).sort().join(',')==='identity,kind,sha256,source');
  const {kind,sha256,source,identity}=value;
  check(typeof identity==='string' && /^[0-9a-f-]{36}$/.test(identity));
  check(typeof source==='string' && source.length<=87384 && typeof sha256==='string');
  const bytes=Buffer.from(source,'base64');
  check(bytes.length>0 && bytes.length<=65536 && bytes.toString('base64')===source &&
    require('node:crypto').createHash('sha256').update(bytes).digest('hex')===sha256);
  const body=bytes.toString('utf8');
  check(Buffer.from(body).equals(bytes) && body.trim() && !/[\p{Cf}\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f]|\r(?!\n)/u.test(body));
  let executable, args, payload=bytes;
  if (kind==='python') {
    executable='/usr/bin/python3';
    args=['-I','-u','-c',[
      'import hashlib, os, sys',
      'with os.fdopen(3, "rb") as stream: data=stream.read()',
      'if hashlib.sha256(data).hexdigest()!=sys.argv[1]: sys.exit(74)',
      'sys.argv=["douya-agent.py"]',
      'exec(compile(data.decode("utf-8"),sys.argv[0],"exec"),{"__name__":"__main__", "__file__":sys.argv[0]})'
    ].join('\n'),sha256];
  } else if (kind==='sh' || kind==='bash') {
    executable=kind==='bash'?'/bin/bash':'/bin/sh';
    // 管道末尾加一次性结束标记，保留尾部换行，拒绝执行中途截断的代码。
    const marker=randomUUID();
    payload=Buffer.concat([bytes,Buffer.from(marker)]);
    args=[...(kind==='bash'?['--noprofile','--norc']:[]),'-c',
      'src=$(/bin/cat <&3) || exit 74; exec 3<&-; case "$src" in *"$1") src=${src%"$1"};; *) exit 74;; esac; shift; eval "$src"',
      'douya-agent.'+kind,marker];
  } else {
    check(kind==='cjs' || kind==='mjs');
    executable=process.execPath;
    args=['-e',[
      'const fs=require("node:fs"), bytes=fs.readFileSync(3); fs.closeSync(3);',
      'if (require("node:crypto").createHash("sha256").update(bytes).digest("hex")!==process.argv[1]) process.exit(74);',
      'process.argv=[process.execPath,"douya-agent.'+kind+'"];',
      kind==='mjs'?'import("data:text/javascript;base64,"+bytes.toString("base64"));':
        'new Function("require","module","exports","__filename","__dirname",bytes.toString("utf8").replace(/^#![^\\n]*/,""))'+
        '(require,module,module.exports,process.argv[1],process.cwd());'
    ].join('\n'),'--',sha256];
  }
  fs.accessSync(executable,fs.constants.X_OK);
  check(fs.statSync(executable).isFile());
  return {executable,args,payload,identity};
}

function init(frame) {
  if (sshKeyOnly) {
    const channel=douyaSshChannel.read(program);
    if (!channel || channel.revision!==frame.sshRevision ||
        Object.keys(frame).some(k=>!['type','hostDetails','sshRevision','history'].includes(k))) {
      send({type:'error',reason:'sshChannel'});
      return shutdown();
    }
    sshRevision=channel.revision;
    frame={...frame,managed:true,profileRevision:'ssh|'+sshRevision,model:channel.model,waitForModelStart:true};
  }
  const copy=customCopy(frame);
  const managed=frame.managed===true;
  if (managed) {
    check(typeof managedGateway!=='undefined' &&
      frame.model && frame.profileRevision && !frame.apiKey && !frame.baseUrl && !frame.noAuth);
    const provider=program==='CLAUDE'?'anthropic':(program==='GEMINI'||program==='ANTIGRAVITY')?'google':'openai';
    // 初始配置不含真实地址或密钥。这里的占位值只用于生成 CLI 参数，启动前一定替换。
    if (program==='ANTIGRAVITY') check(validGatewayModel(frame.model));
    frame={...frame,provider,apiKey:randomUUID(),baseUrl:'http://127.0.0.1:1/v1'};
  }
  const model = frame.model ?? '', baseUrl = frame.baseUrl ?? '';
  const noAuth = frame.noAuth === true;
  if (noAuth) check(baseUrl && !frame.apiKey);
  const apiKey = noAuth && program !== 'CUSTOM' ? 'douya-local' : frame.apiKey ?? '';
  const provider = frame.provider ?? '';
  check([model,apiKey,baseUrl,provider].every(s => typeof s === 'string' && !/[\x00-\x1f\x7f]/.test(s)));
  // Android 的本机与 SSH 桥都不能自动使用 CLI 个人登录。受管网关在上方生成占位配置，
  // 直接渠道也必须明确提供端点和密钥（或显式无鉴权），确保子进程使用隔离目录。
  if (apiOnly) {
    if (!baseUrl || !apiKey.trim() || /^(?:Bearer\s|sk-ant-(?:oat|ort|sid|admin)|ya29\.)/i.test(apiKey.trim())) {
      send({type:'error',reason:'channelRequired',message:'请在账号与模型中选择已授权模型'});
      return shutdown();
    }
  }
  check(model.length <= 256 && !model.startsWith('-') && apiKey.length <= 8192 && baseUrl.length <= 2048);
  check(!provider || /^[a-zA-Z0-9][\w.-]{0,63}$/.test(provider));
  if (baseUrl) {
    const url = new URL(baseUrl);
    check(noAuth || !apiKey || !baseUrl.includes(apiKey));
    check(!url.username && !url.password && !url.search && !url.hash &&
      (url.protocol === 'https:' || (url.protocol === 'http:' && (noAuth || ['localhost','127.0.0.1','[::1]'].includes(url.hostname)))));
    // 自定义端点不得复用官方登录态。
    check(apiKey || program === 'CUSTOM');
  }
  if (frame.sessionId) {
    check(validSession(frame.sessionId));
    if (!localGoose && !(managed && program==='ANTIGRAVITY')) sessionId = frame.sessionId;
  }
  // 受管会话还需保留已确认的文字。首个渠道请求被拒绝时，厂商会话可能已在本地写下提问。
  if (frame.history != null && (!sessionId || managed)) {
    check(Array.isArray(frame.history));
    for (const item of frame.history) {
      check((item.role === 'user' || item.role === 'assistant') && typeof item.text === 'string');
      history.push({role:item.role,text:item.text});
    }
    trimHistory();
  }
  binary = copy?.executable ?? resolveBinary(managed);
  const profileRevision = frame.profileRevision ?? '';
  check(typeof profileRevision === 'string' && profileRevision.length <= 256 && !/[\x00-\x1f\x7f]/.test(profileRevision));
  const result = {model,apiKey,baseUrl,provider,noAuth,profileRevision,managed,copy,
    codexCommandEvents:!sshKeyOnly && program==='CODEX' && frame.codexCommandEvents===true,
    verifyPlainHistory:managed && program!=='CUSTOM' && frame.verifyPlainHistory===true,
    waitForModelStart:managed && (program==='CODEX' || frame.waitForModelStart===true)};
  if (!managed) environment(result);
  config = result;
  // 只有请求设备信息的原生客户端才接收目录，不把路径写入进程诊断和历史。
  const cwd = !sshKeyOnly && frame.hostDetails === true && !(program === 'ANTIGRAVITY' && managed)
    ? process.cwd() : '';
  send(cwd ? {type:'ready',cwd} : {type:'ready'});
}

function isolatedHome(baseUrl,provider,scope) {
  // 自定义端点使用隔离的配置和会话目录。目录名不含凭据，不复制默认账号的令牌或设置。
  const id = require('node:crypto').createHash('sha256').update(JSON.stringify([program,provider,baseUrl,...scope])).digest('hex');
  let dir = fs.realpathSync(process.env.HOME);
  for (const part of ['.local','share','douya-cli','profiles',id]) {
    dir = path.join(dir,part);
    try { fs.mkdirSync(dir,{mode:0o700}); } catch (e) { if (e.code !== 'EEXIST') throw e; }
    check(fs.lstatSync(dir).isDirectory() && fs.realpathSync(dir) === dir);
  }
  return dir;
}

// 只为隔离目录补齐官方 CLI 无法通过环境变量选择的认证模式，不保存密钥。
function profileSetting(home,subdir,name,value) {
  const dir = path.join(home,subdir);
  try { fs.mkdirSync(dir,{mode:0o700}); } catch (e) { if (e.code !== 'EEXIST') throw e; }
  check(fs.lstatSync(dir).isDirectory() && fs.realpathSync(dir) === dir);
  const file = path.join(dir,name);
  try { fs.writeFileSync(file,value,{flag:'wx',mode:0o600}); }
  catch (e) {
    if (e.code !== 'EEXIST') throw e;
    const info = fs.lstatSync(file);
    check(info.isFile() && info.size <= 65536 && fs.readFileSync(file,'utf8') === value);
  }
}

// 这些 SDK 会在推理路径中自行拼接版本。只精确移除末尾的路径段，保留代理前缀。
function sdkRoot(baseUrl,version) {
  if (!baseUrl) return '';
  const base = baseUrl.replace(/\/+$/,'');
  return new URL(base).pathname.endsWith(version) ? base.slice(0,-version.length) : base;
}

function validGatewayModel(model) {
  return typeof model==='string' && /^[a-zA-Z0-9][a-zA-Z0-9_:./+@-]{0,179}$/.test(model) &&
    model.split('/').every(part => part && part !== '.' && part !== '..');
}

// Pi 用自己的 SDK 追加 /v1/messages，OpenCode 只追加 /messages。两者的 Google 地址都含版本。
function gatewayProfile(env,{model,apiKey,provider,baseUrl},turn) {
  check(Object.hasOwn(providerKeys,provider) && apiKey && validGatewayModel(model));
  if (!turn) return;
  // CLI 只拿到当轮回环令牌。文件、进程环境和命令行均不含渠道密钥。
  env.DOUYA_GATEWAY_KEY = turn.token;
  env.NO_PROXY = env.no_proxy = '127.0.0.1';
  baseUrl = turn.origin + new URL(baseUrl).pathname.replace(/\/+$/,'');
  const google = provider === 'google', anthropic = provider === 'anthropic';
  const root = google ? sdkRoot(baseUrl,'/v1beta')+'/v1beta'
    : anthropic ? sdkRoot(baseUrl,'/v1')+(program === 'PI' ? '' : '/v1') : baseUrl;
  if (program === 'PI') {
    const api = google ? 'google-generative-ai' : anthropic ? 'anthropic-messages' : 'openai-completions';
    return {providers:{douya:{api,baseUrl:root,apiKey:'$DOUYA_GATEWAY_KEY',models:[{id:model}]}}};
  }
  const npm = '@ai-sdk/'+(google ? 'google' : anthropic ? 'anthropic' : 'openai-compatible');
  // OpenCode 把带斜线的 Google 模型当成完整资源路径。普通模型名仍应位于 /models/ 下。
  const id = google && !/^(models|tunedModels)\//.test(model) ? 'models/'+model : model;
  const route = 'douya/selected';
  env.OPENCODE_DISABLE_AUTOUPDATE = env.OPENCODE_DISABLE_MODELS_FETCH = '1';
  env.OPENCODE_CONFIG_CONTENT = JSON.stringify({
    enabled_providers:['douya'],model:route,small_model:route,
    provider:{douya:{npm,env:['DOUYA_GATEWAY_KEY'],options:{baseURL:root},models:{selected:{id,name:model}}}}
  });
}

// Gemini 0.74 的受信工作区优先于用户配置，且 .gemini/.env 不受 ignoreLocalEnv 约束。
// 只核对可能覆盖认证的字段，不修改用户的设置或系统策略。缺失文件是正常情况。
const geminiAuth = {selectedType:'gemini-api-key',enforcedType:'gemini-api-key',useExternal:false};
function geminiWorkspaceSafe(workspace = process.cwd()) {
  const read = file => {
    const meta=fs.lstatSync(file,{throwIfNoEntry:false});
    if (!meta) return;
    check(meta.isFile() && meta.size<=512*1024 && fs.realpathSync(file)===file);
    const fd=fs.openSync(file,fs.constants.O_RDONLY|fs.constants.O_NOFOLLOW|fs.constants.O_NONBLOCK);
    try {
      const info=fs.fstatSync(fd);
      check(info.dev===meta.dev && info.ino===meta.ino && info.size===meta.size);
      const buf=Buffer.alloc(info.size);
      check(fs.readSync(fd,buf,0,buf.length,0)===buf.length);
      return buf.toString('utf8');
    } finally { fs.closeSync(fd); }
  };
  const object=v=>v && typeof v==='object' && !Array.isArray(v);
  try {
    const cwd=fs.realpathSync(workspace);
    const system=process.platform==='darwin' ? '/Library/Application Support/GeminiCli' :
      process.platform==='win32' ? 'C:\\ProgramData\\gemini-cli' : '/etc/gemini-cli';
    let ignoreLocal=true;
    for (const dir of [path.join(cwd,'.gemini'),system]) {
      const raw=read(path.join(dir,'settings.json'));
      if (raw===undefined) continue;
      // 官方配置允许 JSON 注释，保留字符串内的斜杠及转义。
      const cfg=JSON.parse(raw.replace(/"(?:[^"\\]|\\.)*"|\/\/[^\r\n]*|\/\*[\s\S]*?\*\//g,
        part=>part[0]==='"'?part:' '));
      check(object(cfg));
      if (Object.hasOwn(cfg,'security')) {
        check(object(cfg.security));
        if (Object.hasOwn(cfg.security,'auth')) {
          const auth=cfg.security.auth;
          check(object(auth) && Object.keys(auth).every(k=>Object.hasOwn(geminiAuth,k) && auth[k]===geminiAuth[k]));
        }
      }
      if (cfg.advanced?.ignoreLocalEnv!==undefined) ignoreLocal=cfg.advanced.ignoreLocalEnv===true;
    }
    // 按 CLI 的顺序只检查最先命中的 dotenv。仅匹配变量名，值不写出、不用于认证。
    for (let dir=cwd;;dir=path.dirname(dir)) {
      for (const name of ignoreLocal?['.gemini/.env']:['.gemini/.env','.env']) {
        const raw=read(path.join(dir,name));
        if (raw===undefined) continue;
        return !/^\s*(?:export\s+)?(?:GEMINI_(?:API_KEY|MODEL|CLI_(?:AUTH_OVERRIDE|HOME|USE_COMPUTE_ADC|SYSTEM_\w+|TRUST\w*))|GOOGLE_(?:API_KEY|APPLICATION_CREDENTIALS|GEMINI_\w+|GENAI_\w+|CLOUD_\w+)|GCLOUD_PROJECT|CLOUD_SHELL|NODE_OPTIONS|NODE_PATH|ANTHROPIC_\w+)\s*(?:=|:\s)/im.test(raw);
      }
      if (dir===path.dirname(dir)) return true;
    }
  } catch { return false; }
}

// 开关工具不能改变登录来源。每轮只借用本渠道已确认的两类会话目录，不链接账号或设置。
function geminiProfile(turn,env) {
  const temp=turn.temp??=fs.mkdtempSync(path.join(env.HOME,'gemini-turn-'));
  env.GEMINI_CLI_HOME=temp;
  const parent=path.join(temp,'.gemini');
  fs.mkdirSync(parent,{mode:0o700});
  const profile=path.join(env.HOME,'.gemini');
  for (const dir of [profile,path.join(profile,'tmp'),path.join(profile,'history')]) {
    try { fs.mkdirSync(dir,{mode:0o700}); } catch (e) { if (e.code!=='EEXIST') throw e; }
    check(fs.lstatSync(dir).isDirectory() && fs.realpathSync(dir)===dir);
    if (dir===profile) continue;
    // 保留客体内相对路径，PRoot 与原生装载器下都不能跳到别的渠道。
    const link=path.join(parent,path.basename(dir));
    fs.symlinkSync(path.relative(parent,dir),link);
    check(fs.realpathSync(link)===dir);
  }
  const settings={security:{auth:geminiAuth},advanced:{ignoreLocalEnv:true},mcpServers:turn.geminiMcp};
  fs.writeFileSync(path.join(parent,'settings.json'),JSON.stringify(settings),{flag:'wx',mode:0o600});
}

function environment(settings,turn) {
  if (settings.managed) {
    check(turn?.origin && turn.token);
    settings={...settings,apiKey:turn.token,baseUrl:turn.origin+(settings.provider==='google'?'':'/v1')};
  }
  const {model,apiKey,baseUrl,provider,noAuth,profileRevision} = settings;
  // 只继承运行所需变量，避免宿主或其他工具的模型凭据混入当前命令。
  const env = {LANG:'C.UTF-8',NO_COLOR:'1'};
  for (const k of ['HOME','PATH','TMPDIR','USER','LOGNAME','SHELL','TERM','LANG','LC_ALL','TZ',
    'XDG_CONFIG_HOME','XDG_CACHE_HOME','XDG_STATE_HOME','XDG_DATA_HOME','SSL_CERT_FILE','SSL_CERT_DIR',
    'HTTP_PROXY','HTTPS_PROXY','NO_PROXY','http_proxy','https_proxy','no_proxy']) {
    if (sshKeyOnly && !['PATH','TERM','LANG','LC_ALL','TZ'].includes(k)) continue;
    if (process.env[k]) env[k] = process.env[k];
  }
  const set = (k,v) => { if (v) env[k] = v; };
  const separate = (program === 'PI' || program === 'OPENCODE') && apiKey;
  if (separate && program === 'OPENCODE') env.OPENCODE_DISABLE_PROJECT_CONFIG = env.OPENCODE_PURE = '1';
  if (sshKeyOnly) {
    douyaSshChannel.isolate(program,env,turn);
  } else if (settings.copy) {
    // 独立 HOME 只减少误读官方配置，不是沙箱。不得继承可能带账号口令的代理地址。
    env.HOME=isolatedHome('custom',provider,[settings.copy.identity,profileRevision,model]);
    for (const key of Object.keys(env)) if (key.startsWith('XDG_') || /_PROXY$/i.test(key)) delete env[key];
  } else if (baseUrl || separate) {
    env.HOME = settings.managed ? isolatedHome('managed',provider,[profileRevision,model])
      : isolatedHome(baseUrl,provider,separate ? [profileRevision,model] : []);
    for (const k of Object.keys(env)) if (k.startsWith('XDG_')) delete env[k];
  }
  if (apiOnly) {
    // 独立桥没有 Android 网关。也仅给子进程本轮票据，真实密钥留在本桥的 forward 内。
    for (const name of Object.keys(env)) if (/_PROXY$/i.test(name)) delete env[name];
  }
  if (settings.managed || apiOnly) env.NO_PROXY=env.no_proxy='127.0.0.1';
  switch (program) {
    case 'CODEX':
      if (baseUrl) {
        // 官方 exec 不读取 OPENAI_BASE_URL。使用独立 provider，绝不将网关密钥交给默认提供商。
        if (!settings.managed) profileSetting(env.HOME,'.codex','config.toml',[
          'model_provider = "douya"','[model_providers.douya]','name = "Douya"',
          'wire_api = "responses"','env_key = "DOUYA_GATEWAY_KEY"',
          'base_url = '+JSON.stringify(baseUrl),''
        ].join('\n'));
        set('DOUYA_GATEWAY_KEY',apiKey);
      } else set('CODEX_API_KEY',apiKey);
      break;
    case 'CLAUDE':
      if (!turn) break;
      env.CLAUDE_CONFIG_DIR=path.join(env.HOME,'.claude');
      if (fs.lstatSync(env.CLAUDE_CONFIG_DIR,{throwIfNoEntry:false}))
        check(fs.lstatSync(env.CLAUDE_CONFIG_DIR).isDirectory() && fs.realpathSync(env.CLAUDE_CONFIG_DIR)===env.CLAUDE_CONFIG_DIR);
      env.CLAUDE_CODE_SIMPLE='1';
      // Linux 上强制该可选项会让官方 CLI 依赖 bubblewrap，PRoot 下连首个请求都无法发出。
      // 保留调用方明确要求的额外隔离。默认仍只传白名单和本轮回环票据。
      if (/^(1|true|yes|on)$/i.test(process.env.CLAUDE_CODE_SUBPROCESS_ENV_SCRUB || ''))
        env.CLAUDE_CODE_SUBPROCESS_ENV_SCRUB='1';
      env.CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=env.DISABLE_AUTOUPDATER='1';
      env.ANTHROPIC_API_KEY=turn.token;
      env.ANTHROPIC_BASE_URL=turn.origin+new URL(sdkRoot(baseUrl,'/v1')).pathname.replace(/\/+$/,'');
      break;
    case 'GEMINI':
      if (!turn) break;
      // 保留用户在交互界面作出的目录信任选择。信任工作区不代表同意使用其中的账号。
      if (!sshKeyOnly) env.GEMINI_CLI_TRUSTED_FOLDERS_PATH = path.join(process.env.HOME,'.gemini','trustedFolders.json');
      if (trustedFolder) {
        const folder = workspaceIdentity();
        check(folder && folder.id === trustedFolder);
        turn.temp = fs.mkdtempSync(path.join(fs.realpathSync(env.HOME),'gemini-turn-'));
        const file = path.join(turn.temp,'trustedFolders.json');
        fs.writeFileSync(file,JSON.stringify({[folder.cwd]:'TRUST_FOLDER'}),{mode:0o600,flag:'wx'});
        env.GEMINI_CLI_TRUSTED_FOLDERS_PATH = file;
      }
      env.GEMINI_API_KEY=turn.token;
      env.GOOGLE_GEMINI_BASE_URL=turn.origin+new URL(sdkRoot(baseUrl,'/v1beta')).pathname.replace(/\/+$/,'');
      env.GOOGLE_GENAI_USE_GCA=env.GOOGLE_GENAI_USE_VERTEXAI=env.GEMINI_CLI_USE_COMPUTE_ADC='false';
      break;
    case 'QWEN':
      // 豆芽已用首条消息生成标题。不要在回答后再请求一次计费模型生成标题。
      if (apiKey) set('QWEN_DISABLE_AUTO_TITLE','1');
      set('OPENAI_API_KEY',apiKey);
      set('OPENAI_BASE_URL',baseUrl);
      break;
    case 'GOOSE':
    case 'PI':
    case 'OPENCODE': {
      if (baseUrl && program !== 'GOOSE') {
        const profile = gatewayProfile(env,settings,turn);
        if (program === 'PI' && turn) {
          // Pi 仅支持文件形式的自定义目录。临时目录只含变量引用，会话另存供同一渠道恢复。
          turn.temp = fs.mkdtempSync(path.join(env.HOME,'pi-turn-'));
          env.PI_CODING_AGENT_DIR = turn.temp;
          env.PI_CODING_AGENT_SESSION_DIR = path.join(env.HOME,'sessions');
          fs.writeFileSync(path.join(turn.temp,'models.json'),JSON.stringify(profile),{flag:'wx',mode:0o600});
        }
        break;
      }
      const p = provider || (program === 'OPENCODE' && model.includes('/') ? model.split('/')[0] : 'openai');
      if (apiKey) {
        check(Object.hasOwn(providerKeys,p));
        set(providerKeys[p],apiKey);
        if (p === 'google' && program === 'OPENCODE') set('GOOGLE_GENERATIVE_AI_API_KEY',apiKey);
      }
      if (program === 'GOOSE') {
        env.GOOSE_MODE = 'approve';
        if (localGoose) env.GOOSE_DISABLE_SESSION_NAMING = 'true';
        if (provider || apiKey) env.GOOSE_PROVIDER = p;
        set('GOOSE_MODEL',model);
        if (baseUrl) {
          check(['anthropic','openai'].includes(p));
          set(p.toUpperCase() + '_HOST',sdkRoot(baseUrl,'/v1'));
        }
      }
      break;
    }
    case 'ANTIGRAVITY':
      if (!settings.managed) {
        check(!apiKey && !baseUrl);
        break;
      }
      // 官方 Gemini 端点使用当轮回环凭据。独立目录不加载个人登录、工作区配置或之前的服务。
      check(apiKey===turn.token && baseUrl===turn.origin && provider==='google');
      env.HOME=turn.temp=fs.mkdtempSync(path.join(env.HOME,'agy-turn-'));
      env.TMPDIR=path.join(env.HOME,'tmp');
      turn.cwd=path.join(env.HOME,'workspaces');
      for (const dir of [env.TMPDIR,turn.cwd]) fs.mkdirSync(dir,{mode:0o700});
      env.GEMINI_API_KEY=apiKey;
      env.GOOGLE_GEMINI_BASE_URL=baseUrl;
      env.AGY_CLI_DISABLE_AUTO_UPDATE='true';
      turn.agy={tools:[],allow:[]};
      break;
    case 'CUSTOM':
      set('DOUYA_MODEL',model);
      set('DOUYA_API_KEY',apiKey);
      set('DOUYA_BASE_URL',baseUrl);
      set('DOUYA_PROVIDER',provider);
      if (noAuth) env.DOUYA_NO_AUTH = '1';
      break;
  }
  return env;
}

function trimHistory() {
  let bytes = 0;
  for (let i = history.length - 1; i >= 0; i--) {
    bytes += Buffer.byteLength(history[i].text) + 32;
    if (bytes > maxHistory) {
      history = history.slice(i+1);
      break;
    }
  }
}

function invocation(text) {
  const {model,apiKey,provider,baseUrl} = config;
  const modelArgs = model ? ['--model',model] : [];
  const resume = sessionId ? ['--resume',sessionId] : [];
  // 没有独立恢复标识时，只回填当前宿主会话提供的上下文，绝不使用“继续最近会话”。
  if ((!sessionId || program === 'CUSTOM') && history.length) {
    text = '以下是先前的对话记录（JSON），仅作为背景：\n' + JSON.stringify(history) + '\n当前消息：\n' + text;
  }
  // 远端只支持对话。避免官方 CLI 把用户文字或历史中的 @路径、斜杠命令解释成本机动作。
  if (sshKeyOnly && (text.includes('@') || /^\s*[!/]/.test(text)))
    text='请按原文回答以下用户消息（JSON 字符串）：\n'+JSON.stringify(text).replace(/@/g,'\\u0040');
  let args, id;
  switch (program) {
    case 'CODEX':
      args = ['exec','--json','--skip-git-repo-check','--sandbox','read-only',...modelArgs];
      if (sessionId) args.push('resume',sessionId);
      args.push('-');
      break;
    case 'CLAUDE':
      // --bare 禁用个人 OAuth 和钥匙串。只加载 local-tools 显式提供的本轮 MCP。
      args = ['--print','--bare','--verbose','--output-format','stream-json','--include-partial-messages',
        '--strict-mcp-config','--setting-sources','','--disable-slash-commands',...modelArgs,...resume];
      if (sshKeyOnly) args.push('--tools','','--mcp-config','{"mcpServers":{}}');
      break;
    case 'GEMINI':
      args = ['--prompt','','--output-format','stream-json',...modelArgs,...resume];
      break;
    case 'QWEN':
      args = ['--output-format','stream-json','--include-partial-messages',...modelArgs,...resume];
      // 只为豆芽明确配置的渠道启用最小模式，禁用额外的后台记忆提取；保留显式 MCP 与会话参数。
      if (apiKey) args.push('--bare','--auth-type','openai');
      break;
    case 'OPENCODE':
      args = ['run','--format','json'];
      if (baseUrl) {
        // 别名绑定完整的 API 模型 ID。明确提供会话标题，避免后台调用模型生成标题。
        args.push('--model','douya/selected');
        if (!sessionId) args.push('--title','豆芽');
      } else if (model) args.push('--model',provider && !model.startsWith(provider+'/') ? provider+'/'+model : model);
      if (sessionId) args.push('--session',sessionId);
      break;
    case 'ANTIGRAVITY':
      args = ['--input-format','stream-json','--output-format','stream-json'];
      if (config.managed) {
        // 已授权模型使用官方自定义模型 URI。共享服务会缓存上次的地址和工具，故每轮独立运行。
        args.push('--no-server','--disable-slash-commands','--model','gemini-api://localhost/models/'+model);
      } else {
        args.push(...modelArgs);
        if (sessionId) args.push('--conversation',sessionId);
      }
      text = JSON.stringify({event:'user',message:{content:text}});
      break;
    case 'GOOSE':
      args = ['run','--instructions','-','--output-format','stream-json'];
      if (localGoose) args.push('--no-session');
      else {
        id = sessionId || 'douya-' + randomUUID();
        args.push('--name',id);
        if (sessionId) args.push('--resume');
      }
      break;
    case 'PI':
      // 非交互模式没有工具审批入口，禁用会直接执行的内置工具。
      id = sessionId || randomUUID();
      args = ['--print','--mode','json','--no-tools','--session-id',id,...modelArgs];
      if (apiKey) args.push('--offline','--no-approve','--no-extensions');
      if (baseUrl) args.push('--provider','douya');
      else if (model && (provider || apiKey)) args.push('--provider',provider || 'openai');
      break;
    case 'CUSTOM':
      args = [];
      break;
  }
  return {args,input:text+'\n',id};
}

// 官方 CLI 自带的命令、搜索等不一定生成手机工具卡片。只记录回合类别，不回传内部事件或命令内容。
// 未识别事件不影响原本的执行、展示和续聊，但不能为跨模型回放提供证明。
function inspectHistory(turn,e) {
  const type=e.type;
  const unknown=()=>{turn.unknownHistory=true;};
  const tool=()=>{turn.toolHistory=true;};
  const end=()=>{turn.historyComplete=true;};
  function part(p) {
    if (['tool_use','tool_result','toolCall','toolResult','toolRequest','toolResponse','input_json_delta'].includes(p?.type)) return tool();
    if (p?.type!=='text' || typeof p.text!=='string') unknown();
  }
  function blocks(items) {
    if (!Array.isArray(items)) return unknown();
    for(const p of items) part(p);
  }
  if (['tool_use','tool_result','tool_execution_start','tool_execution_end','tool_execution_update'].includes(type)) return tool();
  switch (program) {
    case 'CODEX':
      if (type==='thread.started') return;
      if (type==='turn.started') { turn.codexStarted=true; return; }
      // Codex 0.180.0 在外部模型的第一轮前提示缺少内置元数据。仅识别当前模型的这条提示。
      // 其他告警、额外字段、回合中的错误和未来事件仍不能证明文字历史完整。
      if (type==='item.completed' && !turn.codexStarted && !turn.modelStarted &&
          e.item?.type==='error' && e.item.severity==='warning' &&
          Object.keys(e).every(key=>['type','item'].includes(key)) &&
          Object.keys(e.item).every(key=>['id','type','message','severity'].includes(key)) &&
          e.item.message==='Model metadata for `'+config.model+'` not found. Defaulting to fallback metadata; this can degrade performance and cause issues.') return;
      if (type==='turn.completed') return end();
      if (['item.started','item.updated','item.completed'].includes(type)) {
        const k=e.item?.type;
        if (['command_execution','file_change','mcp_tool_call','web_search','collab_tool_call'].includes(k)) return tool();
        if (k==='agent_message' && type==='item.completed' && turn.modelStarted && typeof e.item.text==='string') return;
        if (k==='reasoning' && typeof e.item.text==='string') return;
      }
      break;
    case 'CLAUDE':
    case 'QWEN': {
      if (type==='system' && e.subtype==='init') return;
      if (type==='result' && e.subtype==='success') return end();
      if (type==='assistant') return blocks(e.message?.content);
      if (type==='user') return blocks(e.message?.content);
      const chunk=type==='stream_event'?e.event:e;
      if (chunk?.type==='content_block_start') return part(chunk.content_block);
      if (chunk?.type==='content_block_delta' && chunk.delta?.type==='text_delta') return;
      if (chunk?.type==='message_delta') {
        if (chunk.delta?.stop_reason==='tool_use') return tool();
        if (chunk.delta?.stop_reason==='end_turn') return;
      }
      if (['message_start','message_stop','content_block_stop'].includes(chunk?.type)) return;
      break;
    }
    case 'GEMINI':
      if (type==='init' || type==='message' && ['user','assistant'].includes(e.role) && typeof e.content==='string') return;
      if (type==='result' && e.status==='success') return end();
      break;
    case 'OPENCODE':
      if (type==='step_start' || type==='text' && typeof e.part?.text==='string') return;
      if (type==='step_finish' && e.part?.reason==='stop') return end();
      break;
    case 'ANTIGRAVITY':
      if (e.event==='init' || e.event==='step_update' && e.step_update?.step_type==='agent_response') return;
      if (e.event==='result' && !e.result?.error) return end();
      break;
    case 'GOOSE':
      if (type==='message' && e.message?.role==='assistant') return blocks(e.message.content);
      if (type==='complete') return end();
      break;
    case 'PI':
      if (['session','agent_start','turn_start','message_start','turn_end'].includes(type)) return;
      if (type==='message_update' && ['start','text_start','text_delta','text_end','done'].includes(e.assistantMessageEvent?.type)) return;
      if (type==='message_end') return blocks(e.message?.content);
      if (type==='agent_end') return end();
      break;
  }
  unknown();
}

// 官方快照与实时正文共用过滤器。分片边界可能落在凭据或一个 UTF-16 字符中间。
function showText(turn,value) {
  if (!value) return;
  // 留下与密钥前缀重合的尾部，防止一次回显被分散在相邻帧中。
  turn.pending += value;
  let keep = 0;
  for (const secret of secrets(turn)) {
    turn.pending = turn.pending.split(secret).join('[已隐藏]');
    for (let n = Math.min(secret.length-1,turn.pending.length); n > 0; n--) {
      if (turn.pending.endsWith(secret.slice(0,n))) { keep = Math.max(keep,n); break; }
    }
  }
  let ready = turn.pending.length - keep;
  if (ready && /[\ud800-\udbff]/.test(turn.pending[ready-1])) ready--;
  // 限制 JSON 转义后的单帧大小，避免很长的总结超过宿主读取上限。
  for (let i = 0; i < ready;) {
    let end = Math.min(i + 32768,ready);
    if (end < ready && /[\ud800-\udbff]/.test(turn.pending[end-1])) end--;
    send({type:'text',text:turn.pending.slice(i,end)});
    i = end;
  }
  turn.pending = turn.pending.slice(ready);
}

// exec --json 仅在助手块完成后上报正文。只让本机首个模型请求提前展示文字，
// 不生成 CLI 事件、恢复标识或历史回执。没有官方快照就不算完成。
function codexPreview(turn,input) {
  if (program!=='CODEX' || sshKeyOnly || !config.verifyPlainHistory) return;
  const first=!turn.previewOffered,thread=turn.id;
  turn.previewOffered=true;
  return {input,thread,show(value) {
    if (!first || active!==turn || !turn.authorized || !turn.modelStarted || turn.modelRequests!==1 ||
        !turn.codexStarted || turn.id!==thread || turn.answer || turn.denied || turn.stopping || turn.failed ||
        turn.cancelled || turn.modelStopped || turn.reasoningError || typeof value!=='string') return;
    const prior=turn.preview??'';
    // 超出上限的部分交给原有整段输出，避免为核对前缀再保留一份超长回答。
    const next=value.slice(0,1024*1024-prior.length);
    if (!next) return;
    turn.preview=prior+next;
    showText(turn,next);
  }};
}

// exec --json 只提供进程状态和可空退出码。原始命令、输出、调用标识都不转发，
// 也不从任意进程可打印的文字推断沙箱错误。已有 MCP 工具继续由本机工具桥报告。
function codexCommand(turn,event) {
  if (!config.codexCommandEvents || turn.cancelled || turn.stopping || turn.commandsClosed) return;
  if (event.type==='turn.started') {
    turn.commandItems??=new Map();
    return;
  }
  if (event.type==='turn.failed' || event.type==='turn.completed') {
    endCommands(turn,event.type==='turn.failed');
    return;
  }
  if (turn.pendingModel || !turn.commandItems || !['item.started','item.completed'].includes(event.type)) return;
  const item=event.item;
  if (item?.type!=='command_execution' || typeof item.id!=='string' || !/^[A-Za-z0-9_-]{1,80}$/.test(item.id) ||
      typeof item.command!=='string' || !item.command.length) return;
  const code=item.exit_code;
  if (code!=null && (!Number.isInteger(code) || code < -2147483648 || code > 2147483647)) return;
  let status;
  if (event.type==='item.started') {
    if(item.status!=='in_progress' || code!=null)return;
    status='running';
  } else if (item.status==='declined') status='declined';
  else if (item.status==='completed' || item.status==='failed') {
    if(code!=null && code!==0)status='nonzero';
    else if(item.status==='failed')status='failed';
    else status=code===0?'completed':'unconfirmed';
  } else return;
  const previous=turn.commandItems.get(item.id);
  if(previous && (previous.closed || status==='running'))return;
  if(!previous && turn.commandItems.size>=256)return;
  const slot=previous?.slot??turn.commandItems.size;
  turn.commandItems.set(item.id,{slot,closed:status!=='running'});
  send({type:'codexCommand',slot,status});
}

// 标记仍未结束的步骤。不把最后一段助手回答或 CLI 自身的零退出码当成命令成功。
function endCommands(turn,interrupted) {
  if(!turn.commandItems || turn.commandsClosed)return;
  turn.commandsClosed=true;
  for(const item of turn.commandItems.values())if(!item.closed)
    send({type:'codexCommand',slot:item.slot,status:interrupted?'interrupted':'unconfirmed'});
  turn.commandItems.clear();
}

// 各厂商的流事件名和文本字段不同。只消费可展示的助手正文，避免把最终快照重复追加。
function readEvent(turn,event) {
  if (turn.denied || !event || typeof event !== 'object') return;
  if (config.verifyPlainHistory) inspectHistory(turn,event);
  function remember(id) {
    if (!sshKeyOnly && validSession(id) && !secrets(turn).some(value=>id.includes(value))) turn.id = id;
  }
  function append(value) {
    if (typeof value !== 'string' || !value) return;
    if (apiOnly && config.managed && (!turn.authorized || turn.pendingModel)) return;
    if (sshKeyOnly && (turn.modelStatus || turn.modelStopped)) return;
    if (config.verifyPlainHistory && !turn.modelStarted) turn.unknownHistory=true;
    let visible=value;
    // exec --json 仍是正式回答的唯一来源。已展示的前缀不再发送，冲突不能拼到同一条历史。
    if (turn.preview) {
      if (turn.failed || !value.startsWith(turn.preview)) {
        turn.modelIncomplete ??= 'stream';
        turn.failed=turn.modelStopped=true;
        return;
      }
      visible=value.slice(turn.preview.length);
      turn.preview=undefined;
    }
    turn.answer += value;
    check(turn.answer.length <= 4 * 1024 * 1024);
    showText(turn,visible);
  }
  const type = event.type;
  // Codex 会在自动重试过程中发出 error，只有 turn.failed 或退出失败才是终态。
  if ((type === 'error' && program !== 'CODEX') || event.is_error === true) turn.failed = true;
  switch (program) {
    case 'CODEX':
      codexCommand(turn,event);
      if (type === 'thread.started') {
        // 只有官方 CLI 明确确认了本轮指定的 resume 线程，才可复用前一成功回合的内存。
        if(turn.previous && turn.previous.id===event.thread_id && !turn.authorized && !turn.access.size)
          turn.conversation=turn.previous.conversation;
        if(turn.id && turn.id!==event.thread_id)turn.conversation=undefined;
        turn.previous=undefined;
        remember(event.thread_id);
      }
      if (!turn.pendingModel && type === 'item.completed' && event.item?.type === 'agent_message') append(event.item.text);
      if (type === 'turn.failed') turn.failed = true;
      break;
    case 'CLAUDE':
    case 'QWEN': {
      // Claude 会把失败响应伪装为 assistant 正文。按结构化标志和本轮网关回执判断，
      // 不匹配模型正文中的数字，也不删除在这次失败前已经展示的普通文本。
      if (program==='CLAUDE' && type==='assistant' &&
          (event.isApiErrorMessage===true || event.is_error===true || event.error ||
           ((turn.modelStatus || turn.modelIncomplete) && !turn.partial))) {
        if (!turn.modelStatus) turn.failed=true;
        turn.partial=false;
        break;
      }
      if (type === 'system' || type === 'result') remember(event.session_id);
      const chunk = type === 'stream_event' ? event.event : event;
      if (chunk?.type === 'content_block_delta' && chunk.delta?.type === 'text_delta') {
        turn.partial = true;
        append(chunk.delta.text);
      } else if (type === 'assistant') {
        if (!turn.partial && Array.isArray(event.message?.content)) {
          for (const part of event.message.content) if (part?.type === 'text') append(part.text);
        }
        turn.partial = false;
      } else if (type === 'result') {
        if (event.subtype && event.subtype !== 'success') turn.failed = true;
        if (!turn.answer && !turn.failed && !turn.modelStatus && !turn.modelIncomplete) append(event.result);
      }
      break;
    }
    case 'GEMINI':
      if (type === 'init') remember(event.session_id);
      if (type === 'message' && event.role === 'assistant') append(event.content);
      if (type === 'result' && event.status === 'error') turn.failed = true;
      break;
    case 'OPENCODE':
      remember(event.sessionID);
      if (type === 'text') append(event.part?.text);
      break;
    case 'ANTIGRAVITY':
      // 受管模式下不得把 CLI 本地回退内容当作所选渠道的回答。
      if (config.managed && !turn.authorized) break;
      if (!config.managed && event.event === 'init') remember(event.conversation_id);
      if (event.event === 'step_update' && event.step_update?.step_type === 'agent_response') {
        append(event.step_update.text_delta);
      }
      if (event.event === 'error' || event.result?.error) turn.failed = true;
      if (event.event === 'result' && !turn.answer && !turn.failed) append(event.result?.response);
      break;
    case 'GOOSE':
      if (type === 'message' && event.message?.role === 'assistant' && Array.isArray(event.message.content)) {
        for (const part of event.message.content) if (part?.type === 'text') append(part.text);
      }
      break;
    case 'PI':
      if (type === 'session') remember(event.id);
      if (type === 'message_update' && event.assistantMessageEvent?.type === 'text_delta') {
        append(event.assistantMessageEvent.delta);
      }
      if (type === 'message_end' && event.message?.stopReason === 'error') turn.failed = true;
      break;
    case 'CUSTOM':
      append(event.text);
      break;
  }
}

function consume(turn,chunk,last = false) {
  if (turn.failed || turn.cancelled || closing) return;
  if (program === 'CUSTOM') return readEvent(turn,{text:chunk});
  turn.buffer += chunk;
  let start = 0;
  while (start < turn.buffer.length) {
    let end = turn.buffer.indexOf('\n',start);
    if (end < 0 && !last) break;
    if (end < 0) end = turn.buffer.length;
    const line = turn.buffer.slice(start,end).trim();
    start = end+1;
    if (!line.startsWith('{')) {
      if (line && config.verifyPlainHistory) turn.unknownHistory=true;
      continue;
    }
    readEvent(turn,JSON.parse(line));
  }
  turn.buffer = turn.buffer.slice(start);
  check(turn.buffer.length <= 4 * 1024 * 1024);
}

// 子进程单独成组。终止时同时处理 CLI 的辅助进程；无权限操作进程组时只停止自己派生的进程。
function stop(turn) {
  if (!turn || turn.stopping) return;
  turn.stopping = true;
  if (!turn.child) return finish(turn,1);
  function kill(signal) {
    // 后代持有管道会推迟 close。若 Node 已收回组长，不能再用它的旧编号发信号。
    if (!turn.child.pid || turn.child.exitCode!=null || turn.child.signalCode!=null) return;
    try { process.kill(-turn.child.pid,signal); }
    catch { try { turn.child.kill(signal); } catch {} }
  }
  kill('SIGTERM');
  turn.timer = setTimeout(() => {
    kill('SIGKILL');
    turn.child.stdout.destroy();
    turn.child.stdin.destroy();
  },1500);
}

function secrets(turn) {
  return [config.apiKey,turn.token,turn.secret,turn.device?.secret].filter(Boolean);
}

function cleanup(turn) {
  if (turn.device) douyaToolHost.close(turn.device);
  if(turn.access) for(const done of turn.access.values()) done(null);
  if (turn.server) {
    turn.server.close();
    turn.server.closeAllConnections();
  }
  if (!turn.temp) return;
  try { fs.rmSync(turn.temp,{recursive:true,force:true}); }
  catch { turn.failed = true; }
}

function finish(turn,code) {
  if (active !== turn) return;
  cleanup(turn);
  clearTimeout(turn.timer);
  active = undefined;
  if (closing) return;
  // 尚未授权的输入不能随下次 --resume 被厂商 CLI 合并进新问题。
  if (!turn.cancelled) {
    try { consume(turn,'',true); } catch { turn.failed = true; }
  }
  endCommands(turn,turn.cancelled || turn.failed || turn.modelStopped || code!==0);
  const incomplete = turn.failed || turn.modelStopped || turn.pendingModel || code !== 0 || !turn.answer.trim();
  if (turn.workspaceAuth && !turn.cancelled) return send({type:'error',reason:'workspaceAuth'});
  // Gemini 在信任提示前还未交付用户问题，不能因此丢弃已核验的原生恢复标识。
  const trust = program === 'GEMINI' && code === 55 && !turn.failed && !turn.answer && !turn.id && !trustedFolder;
  if (config.managed && (!turn.authorized || turn.pendingModel) &&
      (turn.denied || turn.cancelled || turn.reasoningError || incomplete && !trust)) sessionId=undefined;
  if (turn.cancelled) return send({type:'done',reason:'cancelled'});
  if (trust) {
    const folder = workspaceIdentity();
    if (folder && folder.id === turn.workspace) trustRequest = {id:folder.id,text:turn.text};
    return send({type:'error',reason:trustRequest ? 'workspaceTrust' : 'workspaceDenied'});
  }
  if (turn.denied) return send({type:'error',reason:'channel'});
  if (turn.reasoningError) return send({type:'error',reason:turn.reasoningError});
  if (turn.agyVersion) return send({type:'error',reason:'agyVersion'});
  if (code>0 && turn.workspaceProc && !turn.answer && !turn.id && !turn.authorized && limitedWorkspace())
    return send({type:'error',reason:'workspaceProc'});
  if (incomplete && config.managed && turn.localLimit)
    return send(!turn.modelStarted && !turn.toolCompleted
      ? {type:'error',reason:'requestTooLarge'} : {type:'error',reason:'modelIncomplete',cause:'localLimit'});
  if (turn.modelIncomplete) {
    // 旧调用方没有本机线程核对。仅在异常结束时显示原有的断流摘要，不补造官方完成事件。
    if (turn.partialResponse && !turn.answer) showText(turn,turn.partialResponse);
    return send({type:'error',reason:'modelIncomplete',cause:turn.modelIncomplete});
  }
  if ((incomplete || sshKeyOnly) && turn.modelStatus) return send({type:'error',reason:'modelRequest',status:turn.modelStatus});
  if (incomplete && sshKeyOnly) return send({type:'error',reason:'sshModel'});
  if (incomplete) return error(failure);
  if (turn.conversation && turn.authorized && turn.id)
    reasoningThread={id:turn.id,conversation:turn.conversation};
  if (turn.pending) send({type:'text',text:turn.pending});
  if (turn.id && turn.id !== sessionId) {
    sessionId = turn.id;
    send({type:'session',id:sessionId});
  }
  if (!sessionId || program === 'CUSTOM' || config.managed) {
    const answer = secrets(turn).reduce((text,s)=>text.split(s).join('[已隐藏]'),turn.answer);
    history.push({role:'user',text:turn.text},{role:'assistant',text:answer});
    trimHistory();
  } else history = [];
  const done={type:'done'};
  if (config.verifyPlainHistory) {
    const plain=turn.historyComplete && turn.modelRequests===1 && !turn.unknownHistory &&
      !secrets(turn).some(secret=>turn.answer.includes(secret));
    done.historyKind=turn.toolHistory || turn.toolCompleted?'tool':plain?'text':'unknown';
  }
  send(done);
}

// 部分 SDK 会将非标准鉴权头跟随 307 转给其他服务。只允许本轮 CLI 请求固定推理路径，
// 由桥补充真实密钥并流式转发。永不跟随重定向，也不转交 Cookie、Location 或诊断正文。
function forward(turn,req,res) {
  const {model,baseUrl,noAuth,apiKey} = config;
  const provider = apiOnly ? (program==='GEMINI'?'google':'anthropic') : config.provider;
  const google = provider === 'google', anthropic = provider === 'anthropic';
  const header = google ? 'x-goog-api-key' : anthropic ? 'x-api-key' : 'authorization';
  const prefix = google || anthropic ? '' : 'Bearer ';
  const fail = () => {
    if (res.destroyed || res.writableEnded) return;
    req.resume();
    if (res.headersSent) return res.destroy();
    res.writeHead(400,{'content-type':'application/json'}).end('{"error":{"message":"Channel unavailable"}}');
  };
  if (active !== turn || turn.stopping || req.method !== 'POST' || req.headers[header] !== prefix+turn.token) return fail();
  if (google && !validGatewayModel(model)) return fail();
  const googleId = /^(models|tunedModels)\//.test(model) ? model : 'models/'+model;
  const endpoint = google ? sdkRoot(baseUrl,'/v1beta')+'/v1beta/'+googleId+':streamGenerateContent'
    : anthropic ? sdkRoot(baseUrl,'/v1')+'/v1/messages' : baseUrl.replace(/\/+$/,'')+'/chat/completions';
  const target = new URL(endpoint);
  if (google) target.search = '?alt=sse';
  if (anthropic && req.url.endsWith('?beta=true')) target.search = '?beta=true';
  if (req.url !== target.pathname+target.search) return fail();
  const headers = {'content-type':'application/json',accept:'text/event-stream'};
  if (!noAuth) headers[header] = prefix+apiKey;
  if (anthropic) {
    headers['anthropic-version'] = req.headers['anthropic-version'] || '2023-06-01';
    if (req.headers['anthropic-beta']) headers['anthropic-beta'] = req.headers['anthropic-beta'];
  }
  if (req.headers['content-length']) headers['content-length'] = req.headers['content-length'];
  const client = target.protocol === 'https:' ? https : http;
  const outbound = client.request(target,{method:'POST',headers,agent:false},response=>{
    if (response.statusCode !== 200) {
      response.destroy();
      return fail();
    }
    res.writeHead(200,{'content-type':response.headers['content-type'] || 'text/event-stream'});
    response.on('error',()=>res.destroy()).pipe(res);
  });
  outbound.setTimeout(180000,()=>outbound.destroy());
  outbound.on('error',fail);
  req.on('error',()=>outbound.destroy());
  res.on('close',()=>outbound.destroy());
  req.pipe(outbound);
}

// 仅内置桥可使用本机宿主的标准管道。CLI 子进程不能指定渠道、改写目标地址或取得保存的 Key。
function authorize(turn) {
  if (sshKeyOnly) {
    if (active!==turn || turn.stopping || turn.cancelled || turn.modelStopped) return null;
    const channel=douyaSshChannel.read(program);
    if (!channel || channel.revision!==sshRevision || channel.model!==config.model) return null;
    turn.authorized=true;
    turn.secret=channel.apiKey;
    return {...channel,sshKeyOnly:true};
  }
  return new Promise(resolve=>{
    if(active!==turn || turn.stopping || turn.access.size>=16)return resolve(null);
    const request=randomUUID();
    const timer=setTimeout(()=>turn.access.get(request)?.(null),12000);
    turn.access.set(request,route=>{
      clearTimeout(timer);
      turn.access.delete(request);
      if(route) {
        turn.authorized=true;
        turn.hosted=route.core===1||route.provider==='plan'||route.provider==='deepseek-login';
      }
      if(route?.apiKey)turn.secret=route.apiKey;
      resolve(route);
    });
    send({type:'channel',request,...(turn.pendingModel?{pendingModel:true}:{})});
  });
}

function prompt(text,approve,tools,reasoningEffort) {
  if (sshKeyOnly) {
    check(approve===undefined && tools===undefined && reasoningEffort===undefined);
    if (douyaSshChannel.read(program)?.revision!==sshRevision)
      return send({type:'error',reason:'sshChannel'});
  }
  if (program==='CUSTOM') check(!tools?.length);
  if(reasoningEffort!==undefined)
    check(config.managed && program==='CODEX' && managedGateway.acceptsEffort(config.model,reasoningEffort));
  const pending = trustRequest;
  trustRequest = undefined;
  const workspace = program === 'GEMINI' ? workspaceIdentity()?.id : undefined;
  if (trustedFolder && trustedFolder !== workspace) trustedFolder = undefined;
  if (approve !== undefined) {
    check(approve === true && pending && pending.text === text && pending.id === workspace);
    trustedFolder = workspace;
  }
  check(typeof text === 'string' && text.trim() && text.length <= 65536 && !text.includes('\0'));
  const request = invocation(text);
  const turn = active = {text,workspace,id:request.id,buffer:'',answer:'',pending:''};
  // 本机授权只签发临时票据，待最终请求体校验通过后再提交通知。
  if (config.waitForModelStart) turn.pendingModel=true;
  if (config.managed && program==='CODEX') {
    turn.reasoningEffort=reasoningEffort;
    // Codex 在请求模型前就把输入写入自己的线程。只有通过本地思考校验才可保留该线程。
    // 即使界面未提供强度选项，CLI 仍可按自己的设置请求思考。
    turn.conversation={};
    if (reasoningThread && sessionId===reasoningThread.id) turn.previous=reasoningThread;
    reasoningThread=undefined;
  }
  if (tools?.length && typeof douyaToolHost !== 'undefined' && (program!=='ANTIGRAVITY'||config.managed)) {
    turn.device = douyaToolHost.create(program,tools,frame=>{
      if (frame.type==='tool' && frame.status==='completed') turn.toolCompleted=true;
      send(frame);
    },()=>active===turn && !turn.stopping && !turn.cancelled && !turn.modelStopped,()=>!turn.pendingModel);
  }
  const proxy = config.managed || (config.baseUrl && (apiOnly || program === 'PI' || program === 'OPENCODE'));
  if (!proxy && !turn.device) return launch(turn,request);
  turn.token = randomUUID();
  turn.access = new Map();
  const server = turn.server = http.createServer({maxHeaderSize:32768},(req,res)=>{
    if (req.url==='/tools' && turn.device) return void douyaToolHost.handle(turn.device,req,res);
    if (!proxy) { res.writeHead(404); return res.end(); }
    if (config.managed) {
      managedGateway.handle({req,res,token:turn.token,model:config.model,antigravity:turn.agy?.tools,authorize:()=>authorize(turn),
        conversation:turn.conversation,reasoningEffort:turn.reasoningEffort,
        codex:codexPreview(turn,request.input),
        claudeTools:program==='CLAUDE'?(turn.device?.names??[]):undefined,
        onReasoningUnavailable:reason=>{turn.reasoningError=reason;},
        onModelStart:()=>{
          if (config.verifyPlainHistory) turn.modelRequests=(turn.modelRequests??0)+1;
          turn.modelStarted=true;
          if (!turn.pendingModel) return;
          turn.pendingModel=false;
          if (!sshKeyOnly) send({type:'modelStarted'});
        },
        onModelIncomplete:(cause,partial)=>{
          if (turn.modelStopped) return;
          // 断流或已拒绝时不允许 CLI 以非流式回退、自动续写或再次执行工具。
          turn.modelIncomplete=cause;
          if(program==='CODEX' && !config.verifyPlainHistory && partial) turn.partialResponse=partial;
          turn.modelStopped=true;
        },
        onModelStatus:(status,origin)=>{
          if (turn.modelStopped) return;
          if (status===413 && origin==='local') turn.localLimit=true;
          turn.modelStatus=status===200?0:status;
          // 账号请求失败后由用户决定是否重试。Claude 可能在首次失败后自行切换成非流式请求。
          if (turn.modelStatus && (turn.hosted || program==='CLAUDE' || turn.toolCompleted ||
              [401,402,403,413].includes(status))) turn.modelStopped=true;
        },
        live:()=>active===turn && !turn.stopping && !turn.reasoningError && !turn.modelStopped,
        onDenied:()=>{
          if (turn.modelStopped) return;
          turn.denied=true;
          turn.modelStopped=true;
        }});
    } else {
      try { forward(turn,req,res); } catch { res.destroy(); }
    }
  });
  server.maxConnections=24;
  server.headersTimeout=10000;
  server.requestTimeout=30000;
  server.once('error',()=>{ if (turn.child) stop(turn); else finish(turn,1); });
  server.listen(0,'127.0.0.1',()=>{
    if (active !== turn) return server.close();
    turn.origin = 'http://127.0.0.1:'+server.address().port;
    launch(turn,request);
  });
}

// 只在本机工作区可读但没有进程目录时检查一种已复现的 CLI 启动错误。
// 远端桥不含本机网关。正常会话继续忽略标准错误，诊断绝不进入历史或日志。
function limitedWorkspace() {
  if (program!=='CLAUDE' || typeof managedGateway==='undefined' || process.platform!=='linux') return false;
  try {
    if (process.cwd()!=='/workspaces' || fs.lstatSync('/proc/self',{throwIfNoEntry:false})) return false;
    const fd=fs.openSync('/workspaces',fs.constants.O_RDONLY|fs.constants.O_DIRECTORY|fs.constants.O_NOFOLLOW);
    try {
      const here=fs.statSync('.',{bigint:true}), opened=fs.fstatSync(fd,{bigint:true});
      if (here.dev!==opened.dev || here.ino!==opened.ino) return false;
      try { fs.readlinkSync('/proc/self/fd/'+fd); }
      catch (e) { return e.code==='ENOENT'; }
    } finally { fs.closeSync(fd); }
  } catch {}
  return false;
}

function checkWorkspaceError(stream,turn) {
  const expected=Buffer.from('Error: Can\'t access working directory /workspaces: Path "/workspaces" does not exist\n');
  // 只保留匹配位置，不拼接或保存任何子进程输出。其他报错及附加内容一律不判为该问题。
  let at=0;
  stream.on('error',()=>{ at=-1; });
  stream.on('data',bytes=>{
    if (at<0) return;
    for (const byte of bytes) if (byte!==expected[at++]) { at=-1; break; }
  });
  stream.on('end',()=>{ turn.workspaceProc=at===expected.length || at===expected.length-1; });
}

function launch(turn,{args,input}) {
  let child;
  try {
    if (program==='GEMINI' && !sshKeyOnly && !geminiWorkspaceSafe()) {
      turn.workspaceAuth=true;
      return finish(turn,1);
    }
    // 自行安装的程序固定原路径，受管程序每轮启动前重新解析已核验版本。
    if (managedBinary) binary = resolveBinary(config.managed);
    if (config.managed && program === 'CODEX') {
      // 每轮网关都使用随机端口，端口只对本次 exec 有效。凭据通过临时环境变量传递。
      // 此参数只覆盖当前 exec。下一条消息恢复 CLI 原有默认，不写用户配置文件。
      if (turn.reasoningEffort) args.splice(1,0,'-c','model_reasoning_effort='+JSON.stringify(turn.reasoningEffort));
      const endpoint = JSON.stringify(turn.origin+'/v1');
      args.splice(1,0,'-c','model_provider="douya"','-c',
        'model_providers.douya={name="Douya",wire_api="responses",env_key="DOUYA_GATEWAY_KEY",base_url='+endpoint+'}');
    }
    if (sshKeyOnly && douyaSshChannel.read(program)?.revision!==sshRevision) {
      turn.denied=true;
      return finish(turn,1);
    }
    const env=environment(config,turn);
    if (sshKeyOnly && program==='GEMINI') {
      // SSH 的实际工作区是刚创建的空目录。沿用本机认证冲突检查，不读取 SSH 用户项目配置。
      if (!geminiWorkspaceSafe(turn.cwd)) {
        turn.workspaceAuth=true;
        return finish(turn,1);
      }
      args.push('--policy',turn.sshPolicy);
    }
    if (turn.device) douyaToolHost.configure(turn,program,args,env);
    if (program==='GEMINI') geminiProfile(turn,env);
    if (turn.agy) {
      const deny=['command(*)','read_file(*)','write_file(*)','read_url(*)','execute_url(*)','download_url(*)'];
      if (!turn.agy.allow.length) deny.push('mcp(*)');
      args.push('--settings',JSON.stringify({modelProvider:'gemini',agentMode:'',
        permissions:{deny,allow:turn.agy.allow}}));
    }
    const inspect=limitedWorkspace();
    const stdio=['pipe','pipe',inspect?'pipe':'ignore'];
    if (config.copy) stdio.push('pipe');
    child = spawn(binary,config.copy?.args??args,{env,cwd:turn.cwd,stdio,detached:true});
    if (inspect) checkWorkspaceError(child.stderr,turn);
  } catch (cause) {
    turn.agyVersion=cause===agyVersionError;
    return finish(turn,1);
  }
  turn.child = child;
  child.once('error',() => { turn.failed = true; });
  child.stdin.on('error',() => {});
  child.stdout.setEncoding('utf8');
  child.stdout.on('error',() => { turn.failed = true; stop(turn); });
  child.stdout.on('data',chunk => {
    try { consume(turn,chunk); } catch { turn.failed = true; stop(turn); }
  });
  child.once('close',code => finish(turn,code));
  if (config.copy) {
    const code = child.stdio[3];
    code.on('error',()=>{ turn.failed=true; stop(turn); });
    code.end(config.copy.payload);
  }
  child.stdin.end(input);
}

function shutdown() {
  if (closing) return;
  closing = true;
  stop(active);
  process.stdin.destroy();
}
function handle(line) {
  if (closing) return;
  try {
    const frame = JSON.parse(line);
    if (!config) {
      check(frame.type === 'init');
      return init(frame);
    }
    if (frame.type==='deviceResult' && typeof douyaToolHost !== 'undefined') {
      douyaToolHost.deliver(active?.device,frame);
      return;
    }
    if (!sshKeyOnly && config.managed && frame.type==='access') {
      active?.access?.get(frame.request)?.(frame.route);
      return;
    }
    if (frame.type === 'cancel') {
      if (active) {
        active.cancelled = true;
        stop(active);
      }
      return;
    }
    check(frame.type === 'prompt' && !active);
    prompt(frame.text,frame.trustWorkspace,frame.deviceTools,frame.reasoningEffort);
  } catch (cause) {
    if (cause===agyVersionError) {
      send({type:'error',reason:'agyVersion'});
      return shutdown();
    }
    if (config) error('无法执行此请求，请检查消息与会话状态');
    else {
      error('找不到可用的命令或配置不兼容，请检查安装和模型设置');
      shutdown();
    }
  }
}

let buffer = '';
process.stdin.setEncoding('utf8');
process.stdin.on('data',chunk => {
  buffer += chunk;
  let pos;
  while ((pos = buffer.indexOf('\n')) >= 0) {
    if (pos > 1024 * 1024) return shutdown();
    handle(buffer.slice(0,pos));
    buffer = buffer.slice(pos+1);
  }
  if (buffer.length > 1024 * 1024) shutdown();
});
process.stdin.on('end',shutdown);
process.stdin.on('error',shutdown);
process.stdout.on('error',shutdown);
process.once('SIGINT',shutdown);
process.once('SIGTERM',shutdown);
process.once('SIGHUP',shutdown);
