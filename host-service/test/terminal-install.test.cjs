'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 隔离 VM 代替下载与原生探测，不给生产接口增加任意来源、参数和目录选项。
const test=require('node:test');
const assert=require('node:assert/strict');
const os=require('node:os');
const path=require('node:path');
const fs=require('node:fs');
const vm=require('node:vm');
const {gzipSync}=require('node:zlib');
const {EventEmitter}=require('node:events');
const {Readable}=require('node:stream');
const {createHash}=require('node:crypto');
const program=vm.compileFunction(fs.readFileSync(path.join(__dirname,'../terminal-install.cjs'),'utf8')+
  '\nmodule.exports.inspect={unpack,fetchPackage,packages,linuxTools,compile};'+
  '\nmodule.exports.fixture=(read,expand)=>{fetchPackage=read; unpack=expand;};',['module','require','process']);

function lab(t,fail=false) {
  const root=fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(),'dy-pty-installer-')));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true,maxRetries:3}));
  const target=path.join(root,'terminal-runtime');
  const out=[],asked=[],net=[],probes=[];
  const f={root,target,out,asked,net,probes,status:200,headers:{},content:Buffer.from('synthetic')};
  const mod={exports:{}};
  const fake=Object.create(process);
  Object.defineProperties(fake,{platform:{value:process.platform==='win32'?'win32':'darwin'},arch:{value:'arm64'}});
  program(mod,k=>{
    if(k==='node:https') return {get(url,opts,done) {
      net.push({url:String(url),opts});
      const req=new EventEmitter();
      req.destroy=e=>{if(e) req.emit('error',e);};
      req.setTimeout=()=>req;
      const res=Readable.from([f.content]);
      res.statusCode=f.status;res.headers=f.headers;
      queueMicrotask(()=>done(res));
      return req;
    }};
    if(k==='./identity.cjs') return {storageRoot:()=>root,standardUser(){if(f.privileged)throw Error('synthetic');}};
    if(k==='./terminal-runtime.cjs') return {probe(stage){probes.push(stage);return {available:!fail};}};
    if(k==='node:child_process') return {spawn(){assert.fail('不应启动外部命令');}};
    return k.startsWith('./')?require('../'+k.slice(2)):require(k);
  },fake);
  f.impl=mod.exports;
  f.synthetic=()=>{
    f.impl.fixture(async (item,signal,progress)=>{
      f.read=(f.read||0)+1;
      progress(item.size);
      return Buffer.from('synthetic');
    },async (_body,wanted)=>new Map([...wanted].map(s=>[s,Buffer.from('synthetic')])));
  };
  f.offer=(...answers)=>f.impl.offer({signal:f.signal,ask:async q=>{
    asked.push(q);
    const answer=answers.shift();
    if(answer==='code') return /\b[a-f0-9]{8}\b/.exec(q)?.[0]||'';
    return answer||'';
  },line:s=>out.push(s)});
  return f;
}

test('仅本机双确认，空输入和重复的 y 都无法触发安装，管理员不可安装',async t=>{
  const f=lab(t);
  f.synthetic();
  assert.equal(await f.offer(''),false);
  assert.equal(await f.offer('y','y'),false);
  f.privileged=true;
  assert.equal(await f.offer('y','code'),false);
  assert.equal(f.read,undefined);
  assert.equal(f.net.length,0);
  assert.equal(f.probes.length,0);
  assert.deepEqual(fs.readdirSync(f.root),[]);
});

test('仅从官方固定包加载，拒绝重定向、伪造长度和摘要不符，不向请求注入账号或密钥',async t=>{
  const f=lab(t);
  const {fetchPackage,packages}=f.impl.inspect;
  const item=packages[0];
  for(const status of [302,403,404,500]) {
    f.status=status;
    await assert.rejects(fetchPackage(item,undefined,()=>{}));
  }
  f.status=200;
  f.headers={'content-length':'123'};
  await assert.rejects(fetchPackage(item,undefined,()=>{}));
  f.headers={};
  await assert.rejects(fetchPackage({...item,size:f.content.length},undefined,()=>{}));
  const valid={...item,size:f.content.length,digest:createHash('sha512').update(f.content).digest('base64')};
  const data=await fetchPackage(valid,undefined,()=>{});
  assert.ok(data.equals(f.content));
  assert.ok(f.net.every(({url,opts})=>url==='https://registry.npmjs.org/node-pty/-/node-pty-1.1.0.tgz' &&
    opts.rejectUnauthorized===true && opts.agent===false && !opts.auth && !opts.headers?.authorization));
});

function archive(entries) {
  const buffers=[];
  for(const [name,content,type='0'] of entries) {
    const b=Buffer.from(content);
    const h=Buffer.alloc(512);
    h.write(name);
    h.write(b.length.toString(8).padStart(10,'0')+' ',124);
    h.fill(32,148,156);
    h.write(type,156);
    h.write('ustar',257);
    h.write(h.reduce((s,n)=>s+n,0).toString(8).padStart(6,'0')+' ',148);
    buffers.push(h,b,Buffer.alloc((512-b.length%512)%512));
  }
  return gzipSync(Buffer.concat([...buffers,Buffer.alloc(1024)]));
}

test('只取清单中的普通文件，拒绝路径越界、链接、重复项、截断与缺件',async t=>{
  const {unpack}=lab(t).impl.inspect;
  const ok=['package/lib/index.js','合成'];
  const wanted=['lib/index.js'];
  const body=archive([['package/ignored','x'.repeat(130000)],ok]);
  const files=await unpack(body,wanted);
  assert.equal(files.size,1);
  assert.ok(files.get(wanted[0]).toString()==='合成');
  for(const entries of [[ok,ok],[['package/../outside','x'],ok],[[ok[0],'x','2']],[[ok[0],'x','1']],
    [['/absolute','x'],ok],[['package/other','x']]]) {
    await assert.rejects(unpack(archive(entries),wanted));
  }
  await assert.rejects(unpack(body.subarray(0,-9),wanted));
});

test('私有临时副本先自检，失败不留目录，完整后才激活，不覆盖已有目录或链接',async t=>{
  const bad=lab(t,true);bad.synthetic();
  assert.equal(await bad.offer('y','code'),false);
  assert.equal(bad.probes.length,1);
  assert.deepEqual(fs.readdirSync(bad.root),[]);
  const f=lab(t);f.synthetic();
  assert.equal(await f.offer('y','code'),true);
  assert.equal(f.read,1);
  assert.ok(f.probes.length>=1 && f.probes[0]!==f.root);
  assert.ok(fs.existsSync(path.join(f.target,'node_modules','node-pty','lib','index.js')));
  assert.deepEqual(fs.readdirSync(f.root),['terminal-runtime']);
  assert.equal(await f.offer('y','code'),false);
  assert.equal(f.read,1);
  assert.ok(!f.out.join('\n').includes(f.root));
  for(const kind of ['file','directory','link']) {
    const g=lab(t);g.synthetic();
    const unrelated=path.join(g.root,'other');
    fs.mkdirSync(unrelated);
    if(kind==='file') fs.writeFileSync(g.target,'keep');
    if(kind==='directory') fs.mkdirSync(g.target);
    if(kind==='link') fs.symlinkSync(unrelated,g.target,process.platform==='win32'?'junction':'dir');
    assert.equal(await g.offer('y','code'),false);
    assert.equal(g.read,undefined);
    assert.deepEqual(fs.readdirSync(unrelated),[]);
    assert.ok(fs.lstatSync(g.target));
  }
});

test('取消及安装中出现的既有目录均优先保留，不执行迟到的发布',async t=>{
  for(const operation of ['cancel','compete']) {
    const f=lab(t);
    const ac=new AbortController();
    f.signal=ac.signal;
    f.impl.fixture(async()=>{
      if(operation==='cancel') ac.abort();
      else fs.mkdirSync(f.target);
      return Buffer.from('synthetic');
    },async (_body,wanted)=>new Map([...wanted].map(s=>[s,Buffer.from('synthetic')])));
    assert.equal(await f.offer('y','code'),false);
    if(operation==='cancel') assert.deepEqual(fs.readdirSync(f.root),[]);
    else assert.deepEqual(fs.readdirSync(f.target),[]);
  }
});

test('Linux 只编译固定源码，拒绝可写工具、伪装编译器和不同版本头文件',async()=>{
  const tool='/usr/bin/x86_64-linux-gnu-g++-13';
  const state={compiler:tool,mode:0o755,version:'22.13.0'};
  const calls=[];
  const dir=s=>({dir:s,dev:4n,ino:BigInt(s.length)});
  const fake={
    platform:'linux',arch:'x64',execPath:'/opt/Node Runtime/bin/node',versions:{node:'22.13.0'},
    env:{CC:'other',PATH:'/foreign',CXXFLAGS:'-E',LD_PRELOAD:'synthetic'},getuid:()=>501,
  };
  const mockFs={
    realpathSync:{native:s=>s==='/usr/bin/g++'?state.compiler:s},
    lstatSync(s,options) {
      const base=dir(s);
      if(options?.bigint) return {...base,mode:0o700n,uid:501n,isDirectory:()=>true};
      const binary=s===state.compiler,output=s.endsWith('/pty.node');
      return {mode:binary?state.mode:0o644,nlink:1,uid:output?501:0,isDirectory:()=>true,
        isFile:()=>binary || output || s.endsWith('.h')};
    },
    accessSync(){},constants:{X_OK:1},
    readFileSync(){return state.version.split('.').map((v,i)=>'#define NODE_'+
      ['MAJOR','MINOR','PATCH'][i]+'_VERSION '+v).join('\n');},
    mkdirSync(){},chmodSync(){},
  };
  const mod={exports:{}};
  program(mod,k=>{
    if(k==='node:fs') return mockFs;
    if(k==='node:path') return path.posix;
    if(k==='node:child_process') return {spawn(file,args,opts) {
      calls.push({file,args,opts});
      const result=new EventEmitter();
      queueMicrotask(()=>result.emit('close',0));
      return result;
    }};
    return k.startsWith('./')?require('../'+k.slice(2)):require(k);
  },fake);
  const {linuxTools,compile}=mod.exports.inspect;
  state.mode=0o777;
  assert.throws(linuxTools,{code:'toolchain'});
  state.mode=0o755;
  state.compiler='/usr/bin/sh';
  assert.throws(linuxTools,{code:'toolchain'});
  state.compiler=tool;
  state.version='22.12.0';
  assert.throws(linuxTools,{code:'toolchain'});
  state.version='22.13.0';
  const stage=dir('/tmp/isolated');
  const base=dir('/tmp/isolated/node-pty');
  await compile(stage,base,dir('/tmp/isolated/node-addon-api'));
  assert.equal(calls.length,1);
  const {file,args,opts}=calls[0];
  assert.equal(file,tool);
  assert.equal(opts.shell,false);
  assert.equal(opts.cwd,stage.dir);
  assert.deepEqual(Object.keys(opts.env).sort(),['HOME','LANG','PATH','TMPDIR']);
  assert.ok(args.includes('/opt/Node Runtime/include/node') && args.includes(base.dir+'/src/unix/pty.cc'));
  assert.ok(!args.some(arg=>/npm|scripts|node-gyp|foreign/.test(arg)));
});
