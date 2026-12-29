// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const {randomUUID}=require('node:crypto');
const fs=require('node:fs');
const path=require('node:path');
const os=require('node:os');
const vm=require('node:vm');
const {setTimeout:delay}=require('node:timers/promises');
const {privateDir,workspace}=require('../identity.cjs');
const {createTerminal}=require('../terminal.cjs');

const encode=text=>Buffer.from(text,'utf8').toString('base64');
const source=vm.compileFunction(fs.readFileSync(path.join(__dirname,'../terminal.cjs'),'utf8'),
  ['module','require','process']);
const plain = view => {
  const keys=['terminalId','state','code','cols','rows','epoch','ack','floor','latest','createdAt','updatedAt'];
  assert.deepEqual(Object.keys(view).sort(),keys.sort());
  return view;
};

// 建立两个合成设备。默认用内存驱动替换原生进程边界，不加载用户电脑上的模块。
function lab(t,{runtime,identity={}}={}) {
  const base=fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(),'douya-terminal-')));
  const root=privateDir(path.join(base,'private'));
  const cwd=path.join(base,'project');
  fs.mkdirSync(cwd,{mode:0o700});
  const hostId=randomUUID(),a=randomUUID(),b=randomUUID();
  const grant={...workspace(root,cwd),permissions:['chat','terminal'],revision:randomUUID(),agents:['PI']};
  const events=[],opened=[],instances=[];
  let clock=1_800_000_000_000;
  const approvals=new Set([a,b]);
  const opts={root,hostId,enabled:true,foreground:true,now:()=>clock,change:event=>events.push(event),
    authorized:(d,r,w,c)=>approvals.has(d)&&r===grant.revision&&w===grant.workspaceId&&c===grant.cwd};
  const fake={
    probe:()=>({available:true,reason:''}),
    open(_root,spec,sink) {
      const channel={spec,closed:0,accepted:[],ready:Promise.resolve(),
        async write(text) {channel.accepted.push(['write',text]);},
        async resize(cols,rows) {channel.accepted.push(['resize',cols,rows]);},
        async close(){channel.closed++;},
        data:chunk=>sink.data(chunk),
        exit:()=>sink.exit(false)};
      opened.push(channel);
      return channel;
    },
  };
  const mod={exports:{}};
  source(mod,key=>{
    if(key==='./terminal-runtime.cjs') return runtime||fake;
    if(key==='./identity.cjs') return {...require('../identity.cjs'),...identity};
    return key.startsWith('./')?require('../'+key.slice(2)):require(key);
  },process);
  function make(extra={}) {
    const instance=mod.exports.createTerminal({...opts,...extra});
    instances.push(instance);
    return instance;
  }
  const app=make();
  const frame=(method,params={},fields={})=>({v:1,hostId,agentId:'',sessionId:'',taskId:'',seq:0,
    id:randomUUID(),method:'terminal.'+method,params:{workspaceId:grant.workspaceId,...params},...fields});
  const run=async(r,{device=a,permission=grant,signal,terminal=app}={})=>{
    const answer=await terminal.dispatch(device,r,permission,signal);
    for(const key of ['hostId','v','id','seq','agentId','sessionId','taskId']) assert.equal(answer[key],r[key]);
    return answer.result;
  };
  const call=(method,params,options)=>run(frame(method,params),options);
  const request=options=>call('request',{cols:80,rows:24},options);
  const attach=(item,options)=>call('attach',{terminalId:item.terminalId,expectedEpoch:item.epoch},options);
  const ref=item=>({terminalId:item.terminalId,epoch:item.epoch});
  const begin=async()=>{
    const pending=await request();
    await app.approve(pending.terminalId);
    return ref(await attach(pending));
  };
  t.after(async()=>{
    try {for(const instance of instances) await instance.close();}
    finally {fs.rmSync(base,{recursive:true,force:true,maxRetries:3});}
  });
  return {root,cwd,hostId,a,b,grant,app,make,events,opts,approvals,opened,frame,run,call,ref,attach,request,begin,
    advance:ms=>{clock+=ms;}};
}

test('默认关闭、后台、未安装、超级用户和未授权均不能创建终端',async t=>{
  const f=lab(t);
  const off=createTerminal({root:f.root,hostId:f.hostId});
  assert.equal(off.available,false);
  assert.equal(off.reason,'disabled');
  await off.close();
  const background=f.make({foreground:false});
  assert.equal(background.available,false);
  await assert.rejects(f.request({terminal:background}),{code:'unavailable'});
  assert.equal(f.make({authorized:undefined}).available,false);
  const missing=createTerminal(f.opts);
  assert.equal(missing.available,false);
  assert.equal(missing.reason,'dependency');
  await missing.close();
  assert.deepEqual(fs.readdirSync(f.root),[]);
  const privileged=lab(t,{identity:{standardUser(){throw Object.assign(Error(),{code:'forbidden'});}}});
  assert.equal(privileged.app.available,false);
  await assert.rejects(privileged.request(),{code:'unavailable'});
  await assert.rejects(f.request({terminal:f.make({authorized:async()=>true})}),{code:'forbidden'});
  await assert.rejects(f.request({terminal:f.make({authorized:async()=>{throw Error();}})}),{code:'forbidden'});
  for(const diff of [{permissions:['chat']},{revision:randomUUID()},{workspaceId:randomUUID()},{cwd:f.root}]) {
    await assert.rejects(f.request({permission:{...f.grant,...diff}}),{code:'forbidden'});
  }
  assert.equal(f.opened.length,0);
});

test('只有固定请求可申请，禁止指定命令、目录、环境、登录和远端审批',async t=>{
  const f=lab(t);
  const req=f.frame('request',{cols:80,rows:24});
  for(const key of ['command','shell','executable','env','cwd','args','root','approved','secret','type','data']) {
    await assert.rejects(f.run({...req,params:{...req.params,[key]:'synthetic'}}),{code:'invalid_request'});
  }
  for(const diff of [{v:2},{seq:1},{agentId:'PI'},{sessionId:'x'},{taskId:'x'},{id:''},{approved:true}]) {
    await assert.rejects(f.run({...req,...diff}),{code:'invalid_request'});
  }
  for(const diff of [{cols:9},{cols:501},{rows:2},{rows:251},{rows:3.5},{cols:'80'}]) {
    await assert.rejects(f.run({...req,params:{...req.params,...diff}}),{code:'invalid_request'});
  }
  await assert.rejects(f.run({...req,hostId:randomUUID()}),{code:'forbidden'});
  await assert.rejects(f.call('approve'),{code:'unsupported'});
  await assert.rejects(f.call('open'),{code:'unsupported'});
  await assert.rejects(f.call('request',{...req.params,workspaceId:randomUUID()}),{code:'forbidden'});
  assert.equal(f.app.list().length,0);
  assert.deepEqual(f.opened,[]);
});

test('首次申请没有子进程，明确同意才启动。原申请重试、拒绝、取消和过期均不重新启动',async t=>{
  const f=lab(t);
  const req=f.frame('request',{cols:86,rows:29});
  const a=plain(await f.run(req));
  assert.equal(a.state,'pending');
  assert.equal(a.epoch,0);
  assert.deepEqual(await f.run(req),a);
  assert.equal(f.opened.length,0);
  assert.equal(f.app.list()[0].deviceId,f.a);
  assert.deepEqual((await f.call('list',{}, {device:f.b})).terminals,[]);
  await assert.rejects(f.attach(a),{code:'conflict'});
  await assert.rejects(f.attach(a,{device:f.b}),{code:'not_found'});
  await assert.rejects(f.run({...req,params:{...req.params,cols:87}}),{code:'conflict'});
  await f.app.deny(a.terminalId);
  assert.equal((await f.run(req)).state,'denied');
  const second=await f.request();
  assert.equal((await f.call('close',f.ref(second))).state,'closed');
  await assert.rejects(f.app.approve(second.terminalId),{code:'conflict'});
  const expired=await f.request();
  f.advance(120001);
  await assert.rejects(f.app.approve(expired.terminalId),{code:'conflict'});
  assert.equal(f.app.list().find(j=>j.terminalId===expired.terminalId).state,'expired');
  assert.equal(f.opened.length,0);
  const pending=await f.request();
  const local=await f.app.approve(pending.terminalId);
  assert.equal(local.state,'running');
  assert.equal(f.opened.length,1);
  assert.deepEqual(f.opened[0].spec,{cwd:f.cwd,workspaceId:f.grant.workspaceId,cols:80,rows:24});
  await assert.rejects(f.app.approve(pending.terminalId),{code:'conflict'});
  assert.equal(f.opened.length,1);
});

test('输入与尺寸共享顺序。断线补读、重复回执和抢占附件不重复投递',async t=>{
  const f=lab(t);
  const target=await f.begin();
  const channel=f.opened[0];
  const first=f.frame('write',{...target,inputSeq:1,data:encode('合成输入🌱\r')});
  assert.equal((await f.run(first)).ack,1);
  assert.equal((await f.run(first)).ack,1);
  await assert.rejects(f.run({...first,params:{...first.params,data:encode('changed')}}),{code:'conflict'});
  await assert.rejects(f.call('resize',{...target,inputSeq:3,cols:91,rows:30}),{code:'conflict'});
  const second=f.frame('resize',{...target,inputSeq:2,cols:91,rows:30});
  assert.equal((await f.run(second)).cols,91);
  assert.equal((await f.run(second)).ack,2);
  assert.deepEqual(channel.accepted,[['write','合成输入🌱\r'],['resize',91,30]]);
  const wait=f.call('read',{...target,after:0,waitMs:1000});
  channel.data('合成输出🌱\r\n');
  const read=await wait;
  assert.equal(read.data,encode('合成输出🌱\r\n'));
  assert.equal(read.lost,false);
  channel.data('补读');
  const recovered=await f.attach(target);
  assert.equal(recovered.epoch,target.epoch+1);
  assert.equal(recovered.ack,2);
  await assert.rejects(f.attach(target),{code:'stale'});
  await assert.rejects(f.run(first),{code:'stale'});
  await assert.rejects(f.call('read',{...target,after:read.next}),{code:'stale'});
  await assert.rejects(f.call('close',target),{code:'stale'});
  const tail=await f.call('read',{...f.ref(recovered),after:read.next});
  assert.equal(tail.data,encode('补读'));
  assert.equal(tail.next,tail.latest);
  assert.equal(tail.more,false);
  assert.ok(!JSON.stringify(f.events).includes('合成'));
  assert.ok(!JSON.stringify(f.events).includes(read.data));
  assert.equal(f.opened.length,1);
  assert.equal(channel.accepted.length,2);
});

// 只有专用临时目录中显式安装的官方包才参与原生测试，默认不会联网、下载或尝试系统安装。
if(process.env.DOUYA_TEST_PTY==='isolated') {
  test('官方 node-pty 合成工作区真实终端，核验尺寸、输入、输出、撤权与关闭', {timeout:40000},async t=>{
    const fixture=process.env.DOUYA_TEST_PTY_DIR;
    assert.ok(typeof fixture==='string' && path.isAbsolute(fixture));
    const moduleDir=path.join(fixture,'terminal-runtime','node_modules','node-pty');
    const env=process.env;
    const home=fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(),'douya-pty-home-')));
    process.env={HOME:home,USERPROFILE:home,APPDATA:home,LOCALAPPDATA:home,TMPDIR:home,TMP:home,TEMP:home,
      PATH:'/usr/bin:/bin',DOUYA_PTY_OMIT:'synthetic',
      ...(process.platform==='win32'?{SystemRoot:env.SystemRoot,WINDIR:env.WINDIR}:{})};
    t.after(()=>{
      process.env=env;
      fs.rmSync(home,{recursive:true,force:true,maxRetries:3});
    });
    const f=lab(t,{runtime:require('../terminal-runtime.cjs')});
    const dest=path.join(f.root,'terminal-runtime','node_modules','node-pty');
    fs.mkdirSync(dest,{recursive:true,mode:0o700});
    const target=process.platform==='linux'?'build/Release':'prebuilds/'+process.platform+'-'+process.arch;
    for (const name of ['lib','package.json',target]) {
      fs.cpSync(path.join(moduleDir,name),path.join(dest,name),{recursive:true,errorOnExist:true});
    }
    if(process.platform==='darwin') {
      // 只改变本用例新建副本的权限，原目录保持不变。
      const helper=path.join(dest,target,'spawn-helper');
      fs.chmodSync(helper,0o600);
      assert.equal(f.make().reason,'helper');
      assert.equal(fs.statSync(helper).mode&0o777,0o600);
      fs.chmodSync(helper,0o700);
    }
    const app=f.make();
    assert.ok(app.available,'未能启用隔离的官方模块');
    const call=(method,p)=>f.call(method,p,{terminal:app});
    async function start() {
      const request=await call('request',{rows:24,cols:80});
      assert.equal(request.state,'pending');
      const approved=await app.approve(request.terminalId);
      assert.equal(approved.state,'running');
      return f.ref(await call('attach',{terminalId:request.terminalId,expectedEpoch:0}));
    }
    const ref=await start();
    await call('resize',{...ref,inputSeq:1,cols:96,rows:32});
    const win=process.platform==='win32';
    const probe=win?'set DOUYA_SYN=PTY\recho TEST_%DOUYA_SYN%_OK\r':
      "if [ -t 0 ] && [ -t 1 ] && [ -z \"$DOUYA_PTY_OMIT\" ]; then printf '\\nTEST_%s_%s\\n' PTY $$; stty size; fi\r";
    await call('write',{...ref,inputSeq:2,data:encode(probe)});
    let after=0,body='',pid;
    for(let n=0;n<12;n++) {
      const read=await call('read',{...ref,after,waitMs:600});
      after=read.next;
      body+=Buffer.from(read.data,'base64').toString('utf8');
      if(win && body.includes('TEST_PTY_OK')) break;
      pid=Number(/TEST_PTY_(\d+)/.exec(body)?.[1]);
      if(pid>1 && /\b32 96\b/.test(body)) break;
    }
    if(win) assert.ok(body.includes('TEST_PTY_OK'));
    else assert.ok(pid>1 && /\b32 96\b/.test(body),'未收到合成 TTY 尺寸');
    let childPid;
    if(!win) {
      const bulk="printf '%0524288d' 1; printf '\\nFIN_%s\\n' BULK\r";
      await call('write',{...ref,inputSeq:3,data:encode(bulk)});
      let total=0,tail='';
      for(let n=0;n<64;n++) {
        const read=await call('read',{...ref,after,waitMs:250});
        after=read.next;
        assert.equal(read.lost,false);
        const block=Buffer.from(read.data,'base64');
        total+=block.length;
        tail=(tail+block.toString('utf8')).slice(-160);
        if(tail.includes('FIN_BULK')) break;
      }
      assert.ok(total>=524288 && tail.includes('FIN_BULK'),'批量输出需完整且不触发限速');
      // 只检查这次合成终端自行启动的短时前台任务。标记被拆开，不能把输入回显当结果。
      const probe="sh -c 'printf \"\\nPROBE_%s_%s\\n\" CHILD $$; exec /bin/sleep 8'\r";
      await call('write',{...ref,inputSeq:4,data:encode(probe)});
      for(let n=0;n<12;n++) {
        const read=await call('read',{...ref,after,waitMs:500});
        after=read.next;
        body+=Buffer.from(read.data,'base64').toString('utf8');
        childPid=Number(/PROBE_CHILD_(\d+)/.exec(body)?.[1]);
        if(childPid>1) break;
      }
      assert.ok(childPid>1 && pid!==childPid,'合成终端未进入前台等待');
    }
    await app.revoke(f.a);
    assert.equal(app.list().length,0);
    if(!win) {
      const gone=n=>{try {process.kill(n,0);return false;} catch(e){return e.code==='ESRCH';}};
      for(let n=0;n<50 && (!gone(pid)||!gone(childPid));n++) await delay(20);
      assert.ok(gone(pid),'已批准的合成 shell 未退出');
      assert.ok(gone(childPid),'已批准的合成前台任务未退出');
      assert.ok(!fs.existsSync(path.join(home,'.bash_history')));
    }
    const other=(method,params)=>f.call(method,params,{terminal:app,device:f.b});
    const pending=await other('request',{cols:80,rows:24});
    await app.approve(pending.terminalId);
    const current=f.ref(await other('attach',{terminalId:pending.terminalId,expectedEpoch:0}));
    const finish=win?'set DOUYA_SYN=END\recho TEST_%DOUYA_SYN%_OK\rexit\r':
      "printf '\\nTEST_%s_OK\\n' END; exit\r";
    await other('write',{...current,inputSeq:1,data:encode(finish)});
    after=0; body='';
    let state='';
    for(let n=0;n<20;n++) {
      const page=await other('read',{...current,after,waitMs:500});
      after=page.next;
      state=page.state;
      body+=Buffer.from(page.data,'base64').toString('utf8');
      if(state==='exited' && !page.more) break;
    }
    assert.ok(state==='exited' && body.includes('TEST_END_OK'),'自然退出前的尾帧不可丢弃');
    await app.close();
    fs.appendFileSync(path.join(dest,'lib','index.js'),'\n// 测试更改\n');
    assert.equal(f.make().reason,'invalid_package');
  });
}

test('长轮询中断只移除等待，新附件令旧读取失效。后台不能保活或继续输入',async t=>{
  const f=lab(t);
  const start=await f.begin();
  const abort=new AbortController();
  const oldRead=f.call('read',{...start,after:0,waitMs:5000},{signal:abort.signal});
  await assert.rejects(f.call('read',{...start,after:0,waitMs:200}),{code:'busy'});
  abort.abort();
  await assert.rejects(oldRead,{code:'cancelled'});
  const pending=f.call('read',{...start,after:0,waitMs:5000});
  const next=f.ref(await f.attach(start));
  await assert.rejects(pending,{code:'stale'});
  f.advance(45001);
  const write={...next,inputSeq:1,data:encode('synthetic')};
  await assert.rejects(f.call('write',write),{code:'stale'});
  await assert.rejects(f.call('close',next),{code:'stale'});
  assert.deepEqual(f.opened[0].accepted,[]);
  const resumed=f.ref(await f.attach(next));
  f.opened[0].data('恢复');
  assert.equal((await f.call('read',{...resumed,after:0})).data,encode('恢复'));
  f.advance(299999);
  assert.equal((await f.call('list')).terminals[0].state,'running');
  f.advance(2);
  assert.equal((await f.call('list')).terminals[0].state,'expired');
  await delay(0);
  assert.equal(f.opened[0].closed,1);
});

test('已有缓存时也在交付前复核附加身份，换页和本机停止都令在途响应失效',async t=>{
  const f=lab(t);
  const first=await f.begin();
  f.opened[0].data('只交还当前页');
  const beforeAttach=f.call('read',{...first,after:0});
  const next=f.ref(await f.attach(first));
  await assert.rejects(beforeAttach,{code:'stale'});
  assert.equal((await f.call('read',{...next,after:0})).data,encode('只交还当前页'));
  const beforeStop=f.call('read',{...next,after:0});
  const stopped=f.app.stop(first.terminalId);
  await assert.rejects(beforeStop,{code:'stale'});
  await stopped;
  assert.equal(f.opened[0].closed,1);
});

test('首次附加超时自动清理。自然退出允许读尾帧，但停止后不留内容',async t=>{
  const f=lab(t);
  const unopened=await f.request();
  await f.app.approve(unopened.terminalId);
  f.advance(60001);
  assert.equal((await f.call('list')).terminals[0].state,'expired');
  const target=await f.begin();
  f.opened[1].data('尾帧');
  f.opened[1].exit();
  const tail=await f.call('read',{...target,after:0});
  assert.equal(tail.state,'exited');
  assert.equal(tail.data,encode('尾帧'));
  await assert.rejects(f.call('write',{...target,inputSeq:1,data:encode('ignored')}),{code:'conflict'});
  f.advance(60001);
  await assert.rejects(f.call('read',{...target,after:0}),{code:'not_found'});
  const other=await f.begin();
  f.opened[2].data('不再可读');
  await f.app.stop(other.terminalId);
  await assert.rejects(f.call('read',{...other,after:0}),{code:'stale'});
  assert.equal(f.opened[2].closed,1);
});

test('输出有界，按帧携带水位并标明截断。每一页都是完整 UTF-8',async t=>{
  const f=lab(t);
  const target=await f.begin();
  const channel=f.opened[0];
  for(let i=0;i<300;i++) channel.data('🌱回环'.repeat(1001));
  const utf8=new TextDecoder('utf8',{fatal:true});
  let cursor=0,bytes=0;
  for(let page=0;page<64;page++) {
    const result=await f.call('read',{...target,after:cursor});
    assert.equal(result.lost,page===0);
    assert.ok(result.floor>0 && result.next>cursor);
    const chunk=Buffer.from(result.data,'base64');
    assert.ok(chunk.length<=65536);
    assert.doesNotThrow(()=>utf8.decode(chunk));
    bytes+=chunk.length;
    cursor=result.next;
    if(!result.more) break;
  }
  assert.ok(bytes>900000 && bytes<=1024*1024);
  const end=await f.call('read',{...target,after:cursor});
  assert.equal(end.latest,cursor);
  assert.equal(end.data,'');
  channel.data('🌱中'.repeat(10000));
  const block=await f.call('read',{...target,after:cursor});
  const tail=await f.call('read',{...target,after:block.next});
  const complete=[block,tail].map(r=>utf8.decode(Buffer.from(r.data,'base64'))).join('');
  assert.ok(complete==='🌱中'.repeat(10000));
  for(let i=0;i<2200;i++) channel.data('x');
  const many=await f.call('read',{...target,after:tail.next});
  assert.equal(many.lost,true);
  assert.equal(Buffer.from(many.data,'base64').length,2048);
});

test('并发输入、编码错误、越界尺寸与限速都不多写。回执丢失时以服务端 ack 恢复',async t=>{
  const f=lab(t);
  const ref=await f.begin();
  const channel=f.opened[0];
  const write=(inputSeq,data,options)=>f.call('write',{...ref,inputSeq,data},options);
  for(const data of ['',true,'YQ','YQ==\n','!!!',Buffer.from([0xff]).toString('base64')]) {
    await assert.rejects(write(1,data),{code:'invalid_request'});
  }
  await assert.rejects(write(1,encode('x'.repeat(8193))),{code:'capacity'});
  await assert.rejects(f.call('resize',{...ref,inputSeq:1,cols:0,rows:40}),{code:'invalid_request'});
  const sent=Promise.withResolvers(),done=Promise.withResolvers();
  const original=channel.write;
  channel.write=async text=>{sent.resolve();await done.promise;return original(text);};
  const signal=new AbortController();
  const operation=write(1,encode('确认一次'),{signal:signal.signal});
  await sent.promise;
  await assert.rejects(write(2,encode('拥塞')),{code:'busy'});
  await assert.rejects(f.attach(ref),{code:'busy'});
  signal.abort();
  done.resolve();
  await assert.rejects(operation,{code:'cancelled'});
  const info=(await f.call('list')).terminals[0];
  assert.equal(info.ack,1);
  assert.equal(channel.accepted.length,1);
  f.advance(1100);
  for(let n=2;n<=9;n++) await write(n,encode('a'.repeat(8192)));
  await assert.rejects(write(10,encode('b')),{code:'capacity'});
  assert.equal(channel.accepted.length,9);
  f.advance(1001);
  assert.equal((await write(10,encode('c'))).ack,10);
});

test('撤权即停且只清理自己的终端。未决的授权、原工作区换代和服务退出都不能复用',async t=>{
  const f=lab(t);
  const live=await f.begin();
  const pending=await f.request({device:f.b});
  await f.app.approve(pending.terminalId);
  const other=f.ref(await f.attach(pending,{device:f.b}));
  const old=f.call('read',{...live,after:0,waitMs:5000});
  await assert.rejects(f.call('read',{...live,after:0},{device:f.b}),{code:'not_found'});
  await assert.rejects(f.call('close',live,{device:f.b}),{code:'not_found'});
  const rejected=assert.rejects(old,e=>['not_found','forbidden'].includes(e.code));
  await f.app.revoke(f.a);
  await rejected;
  assert.equal(f.opened[0].closed,1);
  assert.equal(f.opened[1].closed,0);
  await assert.rejects(f.request(),{code:'forbidden'});
  assert.equal((await f.call('list',{}, {device:f.b})).terminals.length,1);
  const next=await f.request({device:f.b});
  fs.renameSync(f.cwd,f.cwd+'-former');
  fs.mkdirSync(f.cwd,{mode:0o700});
  await assert.rejects(f.app.approve(next.terminalId),{code:'forbidden'});
  await assert.rejects(f.call('write',{...other,inputSeq:1,data:encode('x')},{device:f.b}),{code:'forbidden'});
  assert.equal(f.app.list().length,0);
  await Promise.all([f.app.close(),f.app.close()]);
  assert.equal(f.opened.length,2);
  assert.equal(f.opened[1].closed,1);
  assert.equal(f.opened[1].accepted.length,0);
  assert.equal(f.app.available,false);
});

test('批准完成后迟到的撤回不能误杀已经运行的终端',async t=>{
  const f=lab(t);
  const pending=await f.request();
  const started=await f.app.approve(pending.terminalId);
  assert.equal(started.state,'running');
  await assert.rejects(f.call('close',f.ref(pending)),{code:'stale'});
  assert.equal(f.opened[0].closed,0);
  const current=await f.attach(started);
  assert.equal((await f.call('close',f.ref(current))).state,'closed');
  assert.equal(f.opened[0].closed,1);
});

test('批准启动途中取消，或授权修订不再匹配，子进程就绪后也不能交给手机',async t=>{
  for(const cancel of [true,false]) {
    const enter=Promise.withResolvers(),ready=Promise.withResolvers();
    let closed=0;
    const f=lab(t,{runtime:{probe:()=>({available:true,reason:''}),open(){
      enter.resolve();
      return {ready:ready.promise,async close(){closed++;}};
    }}});
    const job=await f.request();
    const approval=f.app.approve(job.terminalId);
    await enter.promise;
    if(cancel) await f.call('close',f.ref(job));
    else f.approvals.delete(f.a);
    ready.resolve();
    assert.notEqual((await approval).state,'running');
    assert.equal(closed,1);
    assert.ok(!f.events.some(e=>e.state==='running'));
  }
});

test('真实配对库的两个同名设备不能相互附加。撤销会停止原终端并清空待读帧',async t=>{
  const {createAccess}=require('../access.cjs');
  const {token}=require('../protocol.cjs');
  const f=lab(t);
  const grant={...f.grant,trust:true};
  const access=createAccess({root:f.root,hostId:f.hostId,fingerprint:token(),grant});
  const connect=()=>{
    const invite=new URL(access.issue('127.0.0.1',48428,{terminal:true}).link).hash.split('.')[1];
    const pair=access.pair({invite,name:'合成设备'});
    const {deviceId,grant:permission}=access.authorize('Bearer '+pair.deviceId+'.'+pair.secret);
    return {device:deviceId,permission};
  };
  const a=connect(),b=connect();
  const app=f.make({authorized:(id,revision,w,cwd)=>[a,b].some(o=>o.device===id &&
    o.permission.revision===revision && o.permission.workspaceId===w && o.permission.cwd===cwd) &&
    access.list().some(o=>o.id===id)});
  try {
    const job=await f.request({...a,terminal:app});
    await app.approve(job.terminalId);
    const current=f.ref(await f.attach(job,{...a,terminal:app}));
    f.opened[0].data('只属于原设备');
    await assert.rejects(f.attach(current,{...b,terminal:app}),{code:'not_found'});
    assert.ok(access.revoke(a.device));
    await app.revoke(a.device);
    assert.equal(f.opened[0].closed,1);
    assert.deepEqual(app.list(),[]);
    await assert.rejects(f.call('read',{...current,after:0},{...a,terminal:app}),{code:'forbidden'});
    assert.equal((await f.request({...b,terminal:app})).state,'pending');
  } finally {await app.close();access.close();}
});

test('Windows 和 Linux 固定解释器与干净环境，不采纳外部命令、代理或注入参数',()=>{
  const code=fs.readFileSync(path.join(__dirname,'../terminal-runtime.cjs'),'utf8');
  const source=vm.compileFunction(code+'\nmodule.exports={environment,shell,provider};',['module','require','process']);
  function load(platform) {
    const mod={exports:{}};
    const fake={platform,arch:'x64',env:{HOME:'/home/synthetic',SystemRoot:'C:\\Windows',COMSPEC:'foreign',
      SHELL:'foreign',PATH:'foreign',PROMPT_COMMAND:'foreign',NODE_OPTIONS:'foreign',SSH_AUTH_SOCK:'foreign',
      BASH_ENV:'foreign',env:'foreign'}};
    source(mod,key=>{
      if(key==='node:fs') return {accessSync(){},constants:{X_OK:1}};
      if(key==='node:path') return platform==='win32'?path.win32:path.posix;
      if(key==='node:os') return {release:()=>'10.0.17763'};
      return key.startsWith('./')?require('../'+key.slice(2)):require(key);
    },fake);
    assert.ok(!JSON.stringify(mod.exports.environment()).includes('foreign'));
    return mod.exports;
  }
  const win=load('win32');
  assert.deepEqual(win.shell(),{file:'C:\\Windows\\System32\\cmd.exe',args:['/D']});
  assert.throws(()=>win.provider('C:\\demo'),{code:'unsupported'});
  const linux=load('linux');
  assert.deepEqual(linux.shell(),{file:'/bin/bash',args:['--noprofile','--norc','-i']});
  assert.equal(linux.environment().HISTFILE,'/dev/null');
  assert.equal(linux.environment().HISTSIZE,'0');
  assert.equal(linux.environment().PATH,'/usr/bin:/bin');
});
