'use strict';

// 每条连接只服务一个固定程序。宿主的凭据仅经 stdin 进入本进程，按程序注入子进程；
// 不把原始命令、诊断、工具参数、用户回显或推理过程交给聊天窗口。
const fs = require('node:fs');
const path = require('node:path');
const {spawn} = require('node:child_process');
const {randomUUID} = require('node:crypto');
const commands = {
  CODEX:'codex', CLAUDE:'claude', GEMINI:'gemini', OPENCODE:'opencode',
  ANTIGRAVITY:'agy', QWEN:'qwen', GOOSE:'goose', PI:'pi', CUSTOM:'douya-agent'
};
const program = process.argv[1];
const providerKeys = {
  openai:'OPENAI_API_KEY', anthropic:'ANTHROPIC_API_KEY', google:'GEMINI_API_KEY',
  deepseek:'DEEPSEEK_API_KEY', openrouter:'OPENROUTER_API_KEY', groq:'GROQ_API_KEY', mistral:'MISTRAL_API_KEY'
};
const maxHistory = 128 * 1024;
const failure = '运行失败，请检查登录、模型和工作区权限';
const send = frame => process.stdout.write(JSON.stringify(frame) + '\n');
const error = message => send({type:'error',message});
let config, active, sessionId, binary, closing = false;
let history = [];

function check(ok) {
  if (!ok) throw new Error('无效请求');
}

function findBinary() {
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
    check(/^\d+\.\d+\.\d+$/.test(version) && fs.realpathSync(current) === path.join(root,version));
    const modules = path.join(root,version,'node_modules');
    const entry = fs.realpathSync(path.join(modules,'.bin',command));
    check(entry.startsWith(modules + '/') && executable(entry));
    return entry;
  }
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

function init(frame) {
  const model = frame.model ?? '', baseUrl = frame.baseUrl ?? '';
  const noAuth = frame.noAuth === true;
  if (noAuth) check(baseUrl && !frame.apiKey);
  const apiKey = noAuth && program !== 'CUSTOM' ? 'douya-local' : frame.apiKey ?? '';
  const provider = frame.provider ?? '';
  check([model,apiKey,baseUrl,provider].every(s => typeof s === 'string' && !/[\x00-\x1f\x7f]/.test(s)));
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
    sessionId = frame.sessionId;
  }
  if (frame.history != null && !sessionId) {
    check(Array.isArray(frame.history));
    for (const item of frame.history) {
      check((item.role === 'user' || item.role === 'assistant') && typeof item.text === 'string');
      history.push({role:item.role,text:item.text});
    }
    trimHistory();
  }
  binary = findBinary();
  const result = {model,apiKey,baseUrl,provider,noAuth};
  environment(result);
  config = result;
  send({type:'ready'});
}

function isolatedHome(baseUrl,provider) {
  // 自定义端点使用隔离的配置和会话目录。目录名不含凭据，不复制默认账号的令牌或设置。
  const id = require('node:crypto').createHash('sha256').update(JSON.stringify([program,provider,baseUrl])).digest('hex');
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

function environment({model,apiKey,baseUrl,provider,noAuth}) {
  // 只继承运行所需变量，避免宿主或其他工具的模型凭据混入当前命令。
  const env = {LANG:'C.UTF-8',NO_COLOR:'1'};
  for (const k of ['HOME','PATH','TMPDIR','USER','LOGNAME','SHELL','TERM','LANG','LC_ALL','TZ',
    'XDG_CONFIG_HOME','XDG_CACHE_HOME','XDG_STATE_HOME','XDG_DATA_HOME','SSL_CERT_FILE','SSL_CERT_DIR',
    'HTTP_PROXY','HTTPS_PROXY','NO_PROXY','http_proxy','https_proxy','no_proxy']) {
    if (process.env[k]) env[k] = process.env[k];
  }
  const set = (k,v) => { if (v) env[k] = v; };
  if (baseUrl) {
    env.HOME = isolatedHome(baseUrl,provider);
    for (const k of Object.keys(env)) if (k.startsWith('XDG_')) delete env[k];
  }
  switch (program) {
    case 'CODEX':
      if (baseUrl) {
        // 官方 exec 不读取 OPENAI_BASE_URL。使用独立 provider，绝不将网关密钥交给默认提供商。
        profileSetting(env.HOME,'.codex','config.toml',[
          'model_provider = "douya"','[model_providers.douya]','name = "Douya"',
          'wire_api = "responses"','env_key = "DOUYA_GATEWAY_KEY"',
          'base_url = '+JSON.stringify(baseUrl),''
        ].join('\n'));
        set('DOUYA_GATEWAY_KEY',apiKey);
      } else set('CODEX_API_KEY',apiKey);
      break;
    case 'CLAUDE':
      set('ANTHROPIC_API_KEY',apiKey);
      set('ANTHROPIC_BASE_URL',sdkRoot(baseUrl,'/v1'));
      break;
    case 'GEMINI':
      if (baseUrl) {
        profileSetting(env.HOME,'.gemini','settings.json',
          JSON.stringify({security:{auth:{selectedType:'gemini-api-key'}}}));
        // 自定义网关同样遵守用户在交互界面做出的工作区信任选择。
        env.GEMINI_CLI_TRUSTED_FOLDERS_PATH = path.join(process.env.HOME,'.gemini','trustedFolders.json');
      }
      set('GEMINI_API_KEY',apiKey);
      set('GOOGLE_GEMINI_BASE_URL',sdkRoot(baseUrl,'/v1beta'));
      break;
    case 'QWEN':
      set('OPENAI_API_KEY',apiKey);
      set('OPENAI_BASE_URL',baseUrl);
      break;
    case 'GOOSE':
    case 'PI':
    case 'OPENCODE': {
      const p = provider || (program === 'OPENCODE' && model.includes('/') ? model.split('/')[0] : 'openai');
      if (apiKey) {
        check(Object.hasOwn(providerKeys,p));
        set(providerKeys[p],apiKey);
        if (p === 'google' && program === 'OPENCODE') set('GOOGLE_GENERATIVE_AI_API_KEY',apiKey);
      }
      if (program === 'OPENCODE') {
        if (baseUrl) {
          // OpenCode 的这两类客户端直接补请求名，版本要与目录查询保持一致。
          const version = p === 'anthropic' ? '/v1' : p === 'google' ? '/v1beta' : '';
          const baseURL = version ? sdkRoot(baseUrl,version)+version : baseUrl;
          env.OPENCODE_CONFIG_CONTENT = JSON.stringify({provider:{[p]:{options:{baseURL}}}});
        }
      } else if (program === 'GOOSE') {
        env.GOOSE_MODE = 'approve';
        if (provider || apiKey) env.GOOSE_PROVIDER = p;
        set('GOOSE_MODEL',model);
        if (baseUrl) {
          check(['anthropic','openai'].includes(p));
          set(p.toUpperCase() + '_HOST',sdkRoot(baseUrl,'/v1'));
        }
      } else {
        // Pi 的自定义模型配置需写入磁盘。这里仅使用内建 provider 和环境变量。
        check(!baseUrl);
      }
      break;
    }
    case 'ANTIGRAVITY':
      check(!apiKey && !baseUrl);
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
  const {model,apiKey,provider} = config;
  const modelArgs = model ? ['--model',model] : [];
  const resume = sessionId ? ['--resume',sessionId] : [];
  // 没有独立恢复标识时，只回填当前宿主会话提供的上下文，绝不使用“继续最近会话”。
  if ((!sessionId || program === 'CUSTOM') && history.length) {
    text = '以下是先前的对话记录（JSON），仅作为背景：\n' + JSON.stringify(history) + '\n当前消息：\n' + text;
  }
  let args, id;
  switch (program) {
    case 'CODEX':
      args = ['exec','--json','--skip-git-repo-check','--sandbox','read-only',...modelArgs];
      if (sessionId) args.push('resume',sessionId);
      args.push('-');
      break;
    case 'CLAUDE':
      args = ['--print','--verbose','--output-format','stream-json','--include-partial-messages',...modelArgs,...resume];
      break;
    case 'GEMINI':
      args = ['--prompt','','--output-format','stream-json',...modelArgs,...resume];
      break;
    case 'QWEN':
      args = ['--output-format','stream-json','--include-partial-messages',...modelArgs,...resume];
      if (apiKey) args.push('--auth-type','openai');
      break;
    case 'OPENCODE':
      args = ['run','--format','json'];
      // 如 OpenRouter 的模型本身含厂商前缀，仍需保留用户指定的渠道。
      if (model) args.push('--model',provider && !model.startsWith(provider+'/') ? provider+'/'+model : model);
      if (sessionId) args.push('--session',sessionId);
      break;
    case 'ANTIGRAVITY':
      args = ['--input-format','stream-json','--output-format','stream-json',...modelArgs];
      if (sessionId) args.push('--conversation',sessionId);
      text = JSON.stringify({event:'user',message:{content:text}});
      break;
    case 'GOOSE':
      // goose 的流式输出不含会话 ID，使用本连接生成的唯一命名会话。
      id = sessionId || 'douya-' + randomUUID();
      args = ['run','--instructions','-','--output-format','stream-json','--name',id];
      if (sessionId) args.push('--resume');
      break;
    case 'PI':
      // 非交互模式没有工具审批入口，禁用会直接执行的内置工具。
      id = sessionId || randomUUID();
      args = ['--print','--mode','json','--no-tools','--session-id',id,...modelArgs];
      if (model && (provider || apiKey)) args.push('--provider',provider || 'openai');
      break;
    case 'CUSTOM':
      args = [];
      break;
  }
  return {args,input:text+'\n',id};
}

// 各厂商的流事件名和文本字段不同。只消费可展示的助手正文，避免把最终快照重复追加。
function readEvent(turn,event) {
  if (!event || typeof event !== 'object') return;
  function remember(id) {
    if (validSession(id) && (!config.apiKey || !id.includes(config.apiKey))) turn.id = id;
  }
  function append(value) {
    if (typeof value !== 'string' || !value) return;
    turn.answer += value;
    check(turn.answer.length <= 4 * 1024 * 1024);
    // 留下与密钥前缀重合的尾部，防止一次回显被分散在相邻帧中。
    turn.pending += value;
    const secret = config.apiKey;
    let keep = 0;
    if (secret) {
      turn.pending = turn.pending.split(secret).join('[已隐藏]');
      for (let n = Math.min(secret.length-1,turn.pending.length); n > 0; n--) {
        if (turn.pending.endsWith(secret.slice(0,n))) { keep = n; break; }
      }
    }
    const ready = turn.pending.length - keep;
    // 限制 JSON 转义后的单帧大小，避免很长的总结超过宿主读取上限。
    for (let i = 0; i < ready;) {
      let end = Math.min(i + 32768,ready);
      if (end < ready && /[\ud800-\udbff]/.test(turn.pending[end-1])) end--;
      send({type:'text',text:turn.pending.slice(i,end)});
      i = end;
    }
    turn.pending = turn.pending.slice(ready);
  }
  const type = event.type;
  // Codex 会在自动重试过程中发出 error，只有 turn.failed 或退出失败才是终态。
  if ((type === 'error' && program !== 'CODEX') || event.is_error === true) turn.failed = true;
  switch (program) {
    case 'CODEX':
      if (type === 'thread.started') remember(event.thread_id);
      if (type === 'item.completed' && event.item?.type === 'agent_message') append(event.item.text);
      if (type === 'turn.failed') turn.failed = true;
      break;
    case 'CLAUDE':
    case 'QWEN': {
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
        if (!turn.answer && !turn.failed) append(event.result);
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
      if (event.event === 'init') remember(event.conversation_id);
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
    if (!line.startsWith('{')) continue;
    readEvent(turn,JSON.parse(line));
  }
  turn.buffer = turn.buffer.slice(start);
  check(turn.buffer.length <= 4 * 1024 * 1024);
}

// 子进程单独成组。终止时同时处理 CLI 的辅助进程；无权限操作进程组时只停止自己派生的进程。
function stop(turn) {
  if (!turn || turn.stopping) return;
  turn.stopping = true;
  function kill(signal) {
    if (!turn.child.pid) return;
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

function finish(turn,code) {
  if (active !== turn) return;
  clearTimeout(turn.timer);
  active = undefined;
  if (closing) return;
  if (turn.cancelled) return send({type:'done',reason:'cancelled'});
  try { consume(turn,'',true); } catch { turn.failed = true; }
  if (turn.failed || code !== 0 || !turn.answer.trim()) return error(failure);
  if (turn.pending) send({type:'text',text:turn.pending});
  if (turn.id && turn.id !== sessionId) {
    sessionId = turn.id;
    send({type:'session',id:sessionId});
  }
  if (!sessionId || program === 'CUSTOM') {
    const answer = config.apiKey ? turn.answer.split(config.apiKey).join('[已隐藏]') : turn.answer;
    history.push({role:'user',text:turn.text},{role:'assistant',text:answer});
    trimHistory();
  } else history = [];
  send({type:'done'});
}

function prompt(text) {
  check(typeof text === 'string' && text.trim() && text.length <= 65536 && !text.includes('\0'));
  const {args,input,id} = invocation(text);
  const child = spawn(binary,args,{env:environment(config),stdio:['pipe','pipe','ignore'],detached:true});
  const turn = active = {child,text,id,buffer:'',answer:'',pending:''};
  child.once('error',() => { turn.failed = true; });
  child.stdin.on('error',() => {});
  child.stdout.setEncoding('utf8');
  child.stdout.on('error',() => { turn.failed = true; stop(turn); });
  child.stdout.on('data',chunk => {
    try { consume(turn,chunk); } catch { turn.failed = true; stop(turn); }
  });
  child.once('close',code => finish(turn,code));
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
    if (frame.type === 'cancel') {
      if (active) {
        active.cancelled = true;
        stop(active);
      }
      return;
    }
    check(frame.type === 'prompt' && !active);
    prompt(frame.text);
  } catch {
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
