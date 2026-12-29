// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const {parse, addresses, suggestAddress, openHost, menu, folderText} = require('../host.cjs');
const {workspace} = require('../identity.cjs');

const homeAddress = '192.168.88.9';
const otherAddress = '10.0.0.10';
const network = (...values) => ({synthetic: values.map(address => ({family:'IPv4',internal:false,address}))});

// 使用私有合成项目和模拟服务，测试路径不接触已有登录、网络接口或安装内容。
function sample(t) {
  const base = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'douya restart ')));
  const root = path.join(base,'private');
  const dir = path.join(base,'示例 文件 夹');
  fs.mkdirSync(root,{mode:0o700});
  fs.mkdirSync(dir,{mode:0o700});
  t.after(() => fs.rmSync(base,{recursive:true,force:true}));
  const runs = [];
  const lines = [];
  const prompts = [];
  const ops = [];
  let input = [];
  const ui = {
    root, label:'测试电脑', defaultLaunch:true, stopped:() => false,
    print:message => lines.push(message),
    ask:async question => {
      prompts.push(question);
      assert.ok(input.length,'收到意外的询问 '+question);
      const next = input.shift();
      return typeof next === 'function' ? next() : next;
    },
    offers:() => addresses(network(homeAddress)),
    discover:async ({agents,cwd}) => {
      assert.ok(agents.some(x=>x==='CODEX' || x==='PI'));
      assert.equal(cwd,dir);
      ops.push('discover');
      return [
        {id:'CODEX',name:'Codex',version:'1.0.0',available:true},
        {id:'PI',name:'Pi',version:'1.0.0',available:true},
      ].filter(row => agents.includes(row.id));
    },
    async start(config) {
      const {root,dir,agents,permissions,address,port,allowExtensions} = config;
      runs.push(config);
      return {
        address,port,grant:{...workspace(root,dir), agents, trust:allowExtensions,
          permissions:permissions.filter(item => item!=='terminal')},
        initial:[],terminal:{available:false,list:() => []},maintenance:{list:() => []},
        stats:() => ({active:0}),devices:() => [],
        pair() { ops.push('pair'); throw Error('unexpected invite'); },
        async close() { ops.push('close'); },
      };
    },
  };
  const steps = async (entries,fn) => {
    input = entries.slice();
    prompts.length = lines.length = 0;
    const result = await fn();
    assert.deepEqual(input,[]);
    return result;
  };
  const open = (stepsList,args=[]) => {
    ui.defaultLaunch = args.length === 0;
    return steps(stepsList, () => openHost(parse(args),ui));
  };
  const use = (session,...actions) => steps(actions,() => menu(session,ui));
  return {base,root,dir,ui,open,use,prompts,lines,ops,runs,
    record:path.join(root,'startup-profile.json'),
    detailed:(last='s') => ['"'+dir+'"','y','1, 2','1','2',last],
    initial:(last='s') => ['"'+dir+'"','c','y','1, 2','1','2',last]};
}

test('只选系统安装的 Qwen 和 OpenCode 时不授予安装申请，启动前说明文件确认范围',async t=>{
  const f=sample(t);
  f.ui.discover=async()=>[
    {id:'QWEN',name:'Qwen Code',version:'0.32.0',available:true},
    {id:'OPENCODE',name:'OpenCode',version:'2.6.7',available:true},
  ];
  const session=await f.open(f.initial());
  assert.ok(session);
  assert.deepEqual(f.runs[0].agents,['QWEN','OPENCODE']);
  assert.deepEqual(f.runs[0].permissions,['chat','files.read']);
  assert.equal(f.runs[0].allowExtensions,true);
  assert.ok(f.lines.some(line=>line.includes('读取文件需逐次确认')));
  await f.open(['y']);
  assert.deepEqual(f.runs[1].permissions,f.runs[0].permissions);
  assert.deepEqual(f.runs[1].agents,f.runs[0].agents);
});

test('首次启动只在电脑明确选择后记住范围，下一次只核对一次，地址菜单不签发邀请',async t=>{
  const f=sample(t);
  const first=await f.open(f.initial());
  assert.ok(first);
  assert.equal(f.runs.length,1);
  assert.equal(f.runs[0].dir,f.dir);
  assert.deepEqual(f.runs[0].agents,['CODEX','PI']);
  assert.deepEqual(f.runs[0].permissions,['chat','files.read','install']);
  assert.equal(f.runs[0].address,homeAddress);
  assert.equal(f.runs[0].allowExtensions,true);
  assert.ok(fs.existsSync(f.record));
  const firstBytes=fs.readFileSync(f.record);
  await f.use(first,'n','q');
  assert.equal(f.ops.includes('pair'),false);
  assert.match(f.lines.join('\n'),/连接电脑 → 豆芽电脑端 → 更改地址/);
  assert.ok(f.lines.includes(homeAddress+':48428'));
  assert.ok(f.lines.some(s=>s.includes('无需重新配对')));
  assert.equal(await f.open(['']),null);
  assert.equal(f.runs.length,1);
  const second=await f.open(['y']);
  assert.ok(second);
  assert.equal(f.prompts.length,1);
  assert.deepEqual(f.runs[1],f.runs[0]);
  assert.deepEqual(fs.readFileSync(f.record),firstBytes);
  assert.deepEqual(f.ops,['discover']);
});


test('空白不会选择网卡、启动、持久化或自动配对，运行中也能显式记住与忘记',async t=>{
  const f=sample(t);
  assert.equal(await f.open([f.dir,'c','','1','']),null);
  assert.equal(await f.open(f.initial('')),null);
  assert.equal(await f.open(f.initial('n')),null);
  assert.deepEqual(f.runs,[]);
  assert.equal(fs.existsSync(f.record),false);
  const session=await f.open(f.initial('y'));
  assert.equal(fs.existsSync(f.record),false);
  await f.use(session,'s','','q');
  assert.equal(fs.existsSync(f.record),false);
  await f.use(session,'s','y','q');
  assert.ok(fs.existsSync(f.record));
  const pairingMarker=path.join(f.root,'pairing-fixture');
  fs.writeFileSync(pairingMarker,'unchanged');
  await f.use(session,'f','','q');
  assert.ok(fs.existsSync(f.record));
  await f.use(session,'f','y','n','q');
  assert.equal(fs.existsSync(f.record),false);
  assert.equal(fs.readFileSync(pairingMarker,'utf8'),'unchanged');
  assert.equal(f.ops.includes('close'),false);
  assert.equal(f.ops.includes('pair'),false);
  assert.equal(await f.open(['']),null);
  assert.equal(f.runs.length,1);
});

test('换 IP 只接受本次明确选择，旧范围不变，未同意不会改写原记录',async t=>{
  const f=sample(t);
  await f.open(f.initial());
  const first=f.runs[0];
  const bytes=fs.readFileSync(f.record);
  f.ui.offers=()=>addresses(network(otherAddress));
  assert.equal(await f.open(['']),null);
  assert.equal(await f.open(['1','']),null);
  assert.deepEqual(fs.readFileSync(f.record),bytes);
  const second=await f.open(['1','y']);
  assert.equal(f.prompts.length,2);
  assert.deepEqual(f.runs[1],{...first,address:otherAddress});
  assert.deepEqual(fs.readFileSync(f.record),bytes);
  await f.use(second,'n','q');
  assert.ok(f.lines.some(s=>s.includes(otherAddress)));
  assert.ok(!f.lines.some(s=>s.includes(homeAddress)));
  assert.equal(f.ops.includes('pair'),false);
  await f.open(['1','s']);
  assert.equal(JSON.parse(fs.readFileSync(f.record)).address,otherAddress);
  await f.open(['y']);
  assert.equal(f.prompts.length,1);
  assert.deepEqual(f.runs.at(-1),{...first,address:otherAddress});
  f.ui.offers=()=>addresses(network(otherAddress,homeAddress));
  await f.open(['a','2','y']);
  assert.equal(f.runs.at(-1).address,homeAddress);
  assert.equal(JSON.parse(fs.readFileSync(f.record)).address,otherAddress);
  f.ui.offers=()=>addresses(network(homeAddress));
  await f.use(second,'n','p','q');
  assert.ok(f.lines.some(s=>s.includes('不可用')));
  assert.ok(f.lines.some(s=>s.includes('重开')));
  assert.ok(!f.lines.some(s=>s.includes('扫新码')));
  assert.equal(f.ops.includes('pair'),false);
});

test('可在启动前忘记记录，不启动服务，不改变其他文件',async t=>{
  const f=sample(t);
  await f.open(f.initial());
  assert.equal(await f.open(['f','','']),null);
  assert.ok(fs.existsSync(f.record));
  assert.equal(await f.open(['f','y']),null);
  assert.equal(f.runs.length,1);
  assert.equal(fs.existsSync(f.record),false);
  assert.ok(fs.statSync(f.dir).isDirectory());
  assert.equal(f.ops.includes('pair'),false);
});

test('仅写入静态字段，终端、审批、设备标识、请求内容和一次性邀请全部隔离',async t=>{
  const f=sample(t);
  const start=f.ui.start;
  f.ui.start=async config=>{
    const server=await start(config);
    server.credentials={secret:'never-secret-fixture',conversation:'never-body-fixture'};
    server.fingerprint='never-fingerprint-fixture';
    server.hostId='never-host-fixture';
    server.terminal={available:true,list:()=>[]};
    return server;
  };
  await f.open(f.detailed(),['--allow-terminal','--name','测试电脑','--port','45231']);
  assert.ok(f.runs[0].permissions.includes('terminal'));
  const bytes=fs.readFileSync(f.record,'utf8');
  assert.doesNotMatch(bytes,/never-|"terminal"|"(?:secret|token|password|invite|approval|body|device)":/i);
  const stored=JSON.parse(bytes);
  assert.deepEqual(Object.keys(stored).sort(),[
    'version','dir','workspaceId','label','agents','permissions','address','port','allowExtensions',
  ].sort());
  assert.equal(stored.port,45231);
  assert.deepEqual(stored.permissions,['chat','files.read','install']);
  if (process.platform!=='win32') assert.equal(fs.statSync(f.record).mode&0o077,0);
  await f.open(['y']);
  assert.deepEqual(f.runs[1].permissions,['chat','files.read','install']);
  assert.equal(f.runs[1].port,45231);
  assert.equal(f.ops.includes('pair'),false);
});

test('启动失败、取消或返回范围变化时不留新记忆，所有旧记录保留',async t=>{
  const f=sample(t);
  const success=f.ui.start;
  f.ui.start=async()=>{throw Object.assign(new Error('synthetic'),{code:'EADDRINUSE'});};
  await assert.rejects(f.open(f.initial()),{code:'EADDRINUSE'});
  assert.equal(fs.existsSync(f.record),false);
  f.ui.start=success;
  await f.open(f.initial());
  const old=fs.readFileSync(f.record);
  f.ui.offers=()=>addresses(network(otherAddress));
  f.ui.start=async config=>{
    const server=await success(config);
    server.grant.permissions.push('files.write');
    return server;
  };
  await assert.rejects(f.open(['1','s']),{code:'stale'});
  assert.equal(f.ops.at(-1),'close');
  assert.deepEqual(fs.readFileSync(f.record),old);
  f.ui.start=async config=>{
    const server=await success(config);
    f.ui.stopped=()=>true;
    return server;
  };
  assert.equal(await f.open(['1','s']),null);
  assert.equal(f.ops.at(-1),'close');
  assert.deepEqual(fs.readFileSync(f.record),old);
});

test('项目同名换代或删除后不能直接恢复，校验覆盖最终确认期间的变化',async t=>{
  const f=sample(t);
  await f.open(f.initial());
  const original=fs.readFileSync(f.record);
  const moved=path.join(f.base,'moved');
  await assert.rejects(f.open([()=>{
    fs.renameSync(f.dir,moved);
    fs.mkdirSync(f.dir,{mode:0o700});
    return 'y';
  }]),{code:'stale'});
  assert.equal(f.runs.length,1);
  assert.equal(await f.open(['y']),null);
  assert.ok(f.lines.some(s=>s.includes('替换')));
  assert.deepEqual(fs.readFileSync(f.record),original);
  fs.rmdirSync(f.dir);
  assert.equal(await f.open(['']),null);
  assert.equal(f.runs.length,1);
  assert.deepEqual(fs.readFileSync(f.record),original);
  assert.equal(await f.open(['f','y']),null);
  assert.equal(fs.existsSync(f.record),false);
  assert.ok(fs.statSync(moved).isDirectory());
});

test('自定义参数和无界面模式不继承上次助手、端口、网络或授权',async t=>{
  const f=sample(t);
  await f.open(f.detailed(),['--name','原电脑','--port','47911']);
  const bytes=fs.readFileSync(f.record);
  const args=['--workspace',f.dir,'--agents','PI'];
  await f.open(['','1','y'],[...args,'--listen','127.0.0.1','--files','none']);
  assert.equal(f.runs[1].address,'127.0.0.1');
  assert.deepEqual(f.runs[1].agents,['PI']);
  assert.deepEqual(f.runs[1].permissions,['chat']);
  assert.equal(f.runs[1].port,48428);
  assert.equal(f.runs[1].label,'测试电脑');
  const session=await f.open([],[...args,'--headless']);
  assert.equal(session.memory,null);
  assert.equal(f.runs[2].allowExtensions,false);
  assert.equal(f.runs[2].address,'127.0.0.1');
  assert.equal(f.runs[2].headless,true);
  assert.equal(f.runs[2].foreground,false);
  assert.deepEqual(f.runs[2].permissions,['chat']);
  assert.deepEqual(fs.readFileSync(f.record),bytes);
  assert.equal(await f.open(['c',f.dir,'','1','1','1','']),null);
  assert.deepEqual(fs.readFileSync(f.record),bytes);
});

test('地址列表排除通配、公网和链路本地，带空格的拖放路径不经命令解释',async t=>{
  assert.deepEqual(addresses(network(homeAddress,homeAddress,'0.0.0.0','::','169.254.0.1','203.0.113.4',
    'fe80::2','fc::f','fd01::abc','100.99.1.1','172.30.1.4','10.0.0.1','2001:db8::1')),
    [homeAddress,'100.99.1.1','172.30.1.4','10.0.0.1','fd01::abc','127.0.0.1']);
  assert.deepEqual(addresses({v4:[{address:homeAddress,internal:true}]}),['127.0.0.1']);
  for (const address of ['::','0.0.0.0','0:0:0:0:0:0:0:0','example.org','10.1.2.3\n','fe80::1%test']) {
    assert.throws(()=>parse(['--listen',address]),{code:'invalid_request'});
  }
  const win='C:\\Demo 1\\ 项目 (副本)';
  assert.equal(folderText('"'+win+'"','win32'),win);
  assert.equal(folderText(win,'win32'),win);
  assert.equal(folderText("'"+win+"'",'win32'),win);
  assert.equal(folderText('/tmp/a\\ b\\ \\(x\\)','darwin'),'/tmp/a b (x)');
  assert.equal(folderText('/tmp/$(echo test)','linux'),'/tmp/$(echo test)');
  const f=sample(t);
  const session=await f.open(["'"+f.dir+"'",'c','','1','2','1','y']);
  await f.use(session,'n','q');
  assert.equal(f.lines.some(s=>s.includes('更改地址')),false);
  assert.ok(f.lines.some(s=>s.includes('仅本机')));
});

test('网络变化后仍能直接忘记旧设置，不强迫先选网卡或启动',async t=>{
  const f=sample(t);
  await f.open(f.initial());
  f.ui.offers=()=>addresses({});
  assert.equal(await f.open(['f','y']),null);
  assert.equal(fs.existsSync(f.record),false);
  assert.equal(f.runs.length,1);
});

test('通配地址的 IPv6 和映射形式不能通过命令行监听',()=>{
  for(const ip of ['::','0::0','::ffff:0:0','::ffff:0.0.0.0','0:0:0:0:0:FFFF:0000:0000']) {
    assert.throws(()=>parse(['--listen',ip]),{code:'invalid_request'});
  }
});

test('配置损坏或含未授权字段时不预览原文，不启动，不自动修改记录',async t=>{
  const f=sample(t);
  await f.open(f.initial());
  const good=JSON.parse(fs.readFileSync(f.record));
  const marker='private-test-marker';
  for(const change of [{version:2},{label:'x\u2028'+marker},{agents:['PI','PI']},{agents:['bad']},
    {address:'0.0.0.0'},{address:'203.0.113.9'},{address:'::'},{address:'::ffff:0:0'},{port:0},
    {permissions:['chat','files.write']},{permissions:['chat','terminal']},{permissions:['install']},
    {secret:marker},{allowExtensions:'false'},{dir:'./'+marker},{workspaceId:'bad'}]) {
    const data=JSON.stringify({...good,...change});
    fs.writeFileSync(f.record,data);
    assert.equal(await f.open(['y']),null);
    assert.equal(f.runs.length,1);
    assert.ok(!f.lines.join('\n').includes(marker));
    assert.equal(fs.readFileSync(f.record,'utf8'),data);
  }
  fs.writeFileSync(f.record,'{'+marker);
  assert.equal(await f.open(['f','y']),null);
  assert.equal(fs.existsSync(f.record),false);
  assert.ok(!f.lines.join('\n').includes(marker));
});

test('后打开的窗口已更新记忆，旧窗口不能覆盖或删除新的选择',async t=>{
  const f=sample(t);
  const first=await f.open(f.initial());
  await f.open(f.detailed(),['--port','47001']);
  const current=fs.readFileSync(f.record);
  await f.use(first,'s','y','f','y','q');
  assert.deepEqual(fs.readFileSync(f.record),current);
  assert.equal(JSON.parse(current).port,47001);
});

test('非私有文件与文件链接不可读、不可替换、不可删除', {skip:process.platform==='win32'},async t=>{
  const f=sample(t);
  const foreign=path.join(f.base,'fixture');
  fs.writeFileSync(foreign,'private-test-marker',{mode:0o600});
  for(const build of [
    ()=>fs.symlinkSync(foreign,f.record),
    ()=>fs.linkSync(foreign,f.record),
    ()=>{fs.writeFileSync(f.record,'private-test-marker');fs.chmodSync(f.record,0o644);},
  ]) {
    build();
    const before=fs.lstatSync(f.record);
    const run=await f.open(f.initial('y'));
    assert.ok(!run.memory.writable && !run.memory.present);
    assert.ok(!f.lines.join('\n').includes('private-test-marker'));
    await f.use(run,'s','f','n','q');
    assert.equal(fs.lstatSync(f.record).ino,before.ino);
    assert.equal(fs.readFileSync(foreign,'utf8'),'private-test-marker');
    fs.unlinkSync(f.record);
  }
});

test('菜单必须显式 p 才生成一次性邀请，窄窗口显示可复制链接，n 不重放邀请',async t=>{
  const f=sample(t);
  const session=await f.open(f.initial());
  const clicks=[];
  const link='douya-host://192.168.88.9:48428/v1/00000000-0000-0000-0000-000000000000#'+'a'.repeat(43)+'.'+'b'.repeat(43);
  session.server.fingerprint='synthetic-only';
  session.server.pair=options=>{clicks.push(options);return {link};};
  f.ui.size={columns:28,rows:10};
  await f.use(session,'n','?','n','q');
  assert.deepEqual(clicks,[]);
  assert.equal(f.lines.some(line=>line.includes(link)),false);
  await f.use(session,'p','n','q');
  assert.deepEqual(clicks,[{terminal:false}]);
  assert.equal(f.lines.filter(line=>line===link).length,1);
  assert.ok(f.lines.some(line=>line.includes('复制链接')));
  assert.equal(f.lines.some(line=>line.includes('\x1b')),false);
  const qr=(await import('../../scripts/douya-ssh.mjs')).terminalCode(link);
  f.ui.size={columns:qr[0].length+1,rows:qr.length+2};
  await f.use(session,'p','q');
  assert.equal(f.lines.filter(line=>line.includes('\x1b')).length,qr.length);
  const tail=f.lines.slice(f.lines.findLastIndex(line=>line.includes('\x1b'))+1);
  assert.equal(tail.length,1);
  assert.ok(tail[0].includes('指纹'));
  session.server.terminal.available=true;
  f.ui.size={columns:140,rows:100};
  await f.use(session,'p','y','p','','q');
  assert.deepEqual(clicks,[{terminal:false},{terminal:false},{terminal:true},{terminal:false}]);
  assert.ok(f.lines.some(line=>line.includes('\x1b')));
  assert.equal(fs.readFileSync(f.record,'utf8').includes(link),false);
});

test('仍有进行中任务时退出要额外确认，不授予任何终端许可',async t=>{
  const f=sample(t);
  const session=await f.open(f.initial());
  session.server.stats=()=>({active:1});
  await f.use(session,'q','','n','q','y');
  assert.equal(f.prompts.filter(prompt=>prompt.includes('中断')).length,2);
  assert.equal(f.ops.includes('pair'),false);
});

test('输错编号可重选，不必多次查找助手或重走整个引导',async t=>{
  const f=sample(t);
  const result=await f.open([path.join(f.base,'not-there'),f.dir,'c','','3','1,1','x','1','6','1','y']);
  assert.ok(result);
  assert.deepEqual(f.ops,['discover']);
  assert.deepEqual(f.runs[0].agents,['CODEX']);
  assert.deepEqual(f.runs[0].permissions,['chat']);
  assert.equal(f.runs[0].address,homeAddress);
  assert.equal(fs.existsSync(f.record),false);
});

test('输入确认前本机网卡消失时不尝试启动，也不替用户切换到其他地址',async t=>{
  const f=sample(t);
  await f.open(f.initial());
  const previous=fs.readFileSync(f.record);
  assert.equal(await f.open([()=>{f.ui.offers=()=>addresses(network(otherAddress));return 'y';},'']),null);
  assert.equal(f.runs.length,1);
  assert.deepEqual(fs.readFileSync(f.record),previous);
});

test('运行中替换私有目录后不得将记忆写入新目录',async t=>{
  const f=sample(t);
  const session=await f.open(f.initial('y'));
  fs.renameSync(f.root,path.join(f.base,'old'));
  fs.mkdirSync(f.root,{mode:0o700});
  await f.use(session,'s','y','q');
  assert.equal(fs.existsSync(f.record),false);
});

// 合成手机只连接回环地址。证书、配对和服务目录均为本用例临时创建。
test('真实回环更换 IP，保留原电脑身份、证书、手机配对、授权版本和范围',async t=>{
  const https=require('node:https');
  const net=require('node:net');
  const {once}=require('node:events');
  const {X509Certificate,randomUUID}=require('node:crypto');
  const {startHost}=require('../service.cjs');
  const {hash}=require('../protocol.cjs');
  const f=sample(t);
  const adapters={
    discover:async ({agents})=>agents.map(id=>({id,name:id,version:'1.0.0',available:true})),
    launch(){assert.fail('不得自动发起会话');},
  };
  async function freePort(host,port=0) {
    const probe=net.createServer();
    try {
      probe.listen({host,port,exclusive:true});
      await once(probe,'listening');
      return probe.address().port;
    } finally {
      if (probe.listening) await new Promise(resolve=>probe.close(resolve));
    }
  }
  const port=await freePort('127.0.0.1');
  try { await freePort('::1',port); }
  catch (e) {
    if (['EAFNOSUPPORT','EADDRNOTAVAIL'].includes(e.code)) return t.skip('此环境没有 IPv6 回环。');
    throw e;
  }
  f.ui.start=config=>startHost({...config,adapters});
  f.ui.offers=()=>['::1','127.0.0.1'];
  f.ui.size={columns:24,rows:10};
  let session;
  try {
    session=await f.open([f.dir,'','1','1','sp'],['--listen','127.0.0.1','--port',String(port)]);
    const {hostId,fingerprint,grant}=session.server;
    const ca=new X509Certificate(fs.readFileSync(path.join(f.root,'identity','certificate'))).toString();
    function request(method,params={},auth) {
      const body=Buffer.from(JSON.stringify({v:1,id:randomUUID(),hostId,method,params,seq:0,
        sessionId:'',agentId:'',taskId:''}));
      return new Promise((resolve,reject)=>{
        const req=https.request({
          hostname:session.server.address,port,method:'POST',path:'/v1',ca,agent:false,
          checkServerIdentity(_name,cert) {
            if(hash(cert.raw)!==fingerprint) return Error('原电脑证书不匹配');
          },
          headers:{'Content-Type':'application/json','Content-Length':body.length,
            ...(auth?{Authorization:auth}:{})},
        },res=>{
          const chunks=[];
          res.on('data',data=>chunks.push(data));
          res.on('error',reject);
          res.on('end',()=>{
            try {
              assert.equal(res.statusCode,200);
              const response=JSON.parse(Buffer.concat(chunks));
              assert.equal(response.hostId,hostId);
              resolve(response.result);
            } catch (e) { reject(e); }
          });
        });
        req.setTimeout(6000,()=>req.destroy(Error('回环请求超时')));
        req.on('error',reject);
        req.end(body);
      });
    }
    assert.equal(session.server.devices().length,0);
    assert.ok(!f.lines.some(line=>line.startsWith('douya-host:')));
    await f.use(session,'q');
    const link=f.lines.find(line=>line.startsWith('douya-host:'));
    assert.ok(link);
    const invite=new URL(link).hash.split('.')[1];
    const device=await request('host.pair',{invite,name:'测试手机'});
    await assert.rejects(request('host.pair',{invite,name:'第二台测试手机'}));
    const auth='Bearer '+device.deviceId+'.'+device.secret;
    assert.equal((await request('host.info',{},auth)).revision,device.revision);
    await session.server.close();
    session=await f.open(['a','1','s']);
    assert.equal(session.server.address,'::1');
    assert.equal(session.server.hostId,hostId);
    assert.equal(session.server.fingerprint,fingerprint);
    assert.deepEqual(session.server.grant,grant);
    assert.deepEqual(session.server.devices().map(d=>d.id),[device.deviceId]);
    const record=fs.readFileSync(f.record,'utf8');
    assert.equal(JSON.parse(record).address,'::1');
    for (const item of [link,device.deviceId,device.secret,device.revision,invite]) assert.ok(!record.includes(item));
    await f.use(session,'n','q');
    assert.ok(f.lines.includes('[::1]:'+port));
    for (const item of [link,device.secret,invite,'douya-host:']) assert.ok(!f.lines.join('\n').includes(item));
    const info=await request('host.info',{},auth);
    assert.equal(info.revision,device.revision);
    assert.equal(info.workspaceId,grant.workspaceId);
    assert.deepEqual(info.permissions,['chat']);
    assert.deepEqual(info.agents,['CODEX']);
    await f.use(session,'f','y','q');
    assert.equal(fs.existsSync(f.record),false);
    assert.equal((await request('host.info',{},auth)).revision,device.revision);
  } finally {
    await session?.server.close();
  }
});

test('手机可直接复制非默认端口的 IPv6 地址，已配对时不提示重复配对',async t=>{
  const f=sample(t);
  const address='fd12:3456::12';
  f.ui.offers=()=>addresses(network(address));
  const session=await f.open(f.detailed(),['--port','41356']);
  session.server.devices=()=>[{name:'合成手机',id:'fixture',created:Date.now()}];
  await f.use(session,'n','q');
  assert.equal(f.lines.filter(s=>s==='[fd12:3456::12]:41356').length,2);
  assert.equal(f.lines.filter(s=>s.includes('连接电脑 → 豆芽电脑端 → 更改地址')).length,2);
  assert.equal(f.lines.filter(s=>s.includes('只换地址') && s.includes('无需重新配对')).length,2);
  assert.equal(f.lines.filter(s=>s.includes('原项目、助手和权限')).length,2);
  assert.ok(f.lines.some(s=>s.includes('p') && s.includes('扫新码')));
  assert.equal(f.ops.includes('pair'),false);
  assert.ok(!f.lines.some(s=>s.includes('合成手机') || s.includes('fixture')));
});

test('扫码时不能把其他项目的配对记录当作当前授权',async t=>{
  const f=oneOption(t);
  const session=await f.open([f.dir,'p']);
  session.server.devices=()=>[{name:'原项目的手机',id:'fixture',created:Date.now()}];
  session.server.fingerprint='fixture';
  session.server.pair=()=>({link:'douya-host://fixture',expires:Date.now()+120000});
  await f.use(session,'q');
  assert.ok(f.lines.some(s=>s.includes('只换地址') && s.includes('更改地址')));
  assert.ok(f.lines.some(s=>s.includes('原项目、助手和权限')));
  assert.ok(!f.lines.some(s=>s.includes('已配对手机选「更改地址」，保留原授权')));
});

test('确认期间旧记忆已被忘记时不使用预览里的旧设置启动',async t=>{
  const f=sample(t);
  await f.open(f.initial());
  await assert.rejects(f.open([()=>{fs.unlinkSync(f.record);return 'y';}]),{code:'stale'});
  assert.equal(f.runs.length,1);
  assert.equal(fs.existsSync(f.record),false);
});

test('意外超长的私有配置仍可明确忘记，不预览或自动替换内容',async t=>{
  const f=sample(t);
  fs.writeFileSync(f.record,'synthetic-private'.repeat(4096),{mode:0o600});
  assert.equal(await f.open(['f','y']),null);
  assert.equal(f.runs.length,0);
  assert.equal(fs.existsSync(f.record),false);
  assert.ok(!f.lines.join('\n').includes('synthetic-private'));
});

test('切换网络后运行中的旧窗口无法用失效地址覆盖已有记忆',async t=>{
  const f=sample(t);
  await f.open(f.initial());
  const previous=fs.readFileSync(f.record);
  f.ui.offers=()=>addresses(network(otherAddress));
  const session=await f.open(['1','y']);
  f.ui.offers=()=>addresses(network(homeAddress));
  await f.use(session,'s','y','q');
  assert.ok(f.lines.some(line=>line.includes('未保存')));
  assert.deepEqual(fs.readFileSync(f.record),previous);
  assert.equal(f.ops.includes('pair'),false);
});

test('首次建议须能核对局域网地址和网卡，不选虚拟、同级多地址或不明接口',()=>{
  const card=(...values)=>network(...values).synthetic.map(row=>({...row,netmask:'255.255.255.0'}));
  assert.equal(suggestAddress({en0:card(homeAddress),wg0:card(otherAddress)}),homeAddress);
  for (const nic of ['en0','wlan0','enp0s31f6','Ethernet 2','Wi-Fi','以太网']) {
    assert.equal(suggestAddress({[nic]:card(homeAddress)}),homeAddress);
  }
  for (const interfaces of [
    {}, {utun1:card(homeAddress)}, {unknown:card(homeAddress)}, {vEthernet:card(homeAddress)},
    {en0:card('100.82.1.2')}, {en0:card('127.0.0.1')}, {en0:card('203.0.113.8')},
    {eth0:card('192.168.1.255')}, {en0:card(homeAddress,otherAddress)},
    {en0:card(homeAddress),eth0:card(homeAddress)}, {en0:card(homeAddress),eth0:card(otherAddress)},
  ]) assert.equal(suggestAddress(interfaces),'');
});

function oneOption(t) {
  const f=sample(t);
  f.ui.networkPlan=()=>({preferred:{address:homeAddress,label:'局域网 · en0',link:'en0/24'}});
  const discover=f.ui.discover;
  f.ui.discover=async scope=>(await discover(scope)).slice(0,1);
  return f;
}

test('系统选择只返回目录，取消、错误和敏感目录都不能监听，拖入仍然可用',async t=>{
  const f=oneOption(t);
  const privateFolder=path.join(f.base,'.ssh');
  fs.mkdirSync(privateFolder);
  const answers=[null,Error('synthetic-private'),privateFolder,f.root,f.dir];
  f.ui.pickFolder=async()=>{
    const next=answers.shift();
    if(next instanceof Error)throw next;
    return next;
  };
  assert.equal(await f.open(['o','o','o','o','']),null);
  assert.equal(f.runs.length,0);
  assert.deepEqual(f.ops,[]);
  assert.ok(!f.lines.join('\n').includes('synthetic-private'));
  assert.equal(await f.open(['o','']),null);
  assert.equal(f.runs.length,0);
  assert.ok(!fs.existsSync(f.record));
  const result=await f.open(['"'+f.dir+'"','p']);
  assert.equal(result.config.dir,f.dir);
  assert.ok(result.invite);
});

test('多个助手及多网卡可直接核对、换助手再扫码，只允许已选一个对话助手',async t=>{
  const f=sample(t);
  f.ui.pickFolder=async()=>f.dir;
  f.ui.offers=()=>[homeAddress,otherAddress,'127.0.0.1'];
  f.ui.networkPlan=()=>({preferred:{address:homeAddress,label:'无线网络 · WLAN',link:'WLAN/24'}});
  assert.equal(await f.open(['o','']),null);
  assert.ok(!f.runs.length && !fs.existsSync(f.record));
  assert.equal(f.ops.length,1);
  const text=f.lines.join('\n');
  for(const marker of ['扫码连接',f.dir,'Codex','1.0.0','Pi','只读','文件  关闭','终端  关闭','安装申请  关闭',
    '无线网络 · WLAN',homeAddress+':48428','可能产生费用'])assert.ok(text.includes(marker),marker);
  const first=await f.open(['o','p']);
  assert.equal(f.prompts.length,2);
  assert.ok(first.invite);
  assert.deepEqual(first.config.agents,['CODEX']);
  assert.deepEqual(first.config.permissions,['chat']);
  assert.equal(first.config.address,homeAddress);
  const second=await f.open([f.dir,'2','p']);
  assert.equal(f.prompts.length,3);
  assert.ok(second.invite);
  assert.deepEqual(second.config.agents,['PI']);
  assert.deepEqual(second.config.permissions,['chat']);
  assert(!fs.existsSync(f.record));
  assert.equal(f.ops.filter(v=>v==='discover').length,3);
  assert(!f.ops.includes('pair'));
});

test('建议网卡归属变化或助手版本变化都要重新确认，不能偷换地址或程序',async t=>{
  const f=oneOption(t);
  const add=link=>{f.ui.networkPlan=()=>({preferred:{address:homeAddress,label:'局域网 · en0',link}});};
  add('en0/24');
  assert.equal(await f.open([f.dir,()=>{add('en1/24');return 'p';},'']),null);
  assert.equal(f.runs.length,0);
  f.ui.start=async(config,verify)=>{
    verify([{id:'CODEX',name:'Codex',version:'2.0.0',available:true}]);
    assert.fail('不能在助手更换后继续');
  };
  await assert.rejects(f.open([f.dir,'p']),{code:'stale'});
  assert(!fs.existsSync(f.record));
});

test('小窗口放大时仅展示正在等待的二维码，取消和换页后不再绘制',async t=>{
  const {EventEmitter}=require('node:events');
  const f=oneOption(t);
  const session=await f.open([f.dir,'p']);
  let issued=0;
  session.server.fingerprint='fixture';
  session.server.pair=()=>{issued++;return {link:'douya-host://fixture',expires:Date.now()+120000};};
  const size=f.ui.size=Object.assign(new EventEmitter(),{columns:50,rows:10});
  const enlarge=()=>{size.columns=120;size.rows=60;size.emit('resize');};
  await f.use(session,()=>{enlarge();return 'q';});
  assert.equal(issued,1);
  assert(f.lines.some(text=>text.includes('\x1b')));
  assert.equal(size.listenerCount('resize'),0);
  size.rows=10;
  await f.use(session,'p','n',()=>{enlarge();return 'q';});
  assert.equal(issued,2);
  assert(!f.lines.some(text=>text.includes('\x1b')));
  assert.equal(size.listenerCount('resize'),0);
});

test('首次只需目录和 p，范围核对后仅邀请一次，回车和仅启动均不签发邀请',async t=>{
  const f=oneOption(t);
  assert.equal(await f.open([f.dir,'']),null);
  assert.equal(f.runs.length,0);
  const startup=await f.open([f.dir,'y']);
  await f.use(startup,'q');
  assert(!f.ops.includes('pair'));
  const session=await f.open([f.dir,'p']);
  assert.equal(f.prompts.length,2);
  assert.deepEqual(session.config.agents,['CODEX']);
  assert.deepEqual(session.config.permissions,['chat']);
  assert.equal(session.config.address,homeAddress);
  assert.equal(session.config.dir,f.dir);
  assert.equal(session.config.foreground,true);
  assert(!f.ops.includes('pair'));
  const shown=f.lines.join('\n');
  for (const marker of [homeAddress+':48428',f.dir,'CODEX','终端  关闭','文件  关闭','安装申请  关闭',
    '启动并显示二维码','可能产生费用','MCP','可信网络']) assert(shown.includes(marker));
  const link='douya-host://192.168.88.9:48428/v1/00000000-0000-0000-0000-000000000000#'+'a'.repeat(43)+'.'+'b'.repeat(43);
  const clicks=[];
  session.server.pair=options=>{clicks.push(options);return {link};};
  session.server.fingerprint='fixture';
  f.ui.size={columns:120,rows:60};
  await f.use(session,'q');
  assert.deepEqual(clicks,[{terminal:false}]);
  assert.equal(f.lines.filter(line=>line===link).length,1);
  assert(f.lines.some(line=>line.includes('\x1b')));
  assert(!f.lines.some(line=>line.includes('在电脑输入 p')));
  assert(!fs.existsSync(f.record));
  await f.use(session,'n','q');
  assert.equal(clicks.length,1);
  assert(!f.lines.includes(link));
});

test('没有唯一可信建议时仍需手选助手和地址，换地址后再次确认',async t=>{
  const f=sample(t);
  assert.equal(await f.open([f.dir,'']),null);
  f.ui.offers=()=>[homeAddress,otherAddress,'127.0.0.1'];
  assert.equal(await f.open([f.dir,'2','']),null);
  assert.equal(f.runs.length,0);
  const session=await f.open([f.dir,'2','2','a','1','y']);
  assert.equal(session.config.address,homeAddress);
  assert.deepEqual(session.config.agents,['PI']);
  assert.deepEqual(session.config.permissions,['chat']);
  assert(!session.invite);
});

test('快捷建议发生变化时不沿用 p，启动后网络断开也不签发邀请',async t=>{
  const f=oneOption(t);
  assert.equal(await f.open([f.dir,()=>{ f.ui.networkPlan=()=>({}); return 'p'; },'']),null);
  assert(!f.runs.length);
  f.ui.networkPlan=()=>({preferred:{address:homeAddress,label:'局域网 · en0',link:'en0/24'}});
  const session=await f.open([f.dir,'p']);
  f.ui.offers=()=>['127.0.0.1'];
  await f.use(session,'q');
  assert(!f.ops.includes('pair'));
  assert(f.lines.some(line=>line.includes('不可用')));
});

test('建议页可调整权限，不会直接打开文件、终端、安装或持久记忆',async t=>{
  const f=oneOption(t);
  const session=await f.open([f.dir,'c','y','1','1','2','y']);
  assert.deepEqual(session.config.permissions,['chat','files.read','install']);
  assert(!session.invite);
  assert(!fs.existsSync(f.record));
  assert(!f.ops.includes('pair'));
});

test('启用终端时在核对页选择显示二维码，仍必须另行批准该邀请申请终端',async t=>{
  const f=sample(t);
  const session=await f.open(f.detailed('p'),['--allow-terminal']);
  const clicks=[];
  session.server.terminal={available:true,list:()=>[]};
  session.server.pair=options=>{clicks.push(options);return {link:'douya-host://fixture'};};
  await f.use(session,'','q');
  assert.deepEqual(clicks,[{terminal:false}]);
  assert(f.prompts.some(text=>text.includes('申请终端')));
});

test('启动后发码遇到配对数量上限时保持服务，不重试、不复用原邀请',async t=>{
  const f=oneOption(t);
  const session=await f.open([f.dir,'p']);
  let calls=0;
  session.server.pair=()=>{calls++;throw Object.assign(Error('synthetic'),{code:'capacity'});};
  await f.use(session,'n','q');
  assert.equal(calls,1);
  assert(f.lines.some(line=>line.includes('上限')));
  assert(!f.ops.includes('close'));
});

test('两个入口脚本共用最低 Node 版本和官方安装入口，不会自动安装',()=>{
  const {runInNewContext}=require('node:vm');
  const entries=['start.command','start.cmd'].map(file=>fs.readFileSync(path.join(__dirname,'..',file),'utf8'));
  for (const script of entries) {
    assert.match(script,/https:\/\/nodejs\.org\//);
    assert.match(script,/22\.13/);
    assert.doesNotMatch(script,/\b(?:npm|npx|winget|brew|curl|wget)\s/i);
    const check=script.match(/-e "(var v=process\.versions\.node[^"]+)"/)?.[1];
    assert(check);
    for (const [node,wanted] of [['18.0.0',1],['22.12.0',1],['22.13.0',0],['26.0.0',0]]) {
      const result=runInNewContext(check,{process:{versions:{node},exit:code=>code}});
      assert.equal(result,wanted);
    }
  }
});

test('同级局域网无法推荐时只需选地址，确认前仍能更换项目或退回详细设置',async t=>{
  const f=sample(t);
  const choices=new Map([homeAddress,otherAddress].map((address,i)=>[address,
    {address,label:'局域网 · en'+i,link:'en'+i+'/24'}]));
  f.ui.networkPlan=()=>({choices});
  f.ui.offers=()=>[homeAddress,otherAddress,'127.0.0.1'];
  const session=await f.open([f.dir,'2','p']);
  assert.equal(f.prompts.length,3);
  assert.equal(session.config.address,otherAddress);
  assert.deepEqual(session.config.permissions,['chat']);
  assert.deepEqual(session.config.agents,['CODEX']);
  assert(f.lines.some(s=>s.includes('en1') && s.includes(otherAddress)));
  assert(!fs.existsSync(f.record));
  assert.equal(await f.open([f.dir,'1','o','']),null);
  const last=await f.open([f.dir,'1','c','','1,2','2','1','p']);
  assert.deepEqual(last.config.agents,['CODEX','PI']);
  assert.deepEqual(last.config.permissions,['chat']);
  assert.equal(f.ops.filter(v=>v==='discover').length,3);
  assert.equal(f.runs.length,2);
});

test('只有回环时能刷新本机地址，网络归属再次变化不得签发邀请',async t=>{
  const f=oneOption(t);
  f.ui.networkPlan=()=>({choices:new Map()});
  f.ui.offers=()=>['127.0.0.1'];
  const session=await f.open([f.dir,()=>{
    const current={address:homeAddress,label:'局域网 · en0',link:'en0/24'};
    f.ui.networkPlan=()=>({choices:new Map([[homeAddress,current]]),preferred:current});
    f.ui.offers=()=>[homeAddress,'127.0.0.1'];
    return 'r';
  },'1','p']);
  assert.equal(session.config.address,homeAddress);
  assert.ok(session.invite);
  f.ui.networkPlan=()=>({choices:new Map()});
  await f.use(session,'q');
  assert.ok(!f.ops.includes('pair'));
  assert(f.lines.some(line=>line.includes('网络已变化')));
});
