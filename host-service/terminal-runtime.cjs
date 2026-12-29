// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
// 使用电脑用户单独安装的 Microsoft node-pty 1.1.0（MIT），不分发它的代码或二进制。
// 来源、许可、版本指纹复核与安装说明见 TERMINAL.md。
const fs=require('node:fs');
const path=require('node:path');
const os=require('node:os');
const {createHash}=require('node:crypto');
const {fork,spawnSync}=require('node:child_process');
const {standardUser,workspace}=require('./identity.cjs');
const {check,error}=require('./protocol.cjs');
const windows=process.platform==='win32';
const platform=process.platform+'-'+process.arch;
const failures=['','unavailable','dependency','helper','unsupported','forbidden','invalid_package'];
const nativeHashes={
  'win32-x64':'c2a4ede9efcff6da5f9694a2f995b9f519c78c8a706e8172bde1a529847ed349',
  'win32-arm64':'709d38183d7957a9841692441aaea6dff7303b959b62e7721bf96df3cafa8055',
  'darwin-x64':'757739d9c7f165b41252b889a57ff4ceaf8a2385543c35e1d2f29b286d629017',
  'darwin-arm64':'2070752eb8329c33fc95dcb61ae1b5fe0f3d89bc834d49afe2f291edbfbb06d3',
};
const scripts=['index','terminal','utils','eventEmitter2','unixTerminal','windowsTerminal','windowsPtyAgent',
  'windowsConoutConnection','conpty_console_list_agent','worker/conoutSocketWorker','shared/conout']
  .map(name=>'lib/'+name+'.js');
const scriptsHash='a5a249ac54d7886c34ad13756043045a6c9da802331036a985739a87b81d2330';

function inspect(base,relative,folder=false,limit=4*1024*1024) {
  const file=path.join(base,relative);
  const stat=fs.lstatSync(file,{throwIfNoEntry:false});
  check(stat && (folder ? stat.isDirectory() : stat.isFile() && stat.nlink===1 && stat.size>0 && stat.size<=limit) &&
    !path.relative(file,fs.realpathSync.native(file)) &&
    (windows || stat.uid===process.getuid() && !(stat.mode&0o022)),'invalid_package');
  return file;
}
function digest(base,files) {
  const hash=createHash('sha256');
  for (const name of files) {
    if (name.endsWith('.js')) {
      // 相对 require 会先找无扩展名文件，不能让它遮住已验证的入口。
      check(!fs.lstatSync(path.join(base,name.slice(0,-3)),{throwIfNoEntry:false}),'invalid_package');
    }
    hash.update(name).update('\0').update(createHash('sha256').update(fs.readFileSync(inspect(base,name))).digest());
  }
  return hash.digest('hex');
}

function provider(root) {
  check(['x64','arm64'].includes(process.arch) && ['linux','darwin','win32'].includes(process.platform),'unsupported');
  if (windows) check(Number(os.release().split('.')[2])>=18309,'unsupported');
  const prefix='terminal-runtime/node_modules/node-pty';
  for(const dir of ['terminal-runtime','terminal-runtime/node_modules',prefix]) {
    check(fs.lstatSync(path.join(root,dir),{throwIfNoEntry:false}),'dependency');
    inspect(root,dir,true);
  }
  const base=path.join(root,prefix);
  const meta=JSON.parse(fs.readFileSync(inspect(base,'package.json',false,128*1024),'utf8'));
  check(meta.name==='node-pty' && meta.version==='1.1.0' && meta.main==='./lib/index.js','invalid_package');
  for(const dir of ['lib','lib/worker','lib/shared']) inspect(base,dir,true);
  check(digest(base,scripts)===scriptsHash,'invalid_package');
  // node-pty 会依次搜索 Release、Debug 和预编译目录。只准一个明确的原生入口。
  const sources=['build/Release','build/Debug','prebuilds/'+platform];
  const selected=process.platform==='linux'?sources[0]:sources[2];
  const native=windows?['conpty.node','conpty_console_list.node']:['pty.node'];
  for(const dir of sources) for(const sub of [dir,'lib/'+dir]) {
    if (sub===selected) continue;
    for(const name of native) {
      check(!fs.lstatSync(path.join(base,sub,name),{throwIfNoEntry:false}),'invalid_package');
    }
  }
  inspect(base,selected,true);
  if (process.platform==='linux') {
    // Linux 上由用户在私有目录按官方源码本机编译，不能用另一台机器的二进制指纹代替。
    inspect(base,selected+'/pty.node');
  } else {
    if (!windows) native.push('spawn-helper');
    check(digest(base,native.map(n=>selected+'/'+n))===nativeHashes[platform],'invalid_package');
    if (!windows) {
      try {fs.accessSync(path.join(base,selected,'spawn-helper'),fs.constants.X_OK);}
      catch {throw error('helper');}
    } else {
      for(const name of native) require(path.join(base,selected,name));
    }
  }
  const pty=require(path.join(base,meta.main));
  check(typeof pty.spawn==='function','dependency');
  return pty;
}

// 启动器、解释器和参数只由电脑端固定。禁止读手机提供的路径、环境、配置或命令。
function shell() {
  if (windows) {
    const win=process.env.SystemRoot;
    check(win && /^[a-z]:[\\/]/i.test(win),'unsupported');
    const cmd=path.join(win,'System32','cmd.exe');
    fs.accessSync(cmd,fs.constants.X_OK);
    return {file:cmd,args:['/D']};
  }
  fs.accessSync('/bin/bash',fs.constants.X_OK);
  return {file:'/bin/bash',args:['--noprofile','--norc','-i']};
}
function environment() {
  const env={TERM:'xterm-256color',COLORTERM:'truecolor'};
  for (const key of windows?['USERPROFILE','SystemRoot','TMP','TEMP']:['HOME','TMPDIR']) {
    const value=process.env[key];
    if (value && path.isAbsolute(value)) env[key]=value;
  }
  if(windows) {
    const win=env.SystemRoot;
    check(win && /^[a-z]:[\\/]/i.test(win),'unsupported');
    env.WINDIR=win;
    env.COMSPEC=path.join(win,'System32','cmd.exe');
    env.PATH=[path.join(win,'System32'),win].join(path.delimiter);
    env.HISTFILE='NUL';
  } else {
    env.PATH='/usr/bin:/bin';
    env.LANG=process.platform==='darwin'?'en_US.UTF-8':'C.UTF-8';
    env.HISTFILE='/dev/null';
    env.HISTSIZE=env.HISTFILESIZE='0';
    env.BASH_SILENCE_DEPRECATION_WARNING='1';
  }
  return env;
}

function probe(root) {
  try {
    const p=spawnSync(process.execPath,['--no-global-search-paths',__filename,'--probe'],{
      cwd:root,env:environment(),stdio:'ignore',windowsHide:true,timeout:6000,killSignal:'SIGKILL',
    });
    return {available:p.status===0,reason:failures[p.status]??'unavailable'};
  } catch {return {available:false,reason:'unavailable'};}
}

// 每个已批准的终端使用单独进程。不继承服务的 HTTP 句柄、调试器、账号环境或标准输入输出。
function open(root,spec,sink) {
  const child=fork(__filename,['--pty'],{cwd:root,env:environment(),windowsHide:true,
    execArgv:['--no-global-search-paths'],stdio:['ignore','ignore','ignore','ipc'],serialization:'advanced'});
  const start=Promise.withResolvers(),done=Promise.withResolvers();
  let prepared=false,ready=false,ending=false,ended=false,failed=false,pending,killTimer;
  const startTimer=setTimeout(()=>shutdown(true),10000);
  function send(packet) {
    try {child.send(packet,e=>{if(e) shutdown(true);});}
    catch {shutdown(true);}
  }
  function shutdown(fault) {
    if(ending || ended) return;
    ending=true;
    failed=!!fault;
    clearTimeout(startTimer);
    if(child.connected) send({type:'stop'});
    // 原生库关闭超时只终止本次专属子进程，不枚举或清理其他应用。
    killTimer=setTimeout(()=>{if(!ended) child.kill('SIGKILL');},4000);
  }
  child.on('error',()=>shutdown(true));
  child.on('message',packet=>{
    if(ended || ending) return;
    if(packet.type==='prepared' && !prepared) {
      prepared=true;
      // 原生依赖加载期间手机可能已被撤权。先复核原申请，再允许子进程打开终端。
      if(sink.authorized()!==true) return shutdown(true);
      send({type:'start',...spec});
    } else if(packet.type==='ready' && prepared && !ready) {
      ready=true;
      clearTimeout(startTimer);
      start.resolve();
    } else if(packet.type==='data' && ready && typeof packet.text==='string') {
      sink.data(packet.text);
    } else if(packet.type==='ack' && pending) {
      clearTimeout(pending.timer);
      pending.resolve();
      pending=undefined;
    } else shutdown(true);
  });
  child.once('close',code=>{
    ended=true;
    clearTimeout(startTimer);
    clearTimeout(killTimer);
    if (!ready) start.reject(error('unavailable'));
    if(pending) {
      clearTimeout(pending.timer);
      pending.reject(error('unavailable'));
      pending=undefined;
    }
    done.resolve();
    sink.exit(failed || !ready || code!==0);
  });
  function submit(packet) {
    check(ready && !pending && !ending && !ended,'unavailable');
    pending=Promise.withResolvers();
    pending.timer=setTimeout(()=>shutdown(true),4000);
    send(packet);
    return pending.promise;
  }
  return {ready:start.promise,write:text=>submit({type:'write',text}),
    resize:(cols,rows)=>submit({type:'resize',cols,rows}),
    close(){shutdown(false);return done.promise;}};
}

// 仅有主机签发的本进程 IPC 能进入这里。原生 PTY 推送过快时对读取端施加背压。
function run(pty,program) {
  let term,stopping=false,exited=false,timer,killTimer,exitTimer,paused=false;
  let bytes=0,packets=0,pending=0,since=Date.now();
  let textBuffer='',buffered=0,flushTimer,lastFrame=-Infinity,firstEcho=false,echoUntil=0,echoBudget=32;
  function throttle() {
    if (stopping || exited) return;
    const ms=Date.now()-since;
    if (ms>=1000) {bytes=packets=0;echoBudget=32;since=Date.now();}
    const full=bytes>=2*1024*1024 || packets>=4096;
    if (full || pending>=128*1024) {
      if (!paused) {term.pause();paused=true;}
      if(full && !timer) timer=setTimeout(()=>{timer=null;throttle();},Math.min(1000,Math.max(1,1000-ms)));
    } else if(paused && pending<64*1024) {paused=false;term.resume();}
  }
  function send(packet,size=0) {
    if (!process.connected) return stop();
    pending+=size;
    process.send(packet,e=>{
      pending-=size;
      if (e) stop();
      else if(size) throttle();
    });
  }
  // 空闲后的第一个按键立即回显。密集小片段按时间或大小合并，避免逐片唤醒手机。
  function flush() {
    clearTimeout(flushTimer);
    flushTimer=null;
    if (!buffered || stopping || exited) return;
    const text=textBuffer,count=buffered;
    textBuffer='';
    buffered=0;
    const now=performance.now();
    if(now-lastFrame<12 && count<=2048 && echoBudget>0) echoBudget--;
    lastFrame=now;
    send({type:'data',text},count);
  }
  function receive(text) {
    if(stopping || exited || !text) return;
    const count=Buffer.byteLength(text);
    bytes+=count;
    packets++;
    textBuffer+=text;
    buffered+=count;
    const now=performance.now();
    const quick=now<=echoUntil && echoBudget>0 && buffered<=2048;
    const wait=(quick?2:12)-(now-lastFrame);
    if((firstEcho && quick) || buffered>=49152 || wait<=0) flush();
    else if(!flushTimer) flushTimer=setTimeout(()=>{flush();throttle();},Math.ceil(wait));
    firstEcho=false;
    throttle();
  }
  function stop() {
    if(stopping || exited) return;
    stopping=true;
    if(!term) process.exit(0);
    clearTimeout(timer);
    clearTimeout(flushTimer);
    textBuffer='';
    buffered=0;
    if(paused) term.resume();
    term.kill();
    if(!windows) killTimer=setTimeout(()=>{if(!exited) term.kill('SIGKILL');},1000);
    exitTimer=setTimeout(()=>process.exit(1),3000);
  }
  for(const event of ['disconnect','SIGTERM','SIGINT','SIGHUP']) process.once(event,stop);
  process.on('message',packet=>{
    if(stopping || exited) return;
    if(packet.type==='stop') return stop();
    if(!term && packet.type==='start') {
      const verified=workspace(process.cwd(),packet.cwd);
      check(verified.cwd===packet.cwd && verified.workspaceId===packet.workspaceId,'forbidden');
      term=pty.spawn(program.file,program.args,{cwd:verified.cwd,cols:packet.cols,rows:packet.rows,
        name:'xterm-256color',env:environment(),...(windows?{useConpty:true,useConptyDll:false}:{encoding:'utf8'})});
      term.onData(receive);
      term.onExit(()=>{
        flush();
        exited=true;
        clearTimeout(timer);
        clearTimeout(killTimer);
        clearTimeout(exitTimer);
        if (!process.connected) process.exit(0);
        process.once('disconnect',()=>process.exit(0));
        process.disconnect();
      });
      return send({type:'ready'});
    }
    if(!term) return stop();
    if(packet.type==='write') {
      firstEcho=true;
      echoUntil=performance.now()+80;
      term.write(packet.text);
    }
    else if(packet.type==='resize') term.resize(packet.cols,packet.rows);
    else return stop();
    send({type:'ack'});
  });
  send({type:'prepared'});
}

if(require.main===module) {
  try {
    check(process.argv[2]==='--probe' || (process.argv[2]==='--pty' && process.connected),'forbidden');
    standardUser();
    const program=shell();
    const pty=provider(process.cwd());
    if(process.argv[2]==='--probe') process.exit(0);
    run(pty,program);
  } catch(e) {
    const value=failures.indexOf(e?.code);
    process.exit(value>0?value:1);
  }
}
module.exports={probe,open};
