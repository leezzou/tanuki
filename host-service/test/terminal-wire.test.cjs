'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 只在合成目录上运行真实 Host、HTTPS 配对和本地审批。默认以内存终端代替原生进程。
const test=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const os=require('node:os');
const path=require('node:path');
const vm=require('node:vm');
const https=require('node:https');
const {randomUUID,X509Certificate}=require('node:crypto');
const {setTimeout:delay}=require('node:timers/promises');
const {startHost}=require('../service.cjs');
const {hash,token}=require('../protocol.cjs');
const {createAccess}=require('../access.cjs');
const {privateDir,workspace}=require('../identity.cjs');
const {parse}=require('../host.cjs');

const encode=text=>Buffer.from(text,'utf8').toString('base64');
const ref=({terminalId,epoch})=>({terminalId,epoch});
const size={cols:88,rows:25};
function fixture(t) {
  const temp=fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(),'dy-terminal-wire-')));
  const [dir,home,root]=['project','home','private'].map(n=>path.join(temp,n));
  for(const p of [dir,home]) fs.mkdirSync(p,{mode:0o700});
  const prev=process.env;
  const windows=process.platform==='win32';
  process.env={HOME:home,USERPROFILE:home,APPDATA:home,LOCALAPPDATA:home,TMPDIR:home,TMP:home,TEMP:home,
    LANG:'en_US.UTF-8',PATH:windows?path.join(prev.SystemRoot,'System32'):'/usr/bin:/bin',
    ...(windows?{SystemRoot:prev.SystemRoot,WINDIR:prev.SystemRoot}:{})};
  const channels=[],messages=[],prompts=[],launches=[];
  let server;
  t.after(async()=>{
    try {await server?.close();}
    finally {
      process.env=prev;
      fs.rmSync(temp,{recursive:true,force:true,maxRetries:4,retryDelay:200});
    }
  });
  const runtime={probe:()=>({available:true,reason:''}),open(_root,spec,sink) {
    const channel={spec,closed:0,writes:[],ready:Promise.resolve(),
      async write(s){channel.writes.push(s);sink.data('回环');},
      async resize(){},async close(){channel.closed++;},push:s=>sink.data(s)};
    channels.push(channel);
    return channel;
  }};
  const source=vm.compileFunction(fs.readFileSync(path.join(__dirname,'../terminal.cjs'),'utf8'),['module','require']);
  const mod={exports:{}};
  source(mod,k=>k==='./terminal-runtime.cjs'?runtime:k.startsWith('./')?require('../'+k.slice(2)):require(k));
  const adapters={
    async discover({agents}) {return agents.map(id=>({id,name:id,version:'1.0',available:true}));},
    async launch({emit,permissions}) {
      launches.push([...permissions]);
      return {async send({taskId}) {
        await emit({type:'native.session',taskId,data:{id:randomUUID()}});
        await emit({type:'complete',taskId,data:{}});
      },async close(){},async cancel(){}};
    },
  };
  const f={dir,home,root,channels,prompts,launches,messages,runtime,
    async start(extra={}) {
      await server?.close();
      server=await startHost({root,dir,agents:['CODEX'],label:'合成主机',adapters,port:0,foreground:true,
        permissions:['chat','install','terminal'],newTerminal:mod.exports.createTerminal,
        change:(kind,job)=>{if(kind==='terminal') messages.push(job);},...extra});
      f.server=server;
      return server;
    },
    async pair(terminal=false) {
      const {link}=terminal?server.pair({terminal:true}):server.pair();
      const invite=new URL(link).hash.split('.')[1];
      return f.useInvite(invite);
    },
    async useInvite(invite) {
      const packet=await f.rpc('host.pair',{invite,name:'合成设备'});
      assert.equal(packet.status,200);
      const grant=packet.result;
      const auth='Bearer '+grant.deviceId+'.'+grant.secret;
      const call=(method,p={},fields={})=>f.rpc(method,p,auth,fields);
      const term=(name,p={},fields={})=>call('terminal.'+name,{workspaceId:grant.workspaceId,...p},fields);
      const ok=async(name,p={},fields={})=>{
        const r=await term(name,p,fields);
        assert.equal(r.status,200);
        return r.result;
      };
      const info=async()=>{const r=await call('host.info');assert.equal(r.status,200);return r.result;};
      return {grant,call,term,ok,info};
    },
    async rpc(method,params,auth,fields={}) {
      const {hostId,fingerprint,port}=server;
      const envelope={v:1,hostId,id:randomUUID(),seq:0,agentId:'',sessionId:'',taskId:'',method,params,...fields};
      const ca=new X509Certificate(fs.readFileSync(path.join(root,'identity','certificate'))).toString();
      const body=Buffer.from(JSON.stringify(envelope));
      return new Promise((resolve,reject)=>{
        const req=https.request({hostname:'127.0.0.1',port,path:'/v1',method:'POST',ca,agent:false,
          checkServerIdentity:(_name,cert)=>{if(hash(cert.raw)!==fingerprint)return Error('wrong identity');},
          headers:{'Content-Type':'application/json','Content-Length':body.length,...(auth?{Authorization:auth}:{})}},
          res=>{
            const chunks=[];
            res.on('error',reject);
            res.on('data',data=>chunks.push(data));
            res.on('end',()=>{
              try {
                const value=JSON.parse(Buffer.concat(chunks));
                assert.equal(res.headers['cache-control'],'no-store');
                assert.equal(value.hostId,hostId);
                if(res.statusCode===200) assert.equal(value.id,envelope.id);
                resolve({status:res.statusCode,...value});
              } catch(e) {reject(e);}
            });
          });
        req.on('error',reject);
        req.setTimeout(12000,()=>req.destroy(Error('timeout')));
        req.end(body);
      });
    }};
  return f;
}

function capability(info,expected,issued=expected) {
  assert.equal(info.permissions.includes('terminal'),issued);
  assert.equal(info.capabilities.includes('terminal'),expected);
  assert.equal(info.terminal,expected);
}

test('每张邀请单独授予终端。HTTPS 保留未授权手机、拒绝任意输入且只接受电脑本次批准',async t=>{
  const f=fixture(t);
  const server=await f.start();
  const a=await f.pair(),b=await f.pair(true);
  capability(a.grant,false);
  capability(b.grant,true);
  capability(await a.info(),false);
  capability(await b.info(),true);
  assert.equal((await a.term('list')).status,403);
  assert.equal((await b.term('open')).status,422);
  assert.equal((await b.term('approve')).status,422);
  assert.equal((await b.term('install')).status,422);
  assert.equal((await b.term('setup')).status,422);
  assert.equal((await b.term('request',size,{agentId:'PI'})).status,400);
  assert.equal((await b.term('request',size,{seq:1})).status,400);
  assert.equal((await b.term('request',{...size,command:'forbidden'})).status,400);
  assert.equal((await b.term('list',{workspaceId:'other'})).status,403);
  assert.equal((await f.rpc('terminal.list',{workspaceId:b.grant.workspaceId})).status,403);
  const invite=new URL(server.pair().link).hash.split('.')[1];
  assert.equal((await f.rpc('host.pair',{invite,name:'合成设备',terminal:true})).status,400);
  const c=await f.useInvite(invite);
  capability(c.grant,false);
  const pending=await b.ok('request',size);
  assert.equal(pending.state,'pending');
  assert.equal(f.channels.length,0);
  assert.equal((await b.term('write',{...ref(pending),inputSeq:1,data:encode('未批准')})).status,410);
  assert.equal((await b.ok('list')).terminals.length,1);
  assert.equal((await server.terminal.approve(pending.terminalId)).state,'running');
  const first=await b.ok('attach',{terminalId:pending.terminalId,expectedEpoch:0});
  const r=ref(first);
  const id=randomUUID();
  const input={...r,inputSeq:1,data:encode('合成输入')};
  assert.equal((await b.ok('write',input,{id})).ack,1);
  assert.equal((await b.ok('write',input,{id})).ack,1);
  assert.equal(f.channels[0].writes.length,1);
  assert.equal((await b.ok('resize',{...r,inputSeq:2,cols:100,rows:20})).ack,2);
  const screen=await b.ok('read',{...r,after:0});
  assert.ok(screen.data===encode('回环'));
  assert.ok(f.messages.length>=2 && f.messages.every(m=>m.deviceId===b.grant.deviceId && !m.data));
  const r2=ref(await b.ok('attach',{terminalId:first.terminalId,expectedEpoch:first.epoch}));
  assert.equal((await b.term('close',r)).status,410);
  assert.equal((await b.ok('close',r2)).state,'closed');
  assert.equal(f.channels[0].closed,1);
});

test('四类签发范围在两个开关切换后只取交集，助手维护不因终端变化丢失或扩权',t=>{
  const f=fixture(t);
  const root=privateDir(f.root);
  const hostId=randomUUID(),fingerprint=token(),project=workspace(root,f.dir);
  const config=(permissions,extra={})=>createAccess({root,hostId,fingerprint,
    grant:{...project,trust:false,agents:['CODEX'],permissions,...extra}});
  const rows=[];
  const sets=[['chat'],['chat','terminal'],['chat','install'],['chat','install','terminal']];
  for(const permissions of sets) {
    const access=config(permissions);
    try {
      const {link}=access.issue('127.0.0.1',48428,{terminal:permissions.includes('terminal')});
      const d=access.pair({invite:new URL(link).hash.split('.')[1],name:'同名'});
      rows.push({...d,header:'Bearer '+d.deviceId+'.'+d.secret,permissions});
    } finally {access.close();}
  }
  for(const permissions of sets) {
    const access=config(permissions);
    try {
      for(const d of rows) {
        const {issuedPermissions,grant}=access.authorize(d.header);
        const expected=permissions.filter(p=>d.permissions.includes(p));
        assert.deepEqual([...issuedPermissions].sort(),[...d.permissions].sort());
        assert.deepEqual([...grant.permissions].sort(),[...expected].sort());
        assert.equal(access.canMaintain(d.deviceId,d.revision,'CODEX'),expected.includes('install'));
        assert.equal(access.canMaintain(d.deviceId,d.revision,'PI'),false);
        assert.equal(access.canTerminal(d.deviceId,d.revision,project.workspaceId,project.cwd),expected.includes('terminal'));
        assert.equal(access.canTerminal(d.deviceId,randomUUID(),project.workspaceId,project.cwd),false);
        assert.equal(access.canTerminal(d.deviceId,d.revision,randomUUID(),project.cwd),false);
      }
    } finally {access.close();}
  }
  for(const extra of [{trust:true},{agents:['PI']},{permissions:['chat','files.read']}]) {
    const access=config(['chat'],extra);
    try {for(const d of rows) assert.throws(()=>access.authorize(d.header),{code:'stale'});}
    finally {access.close();}
  }
});

test('关闭与无界面保留原授权和历史，不向助手下发终端与维护权限',async t=>{
  const f=fixture(t);
  const active=await f.start();
  const phone=await f.pair(true);
  const created=await phone.call('session.create',{workspaceId:phone.grant.workspaceId},{agentId:'CODEX'});
  assert.equal(created.status,200);
  const session={agentId:'CODEX',sessionId:created.result.sessionId};
  const sent=await phone.call('task.send',{text:'合成请求',expectedSeq:0},{...session,taskId:randomUUID()});
  assert.equal(sent.status,200);
  for(let i=0;i<100 && !f.launches.length;i++) await delay(10);
  assert.deepEqual(f.launches,[['chat']]);
  const pending=await phone.ok('request',size);
  await active.terminal.approve(pending.terminalId);
  const stale=new URL(active.pair({terminal:true}).link).hash.split('.')[1];
  await active.disableTerminal();
  assert.equal(f.channels[0].closed,1);
  capability(await phone.info(),false,true);
  assert.equal((await phone.term('list')).status,403);
  assert.throws(()=>active.pair({terminal:true}),{code:'unavailable'});
  active.enableTerminal();
  assert.equal((await f.rpc('host.pair',{invite:stale,name:'旧邀请'})).status,403);
  capability(await phone.info(),true);
  assert.deepEqual((await phone.ok('list')).terminals,[]);
  const headless=await f.start({headless:true});
  assert.throws(()=>headless.pair({terminal:true}),{code:'unavailable'});
  assert.throws(()=>headless.enableTerminal(),{code:'unavailable'});
  const silent=await phone.info();
  capability(silent,false,true);
  assert.equal(silent.capabilities.includes('install'),false);
  assert.equal((await phone.term('request',size)).status,403);
  const history=await phone.call('sessions.page',{archived:false,limit:10});
  assert.equal(history.status,200);
  assert.ok(JSON.stringify(history.result).includes(session.sessionId));
  const plain=await f.start({permissions:['chat']});
  capability(await phone.info(),false,true);
  assert.ok(plain.enableTerminal().available);
  capability(await phone.info(),true);
  assert.equal((await phone.info()).capabilities.includes('install'),false);
  assert.equal((await phone.call('session.events',{},session)).status,200);
});

test('未显式前台、缺依赖或未选终端时都不能签发终端权限，也不影响普通聊天',async t=>{
  const f=fixture(t);
  const detached=await f.start({foreground:false});
  const a=await f.pair();
  capability(await a.info(),false);
  assert.throws(()=>detached.enableTerminal(),{code:'unavailable'});
  assert.throws(()=>detached.pair({terminal:true}),{code:'unavailable'});
  const plain=await f.start({permissions:['chat']});
  const b=await f.pair();
  capability(await b.info(),false);
  assert.throws(()=>plain.pair({terminal:true}),{code:'unavailable'});
  f.runtime.probe=()=>({available:false,reason:'dependency'});
  const missing=await f.start();
  assert.equal(missing.terminal.reason,'dependency');
  assert.throws(()=>missing.pair({terminal:true}),{code:'unavailable'});
  capability(await b.info(),false);
  assert.equal((await b.call('host.agents')).status,200);
});

test('两部同名手机互相隔离。撤销配对和停止 Host 清理自己的等待、输出与终端',async t=>{
  const f=fixture(t);
  const server=await f.start();
  const a=await f.pair(true),b=await f.pair(true);
  const open=async phone=>{
    const p=await phone.ok('request',size);
    await server.terminal.approve(p.terminalId);
    return ref(await phone.ok('attach',{terminalId:p.terminalId,expectedEpoch:0}));
  };
  const ar=await open(a),br=await open(b);
  assert.equal((await b.term('read',{...ar,after:0})).status,404);
  assert.equal((await a.term('close',br)).status,404);
  const wait=a.term('read',{...ar,after:0,waitMs:10000});
  await delay(60);
  assert.equal((await a.call('host.revoke')).status,200);
  const blocked=await wait;
  assert.ok(blocked.status>=400 && !blocked.result);
  assert.equal(f.channels[0].closed,1);
  assert.equal(f.channels[1].closed,0);
  assert.equal((await a.term('list')).status,403);
  f.channels[1].push('在用');
  assert.ok((await b.ok('read',{...br,after:0})).data===encode('在用'));
  const pending=await b.ok('request',size);
  assert.equal(pending.state,'pending');
  await Promise.all([server.close(),server.close()]);
  assert.equal(f.channels[1].closed,1);
  assert.deepEqual(server.terminal.list(),[]);
  await assert.rejects(server.terminal.approve(pending.terminalId),{code:'unavailable'});
});

// 单独的显式开关，绝不使用用户日常的 Host 配对目录和模块。
if(process.env.DOUYA_TEST_PTY==='isolated') {
  test('官方 node-pty 经实际 HTTPS 配对、申请、授权、输入、补读和撤销', {timeout:65000},async t=>{
    const fixtureDir=process.env.DOUYA_TEST_PTY_DIR;
    assert.ok(typeof fixtureDir==='string' && path.isAbsolute(fixtureDir));
    const f=fixture(t);
    const from=path.join(fixtureDir,'terminal-runtime','node_modules','node-pty');
    const local=path.join(privateDir(f.root),'terminal-runtime','node_modules','node-pty');
    const target=process.platform==='linux'?'build/Release':'prebuilds/'+process.platform+'-'+process.arch;
    fs.mkdirSync(local,{recursive:true,mode:0o700});
    for (const sub of ['package.json','lib',target]) {
      fs.cpSync(path.join(from,sub),path.join(local,sub),{recursive:true,errorOnExist:true});
    }
    if(process.platform==='darwin') fs.chmodSync(path.join(local,target,'spawn-helper'),0o700);
    const server=await f.start({newTerminal:require('../terminal.cjs').createTerminal});
    assert.ok(server.terminal.available,'需要已验证的官方 PTY 模块');
    const phone=await f.pair(true);
    const other=await f.pair();
    capability(await phone.info(),true);
    capability(await other.info(),false);
    const pending=await phone.ok('request',size);
    assert.equal(pending.state,'pending');
    assert.equal((await other.term('close',ref(pending))).status,403);
    assert.equal((await server.terminal.approve(pending.terminalId)).state,'running');
    const first=ref(await phone.ok('attach',{terminalId:pending.terminalId,expectedEpoch:0}));
    await phone.ok('resize',{...first,inputSeq:1,cols:91,rows:27});
    const windows=process.platform==='win32';
    // 拆开标记，输入回显本身不能令验收通过。
    const input=windows?'set SYNMARK=TTY\recho DY_%SYNMARK%_YES\r':
      "if [ -t 0 ] && [ -t 1 ]; then stty size; printf '\\nDY_%s_YES\\n' TTY; fi\r";
    const req={...first,inputSeq:2,data:encode(input)};
    const id=randomUUID();
    assert.equal((await phone.ok('write',req,{id})).ack,2);
    assert.equal((await phone.ok('write',req,{id})).ack,2);
    const next=await phone.ok('attach',{terminalId:first.terminalId,expectedEpoch:first.epoch});
    assert.equal(next.ack,2);
    assert.equal((await phone.term('read',{...first,after:0})).status,410);
    let after=0,body='';
    for(let n=0;n<30;n++) {
      const screen=await phone.ok('read',{...ref(next),after,waitMs:500});
      assert.equal(screen.lost,false);
      after=screen.next;
      body+=Buffer.from(screen.data,'base64').toString('utf8');
      if(body.includes('DY_TTY_YES')) break;
    }
    assert.ok(body.includes('DY_TTY_YES') && (windows || /\b27 91\b/.test(body)),'未收到原生终端的合成标记或尺寸');
    assert.equal((await phone.call('host.revoke')).status,200);
    assert.deepEqual(server.terminal.list(),[]);
    assert.equal((await phone.term('list')).status,403);
    assert.equal((await other.call('host.agents')).status,200);
    await server.close();
  });
}

test('电脑交互参数默认关闭，拒绝无界面启用，邀请只能在当前电脑明确允许后发放',async()=>{
  assert.equal(parse([])['allow-terminal'],undefined);
  assert.equal(parse(['--allow-terminal'])['allow-terminal'],true);
  assert.throws(()=>parse(['--headless','--workspace',path.resolve('.'),'--agents','PI','--allow-terminal']));
  assert.throws(()=>parse(['--allow-terminal','--allow-terminal']));
  assert.throws(()=>parse(['--allow-terminal','--install','PI']));
  const ui=require('../terminal-ui.cjs');
  const out=[];
  let prompts=0;
  const disabled={terminal:{available:false}};
  assert.deepEqual(await ui.invitation(disabled,()=>{throw Error('disabled');}),{terminal:false});
  const enabled={terminal:{available:true}};
  assert.deepEqual(await ui.invitation(enabled,async q=>{prompts++;out.push(q);return '';}),{terminal:false});
  assert.deepEqual(await ui.invitation(enabled,async q=>{prompts++;out.push(q);return 'y';}),{terminal:true});
  assert.equal(prompts,2);
  assert.ok(out.every(s=>s.includes('终端')));
});

test('电脑确认锁定原申请，拒绝误按回车与迟到批准，停用前明确确认',async()=>{
  const ui=require('../terminal-ui.cjs');
  const first={terminalId:randomUUID(),deviceId:randomUUID(),state:'pending',cols:80,rows:24};
  const second={...first,terminalId:randomUUID(),deviceId:randomUUID()};
  const jobs=[first];
  const ok=[],denied=[],stopped=[],log=[];
  let disabled=0;
  const terminal={available:true,list:()=>[...jobs],approve:async id=>{ok.push(id);return {state:'running'};},
    deny:id=>{denied.push(id);},stop:async id=>{stopped.push(id);}};
  const server={terminal,grant:{cwd:'合成项目'},devices:()=>[first,second].map(j=>({name:'同名',id:j.deviceId})),
    async disableTerminal(){disabled++;}};
  const menu=(...steps)=>ui.menu(server,async q=>{
    log.push(q);
    const step=steps.shift();
    if(typeof step==='function') return step();
    assert.notEqual(step,undefined);
    return step;
  },s=>log.push(s));
  await menu('1','');
  assert.deepEqual(denied,[first.terminalId]);
  await menu('1',()=>{jobs.unshift(second);return first.terminalId.slice(0,8);});
  assert.deepEqual(ok,[first.terminalId]);
  assert.ok(log.some(s=>s.includes('合成项目')) && log.some(s=>s.includes(first.deviceId.slice(0,8))));
  assert.ok(log.some(s=>s.includes('普通用户')));
  jobs[1]={...first,state:'running'};
  await menu('2','');
  assert.deepEqual(stopped,[]);
  await menu('2','y');
  assert.deepEqual(stopped,[first.terminalId]);
  await menu('off','');
  assert.equal(disabled,0);
  await menu('off','y');
  assert.equal(disabled,1);
});

test('电脑前台授权提示默认否，组件异常明确报错且不自动安装',async()=>{
  const ui=require('../terminal-ui.cjs');
  const output=[];
  let enabled=0;
  const server={grant:{cwd:'临时项目'},terminal:{available:false,reason:'disabled'},
    enableTerminal(){enabled++;return {available:false,reason:'dependency'};}};
  const choose=answer=>ui.menu(server,async()=>answer,s=>output.push(s));
  await choose('');
  assert.equal(enabled,0);
  await choose('y');
  assert.equal(enabled,1);
  assert.ok(output.some(x=>x.includes('node-pty') && x.includes('TERMINAL.md')));
});

test('缺少组件只在电脑 t 菜单内提供一次安装入口，取消和已存在的异常组件都不会被替换',async()=>{
  const ui=require('../terminal-ui.cjs');
  let count=0,approved=false;
  const server={grant:{cwd:'临时项目'},terminal:{available:false,reason:'disabled'},
    enableTerminal(){return this.terminal={available:approved,reason:approved?'':'dependency'};}};
  const menu=ok=>ui.menu(server,async()=>'y',()=>{},async()=>{count++;return approved=ok;});
  await menu(false);
  assert.equal(count,1);
  assert.equal(server.terminal.available,false);
  await menu(true);
  assert.equal(count,2);
  assert.equal(server.terminal.available,true);
  server.terminal={available:false,reason:'invalid_package'};
  server.enableTerminal=()=>server.terminal;
  await menu(true);
  assert.equal(count,2);
});

test('已有配对临时申请只对这台手机有效，仍须逐次批准，退出与停用立即失效',async t=>{
  const f=fixture(t);
  const server=await f.start();
  const a=await f.pair(), b=await f.pair(), remembered=await f.pair(true);
  const id=a.grant.deviceId;
  const ui=require('../terminal-ui.cjs');
  const outputs=[];
  const approval=async(...steps)=>ui.menu(server,async()=>steps.shift()??'',s=>outputs.push(s));
  const code=id.slice(0,8);
  await approval('a',code,'');
  capability(await a.info(),false);
  await approval('a',code.slice(0,6),'y');
  capability(await a.info(),false);
  assert.equal((await a.term('grant')).status,422);
  await approval('a',code.toUpperCase(),'y');
  const current=await a.info();
  capability(current,true,false);
  assert.equal(current.terminalDeviceId,id);
  assert.equal(current.revision,a.grant.revision);
  assert.deepEqual(current.permissions,a.grant.permissions);
  assert.ok(outputs.some(s=>s.includes('刷新电脑能力')));
  capability(await b.info(),false);
  assert.equal((await b.info()).terminalDeviceId,undefined);
  assert.equal((await b.term('request',size)).status,403);
  const pending=await a.ok('request',size);
  assert.equal(pending.state,'pending');
  assert.equal(f.channels.length,0);
  await server.terminal.approve(pending.terminalId);
  assert.equal(f.channels.length,1);
  const created=await a.call('session.create',{workspaceId:a.grant.workspaceId},{agentId:'CODEX'});
  assert.equal(created.status,200);
  const session={agentId:'CODEX',sessionId:created.result.sessionId};
  assert.equal((await a.call('task.send',{text:'合成请求',expectedSeq:0},{...session,taskId:randomUUID()})).status,200);
  for(let i=0;i<100&&!f.launches.length;i++) await delay(10);
  assert.deepEqual(f.launches,[['chat']]);
  await server.disableTerminal();
  assert.equal(f.channels[0].closed,1);
  assert.throws(()=>server.allowTerminal(id),{code:'unavailable'});
  server.enableTerminal();
  capability(await remembered.info(),true);
  capability(await a.info(),false);
  assert.equal((await a.info()).terminalDeviceId,undefined);
  assert.equal((await a.term('request',size)).status,403);
  server.allowTerminal(id);
  capability(await a.info(),true,false);
  const next=await f.start();
  capability(await a.info(),false);
  assert.equal((await a.call('session.events',{},session)).status,200);
  next.allowTerminal(id);
  assert.equal(await next.revoke(id),true);
  assert.throws(()=>next.allowTerminal(id),{code:'not_found'});
  assert.equal((await a.term('request',size)).status,403);
  const quiet=await f.start({headless:true});
  assert.throws(()=>quiet.allowTerminal(b.grant.deviceId),{code:'unavailable'});
});

test('授权须完整输入手机编号并再次确认，编号冲突或等待时撤销都不会选错手机',async()=>{
  const ui=require('../terminal-ui.cjs');
  const phone={id:randomUUID(),name:'同名'};
  const code=phone.id.slice(0,8);
  const devices=[phone,{id:code+randomUUID().slice(8),name:phone.name}];
  const seen=[];
  const server={grant:{cwd:'合成项目'},terminal:{available:true,list:()=>[]},
    devices:()=>devices.slice(),allowTerminal:id=>seen.push(id)};
  const menu=(...answers)=>ui.menu(server,async()=>{const a=answers.shift();return typeof a==='function'?a():a??'';},()=>{});
  await menu('a',code,'y');
  assert.deepEqual(seen,[]);
  devices.pop();
  await menu('a',code,()=>{devices.pop();return 'y';});
  assert.deepEqual(seen,[]);
  devices.push(phone);
  await menu('a',code,'y');
  assert.deepEqual(seen,[phone.id]);
});
