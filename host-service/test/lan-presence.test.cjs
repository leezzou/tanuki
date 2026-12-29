// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {EventEmitter} = require('node:events');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const {randomUUID} = require('node:crypto');
const {createAccess} = require('../access.cjs');
const {workspace} = require('../identity.cjs');
const {menu,confirmation,parse} = require('../host.cjs');
const {createPresence} = require('../lan-presence.cjs');

const address='192.168.22.15', port=49876;
const nic=(ip=address,mask='255.255.255.0')=>({family:'IPv4',address:ip,netmask:mask,internal:false});

// 所有时钟、网卡和 UDP 操作都在内存中模拟，测试从不打开真实端口或加入组播组。
function sample(options={}) {
  let time=0, wall=0;
  const alarms=new Set(), sockets=[], lines=[], frames=[];
  const clock={now:()=>time,wall:()=>time+wall,
    set(fn,ms){const item={at:time+ms,fn};alarms.add(item);return item;},
    clear(item){alarms.delete(item);}};
  function advance(ms) {
    const end=time+ms;
    while (alarms.size) {
      const alarm=[...alarms].sort((a,b)=>a.at-b.at)[0];
      if (alarm.at>end) break;
      time=alarm.at;
      alarms.delete(alarm);
      alarm.fn();
    }
    time=end;
  }
  const env={paired:true,cards:{en0:[nic(options.address)]},sockets,lines,frames,alarms,advance,
    jump(ms){wall+=ms;}};
  const socket=type=>{
    const s=Object.assign(new EventEmitter(),{
      type,closed:false,
      bind(binding,onBound) {
        this.binding=binding;
        if (options.error==='bind') throw Error('本地测试');
        if (options.stall==='bind') { this.onBound=onBound; return; }
        onBound();
      },
      address(){return {...this.binding,family:'IPv4',...options.bound};},
      setMulticastInterface(ip) {
        if (options.error==='route') throw Error('本地测试');
        this.route=ip;
      },
      setMulticastTTL(n){this.ttl=n;},
      send(bytes,to,group,done) {
        if (options.error==='send') return done(Error('本地测试'));
        frames.push({bytes,time,to,group,ttl:this.ttl,route:this.route});
        if (options.stall==='send') {this.ack=done;return;}
        done(null,bytes.length);
      },
      close(){this.closed=true;this.emit('close');},
    });
    sockets.push(s);
    return s;
  };
  env.create=options=>createPresence(options,{clock,interfaces:()=>env.cards,socket});
  const offer=env.create({address,port,...options,paired:()=>env.paired});
  const ui={print:text=>lines.push(text),ask:async()=>{throw Error('不应要求确认');},stopped:()=>false};
  env.ui=ui;
  env.toggle=async (answer='y')=>offer.toggle({...ui,ask:async q=>{
    lines.push(q);
    return typeof answer==='function'?answer():answer;
  }},confirmation);
  env.offer=offer;
  return env;
}

// 逐字段独立拆出完整记录，避免只查文本导致漏掉多余记录或稳定标识。
function decode({bytes:b,to,group,route,ttl},life) {
  assert.deepEqual([route,to,group,ttl],[address,5353,'224.0.0.251',255]);
  let pos=0;
  const word=()=>{const n=b.readUInt16BE(pos);pos+=2;return n;};
  const name=()=>{
    let text='';
    while (b[pos]) {
      const n=b[pos++];
      assert.ok(n<=63);
      text+=b.toString('ascii',pos,pos+n)+'.';
      pos+=n;
    }
    pos++;
    return text;
  };
  assert.deepEqual(Array.from({length:6},word),[0,0x8400,0,1,0,3]);
  const service='_douya-host._tcp.local.';
  function record(owner,type,read) {
    assert.equal(name(),owner);
    assert.equal(word(),type);
    assert.equal(word(),type===12?1:0x8001);
    assert.equal(b.readUInt32BE(pos),life);
    pos+=4;
    const size=word(),end=pos+size;
    const value=read();
    assert.equal(pos,end);
    return value;
  }
  const instance=record(service,12,name);
  assert.match(instance,/^Douya-\d{6}\._douya-host\._tcp\.local\.$/);
  const target=record(instance,33,()=>{
    assert.deepEqual([word(),word(),word()],[0,0,port]);
    return name();
  });
  assert.match(target,/^dy-[0-9a-f]{20}\.local\.$/);
  record(instance,16,()=>{assert.deepEqual(b.subarray(pos,pos+4),Buffer.from('\x03v=1'));pos+=4;});
  record(target,1,()=>{assert.equal([...b.subarray(pos,pos+4)].join('.'),address);pos+=4;});
  assert.equal(pos,b.length);
  return {instance,target};
}

test('默认关闭，拒绝、退出或未配对都不创建套接字，无命令行开关',async()=>{
  const f=sample();
  f.advance(120000);
  assert.equal(f.alarms.size,0);
  await f.toggle('');await f.toggle('n');await f.toggle('l');
  f.paired=false;
  await f.offer.toggle(f.ui,confirmation);
  assert.ok(f.lines.at(-1).includes('配对'));
  f.paired=true;
  await f.toggle(()=>{f.paired=false;return 'y';});
  assert.equal(f.sockets.length,0);
  assert.throws(()=>parse(['--headless','--nearby']));
});

test('只允许单网卡、有效私网单播、连续子网掩码及服务的真实端口',async()=>{
  for (const ip of ['0.0.0.0','127.0.0.1','10.0.0.0','10.0.0.255','169.254.0.1','172.15.2.3','172.32.0.5',
    '192.0.2.1','100.64.22.2','224.0.0.251','::1','fd12::1','192.168.001.004']) {
    const f=sample({address:ip});
    await f.offer.toggle(f.ui,confirmation);
    assert.equal(f.sockets.length,0,ip);
  }
  for (const cards of [{},null,{en0:[nic()],eth0:[nic()]},{utun2:[nic()]},{en0:[{...nic(),internal:true}]},
    {en0:[nic(address,'255.0.255.0')]},{en0:[nic(address,'255.0.0.0')]},{en0:[nic(address,'255.255.255.255')]},
    {en0:[nic(address,'255.255.255.240')]},{en0:[{...nic(),cidr:address+'/16'}]}]) {
    const f=sample();
    f.cards=cards;
    await f.offer.toggle(f.ui,confirmation);
    assert.equal(f.sockets.length,0);
  }
  for (const id of [0,-1,65536,123.4]) {
    const f=sample({port:id});
    await f.offer.toggle(f.ui,confirmation);
    assert.equal(f.sockets.length,0);
  }
  for (const [name,ip] of [['en0',address],['Wi-Fi','172.16.0.1'],['以太网 2','172.31.255.254'],['enp6s0','10.0.0.1']]) {
    const f=sample({address:ip});
    f.cards={[name]:[nic(ip)],eth3:[nic('10.11.12.13')]};
    await f.toggle();
    assert.equal(f.frames[0].route,ip);
    await f.offer.stop();
  }
});

test('只发四项 DNS-SD 记录，退避六次，60 秒时发告别并清理',async()=>{
  const f=sample();
  await f.toggle('yes');
  const s=f.sockets[0];
  assert.deepEqual(s.type,{type:'udp4',reuseAddr:true});
  assert.deepEqual(s.binding,{address,port:5353,exclusive:true});
  assert.equal(s.listenerCount('message'),0);
  const before=decode(f.frames[0],60);
  assert.ok(f.lines.some(line=>line.includes(before.instance.slice(6,12))));
  assert.ok(f.lines.some(line=>line.includes('60') && line.includes('端口')));
  f.advance(59999);
  assert.deepEqual(f.frames.map(x=>x.time),[0,1000,3000,7000,15000,31000]);
  for (const frame of f.frames) assert.deepEqual(decode(frame,60-frame.time/1000),before);
  f.advance(1);
  assert.equal(f.frames.length,7);
  assert.deepEqual(decode(f.frames[6],0),before);
  assert.ok(s.closed);
  assert.equal(f.alarms.size,0);
  await f.toggle();
  const after=decode(f.frames[7],60);
  assert.notEqual(after.instance,before.instance);
  assert.notEqual(after.target,before.target);
  await f.offer.toggle(f.ui,confirmation);
  assert.deepEqual(decode(f.frames[8],0),after);
  assert.ok(f.lines.at(-1).includes('再次输入 l') && f.lines.at(-1).includes('按 y') &&
    f.lines.at(-1).includes('新编号'));
  await f.offer.stop();
  f.advance(90000);
  assert.equal(f.frames.length,9);
  assert.equal(f.alarms.size,0);
});

test('确认期间或运行中换网立即停，绝不切换接口或向新网络补发',async()=>{
  const f=sample();
  await f.toggle(()=>{f.cards={eth1:[nic()]};return 'y';});
  assert.equal(f.sockets.length,0);
  await f.toggle();
  f.cards={eth1:[nic(address,'255.255.0.0')]};
  f.advance(1000);
  assert.equal(f.frames.length,1);
  assert.ok(f.sockets[0].closed);
  assert.equal(f.alarms.size,0);
});

test('配对撤销、系统休眠和异常均停止，过期后不补发',async()=>{
  for (const why of ['revoke','sleep','error','close']) {
    const f=sample();
    await f.toggle();
    if (why==='revoke') {f.paired=false;f.offer.recheck();}
    if (why==='sleep') f.jump(250000);
    if (why==='error') f.sockets[0].emit('error',Error('本地测试'));
    if (why==='close') f.sockets[0].close();
    f.advance(120000);
    assert.ok(f.sockets[0].closed);
    assert.equal(f.alarms.size,0);
    assert.ok(f.frames.length<=2);
    if (f.frames.length===2) decode(f.frames[1],0);
    if (why==='revoke') assert.equal(f.frames.length,2);
    assert.ok(!f.lines.some(line=>line.includes('本地测试')));
  }
});

test('绑定错误、接口失效、发送超时、迟到回调均不展示成功，不退回其他地址',async()=>{
  for (const options of [{error:'bind'},{error:'route'},{error:'send'},{bound:{address:'0.0.0.0'}},
    {bound:{port:3000}},{stall:'bind'},{stall:'send'}]) {
    const f=sample(options);
    await f.toggle();
    f.advance(6000);
    const s=f.sockets[0];
    s.onBound?.();
    s.ack?.(null,f.frames[0]?.bytes.length);
    f.advance(120000);
    assert.equal(f.sockets.length,1);
    assert.ok(s.closed);
    assert.ok(f.lines.some(line=>line.includes('未能')));
    assert.ok(!f.lines.some(line=>/编号\s*\d{6}/.test(line)));
    assert.equal(f.alarms.size,0);
  }
});

test('交互菜单需要 l 后再确认，l 立即停止，n 只看地址',async()=>{
  const f=sample();
  const server={address,port,presence:f.offer,devices:()=>[{}],stats:()=>({}),maintenance:{list:()=>[]},
    terminal:{list:()=>[]},pair(){throw Error('不应生成邀请');}};
  const actions=['n','l','','l','y','l','q'];
  await menu({server,config:{agents:['PI']},memory:{}},{...f.ui,offers:()=>[address],ask:async q=>{
    assert.ok(actions.length,q);
    f.lines.push(q);
    return actions.shift();
  }});
  assert.deepEqual(actions,[]);
  assert.equal(f.sockets.length,1);
  assert.equal(f.frames.length,2);
  decode(f.frames[1],0);
  assert.equal(f.alarms.size,0);
});

test('旧工作区或权限范围的有效记录不能代替本次真实配对',t=>{
  const dir=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'douya-presence-')));
  const root=path.join(dir,'private'),project=path.join(dir,'project');
  for (const p of [root,project]) fs.mkdirSync(p,{mode:0o700});
  const hostId=randomUUID(),fingerprint='z'.repeat(43);
  const grant={...workspace(root,project),trust:true,agents:['CODEX'],permissions:['chat']};
  let access=createAccess({root,hostId,fingerprint,grant});
  t.after(()=>{access.close();fs.rmSync(dir,{recursive:true,force:true});});
  const issue=()=>new URL(access.issue(address,port).link).hash.split('.')[1];
  const invite=issue();
  assert.equal(access.hasCurrentPairing(),false);
  const first=access.pair({invite,name:'合成设备'});
  const second=access.pair({invite:issue(),name:'合成设备'});
  assert.equal(access.hasCurrentPairing(),true);
  access.close();
  access=createAccess({root,hostId,fingerprint,grant:{...grant,agents:['PI']}});
  assert.equal(access.list().length,2);
  assert.equal(access.hasCurrentPairing(),false);
  access.close();
  access=createAccess({root,hostId,fingerprint,grant});
  access.revoke(first.deviceId);
  assert.equal(access.hasCurrentPairing(),true);
  access.revoke(second.deviceId);
  assert.equal(access.hasCurrentPairing(),false);
});

test('已交给系统的首包尚未确认时手动关闭，补发告别且迟到的确认不能重启',async()=>{
  const f=sample({stall:'send'});
  await f.toggle();
  const first=f.sockets[0].ack;
  const stopped=f.offer.stop();
  f.advance(250);
  await stopped;
  assert.equal(f.frames.length,2);
  decode(f.frames[1],0);
  first(null,f.frames[0].bytes.length);
  f.advance(60000);
  assert.equal(f.frames.length,2);
  assert.ok(f.sockets[0].closed);
  assert.equal(f.alarms.size,0);
  assert.ok(!f.lines.some(line=>/编号\s*\d{6}/.test(line)));
});

test('合成电脑服务只允许前台开启，绑定实际监听端口，撤销最后授权和退出都关闭公告',async t=>{
  const {compileFunction}=require('node:vm');
  const source=fs.readFileSync(path.join(__dirname,'../service.cjs'),'utf8');
  const load=compileFunction(source,['module','require']);
  const dir=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'douya-offer-')));
  const root=path.join(dir,'private'),project=path.join(dir,'project');
  for (const p of [root,project]) fs.mkdirSync(p,{mode:0o700});
  const f=sample();
  const table={exports:{}};
  const hostId=randomUUID(),fingerprint='y'.repeat(43);
  let access,https,server;
  const bindings=[];
  // 使用真实服务的授权、撤销及清理逻辑，替换证书、操作系统检查、网络和任务执行边界。
  load(table,k=>{
    if (k==='node:https') return {createServer(){
      return https=Object.assign(new EventEmitter(),{
        listen(binding){ bindings.push(binding);this.listening=true;queueMicrotask(()=>this.emit('listening')); },
        setTimeout(){},closeAllConnections(){},address:()=>({address,port}),
        close(done){this.listening=false;done();},
      });
    }};
    if (k==='./identity.cjs') return {workspace,standardUser(){},privateDir:p=>p,identity:()=>({hostId,fingerprint,options:{}})};
    if (k==='./access.cjs') return {createAccess:args=>access=createAccess(args)};
    if (k==='./lan-presence.cjs') return {createPresence:args=>f.create(args)};
    return k.startsWith('./') ? require('../'+k.slice(2)) : require(k);
  });
  const idle=()=>({close(){},revoke(){}});
  const start=extra=>table.exports.startHost({root,port:0,address,dir:project,label:'合成电脑',
    adapters:{discover:async()=>[{id:'CODEX',available:true}]},newSessions:idle,newTerminal:idle,newMaintenance:idle,...extra});
  t.after(async()=>{await server?.close();fs.rmSync(dir,{recursive:true,force:true});});
  server=await start({foreground:true});
  const pair=()=>access.pair({invite:new URL(server.pair().link).hash.split('.')[1],name:'合成设备'});
  const one=pair(),two=pair();
  const on=()=>server.presence.toggle({...f.ui,ask:async()=> 'y'},confirmation);
  assert.equal(f.sockets.length,0);
  await on();
  decode(f.frames[0],60);
  await server.revoke(one.deviceId);
  assert.ok(server.presence.active);
  await server.revoke(two.deviceId);
  assert.ok(!server.presence.active);
  decode(f.frames[1],0);
  assert.equal(https.listening,true);
  assert.deepEqual(bindings,[{host:address,port:0,exclusive:true}]);
  pair();
  await on();
  await server.close();
  assert.equal(f.frames.length,4);
  decode(f.frames[3],0);
  for (const extra of [{headless:true,foreground:true},{foreground:false}]) {
    server=await start(extra);
    assert.equal(server.presence,undefined);
    assert.equal(server.devices().length,1);
    await server.close();
  }
  assert.equal(f.frames.length,4);
  assert.equal(f.alarms.size,0);
});
