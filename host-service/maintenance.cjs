'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 手机只提出固定产品的安装意向，授权和提交都由电脑端决定。绝不修改系统中的安装。
const fs = require('node:fs');
const path = require('node:path');
const subprocess = require('node:child_process');
const {standardUser,privateDir} = require('./identity.cjs');
const {check,error,envelope,isUuid,randomUUID} = require('./protocol.cjs');

const programs = new Map([
  ['CODEX',{name:'@openai/codex',command:'codex',entries:['bin/codex.js']}],
  ['CLAUDE',{name:'@anthropic-ai/claude-code',command:'claude',entries:['bin/claude.exe','cli.js']}],
  ['PI',{name:'@earendil-works/pi-coding-agent',command:'pi',entries:['dist/bundle/cli.js','dist/cli.js']}],
]);
const registry = 'https://registry.npmjs.org/';
const windows = process.platform === 'win32';
const platform = process.platform+'-'+process.arch;
const supported = ['darwin','linux','win32'].includes(process.platform) && ['arm64','x64'].includes(process.arch);
const maintainedAgents = Object.freeze(supported ? [...programs.keys()] : []);
const validVersion = v => typeof v === 'string' && /^(?:0|[1-9]\d{0,5})(?:\.(?:0|[1-9]\d{0,5})){2}$/.test(v);
const pendingMs = 5*60_000;
const running = state => ['installing','verifying','activating'].includes(state);
const active = state => state === 'pending' || running(state);
const validId = s => typeof s === 'string' && /^[\w.-]{1,128}$/.test(s);
function compare(a,b) {
  const left=a.split('.').map(Number), right=b.split('.').map(Number);
  return left[0]-right[0] || left[1]-right[1] || left[2]-right[2];
}

function directory(dir,create=false) {
  if (create) {
    try { fs.mkdirSync(dir,{mode:0o700}); }
    catch(e) { if (e.code !== 'EEXIST') throw e; }
  }
  const st=fs.lstatSync(dir,{throwIfNoEntry:false});
  if (!st && !create) return false;
  check(st?.isDirectory() && (windows || (st.uid===process.getuid() && !(st.mode&0o077))),'unavailable');
  return true;
}
function fileIn(dir,name,limit=Infinity) {
  const file=path.join(dir,name);
  const st=fs.lstatSync(file);
  check(st.isFile() && st.size>0 && st.size<=limit && st.nlink===1 &&
    path.relative(file,fs.realpathSync.native(file))==='', 'unavailable');
  return file;
}
const jsonIn = (dir,name,limit=262144) => JSON.parse(fs.readFileSync(fileIn(dir,name,limit),'utf8'));

// 禁止执行 npm 生成的 .cmd 或通用脚本。只取固定包名和当前系统允许的官方入口。
function binary(dir,agentId,version) {
  const program=programs.get(agentId);
  const base=path.join(dir,'node_modules',program.name);
  const meta=jsonIn(base,'package.json');
  const entry=typeof meta.bin==='string'?meta.bin:meta.bin?.[program.command];
  check(meta.name===program.name && meta.version===version && typeof entry==='string','unavailable');
  const target=entry.replace(/^\.\//,'');
  check(program.entries.includes(target),'unavailable');
  if (agentId==='CLAUDE' && target==='bin/claude.exe') {
    // 新版 npm 包默认通过 postinstall 复制可执行文件。保持脚本禁用，直接核验平台包。
    const prefix=program.name+'-'+platform;
    const choices=[prefix];
    if (process.platform==='linux') choices.push(prefix+'-musl');
    const available=choices.filter(name=>fs.existsSync(path.join(dir,'node_modules',name)));
    check(available.length===1,'unavailable');
    const folder=path.join(dir,'node_modules',available[0]);
    const native=jsonIn(folder,'package.json');
    check(native.name===available[0] && native.version===version,'unavailable');
    const file=fileIn(folder,windows?'claude.exe':'claude');
    fs.accessSync(file,fs.constants.X_OK);
    return {file,args:[],version};
  }
  if (agentId==='CODEX') {
    const folder=path.join(dir,'node_modules',program.name+'-'+platform);
    const native=jsonIn(folder,'package.json');
    check(native.name===program.name && native.version===version+'-'+platform,'unavailable');
    const cpu=process.arch==='arm64'?'aarch64':'x86_64';
    const os={darwin:'apple-darwin',win32:'pc-windows-msvc',linux:'unknown-linux-musl'}[process.platform];
    const file=fileIn(folder,'vendor/'+cpu+'-'+os+'/bin/'+(windows?'codex.exe':'codex'));
    fs.accessSync(file,fs.constants.X_OK);
  }
  return {file:process.execPath,args:[fileIn(base,target)],version};
}

function current(root,agentId) {
  try {
    check(typeof root==='string' && path.isAbsolute(root),'unavailable');
    if (!directory(root)) return null;
    const install=path.join(fs.realpathSync.native(root),'managed-cli');
    const dir=path.join(install,agentId);
    if (!directory(install) || !directory(dir)) return null;
    if (!fs.lstatSync(path.join(dir,'active.json'),{throwIfNoEntry:false})) {
      // 曾有发布目录但指针丢失时，不能悄悄退回系统 CLI 和另一份配置。
      check(!fs.readdirSync(dir).some(isUuid),'unavailable');
      return null;
    }
    const saved=jsonIn(dir,'active.json',1024);
    check(saved.agentId===agentId && isUuid(saved.generation) && validVersion(saved.version),'unavailable');
    const release=path.join(dir,saved.generation);
    check(directory(release),'unavailable');
    return {generation:saved.generation,bin:binary(release,agentId,saved.version)};
  } catch { throw error('unavailable'); }
}

// 返回值只在电脑内部使用。每个适配器启动时捕获一次，切换后原版本仍可执行。
function managedBin(root,agentId) {
  return programs.has(agentId) ? current(root,agentId)?.bin ?? null : null;
}

// 只返回私有版本号。指针或已安装的入口异常时不提供覆盖或重装选项。
function managedStatus(root,agentId) {
  try {
    if (maintainedAgents.includes(agentId)) return {
      maintainable:true,managedVersion:managedBin(root,agentId)?.version || '',
    };
  } catch { /* 不向手机暴露安装路径和本机错误。 */ }
  return {maintainable:false,managedVersion:''};
}

function writer(install) {
  const {DatabaseSync} = require('node:sqlite');
  const file=path.join(install,'writer.db');
  try { fs.closeSync(fs.openSync(file,'wx',0o600)); }
  catch(e) { if (e.code!=='EEXIST') throw e; }
  const st=fs.lstatSync(file);
  check(st.isFile() && st.nlink===1 && (windows || (st.uid===process.getuid() && !(st.mode&0o077))),'unavailable');
  // 初次安装在配对和会话管理之前也可以执行。跨服务进程只允许一个发布者，进程退出后自动解锁。
  const db=new DatabaseSync(file);
  try { db.exec('PRAGMA trusted_schema=OFF; BEGIN EXCLUSIVE;'); }
  catch { db.close(); throw error('busy'); }
  return db;
}

function isolatedEnvironment(tmp) {
  const env={HOME:tmp, USERPROFILE:tmp, TMPDIR:tmp, TEMP:tmp, TMP:tmp, LANG:'C',
    NO_COLOR:'1', TERM:'dumb', DISABLE_AUTOUPDATER:'1', DISABLE_TELEMETRY:'1',
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC:'1', PI_OFFLINE:'1', NPM_CONFIG_UPDATE_NOTIFIER:'false'};
  const dirs=[path.dirname(process.execPath)];
  if (windows) {
    const win=process.env.SystemRoot;
    check(win && path.isAbsolute(win),'unsupported');
    env.SystemRoot=env.WINDIR=win;
    dirs.push(path.join(win,'System32'),win);
  } else dirs.push('/usr/bin','/bin');
  env.PATH=dirs.join(path.delimiter);
  for (const key of ['APPDATA','LOCALAPPDATA','XDG_CONFIG_HOME','XDG_DATA_HOME','XDG_CACHE_HOME',
    'XDG_STATE_HOME','CODEX_HOME','CLAUDE_CONFIG_DIR','PI_CODING_AGENT_DIR','NPM_CONFIG_CACHE']) {
    env[key]=path.join(tmp,key);
    fs.mkdirSync(env[key],{mode:0o700});
  }
  for (const key of ['NPM_CONFIG_USERCONFIG','NPM_CONFIG_GLOBALCONFIG']) {
    env[key]=path.join(tmp,key);
    fs.writeFileSync(env[key],'',{mode:0o600,flag:'wx'});
  }
  return env;
}

function npmCli() {
  // 不按 PATH 搜索 npm，不执行 shell / 批处理启动器，避免运行项目提供的同名命令。
  const bin=path.dirname(process.execPath);
  const candidates=windows ? ['node_modules/npm/bin/npm-cli.js'] :
    ['npm','../lib/node_modules/npm/bin/npm-cli.js','../share/nodejs/npm/bin/npm-cli.js'];
  for (const relative of candidates) {
    try {
      const file=fs.realpathSync.native(path.join(bin,relative));
      if (file.endsWith(path.sep+path.join('npm','bin','npm-cli.js')) && fs.statSync(file).isFile()) return file;
    } catch { /* 不回显本机路径。 */ }
  }
  throw error('npm_missing');
}

function runCommand({phase,file,args,cwd,env,signal}) {
  const verify=phase==='verify';
  signal.throwIfAborted();
  const argv=verify?args:[npmCli(),...args];
  return new Promise((resolve,reject)=>{
    const child=subprocess.spawn(verify?file:process.execPath,argv,{
      cwd,env,shell:false,windowsHide:true,detached:!windows,stdio:['ignore',verify?'pipe':'ignore','ignore'],
    });
    let output='', invalid=false, terminated=false, drain;
    const stop=()=>{
      if (terminated || !child.pid || child.exitCode!==null || child.signalCode!==null) return;
      terminated=true;
      // 只回收本次创建的进程树，不使用按名称查杀或全局清理。
      if (windows) {
        const killer=path.join(env.SystemRoot,'System32','taskkill.exe');
        const task=subprocess.spawn(killer,['/PID',String(child.pid),'/T','/F'],{
          cwd,env,shell:false,windowsHide:true,stdio:'ignore',timeout:3000,
        });
        const fallback=()=>{ if (child.exitCode===null && child.signalCode===null) child.kill('SIGKILL'); };
        task.once('error',fallback);
        task.once('exit',fallback);
      } else {
        try { process.kill(-child.pid,'SIGKILL'); } catch { child.kill('SIGKILL'); }
      }
    };
    signal.addEventListener('abort',stop,{once:true});
    child.stdout?.setEncoding('utf8').on('data',chunk=>{
      if (output.length+chunk.length>512) { invalid=true; stop(); }
      else output+=chunk;
    }).on('error',()=>{ invalid=true; stop(); });
    child.once('error',()=>{invalid=true;});
    child.once('exit',()=>{
      if (child.stdout) drain=setTimeout(()=>{invalid=true;child.stdout.destroy();},1000).unref();
    });
    child.once('close',code=>{
      clearTimeout(drain);
      signal.removeEventListener('abort',stop);
      if (code===0 && !invalid && !signal.aborted) resolve(output);
      else reject(error('unavailable'));
    });
  });
}

function npmFlags(project) {
  return ['--prefix',project,'--registry='+registry,'--strict-ssl','--global=false','--ignore-scripts',
    '--no-audit','--no-fund','--no-progress','--bin-links=false','--include=optional','--omit=dev',
    '--workspaces=false','--fetch-retries=1','--fetch-timeout=45000',
    '--allow-git=none','--allow-remote=none','--allow-directory=none','--allow-file=none'];
}

// 先解析临时清单，再按同一份锁文件安装。逐项限制仓库和完整性，不能只校验顶层包名。
function plannedVersion(project,name) {
  const lock=jsonIn(project,'package-lock.json',2*1024*1024);
  const packages=lock.packages;
  check(lock.lockfileVersion===3 && packages && Object.keys(packages).length<=1024,'unavailable');
  for (const [key,pkg] of Object.entries(packages)) {
    if (!key) continue;
    check(/^node_modules\//.test(key) && !key.includes('\\') && !key.split('/').includes('..') &&
      !pkg.link && typeof pkg.resolved==='string' && pkg.resolved.startsWith(registry) &&
      !/[?#\\\p{Cc}]/u.test(pkg.resolved) && pkg.resolved.endsWith('.tgz') &&
      typeof pkg.integrity==='string' && /^sha512-[\da-zA-Z+/]{86}==$/.test(pkg.integrity),'unavailable');
  }
  const main=packages['node_modules/'+name];
  check(validVersion(main?.version) && main.resolved===registry+name+'/-/'+
    path.basename(name)+'-'+main.version+'.tgz','unavailable');
  const minimum=/^>=(\d+\.\d+\.\d+)$/.exec(main.engines?.node)?.[1];
  if (minimum && compare(process.versions.node,minimum)<0) throw error('node_version');
  return main.version;
}

function validReport(agentId,version,output) {
  const text=typeof output==='string' && output.length<=512 && output.trim();
  if (agentId==='CODEX') return text==='codex-cli '+version;
  if (agentId==='CLAUDE') return text===version+' (Claude Code)';
  return text===version || text==='pi '+version;
}

function publish(job,dir,project,scratch,version) {
  const generation=randomUUID();
  const release=path.join(dir,generation);
  const marker=path.join(scratch,'active.json');
  const body=JSON.stringify({agentId:job.agentId,generation,version});
  fs.writeFileSync(marker,body,{flag:'wx',mode:0o600,flush:true});
  fs.renameSync(project,release);
  try {
    binary(release,job.agentId,version);
    // 不先删除旧指针，替换失败时现有版本和在跑的会话仍然有效。
    fs.renameSync(marker,path.join(dir,'active.json'));
  } catch (e) {
    fs.renameSync(release,project);
    throw e;
  }
}


function createMaintenance({root,hostId='',now=Date.now,change=()=>{},authorized=()=>false,
  run=runCommand,timeoutMs=600_000}) {
  check((hostId==='' || isUuid(hostId)) && typeof root==='string' && path.isAbsolute(root));
  check(typeof authorized==='function' && typeof run==='function' && typeof change==='function');
  check(Number.isSafeInteger(timeoutMs) && timeoutMs>0 && timeoutMs<=900_000);
  standardUser();
  root=privateDir(root);
  const jobs=new Map();
  let executing,closed=false;

  function allowed(job) {
    if (!job.deviceId) return true;
    try { return authorized(job.deviceId,job.revision,job.agentId)===true; }
    catch { return false; }
  }
  function view(job,local=true) {
    const {jobId,agentId,action,state,version,previousVersion,createdAt,updatedAt,code}=job;
    const elapsedMs=Math.max(0,(active(state)?now():updatedAt)-(job.startedAt??createdAt));
    return {jobId,agentId,action,state,version,previousVersion,createdAt,updatedAt,elapsedMs,code,
      ...(local?{deviceId:job.deviceId}:{})};
  }
  function notify(job) {
    try { Promise.resolve(change(view(job))).catch(()=>{}); }
    catch { /* 电脑界面退出或显示失败不影响安装结果。 */ }
  }
  function set(job,state,code='') {
    job.state=state;
    job.code=code;
    job.updatedAt=now();
    if (state!=='pending') clearTimeout(job.expiry);
    notify(job);
  }
  function expire(job) {
    if (job.state==='pending' && now()>=job.createdAt+pendingMs) set(job,'expired');
  }
  function get(jobId) {
    const job=jobs.get(jobId);
    check(job,'not_found');
    expire(job);
    return job;
  }
  function checkLive(job) {
    if (closed) job.controller.abort('cancelled');
    else if (!allowed(job)) job.controller.abort('forbidden');
    job.controller.signal.throwIfAborted();
  }
  function unchanged(job) {
    check((current(root,job.agentId)?.generation??'')===job.previous,'stale');
  }

  async function perform(job) {
    const program=programs.get(job.agentId);
    const signal=job.controller.signal;
    const abort=()=>job.controller.abort('timeout');
    const timer=setTimeout(abort,timeoutMs);
    const tick=setInterval(()=>{ if (running(job.state)) notify(job); },5000);
    let db,scratch,verifyTimer,reason='storage';
    try {
      checkLive(job);
      const install=path.join(root,'managed-cli');
      const dir=path.join(install,job.agentId);
      directory(install,true);
      db=writer(install);
      unchanged(job);
      directory(dir,true);
      scratch=fs.mkdtempSync(path.join(dir,'.tmp-'));
      const project=path.join(scratch,'project'), home=path.join(scratch,'home');
      directory(project,true);
      directory(home,true);
      const env=isolatedEnvironment(home);
      fs.writeFileSync(path.join(project,'package.json'),JSON.stringify({
        name:'douya-private',version:'1.0.0',private:true,dependencies:{[program.name]:'latest'},
      }),{flag:'wx',mode:0o600});
      const flags=npmFlags(project);
      reason='registry';
      await run({phase:'resolve',args:['install','--package-lock-only',...flags],env,cwd:project,signal});
      checkLive(job);
      reason='invalid_package';
      const version=plannedVersion(project,program.name);
      if (job.previousVersion && compare(version,job.previousVersion)<0) throw error('downgrade');
      if (version!==job.previousVersion) {
        reason='install_failed';
        await run({phase:'install',args:['ci','--engine-strict',...flags],env,cwd:project,signal});
        checkLive(job);
      }
      set(job,'verifying');
      checkLive(job);
      reason='invalid_package';
      const bin=version===job.previousVersion ? current(root,job.agentId).bin : binary(project,job.agentId,version);
      reason='invalid_version';
      verifyTimer=setTimeout(abort,20_000);
      const output=await run({phase:'verify',file:bin.file,args:[...bin.args,'--version'],env,cwd:home,signal});
      clearTimeout(verifyTimer);
      checkLive(job);
      check(validReport(job.agentId,version,output),'unavailable');
      if (version!==job.previousVersion) set(job,'activating');
      checkLive(job);
      unchanged(job);
      reason='storage';
      if (version!==job.previousVersion) publish(job,dir,project,scratch,version);
      job.version=version;
      set(job,'ready');
    } catch(e) {
      if (running(job.state)) {
        if (signal.aborted) set(job,signal.reason==='timeout'?'failed':'cancelled',signal.reason);
        else {
          const fixed=['npm_missing','node_version','busy','unsupported','stale','downgrade'];
          if (e?.code==='ENOSPC' || e?.code==='EDQUOT') reason='no_space';
          set(job,'failed',fixed.includes(e?.code)?e.code:reason);
        }
      }
    } finally {
      clearTimeout(timer);
      clearTimeout(verifyTimer);
      clearInterval(tick);
      try { db?.close(); } catch { /* 不以清理异常覆盖已提交的结果。 */ }
      if (scratch) await fs.promises.rm(scratch,{recursive:true,force:true,maxRetries:3}).catch(()=>{});
      executing=undefined;
    }
  }

  function propose(agentId,action,owner) {
    check(!closed,'unavailable');
    check(supported && programs.has(agentId),'unsupported');
    check(action==='install' || action==='update');
    for (const job of jobs.values()) {
      expire(job);
      if (job.deviceId!==owner.deviceId) continue;
      if (owner.requestId && job.requestId===owner.requestId) {
        check(job.agentId===agentId && job.action===action && job.revision===owner.revision &&
          job.workspaceId===owner.workspaceId,'conflict');
        return job;
      }
      check(!active(job.state) || job.agentId!==agentId,'busy');
    }
    const previous=current(root,agentId);
    check(Boolean(previous)===(action==='update'),'conflict');
    if (jobs.size>=128) {
      const oldest=[...jobs.values()].find(job=>!active(job.state) && job!==executing);
      check(oldest,'capacity');
      jobs.delete(oldest.jobId);
    }
    const at=now();
    const job={...owner,jobId:randomUUID(),agentId,action,state:'pending',version:'',code:'',
      previous:previous?.generation??'',previousVersion:previous?.bin.version??'',createdAt:at,updatedAt:at};
    jobs.set(job.jobId,job);
    job.expiry=setTimeout(()=>expire(job),pendingMs).unref();
    notify(job);
    return job;
  }
  function approve(jobId) {
    check(!closed,'unavailable');
    const job=get(jobId);
    check(job.state==='pending','conflict');
    check(!executing,'busy');
    if (!allowed(job)) {
      set(job,'cancelled','forbidden');
      throw error('forbidden');
    }
    executing=job;
    job.controller=new AbortController();
    job.startedAt=now();
    job.done=Promise.resolve().then(()=>perform(job));
    set(job,'installing');
    return view(job);
  }
  function stop(job,code='cancelled') {
    if (!active(job.state)) return;
    job.controller?.abort(code);
    set(job,'cancelled',code);
  }
  function deny(jobId) {
    const job=get(jobId);
    check(job.state==='pending','conflict');
    set(job,'denied');
    return view(job);
  }
  async function wait(jobId) {
    const job=get(jobId);
    check(job.state!=='pending','busy');
    await job.done;
    return view(job);
  }


  async function dispatch(deviceId,r,grant,signal) {
    check(!closed,'unavailable');
    check(!signal?.aborted,'cancelled');
    check(hostId && r?.hostId===hostId && isUuid(deviceId),'forbidden');
    check(r.v===1 && validId(r.id) && r.seq===0 && r.taskId==='' && r.sessionId==='' &&
      Object.keys(r).every(k=>['v','id','hostId','agentId','sessionId','taskId','seq','method','params'].includes(k)));
    check(['agents.request','agents.status','agents.cancel'].includes(r.method),'unsupported');
    const proposal=r.method==='agents.request';
    const params=r.params;
    check(params && typeof params==='object' && !Array.isArray(params) && Object.keys(params).length===1 &&
      Object.hasOwn(params,proposal?'action':'jobId'));
    if (!proposal) check(isUuid(params.jobId));
    const {agentId}=r;
    check(programs.has(agentId),'unsupported');
    check(validId(grant?.revision) && validId(grant.workspaceId) && Array.isArray(grant.permissions) &&
      grant.permissions.includes('install') && Array.isArray(grant.agents) && grant.agents.includes(agentId),'forbidden');
    const owner={deviceId,agentId,workspaceId:grant.workspaceId,revision:grant.revision,requestId:r.id};
    check(allowed(owner),'forbidden');
    let job;
    if (proposal) job=propose(agentId,params.action,owner);
    else {
      job=get(params.jobId);
      check(job.agentId===agentId && job.deviceId===deviceId && job.revision===owner.revision &&
        job.workspaceId===owner.workspaceId,'not_found');
      if (r.method==='agents.cancel') stop(job);
    }
    return envelope(r,view(job,false));
  }

  async function revoke(deviceId) {
    check(isUuid(deviceId));
    for (const job of jobs.values()) if (job.deviceId===deviceId) stop(job,'forbidden');
    if (executing?.deviceId===deviceId) await executing.done;
  }
  async function close() {
    closed=true;
    for (const job of jobs.values()) stop(job);
    await executing?.done;
  }
  // 按创建顺序恢复本设备的最近一条，不用更新时间，以免重连时串入另一台设备的结果。
  function latest(deviceId,agentId,grant) {
    check(!closed && hostId && isUuid(deviceId) && grant.permissions.includes('install') &&
      grant.agents.includes(agentId),'forbidden');
    const job=[...jobs.values()].findLast(item=>item.deviceId===deviceId && item.agentId===agentId &&
      item.revision===grant.revision && item.workspaceId===grant.workspaceId);
    if (!job) return null;
    check(allowed(job),'forbidden');
    expire(job);
    return view(job,false);
  }
  return {
    dispatch,approve,deny,wait,revoke,close,latest,
    cancel(jobId) { const job=get(jobId); stop(job); return view(job); },
    list() { return [...jobs.values()].map(job=>{ expire(job); return view(job); }); },
    requestLocal(agentId,action) { return view(propose(agentId,action,{deviceId:''})); },
  };
}

module.exports={createMaintenance,managedBin,maintainedAgents,managedStatus};
