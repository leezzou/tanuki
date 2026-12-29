'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 只由电脑前台终端菜单调用。固定上游 node-pty 与 node-addon-api 发行包（MIT），来源见 TERMINAL.md。
// 不调用 npm、包内脚本或项目命令。安装所用源、版本、目录和编译参数均不接受外部输入。
const fs=require('node:fs');
const path=require('node:path');
const os=require('node:os');
const https=require('node:https');
const {createGunzip}=require('node:zlib');
const {createHash,randomUUID}=require('node:crypto');
const {spawn}=require('node:child_process');
const {setImmediate:nextTurn}=require('node:timers/promises');
const {storageRoot,standardUser}=require('./identity.cjs');
const {probe}=require('./terminal-runtime.cjs');
const {check,error}=require('./protocol.cjs');

const packages=Object.freeze([
  Object.freeze({name:'node-pty',version:'1.1.0',size:15468777,
    digest:'20JqtutY6JPXTUnL0ij1uad7Qe1baT46lyolh2sSENDd4sTzKZ4nmAFkeAARDKwmlLjPx6XKRlwRUxwjOy+lUg=='}),
  Object.freeze({name:'node-addon-api',version:'7.1.1',size:60031,
    digest:'5m3bsyrjFWE1xf7nz7YXdN4udnVtXK6/Yfgn5qnahL6bCkf2yKt4k3nuTKAtT4r3IG8JNR2ncsIMdZuAzJjHQQ=='}),
]);
const windows=process.platform==='win32';
const linux=process.platform==='linux';
const native='prebuilds/'+process.platform+'-'+process.arch;
const scripts=['index','terminal','utils','eventEmitter2','unixTerminal','windowsTerminal','windowsPtyAgent',
  'windowsConoutConnection','conpty_console_list_agent','worker/conoutSocketWorker','shared/conout']
  .map(name=>'lib/'+name+'.js');
const addon=['napi-inl.deprecated.h','napi-inl.h','napi.h','LICENSE.md','package.json'];
const pty=['LICENSE','package.json',...scripts,...(linux?['src/unix/pty.cc']:
  (windows?['conpty.node','conpty_console_list.node']:['pty.node','spawn-helper']).map(name=>native+'/'+name))];
const verify=ok=>check(ok,'integrity');
const active=signal=>check(!signal?.aborted,'cancelled');

async function fetchPackage(item,signal,progress) {
  active(signal);
  const url='https://registry.npmjs.org/'+item.name+'/-/'+item.name+'-'+item.version+'.tgz';
  const deadline=AbortSignal.timeout(180000);
  const requestSignal=signal?AbortSignal.any([signal,deadline]):deadline;
  const res=await new Promise((resolve,reject)=>{
    const req=https.get(url,{agent:false,rejectUnauthorized:true,minVersion:'TLSv1.2',signal:requestSignal,
      headers:{'accept-encoding':'identity'}},resolve);
    req.setTimeout(30000,()=>req.destroy(error('timeout')));
    req.on('error',reject);
  });
  try {
    check(res.statusCode===200,'network');
    verify(!res.headers['content-encoding'] || res.headers['content-encoding']==='identity');
    verify(res.headers['content-length']===undefined || res.headers['content-length']===String(item.size));
    const body=Buffer.alloc(item.size);
    const digest=createHash('sha512');
    let offset=0;
    for await (const chunk of res) {
      active(requestSignal);
      verify(offset+chunk.length<=item.size);
      chunk.copy(body,offset);
      offset+=chunk.length;
      digest.update(chunk);
      progress(chunk.length);
    }
    verify(offset===item.size && digest.digest('base64')===item.digest);
    return body;
  } finally {res.destroy();}
}

// 两个已锁定的上游 tar 均为普通 ustar 文件。先核验整包摘要，再逐段取出白名单，
// 不向磁盘展开原始包、未选平台、符号链接、任意路径或脚本。
function field(block,start,length) {
  const bytes=block.subarray(start,start+length);
  const zero=bytes.indexOf(0);
  return bytes.subarray(0,zero<0?length:zero).toString('utf8');
}
function octal(block,start,length) {
  const s=field(block,start,length).trim();
  verify(/^[0-7]+$/.test(s));
  return Number.parseInt(s,8);
}
async function unpack(body,wanted,signal) {
  const files=new Map(),names=new Set(wanted),seen=new Set();
  const gzip=createGunzip({chunkSize:65536});
  let header=Buffer.alloc(512),used=0,entry=null,total=0,end=0;
  gzip.end(body);
  for await (const chunk of gzip) {
    active(signal);
    total+=chunk.length;
    verify(total<=68*1024*1024);
    let i=0;
    while(i<chunk.length) {
      if(entry) {
        const n=Math.min(chunk.length-i,entry.length-entry.used);
        if(entry.content && entry.used<entry.content.length) {
          chunk.copy(entry.content,entry.used,i,i+Math.min(n,entry.content.length-entry.used));
        }
        entry.used+=n;
        i+=n;
        if(entry.used===entry.length) entry=null;
        continue;
      }
      const n=Math.min(512-used,chunk.length-i);
      chunk.copy(header,used,i,i+n);
      used+=n;
      i+=n;
      if(used<512) continue;
      used=0;
      if(header.every(b=>b===0)) {end++;continue;}
      verify(!end && header[156]===48 && field(header,257,6)==='ustar' &&
        !field(header,345,155) && !field(header,157,100));
      const checksum=octal(header,148,8);
      header.fill(32,148,156);
      verify(header.reduce((s,b)=>s+b,0)===checksum);
      const name=field(header,0,100);
      verify(name.startsWith('package/') && !name.includes('\\') &&
        name.split('/').every(s=>s && s!=='.' && s!=='..') && !seen.has(name) && seen.size<512);
      seen.add(name);
      const key=name.slice(8);
      const size=octal(header,124,12);
      let content;
      if(names.has(key)) {
        verify(size>0 && size<=4*1024*1024);
        content=Buffer.alloc(size);
        files.set(key,content);
      }
      if(size) entry={length:Math.ceil(size/512)*512,used:0,content};
    }
  }
  verify(!entry && !used && end>=2 && files.size===names.size);
  return files;
}

function directory(dir) {
  const st=fs.lstatSync(dir,{bigint:true});
  check(st.isDirectory() && !path.relative(dir,fs.realpathSync.native(dir)) &&
    (windows || st.uid===BigInt(process.getuid()) && !(Number(st.mode)&0o077)),'location');
  return {dir,dev:st.dev,ino:st.ino};
}
function current(record) {
  const live=directory(record.dir);
  check(live.dev===record.dev && live.ino===record.ino,'location');
}
function absent(file) {
  check(!fs.lstatSync(file,{throwIfNoEntry:false}),'existing');
}
function create(base,name) {
  current(base);
  const file=path.join(base.dir,name);
  fs.mkdirSync(file,{mode:0o700});
  return directory(file);
}
function writeFiles(folder,wanted,data) {
  const dirs=new Map([['',folder]]);
  // 落地路径完全来自程序内置清单，归档文件名不直接参与文件操作。
  for(const name of wanted) {
    const parts=name.split('/');
    const leaf=parts.pop();
    let parent=folder,sub='';
    for(const part of parts) {
      sub+='/'+part;
      if(!dirs.has(sub)) dirs.set(sub,create(parent,part));
      parent=dirs.get(sub);
    }
    current(parent);
    fs.writeFileSync(path.join(parent.dir,leaf),data.get(name),{flag:'wx',mode:leaf==='spawn-helper'?0o700:0o600});
  }
}

// Linux 只允许系统编译器和当前 Node 随附且版本相同的头文件。不能执行 gyp 描述或 npm 钩子。
function linuxTools() {
  try {
    const compiler=fs.realpathSync.native('/usr/bin/g++');
    const bin=fs.lstatSync(compiler);
    check(path.dirname(compiler)==='/usr/bin' && /^(?:[a-z0-9_-]+-)?g\+\+(?:-\d+)?$/.test(path.basename(compiler)) &&
      bin.isFile() && bin.uid===0 && !(bin.mode&0o022));
    fs.accessSync(compiler,fs.constants.X_OK);
    const include=path.resolve(path.dirname(process.execPath),'..','include','node');
    const header=path.join(include,'node_version.h');
    for(const name of ['','node_version.h','node_api.h','node_api_types.h','js_native_api.h','js_native_api_types.h']) {
      const file=path.join(include,name),st=fs.lstatSync(file);
      check((name?st.isFile():st.isDirectory()) && !path.relative(file,fs.realpathSync.native(file)) &&
        (st.uid===0 || st.uid===process.getuid()) && !(st.mode&0o022));
    }
    const text=fs.readFileSync(header,'utf8');
    const version=['MAJOR','MINOR','PATCH'].map(p=>
      new RegExp('^\\s*#\\s*define\\s+NODE_'+p+'_VERSION\\s+(\\d+)\\b','m').exec(text)?.[1]).join('.');
    check(version===process.versions.node);
    return {compiler,include};
  } catch {throw error('toolchain');}
}
async function compile(stage,base,headers,signal) {
  active(signal);
  const {compiler,include}=linuxTools();
  const release=create(create(base,'build'),'Release');
  const output=path.join(release.dir,'pty.node');
  current(stage);current(base);current(headers);
  const args=['-std=c++17','-shared','-fPIC','-O2','-pthread','-D_FORTIFY_SOURCE=2','-DNAPI_CPP_EXCEPTIONS',
    '-DNODE_GYP_MODULE_NAME=pty','-DBUILDING_NODE_EXTENSION','-Wl,-z,relro,-z,now',
    '-I',include,'-I',headers.dir,path.join(base.dir,'src','unix','pty.cc'),'-o',output,'-lutil'];
  await new Promise((resolve,reject)=>{
    const child=spawn(compiler,args,{cwd:stage.dir,stdio:'ignore',detached:true,shell:false,
      env:{HOME:stage.dir,TMPDIR:stage.dir,LANG:'C',PATH:'/usr/bin:/bin'}});
    let failed=false;
    function stop() {
      failed=true;
      // 独立进程组只包含本次编译及其子进程。取消时不要影响其他构建。
      if(child.pid>1 && child.exitCode===null && child.signalCode===null) {
        try {process.kill(-child.pid,'SIGKILL');} catch {child.kill('SIGKILL');}
      }
    }
    const timer=setTimeout(stop,120000);
    child.once('error',()=>{failed=true;});
    child.once('close',code=>{
      clearTimeout(timer);
      signal?.removeEventListener('abort',stop);
      if(failed || code!==0) reject(error('compile'));
      else resolve();
    });
    signal?.addEventListener('abort',stop,{once:true});
    if(signal?.aborted) stop();
  });
  current(stage);current(release);
  const st=fs.lstatSync(output);
  check(st.isFile() && st.nlink===1 && st.uid===process.getuid(),'compile');
  fs.chmodSync(output,0o600);
}

function validateRoot(root) {
  current(root);
  absent(path.join(root.dir,'terminal-runtime'));
}
function activate(root,stage,modules) {
  validateRoot(root);
  current(stage);current(modules);
  // 独占创建最终容器，已存在的同名空目录也不可挪走。实际加载入口通过同卷重命名一次出现。
  const target=create(root,'terminal-runtime');
  try {
    const final=path.join(target.dir,'node_modules');
    current(root);current(target);current(modules);
    absent(final);
    fs.renameSync(modules.dir,final);
  } catch(e) {
    try {current(root);current(target);fs.rmdirSync(target.dir);}
    catch { /* 保留已发生变化的目录，绝不递归删除正式路径。 */ }
    throw e;
  }
}

const messages={
  location:'电脑服务的私有目录不安全或已变化。',
  existing:'已有终端组件目录或链接，未替换任何文件。请先核对该目录。',
  forbidden:'请用普通用户运行电脑端。',
  unsupported:'此系统暂不支持原生终端。',
  toolchain:'需要系统 g++ 和与当前 Node.js 同版本的开发头文件。',
  network:'未能获取官方发行包，请检查电脑网络。',
  integrity:'官方包无法通过完整性检查，已停止安装。',
  compile:'本机编译未完成，请检查系统编译工具和 Node.js 开发头文件。',
  probe:'原生组件未能通过独立加载验证。',
  cancelled:'已取消安装。',
};
async function offer({ask,line,signal}) {
  let root,stage,timer,started;
  let phase='检查安装环境',bytes=0,last=-Infinity;
  const sources=linux?packages:[packages[0]];
  const total=sources.reduce((n,item)=>n+item.size,0);
  function report(label) {
    if(!started) return;
    const at=performance.now();
    if(!label && at-last<1000) return;
    last=at;
    if(label) phase=label;
    const transfer=phase.startsWith('下载')?' · '+bytes+' / '+total+' 字节':'';
    line(phase+transfer+' · '+Math.floor((at-started)/1000)+' 秒');
  }
  try {
    active(signal);
    standardUser();
    check(['darwin','win32','linux'].includes(process.platform) && ['x64','arm64'].includes(process.arch) &&
      (!windows || Number(os.release().split('.')[2])>=18309),'unsupported');
    root=directory(storageRoot());
    validateRoot(root);
    if(linux) linuxTools();
    line('只为豆芽安装 Microsoft node-pty 1.1.0。来源 registry.npmjs.org，下载 '+total+' 字节。');
    line('校验固定 SHA-512 后安装到服务专用目录，不修改项目和全局程序，也不执行包内安装脚本。');
    if(linux) line('本次还将使用 node-addon-api 7.1.1 头文件和系统 g++ 在电脑上编译原生组件。');
    const answer=await ask('在这台电脑上准备终端组件？[y/N] ');
    if(!['y','yes','是','允许'].includes(answer.trim().toLowerCase())) return false;
    const code=randomUUID().slice(0,8);
    const confirm=await ask('输入 '+code+' 确认下载'+(linux?'、本机编译':'')+'并安装，直接回车取消 ');
    if(confirm.trim().toLowerCase()!==code) return false;
    active(signal);
    validateRoot(root);
    started=performance.now();
    report('检查安装环境');
    timer=setInterval(()=>report(),1200).unref();
    stage=directory(fs.mkdtempSync(path.join(root.dir,'.terminal-new-')));
    const modules=create(create(stage,'terminal-runtime'),'node_modules');
    const folders=[];
    for(const item of sources) {
      active(signal);
      report('下载 '+item.name);
      let data;
      try {
        data=await fetchPackage(item,signal,n=>{bytes+=n;report();});
      } catch(e) {throw error(e?.code==='integrity'?'integrity':'network');}
      report('下载 '+item.name);
      report('核验组件清单');
      const wanted=item===packages[0]?pty:addon;
      const files=await unpack(data,wanted,signal);
      active(signal);
      validateRoot(root);current(stage);current(modules);
      const dir=create(modules,item.name);
      folders.push(dir);
      writeFiles(dir,wanted,files);
    }
    if(linux) {
      report('使用系统 g++ 编译');
      await compile(stage,folders[0],folders[1],signal);
    }
    active(signal);
    validateRoot(root);current(stage);current(modules);
    report('验证原生组件');
    check(probe(stage.dir).available===true,'probe');
    // 探测在独立进程完成。提交前处理已经到达的取消通知，再次核对原目录。
    await nextTurn();
    active(signal);
    report('启用专用副本');
    activate(root,stage,modules);
    report('终端组件已安装');
    return true;
  } catch(e) {
    const code=signal?.aborted?'cancelled':e?.code;
    const help=Object.hasOwn(messages,code)?messages[code]:'安装未完成，请检查电脑目录权限与可用空间。';
    line(help+' 详见 host-service/TERMINAL.md。');
    return false;
  } finally {
    clearInterval(timer);
    if(stage) {
      try {
        current(root);current(stage);
        fs.rmSync(stage.dir,{recursive:true,force:false,maxRetries:3,retryDelay:100});
      } catch {line('临时目录状态已变化或无法清理，请在电脑检查豆芽服务目录。');}
    }
  }
}

module.exports={offer};
