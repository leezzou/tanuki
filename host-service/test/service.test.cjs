'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const https = require('node:https');
const {randomUUID, X509Certificate} = require('node:crypto');
const {setTimeout:delay} = require('node:timers/promises');
const {startHost} = require('../service.cjs');
const {hash, token, pairingLink} = require('../protocol.cjs');
const {privateDir} = require('../identity.cjs');

function setup(t, options={}) {
  const base = fs.mkdtempSync(path.join(os.tmpdir(),'douya-service-'));
  const root = path.join(base,'private');
  const dir = path.join(base,'work');
  const tasks = [];
  let started = 0;
  fs.mkdirSync(dir,{mode:0o700});
  const adapters = {
    async discover({agents}) {return agents.map(id => ({id,name:id,version:'1.0',available:true}));},
    async launch({emit,agentId,cwd}) {
      assert.equal(agentId,'CODEX');
      assert.equal(cwd,fs.realpathSync(dir));
      started++;
      return {
        async send({taskId,text}) {
          await emit({type:'native.session',taskId,data:{id:randomUUID()}});
          tasks.push({taskId,text,emit:item => emit({taskId,...item})});
        },
        async cancel(taskId) { await emit({type:'cancelled',taskId,data:{}}); },
        async close() {},
        async answer({taskId}) {await emit({type:'complete',taskId,data:{}});},
      };
    },
  };
  const lab = {
    root,dir,tasks,
    count:() => started,
    async start(extra={}) {
      const server = await startHost({root,dir,port:0,adapters,...options,...extra});
      lab.server = server;
      return server;
    },
  };
  t.after(async () => {
    await lab.server?.close();
    fs.rmSync(base,{force:true,recursive:true});
  });
  return lab;
}
function client(lab) {
  const {hostId,port,fingerprint,grant} = lab.server;
  const ca = new X509Certificate(fs.readFileSync(path.join(lab.root,'identity','certificate'))).toString();
  const frame = (method,params={},fields={}) => ({
    v:1,hostId,agentId:'',sessionId:'',taskId:'',seq:0,id:randomUUID(),method,params,...fields,
  });
  const rpc = async (r,auth,opts={}) => {
    const body = Buffer.from(typeof r === 'string' ? r : JSON.stringify(r));
    return new Promise((resolve,reject) => {
      const req = https.request({
        hostname:'127.0.0.1',port,method:'POST',path:'/v1',ca,
        checkServerIdentity(_name,cert) {
          if(hash(cert.raw) !== (opts.pin || fingerprint)) return Error('wrong identity');
        },
        agent:false,
        headers:{'Content-Type':'application/json','Content-Length':body.length,
          ...(auth?{Authorization:auth}:{}),...opts.headers},
      },res => {
        const chunks = [];
        res.on('data',d => chunks.push(d));
        res.on('error',reject);
        res.on('end',() => {
          try {
            assert.equal(res.headers['cache-control'],'no-store');
            const result = JSON.parse(Buffer.concat(chunks));
            assert.equal(result.v,1);
            assert.equal(result.hostId,hostId);
            if (res.statusCode === 200) assert.equal(result.id,r.id);
            resolve({status:res.statusCode,...result});
          } catch(e) { reject(e); }
        });
      });
      req.on('error',reject);
      req.setTimeout(6000,() => req.destroy(Error('timeout')));
      req.end(body);
    });
  };
  const invite = () => {
    const url = new URL(lab.server.pair().link);
    assert.equal(url.pathname,'/v1/'+hostId);
    assert.equal(url.hash.split('.')[0],'#'+fingerprint);
    assert.equal(url.search,'');
    return url.hash.split('.')[1];
  };
  const pair = async (secret=invite()) => {
    const r = await rpc(frame('host.pair',{invite:secret,name:'测试手机'}));
    assert.equal(r.status,200);
    assert.equal(r.result.workspaceId,grant.workspaceId);
    return 'Bearer '+r.result.deviceId+'.'+r.result.secret;
  };
  const create = async auth => {
    const r = await rpc(frame('session.create',{workspaceId:grant.workspaceId},{agentId:'CODEX'}),auth);
    assert.equal(r.status,200);
    return {agentId:'CODEX',sessionId:r.result.sessionId};
  };
  return {rpc,frame,invite,pair,create};
}
async function until(predicate) {
  for(let i=0;i<250;i++) {
    if (await predicate()) return;
    await delay(10);
  }
  assert.fail('timeout');
}

test('配对只用一次，过期和证书变化均不能静默重新授权', async t => {
  let clock = Date.now();
  const lab = setup(t,{now:()=>clock});
  const server = await lab.start();
  const {rpc,frame,invite,pair} = client(lab);
  const first = invite();
  const r = frame('host.pair',{invite:first,name:'手机'});
  await assert.rejects(rpc(r,null,{pin:token()}),/wrong identity/);
  assert.equal(server.devices().length,0);
  clock += 180001;
  assert.equal((await rpc(r)).status,403);
  const replaced = invite();
  const live = invite();
  assert.equal((await rpc(frame('host.pair',{invite:replaced,name:'手机'}))).status,403);
  const auth = await pair(live);
  assert.equal((await rpc(frame('host.pair',{invite:live,name:'手机'}))).status,403);
  assert.equal((await rpc(frame('host.info'))).status,403);
  assert.equal((await rpc(frame('host.info'),auth)).status,200);
  assert.equal((await rpc(frame('host.agents'),auth)).result.agents[0].id,'CODEX');
  assert.equal((await rpc(frame('host.info',{}, {hostId:randomUUID()}),auth)).status,403);
  assert.equal((await rpc(frame('host.info',{command:'forbidden'}),auth)).status,400);
  assert.equal((await rpc(frame('host.info'),auth,{headers:{Origin:'https://example.com'}})).status,400);
  assert.equal((await rpc(frame('host.info',{}, {v:2}),auth)).status,400);
  assert.equal((await rpc('{',auth)).status,400);
  assert.equal((await rpc(frame('files.list',{workspaceId:server.grant.workspaceId,path:''}),auth)).status,403);
  assert.equal((await rpc(frame('terminal.open'),auth)).status,422);
  assert.equal(server.devices().length,1);
  const file = fs.readFileSync(path.join(lab.root,'devices.db'));
  assert.equal(file.includes(Buffer.from(auth.split('.')[1])),false);
  assert.equal(await server.revoke(server.devices()[0].id),true);
  assert.equal((await rpc(frame('host.info'),auth)).status,403);
});

test('两个 Host 同时接单，断线后只补事件，另一主机下线后仍能问答',async t => {
  const lab = setup(t);
  const other = setup(t);
  const [server,b] = await Promise.all([lab.start(),other.start()]);
  const a = client(lab), c = client(other);
  const [one,two] = await Promise.all([a.pair(),c.pair()]);
  const three = await a.pair();
  const [local,remote] = await Promise.all([a.create(one),c.create(two)]);
  const work = a.frame('task.send',{text:'第一台'},{...local,taskId:randomUUID()});
  const work2 = c.frame('task.send',{text:'第二台'},{...remote,taskId:randomUUID()});
  const [first,second] = await Promise.all([a.rpc(work,one),c.rpc(work2,two)]);
  assert.equal(first.status,200);
  assert.equal(second.status,200);
  await until(()=>lab.tasks.length === 1 && other.tasks.length === 1);
  assert.equal(lab.tasks[0].text,'第一台');
  assert.equal(other.tasks[0].text,'第二台');
  assert.equal((await c.rpc(work,two)).status,403);
  assert.notEqual((await a.rpc(a.frame('session.events',{},local),three)).status,200);
  assert.equal((await a.rpc(work,one)).status,200);
  assert.equal(lab.tasks.length,1);
  await lab.tasks[0].emit({type:'delta',data:{text:'部分'}});
  const prior = await a.rpc(a.frame('session.events',{},local),one);
  assert.equal(prior.result.events.at(-1).type,'delta');
  const seq = prior.result.events.at(-1).seq;
  await b.close();
  await lab.tasks[0].emit({type:'complete',data:{}});
  const later = await a.rpc(a.frame('session.events',{}, {...local,seq}),one);
  assert.deepEqual(later.result.events.map(e=>e.type),['complete']);
  const id = server.hostId;
  await server.close();
  await lab.start();
  const connected = client(lab);
  assert.equal(lab.server.hostId,id);
  const list = await connected.rpc(connected.frame('sessions.list'),one);
  assert.equal(list.result.sessions[0].state,'completed');
  assert.equal(list.result.sessions[0].sessionId,local.sessionId);
  assert.equal((await connected.rpc(work,one)).status,200);
  assert.equal(lab.count(),1);
  assert.equal(lab.tasks.length,1);
  assert.equal((await connected.rpc(connected.frame('host.revoke'),one)).result.revoked,true);
  assert.equal((await connected.rpc(connected.frame('sessions.list'),one)).status,403);
  assert.equal((await connected.rpc(connected.frame('host.info'),three)).status,200);
});

// 前台正等待输入时，光关闭 readline 不会让未决的 question() 完成。
// 只替换项目选择、标准流和监听服务，保留主循环、真实 readline 与退出清理。
test('在电脑菜单等待输入时，Ctrl+C、进程信号和输入关闭都能回收服务',async()=>{
  const {PassThrough}=require('node:stream');
  const {EventEmitter}=require('node:events');
  const {compileFunction}=require('node:vm');
  const src=fs.readFileSync(path.join(__dirname,'../host.cjs'),'utf8').replace(/^#!.*\n/,'');
  const entry=compileFunction(src+'\nopenHost=async(flags,ui)=>({server:await ui.start({}),config:{agents:[]},memory:{}}); return main;', ['module','require','process']);
  for(const mode of ['SIGTERM','interrupt','eof','starting']) {
    const input=new PassThrough(),output=new PassThrough();
    input.isTTY=output.isTTY=true;
    input.setRawMode=on=>{input.isRaw=on;};
    const proc=Object.assign(new EventEmitter(),{versions:process.versions});
    let closed=false,started=false,prompt=false,timer;
    output.on('data',chunk=>{
      if(prompt || !chunk.toString().includes('操作（? 帮助）')) return;
      prompt=true;
      setImmediate(()=>{
        if(mode==='eof') input.end();
        else if(mode==='interrupt') input.write('\x03');
        else proc.emit('SIGTERM');
      });
    });
    const server={address:'127.0.0.1',port:4444,terminal:{available:false},
      devices:()=>[{id:randomUUID()}],
      async close(){await delay(1);closed=true;}};
    const main=entry({exports:{}},k=>{
      if(k==='node:process') return {stdin:input,stdout:output};
      if(k==='./identity.cjs') return {standardUser(){},privateDir:()=>'.',storageRoot:()=>'.'};
      if(k==='./service.cjs') return {async startHost(){
        started=true;
        if(mode==='starting') proc.emit('SIGTERM');
        return server;
      }};
      return k.startsWith('./')?require('../'+k.slice(2)):require(k);
    },proc);
    try {
      await Promise.race([main([]),new Promise((_,reject)=>{
        timer=setTimeout(()=>reject(Error('电脑未退出 '+mode)),1200);
      })]);
      assert.ok(started && closed,mode);
      assert.equal(prompt,mode!=='starting');
      for(const name of ['SIGTERM','SIGINT','SIGHUP']) assert.equal(proc.listenerCount(name),0);
    } finally {
      clearTimeout(timer);
      assert.ok(!input.isRaw);
      input.destroy();output.destroy();
    }
  }
});

// 系统名称仅用于显示。托管电脑可能有很长的完整域名，配对身份仍以证书和主机 ID 为准。
test('过长的系统主机名可配对，用户指定的非法名称仍会被拒绝',async t => {
  const lab = setup(t);
  // 和电脑菜单相同，选择项目时已保护专属目录，服务启动和重启会再次校验。
  assert.equal(privateDir(lab.root),fs.realpathSync(lab.root));
  const fqdn = 'build-mac.'+'development.'.repeat(6)+'example.org';
  const hostname = t.mock.method(os,'hostname',()=>fqdn);
  const first = await lab.start();
  // 新建的 Windows 身份也要能用 Node.js 默认的 TLS 配置直接加载，不依赖旧版 PFX 算法。
  assert.ok(fs.statSync(path.join(lab.root,'identity','identity.key')).isFile());
  const a = client(lab);
  const auth = await a.pair();
  assert.equal((await a.rpc(a.frame('host.info'),auth)).result.name,'build-mac');
  await first.close();
  for (const label of [fqdn,'','bad\nlabel']) {
    await assert.rejects(lab.start({label}),{code:'invalid_request'});
  }
  hostname.mock.mockImplementation(()=>'x'.repeat(70));
  const second = await lab.start();
  const b = client(lab);
  assert.equal(second.hostId,first.hostId);
  assert.equal(second.fingerprint,first.fingerprint);
  assert.equal((await b.rpc(b.frame('host.info'),auth)).result.name,'我的电脑');
});

test('两台手机刷新并同时发送时共享探测，目标助手无需等待慢助手', async t => {
  const release = {CODEX:Promise.withResolvers(),PI:Promise.withResolvers()};
  const calls = [];
  let hold=false, launched=0;
  const lab = setup(t,{agents:['PI','CODEX'],adapters:{
    async discover({agents}) {
      if (hold) {
        calls.push(...agents);
        await Promise.all(agents.map(id => release[id].promise));
      }
      return agents.map(id => ({id,name:id,version:'1.0',available:true}));
    },
    async launch({agentId}) {
      assert.equal(agentId,'CODEX');
      launched++;
      return {async send(){},async cancel(){},async close(){}};
    },
  }});
  await lab.start();
  const {rpc,frame,pair,create} = client(lab);
  const phones = [await pair(),await pair()];
  const sessions = await Promise.all(phones.map(create));
  hold=true;
  const listings = phones.map(auth => rpc(frame('host.agents'),auth));
  try {
    await until(()=>calls.length>=2);
    const tasks = await Promise.all(phones.map((auth,i) =>
      rpc(frame('task.send',{text:'合成任务'},{...sessions[i],taskId:randomUUID()}),auth)));
    assert.ok(tasks.every(r=>r.status===200));
    release.CODEX.resolve();
    await until(()=>launched===2);
    assert.deepEqual(calls,['PI','CODEX']);
  } finally {
    release.CODEX.resolve();
    release.PI.resolve();
    await Promise.allSettled(listings);
  }
  for (const reply of await Promise.all(listings)) {
    assert.equal(reply.status,200);
    assert.deepEqual(reply.result.agents.map(r=>r.id),['PI','CODEX']);
  }
  const next = await create(phones[0]);
  const result = await rpc(frame('task.send',{text:'单助手'},{...next,taskId:randomUUID()}),phones[0]);
  assert.equal(result.status,200);
  await until(()=>launched===3);
  assert.deepEqual(calls,['PI','CODEX','CODEX']);
});

test('新电脑证书声明可验证的本机 DNS 名，重启仍然使用同一身份', async t => {
  const lab = setup(t);
  const server = await lab.start();
  const file = path.join(lab.root,'identity','certificate');
  const cert = new X509Certificate(fs.readFileSync(file));
  assert.equal(cert.checkHost('douya-host.localhost',{subject:'never'}),'douya-host.localhost');
  assert.equal(cert.checkHost('other.localhost'),undefined);
  assert.equal(hash(cert.raw),server.fingerprint);
  await server.close();
  const again = await lab.start();
  assert.equal(again.hostId,server.hostId);
  assert.equal(again.fingerprint,server.fingerprint);
});

test('启动时助手核对失效，监听前终止并释放本机资源',async t=>{
  const f=setup(t);
  const listen=t.mock.method(https.Server.prototype,'listen',()=>assert.fail('不能监听'));
  await assert.rejects(f.start({beforeListen:rows=>{
    assert.deepEqual(rows.map(item=>[item.id,item.version,item.available]),[['CODEX','1.0',true]]);
    throw Object.assign(Error('stale'),{code:'stale'});
  }}),{code:'stale'});
  assert.equal(listen.mock.callCount(),0);
  listen.mock.restore();
  const server=await f.start();
  assert.deepEqual(server.devices(),[]);
});
