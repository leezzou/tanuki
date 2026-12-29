'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const https = require('node:https');
const {randomUUID,X509Certificate} = require('node:crypto');
const {setTimeout:delay} = require('node:timers/promises');
const {startHost} = require('../service.cjs');
const {hash} = require('../protocol.cjs');
const {createMaintenance,managedBin} = require('../maintenance.cjs');
const {parse} = require('../host.cjs');

const pkg = '@earendil-works/pi-coding-agent';
const entry = 'dist/bundle/cli.js';
const id = 'PI';
const permissions = ['chat','install'];
const produce = (file,data,mode=0o600) => {
  fs.mkdirSync(path.dirname(file),{recursive:true,mode:0o700});
  fs.writeFileSync(file,typeof data === 'string'?data:JSON.stringify(data),{mode});
};

// 使用真正的子进程和协议读写，但只接收回环测试里临时安装的模拟 Pi，不访问模型。
function simulatedPi(version) {
  if(process.argv.includes('--version')) return console.log(version);
  const args = process.argv.slice(2);
  const flag = args.includes('--session-id')?'--session-id':'--session';
  if(!args.includes(flag) || !['--no-tools','--no-extensions','--no-mcp'].every(k=>args.includes(k))) process.exit(1);
  const send = obj=>console.log(JSON.stringify(obj));
  process.stdin.once('end',()=>{
    send({type:'session',id:args[args.indexOf(flag)+1],cwd:process.cwd()});
    send({type:'message_end',message:{role:'assistant',content:[{type:'text',text:'reply-'+version}]}});
    send({type:'agent_end'});
  });
  process.stdin.resume();
}
function release(dir,version) {
  const source='#!'+process.execPath+'\n('+simulatedPi.toString()+')('+JSON.stringify(version)+');\n';
  const base=path.join(dir,'node_modules',pkg);
  produce(path.join(base,'package.json'),{name:pkg,version,bin:{pi:entry}});
  produce(path.join(base,entry),source,0o700);
  return path.join(base,entry);
}
function lab(t) {
  const folder=fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(),'douya-manage-')));
  const [dir,root,bin,home]=['work','private','bin','home'].map(n=>path.join(folder,n));
  for(const d of [dir,bin,home]) fs.mkdirSync(d,{mode:0o700});
  const saved = process.env;
  process.env={HOME:home,USERPROFILE:home,LOCALAPPDATA:home,APPDATA:home,TMPDIR:home,TEMP:home,TMP:home,
    PATH:bin,LANG:'en_US.UTF-8',...(process.platform==='win32'?{SystemRoot:saved.SystemRoot,WINDIR:saved.WINDIR}:{})};
  const events=[], steps=[];
  let clock=Date.now(), server;
  const lab = {
    dir,root,bin,events,steps,version:'1.10.3',
    move:n=>{clock+=n;},
    system() {
      const file=release(bin,'1.1.1');
      if(process.platform!=='win32') fs.symlinkSync(file,path.join(bin,'pi'));
      return file;
    },
    async start(options={}) {
      server=await startHost({root,dir,label:'合成主机',agents:[id],permissions,port:0,now:()=>clock,
        newMaintenance:opts=>createMaintenance({...opts,run}),
        change:(type,item)=>{if(type==='maintenance') events.push(item);},...options});
      return server;
    },
  };
  async function run(step) {
    const {phase,cwd,signal}=step;
    steps.push(phase);
    await lab.pause?.(step);
    signal.throwIfAborted();
    const version=lab.version;
    if(phase==='resolve') {
      const {dependencies}=JSON.parse(fs.readFileSync(path.join(cwd,'package.json'),'utf8'));
      assert.deepEqual(dependencies,{[pkg]:'latest'});
      const main={version,integrity:'sha512-'+Buffer.alloc(64,1).toString('base64'),
        resolved:'https://registry.npmjs.org/'+pkg+'/-/pi-coding-agent-'+version+'.tgz'};
      produce(path.join(cwd,'package-lock.json'),{lockfileVersion:3,packages:{['node_modules/'+pkg]:main}});
    } else if(phase==='install') release(cwd,version);
    else {
      assert.equal(phase,'verify');
      return version;
    }
  }
  t.after(async()=>{
    try { await server?.close(); }
    finally { process.env=saved; fs.rmSync(folder,{recursive:true,force:true,maxRetries:3}); }
  });
  return lab;
}

// 每次请求都重新建立固定证书的 TLS 连接，验证断开后不会依赖原连接状态。
async function phone(lab,host,prior) {
  const {hostId,port,fingerprint}=host;
  const ca=new X509Certificate(fs.readFileSync(path.join(lab.root,'identity','certificate'))).toString();
  let credential=prior;
  const rpc=(method,params={},extra={})=>{
    const frame={v:1,hostId,id:randomUUID(),seq:0,sessionId:'',taskId:'',method,params,
      agentId:method.startsWith('agents.')?id:'',...extra};
    const body=Buffer.from(JSON.stringify(frame));
    return new Promise((resolve,reject)=>{
      const req=https.request({hostname:'127.0.0.1',port,agent:false,ca,path:'/v1',method:'POST',
        checkServerIdentity(_name,cert){if(hash(cert.raw)!==fingerprint) return new Error('证书不一致');},
        headers:{'Content-Type':'application/json','Content-Length':body.length,
          ...(credential?{Authorization:'Bearer '+credential.deviceId+'.'+credential.secret}:{})}},
      res=>{
        const chunks=[];
        res.on('error',reject);
        res.on('data',data=>chunks.push(data));
        res.on('end',()=>{
          try {
            const answer=JSON.parse(Buffer.concat(chunks));
            if(res.statusCode===200) {
              for(const field of ['agentId','v','hostId','id','taskId']) assert.equal(answer[field],frame[field]);
              if(method.startsWith('agents.')) {
                assert.equal(answer.seq,0);
                assert.equal(answer.sessionId,'');
              }
            }
            resolve(answer);
          } catch(e) {reject(e);}
        });
      });
      req.on('error',reject);
      req.setTimeout(15000,()=>req.destroy(Error('回环超时')));
      req.end(body);
    });
  };
  const ok=async(...args)=>{
    const answer=await rpc(...args);
    assert.equal(answer.error?.code,undefined,args[0]+' 被拒绝');
    return answer.result;
  };
  const failure=async(code,...args)=>assert.deepEqual((await rpc(...args)).error,{code});
  if(!credential) {
    const invite=new URL(host.pair().link).hash.split('.')[1];
    credential=await ok('host.pair',{invite,name:'合成手机'});
  }
  const list=async()=>(await ok('host.agents')).agents;
  const request=(action='install',extra)=>ok('agents.request',{action},extra);
  const session=async()=>({agentId:id,sessionId:(await ok('session.create',
    {workspaceId:credential.workspaceId},{agentId:id})).sessionId});
  async function turn(target) {
    const taskId=randomUUID();
    await ok('task.send',{text:'合成回合'},{...target,taskId});
    let seq=0,text='';
    for(let i=0;i<30;i++) {
      const {events}=await ok('session.events',{waitMs:250},{...target,seq});
      for(const event of events) {
        seq=event.seq;
        if(event.taskId!==taskId) continue;
        if(event.type==='delta') text+=event.data.text;
        if(event.type==='complete') return text;
        if(event.type==='error') assert.fail('合成回合未完成');
      }
    }
    assert.fail('合成回合超时');
  }
  return {ok,failure,list,request,credential,session,turn};
}

test('未授权时不展示维护能力。仅打开维护开关不改变旧手机授权和原会话',async t=>{
  const f=lab(t);
  f.system();
  const old=await f.start({permissions:['chat']});
  const a=await phone(f,old);
  const first=await a.session();
  const original=await a.list();
  assert.equal(original[0].available,true);
  assert.ok(!Object.hasOwn(original[0],'maintainable'));
  await a.failure('forbidden','agents.request',{action:'install'});
  await old.close();
  const host=await f.start();
  const restored=await phone(f,host,a.credential);
  assert.deepEqual((await restored.ok('host.info')).permissions,['chat']);
  assert.equal((await restored.ok('sessions.list')).sessions[0].sessionId,first.sessionId);
  assert.deepEqual(await restored.list(),original);
  await restored.failure('forbidden','agents.request',{action:'install'});
  const b=await phone(f,host);
  assert.deepEqual((await b.ok('host.info')).permissions,permissions);
  assert.deepEqual(await b.list(),[{...original[0],maintainable:true,managedVersion:'',maintenance:null}]);
  assert.deepEqual(f.steps,[]);
  const later=await b.session();
  assert.equal(await b.turn(later),'reply-1.1.1');
  await host.close();
  const disabled=await f.start({permissions:['chat']});
  const noInstall=await phone(f,disabled,b.credential);
  const frozen=await noInstall.ok('host.info');
  assert.deepEqual(frozen.permissions,b.credential.permissions);
  assert.equal(frozen.revision,b.credential.revision);
  assert.ok(!frozen.capabilities.includes('install'));
  assert.equal((await noInstall.list())[0].maintainable,false);
  assert.equal((await noInstall.ok('sessions.list')).sessions[0].sessionId,later.sessionId);
  assert.equal(await noInstall.turn(later),'reply-1.1.1');
  await noInstall.failure('forbidden','agents.request',{action:'install'});
  const c=await phone(f,disabled);
  assert.deepEqual(c.credential.permissions,['chat']);
  await disabled.close();
  const back=await f.start();
  assert.equal((await (await phone(f,back,b.credential)).list())[0].maintainable,true);
  assert.deepEqual(await (await phone(f,back,c.credential)).list(),original);
  await back.close();
  const changed=await f.start({permissions:[...permissions,'files.read']});
  await (await phone(f,changed,a.credential)).failure('stale','host.info');
  await (await phone(f,changed,b.credential)).failure('stale','host.info');
});

test('没有助手也能在明确允许后先配对。手机不能扩展安装参数、指定路径或自行批准',async t=>{
  const f=lab(t);
  await assert.rejects(f.start({permissions:['chat']}),{code:'unavailable'});
  await assert.rejects(f.start({agents:['CODEX']}),{code:'forbidden'});
  // Claude 只认电脑专用密钥，不继承个人配置。可请求安装不代表可以直接使用。
  const isolated=await f.start({agents:['CLAUDE']});
  const before=await phone(f,isolated);
  const [claude]=await before.list();
  assert.equal(claude.available,false);
  assert.equal(claude.maintainable,true);
  assert.equal(claude.inheritsExtensions,false);
  assert.equal((await before.ok('host.info')).inheritsExtensions,false);
  await isolated.close();
  const host=await f.start({agents:[id,'GOOSE']});
  const a=await phone(f,host);
  const list=await a.list();
  assert.equal(list[0].available,false);
  assert.equal(list[0].maintainable,true);
  assert.equal(list[1].maintainable,false);
  const fixed={action:'install'};
  for(const field of ['package','version','args','root','url','command','approved','deviceId','cwd']) {
    await a.failure('invalid_request','agents.request',{...fixed,[field]:'拒绝'});
  }
  for(const extra of [{seq:1},{sessionId:'one'},{taskId:'other'},{approved:true}]) {
    await a.failure('invalid_request','agents.request',fixed,extra);
  }
  await a.failure('invalid_request','agents.request',{action:'uninstall'});
  await a.failure('invalid_request','agents.cancel',{jobId:'invalid'});
  await a.failure('unsupported','agents.approve',{jobId:randomUUID()});
  await a.failure('unsupported','agents.request',fixed,{agentId:'GOOSE'});
  await a.failure('forbidden','agents.request',fixed,{agentId:'CODEX'});
  await a.failure('conflict','agents.request',{action:'update'});
  assert.deepEqual(host.maintenance.list(),[]);
  assert.deepEqual(f.steps,[]);
});

test('电脑确认允许沿用设置后，配对和主机状态仍按适配器声明报告扩展',async t=>{
  const f=lab(t);
  for (const [agents,expected] of [[['PI'],false],[['PI','CLAUDE'],false],[['PI','CODEX'],true]]) {
    const host=await f.start({agents,allowExtensions:true});
    const a=await phone(f,host);
    assert.equal(a.credential.inheritsExtensions,expected);
    assert.equal((await a.ok('host.info')).inheritsExtensions,expected);
    assert.equal((await a.list()).some(item=>item.inheritsExtensions),expected);
    await host.close();
  }
});

test('申请按设备和助手隔离。重试只回原申请，拒绝、超时、取消不安装',async t=>{
  const f=lab(t);
  const host=await f.start({agents:[id,'CODEX'],allowExtensions:true});
  const a=await phone(f,host),b=await phone(f,host);
  const ticket={id:randomUUID()};
  const job=await a.request('install',ticket);
  assert.equal(job.state,'pending');
  assert.deepEqual(Object.keys(job).sort(),['jobId','agentId','action','state','version','previousVersion',
    'createdAt','updatedAt','elapsedMs','code'].sort());
  const ref={jobId:job.jobId};
  const again=await phone(f,host,a.credential);
  assert.deepEqual(await again.request('install',ticket),job);
  assert.deepEqual(await again.ok('agents.status',ref),job);
  assert.deepEqual((await again.list())[0].maintenance,job);
  assert.equal((await b.list())[0].maintenance,null);
  await b.failure('not_found','agents.cancel',ref);
  await b.failure('not_found','agents.status',ref);
  await again.failure('not_found','agents.status',ref,{agentId:'CODEX'});
  await again.failure('busy','agents.request',{action:'install'});
  host.maintenance.deny(job.jobId);
  assert.equal((await a.request('install',ticket)).state,'denied');
  const next=await a.request();
  assert.equal((await a.ok('agents.cancel',{jobId:next.jobId})).state,'cancelled');
  assert.throws(()=>host.maintenance.approve(next.jobId),{code:'conflict'});
  const last=await a.request();
  f.move(300001);
  assert.equal((await again.list())[0].maintenance.state,'expired');
  assert.throws(()=>host.maintenance.approve(last.jobId),{code:'conflict'});
  assert.deepEqual(f.steps,[]);
  assert.equal(f.events[0].deviceId,a.credential.deviceId);
});

test('隔离副本就绪后新对话才使用新版本。原对话可继续，重新启动不重发安装',async t=>{
  const f=lab(t);
  const system=f.system(), initial=fs.readFileSync(system);
  const host=await f.start();
  const a=await phone(f,host),b=await phone(f,host);
  const first=await a.session();
  assert.equal(await a.turn(first),'reply-1.1.1');
  async function activate(action,version) {
    f.version=version;
    const start=await a.request(action);
    assert.equal(start.state,'pending');
    const ref={jobId:start.jobId};
    host.maintenance.approve(start.jobId);
    const final=await host.maintenance.wait(start.jobId);
    assert.equal(final.state,'ready');
    assert.equal((await a.ok('agents.status',ref)).version,version);
    const other=(await b.list())[0];
    assert.equal(other.maintenance,null);
    assert.equal(other.managedVersion,version);
    assert.equal(other.version,version);
    assert.equal(other.available,true);
    assert.deepEqual(fs.readFileSync(system),initial);
    return final;
  }
  await activate('install','1.10.3');
  const previous=managedBin(f.root,id).args[0];
  const second=await a.session();
  assert.equal(await a.turn(second),'reply-1.10.3');
  assert.equal(await a.turn(first),'reply-1.1.1');
  const updated=await activate('update','1.10.4');
  assert.equal(updated.previousVersion,'1.10.3');
  assert.ok(fs.existsSync(previous));
  assert.equal(await a.turn(second),'reply-1.10.3');
  assert.equal(await a.turn(await a.session()),'reply-1.10.4');
  assert.deepEqual(f.steps,['resolve','install','verify','resolve','install','verify']);
  assert.deepEqual(f.events.slice(-5).map(e=>e.state),['pending','installing','verifying','activating','ready']);
  await host.close();
  const headless=await f.start({headless:true});
  assert.throws(()=>headless.pair(),{code:'unavailable'});
  const resumed=await phone(f,headless,a.credential);
  const [row]=await resumed.list();
  assert.ok(!(await resumed.ok('host.info')).capabilities.includes('install'));
  assert.equal(row.maintenance,null);
  assert.equal(row.maintainable,false);
  assert.equal(row.managedVersion,'1.10.4');
  assert.equal(await resumed.turn(await resumed.session()),'reply-1.10.4');
  await resumed.failure('unavailable','agents.request',{action:'update'});
  assert.equal(f.steps.length,6);
});

test('暂停获取时手机取消、电脑撤权和服务退出均中断原任务，不切换版本',async t=>{
  const f=lab(t);
  const host=await f.start();
  const a=await phone(f,host),b=await phone(f,host);
  async function begin(client) {
    const gate=Promise.withResolvers();
    f.pause=async({signal})=>{
      gate.resolve();
      await new Promise(resolve=>signal.addEventListener('abort',resolve,{once:true}));
    };
    const job=await client.request();
    host.maintenance.approve(job.jobId);
    await Promise.race([gate.promise,delay(4000,null,{ref:false}).then(()=>assert.fail('未进入获取阶段'))]);
    const now=(await client.list())[0].maintenance;
    assert.equal(now.state,'installing');
    assert.equal(now.jobId,job.jobId);
    return {jobId:job.jobId};
  }
  const stopped=await begin(a);
  await b.failure('not_found','agents.cancel',stopped);
  assert.equal((await a.ok('agents.cancel',stopped)).state,'cancelled');
  assert.equal((await host.maintenance.wait(stopped.jobId)).state,'cancelled');
  const revoked=await begin(a);
  await host.revoke(a.credential.deviceId);
  await a.failure('forbidden','agents.status',revoked);
  assert.equal((await host.maintenance.wait(revoked.jobId)).code,'forbidden');
  const ended=await begin(b);
  await host.close();
  assert.equal((await host.maintenance.wait(ended.jobId)).state,'cancelled');
  assert.equal(managedBin(f.root,id),null);
  assert.deepEqual(f.steps,['resolve','resolve','resolve']);
});

test('本机批准前和提交前均重新核对工作区，目录换代后拒绝生效',async t=>{
  const f=lab(t);
  const host=await f.start();
  const a=await phone(f,host);
  const move=()=>{
    fs.renameSync(f.dir,f.dir+'-prior');
    fs.mkdirSync(f.dir,{mode:0o700});
  };
  const job=await a.request();
  move();
  assert.throws(()=>host.maintenance.approve(job.jobId),{code:'forbidden'});
  assert.deepEqual(f.steps,[]);
  fs.rmdirSync(f.dir);
  fs.renameSync(f.dir+'-prior',f.dir);
  const next=await a.request();
  f.pause=async({phase})=>{if(phase==='verify') move();};
  host.maintenance.approve(next.jobId);
  const final=await host.maintenance.wait(next.jobId);
  assert.equal(final.state,'cancelled');
  assert.equal(final.code,'forbidden');
  assert.equal(managedBin(f.root,id),null);
});

test('本机操作不要求手机授权，服务专用入口损坏后拒绝回退系统副本',async t=>{
  const f=lab(t);
  f.system();
  const host=await f.start({permissions:['chat']});
  const a=await phone(f,host);
  const local=host.maintenance.requestLocal(id,'install');
  assert.equal(local.deviceId,'');
  host.maintenance.approve(local.jobId);
  assert.equal((await host.maintenance.wait(local.jobId)).state,'ready');
  assert.equal((await a.list())[0].version,f.version);
  assert.equal((await a.list())[0].maintenance,undefined);
  const file=managedBin(f.root,id).args[0];
  fs.unlinkSync(file);
  assert.equal((await a.list())[0].available,false);
  await assert.rejects(require('../adapters.cjs').launch({agentId:id,cwd:f.dir,sessionId:randomUUID(),
    workspaceId:host.grant.workspaceId,emit:async()=>{}},f.root),{code:'unavailable'});
});

test('主机参数默认关闭维护申请，本机安装仅接收单个固定助手，不能无界面自动批准',()=>{
  assert.ok(!parse([])['allow-install']);
  assert.equal(parse(['--allow-install'])['allow-install'],true);
  assert.equal(parse(['--install','codex']).install,'CODEX');
  assert.equal(parse(['--update','PI']).update,'PI');
  for(const args of [['--install','CUSTOM'],['--install','@openai/codex'],['--install','CODEX,PI'],
      ['--install','PI','--headless'],['--update','PI','--install','CODEX'],
      ['--install','PI','--allow-install'],['--yes'],['--approve','PI']]) {
    assert.throws(()=>parse(args),{code:'invalid_request'});
  }
});

test('电脑核准时锁定原手机和申请，撤销后迟到的同意不能批准下一笔',async t=>{
  const f=lab(t);
  const host=await f.start();
  const a=await phone(f,host),b=await phone(f,host);
  const first=await a.request();
  const ui=require('../maintenance-ui.cjs');
  const lines=[];
  const menu=ask=>ui.menu(host,f.root,ask,line=>lines.push(line));
  let n=0;
  await menu(async()=>{
    if(!n++) return '1';
    await a.ok('agents.cancel',{jobId:first.jobId});
    await b.request();
    return first.jobId.slice(0,6);
  });
  assert.equal((await b.list())[0].maintenance.state,'pending');
  assert.equal((await a.list())[0].maintenance.state,'cancelled');
  assert.deepEqual(f.steps,[]);
  assert.ok(lines.some(text=>text.includes('合成手机') && text.includes(a.credential.deviceId.slice(0,8))));
  n=0;
  await menu(async()=>n++?'':'1');
  assert.equal((await b.list())[0].maintenance.state,'denied');
  const approved=await b.request();
  n=0;
  await menu(async question=>{
    if(!n++) return '1';
    const code=approved.jobId.slice(0,6);
    assert.ok(question.includes(code));
    return code;
  });
  assert.equal((await host.maintenance.wait(approved.jobId)).state,'ready');
  assert.deepEqual(f.steps,['resolve','install','verify']);
});

test('电脑独立安装默认拒绝，确认后才下载。更新校验原版并提供可取消的进度',async t=>{
  const f=lab(t);
  const {local,progress}=require('../maintenance-ui.cjs');
  const lines=[];
  const line=s=>lines.push(s);
  const host=await f.start({change:(type,job)=>{if(type==='maintenance') progress(job,line);}});
  const localOnly=async(action,answer)=>local(host.maintenance,f.root,[id],async()=>answer,line,{agentId:id,action,wait:true});
  assert.equal((await localOnly('install','')).state,'denied');
  assert.deepEqual(f.steps,[]);
  assert.equal((await localOnly('install','y')).state,'ready');
  assert.equal((await localOnly('update','是')).state,'ready');
  assert.ok(lines.some(text=>text.includes('官方') && text.includes('npm')));
  assert.ok(lines.some(text=>text.includes('秒') && text.includes('1.10.3')));
  assert.ok(!lines.join('\n').includes(f.root));
  assert.equal(f.steps.filter(phase=>phase==='install').length,1);
});

test('申请等待期间更换配对修订，旧申请不能批准、查询或转移到新修订',async t=>{
  const {DatabaseSync}=require('node:sqlite');
  const f=lab(t);
  const host=await f.start();
  const a=await phone(f,host);
  const job=await a.request();
  const db=new DatabaseSync(path.join(f.root,'devices.db'));
  try {
    db.prepare('UPDATE device SET revision=? WHERE id=?').run(randomUUID(),a.credential.deviceId);
  } finally {db.close();}
  assert.throws(()=>host.maintenance.approve(job.jobId),{code:'forbidden'});
  await a.failure('not_found','agents.status',{jobId:job.jobId});
  assert.equal((await a.list())[0].maintenance,null);
  assert.deepEqual(f.steps,[]);
});

test('探测期间已完成安装则刷新清单，发送给对话程序的权限不含安装',async t=>{
  const f=lab(t);
  const entered=Promise.withResolvers(), release=Promise.withResolvers();
  let hold=false,observed;
  const host=await f.start({adapters:{
    async discover() {
      const version=managedBin(f.root,id)?.version ?? '';
      if (hold) {
        hold=false;
        entered.resolve();
        await release.promise;
      }
      return [{id,version,available:!!version}];
    },
    async launch(args,root) {
      observed=args.permissions;
      return require('../adapters.cjs').launch(args,root);
    },
  }});
  const a=await phone(f,host);
  const job=await a.request();
  hold=true;
  const snapshot=a.list();
  try {
    await Promise.race([entered.promise,delay(4000,null,{ref:false}).then(()=>assert.fail('未进入探测'))]);
    host.maintenance.approve(job.jobId);
    await host.maintenance.wait(job.jobId);
  } finally {release.resolve();}
  const [row]=await snapshot;
  assert.equal(row.version,f.version);
  assert.equal(row.managedVersion,f.version);
  assert.equal(row.maintenance.state,'ready');
  assert.equal(await a.turn(await a.session()),'reply-1.10.3');
  assert.deepEqual(observed,['chat']);
});

test('模拟 Windows 私有安装布局。只启动官方入口，拒绝损坏的 Claude 原生文件和项目命令',async t=>{
  const {compileFunction}=require('node:vm');
  const {PassThrough}=require('node:stream');
  const {EventEmitter}=require('node:events');
  const f=lab(t);
  const fake={env:{...process.env,DOUYA_ANTHROPIC_API_KEY:'synthetic-host-key'},platform:'win32',arch:'x64',execPath:process.execPath,versions:{node:process.versions.node}};
  const load=(name,provide)=>{
    const mod={exports:{}};
    const source=fs.readFileSync(path.join(__dirname,'..',name+'.cjs'),'utf8');
    compileFunction(source,['module','require','process'])(mod,key=>
      provide[key] || (key.startsWith('./')?require('../'+key.slice(2)):require(key)),fake);
    return mod.exports;
  };
  const started=[];
  function spawn(file,args,options) {
    started.push({file,args,shell:options.shell});
    const child=Object.assign(new EventEmitter(),{stdout:new PassThrough(),stdin:new PassThrough()});
    child.stdin.resume();
    setImmediate(()=>{
      child.stdout.end(options.env.CLAUDE_CONFIG_DIR?'2.1.358 (Claude Code)\n':'1.12.0\n');
      child.emit('exit',0);
      child.emit('close',0);
    });
    return child;
  }
  const maintenance=load('maintenance',{});
  const adapters=load('adapters',{'./maintenance.cjs':maintenance,'node:child_process':{spawn}});
  const expected=[];
  for(const [agentId,name,command,script] of [
    ['CODEX','@openai/codex','codex','bin/codex.js'],
    ['CLAUDE','@anthropic-ai/claude-code','claude','bin/claude.exe'],
    ['PI',pkg,'pi',entry],
  ]) {
    const holder=path.join(f.root,'managed-cli',agentId);
    const generation=randomUUID(),version=agentId==='CLAUDE'?'2.1.358':'1.12.0';
    produce(path.join(holder,'active.json'),{agentId,generation,version});
    const modules=path.join(holder,generation,'node_modules');
    const base=path.join(modules,name);
    produce(path.join(base,'package.json'),{name,version,bin:{[command]:script}});
    const target=path.join(base,script);
    produce(target,'仅合成布局，禁止执行');
    produce(path.join(f.dir,command+'.cmd'),'exit /b 1');
    if(agentId==='PI') {
      expected.push([process.execPath,target,'--version']);
      continue;
    }
    const platform=name+'-win32-x64';
    const native=path.join(modules,platform);
    const codex=agentId==='CODEX';
    produce(path.join(native,'package.json'),codex?{name,version:version+'-win32-x64'}:{name:platform,version});
    const exe=path.join(native,codex?'vendor/x86_64-pc-windows-msvc/bin/codex.exe':'claude.exe');
    const pe=Buffer.alloc(128);
    pe.write('MZ');
    pe.writeUInt32LE(64,60);
    pe.write('PE\0\0',64);
    fs.mkdirSync(path.dirname(exe),{recursive:true,mode:0o700});
    fs.writeFileSync(exe,pe,{mode:0o700});
    expected.push(codex?[process.execPath,target,'--version']:[exe,'--version','--bare']);
  }
  const request={agents:['CODEX','CLAUDE','PI'],cwd:f.dir};
  const rows=await adapters.discover(request,f.root);
  assert.ok(rows.every(row=>row.available && row.version===(row.id==='CLAUDE'?'2.1.358':'1.12.0')));
  assert.deepEqual(started.map(s=>[s.file,...s.args]),expected);
  assert.ok(started.every(s=>s.shell===false));
  fs.writeFileSync(expected[1][0],'echo invalid');
  const [broken]=await adapters.discover({agents:['CLAUDE'],cwd:f.dir},f.root);
  assert.equal(broken.available,false);
  assert.equal(started.length,3);
});

test('会话分页和归档经原配对转给对话服务，不需要维护权限，错误目标不投递',async t=>{
  const {envelope}=require('../protocol.cjs');
  const f=lab(t);
  const seen=[];
  f.system();
  // 此处只检查真实 HTTPS 和协议边界。存储、分页内容和归属由会话引擎的独立回归覆盖。
  const host=await f.start({permissions:['chat'],newSessions:()=>({
    async dispatch(deviceId,r,grant) {
      seen.push({deviceId,permissions:grant.permissions,method:r.method,params:r.params});
      return envelope(r,{ok:true});
    },
    async close(){}, async revoke(){}, stats(){return {active:0};},
  })});
  const a=await phone(f,host);
  const info=await a.ok('host.info');
  assert.equal(info.sessionArchive,true);
  assert.deepEqual(info.permissions,['chat']);
  assert.deepEqual(info.capabilities,['chat','resume','cancel','approval']);
  const target={agentId:id,sessionId:randomUUID()};
  const calls=[
    ['sessions.page',{archived:false}],
    ['sessions.page',{archived:true,after:target.sessionId,limit:64}],
    ['session.archive',{expectedSeq:0},target],
    ['session.restore',{expectedSeq:7},target],
  ];
  for (const call of calls) assert.ok((await a.ok(...call)).ok);
  for (const p of [{},{archived:0},{archived:false,after:''},{archived:true,after:'other'},
    {archived:true,limit:65},{archived:false,limit:0},{archived:true,limit:1.2},{archived:false,cursor:'extra'}]) {
    await a.failure('invalid_request','sessions.page',p);
  }
  for (const fields of [{agentId:id},{taskId:'extra'},{sessionId:target.sessionId},{seq:1}]) {
    await a.failure('invalid_request','sessions.page',{archived:true},fields);
  }
  for (const method of ['session.archive','session.restore']) {
    for (const p of [{},{expectedSeq:-1},{expectedSeq:1.2},{expectedSeq:2**53},{expectedSeq:0,force:true}]) {
      await a.failure('invalid_request',method,p,target);
    }
    for (const fields of [{agentId:id},{sessionId:target.sessionId},{...target,taskId:'extra'},{...target,seq:1}]) {
      await a.failure('invalid_request',method,{expectedSeq:0},fields);
    }
  }
  await host.revoke(a.credential.deviceId);
  await a.failure('forbidden','sessions.page',{archived:false});
  assert.deepEqual(seen,calls.map(([method,params])=>({
    deviceId:a.credential.deviceId,permissions:['chat'],method,params,
  })));
  assert.deepEqual(f.steps,[]);
});
