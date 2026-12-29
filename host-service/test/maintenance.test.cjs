'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {randomUUID} = require('node:crypto');
const {createMaintenance, managedBin} = require('../maintenance.cjs');

const hostId = randomUUID(), device = randomUUID();
const grant = {agents:['CODEX','CLAUDE','PI'], permissions:['chat','install'],
  revision:randomUUID(), workspaceId:'project-1'};
const req = (agentId='CODEX',action='install') => ({
  v:1, hostId, id:randomUUID(), agentId, sessionId:'', taskId:'', seq:0, method:'agents.request', params:{action},
});
const ref = (job,method='status') =>
  ({...req(job.agentId), method:'agents.'+method, params:{jobId:job.jobId}});
const platform = process.platform+'-'+process.arch;
const profiles = {
  '@openai/codex':['codex','bin/codex.js'],
  '@anthropic-ai/claude-code':['claude','bin/claude.exe'],
  '@earendil-works/pi-coding-agent':['pi','dist/bundle/cli.js'],
};
function write(file,data,mode=0o600) {
  fs.mkdirSync(path.dirname(file),{recursive:true,mode:0o700});
  fs.writeFileSync(file,typeof data === 'string' ? data : JSON.stringify(data),{mode});
}
function tarball(name,version) {
  return {resolved:'https://registry.npmjs.org/'+name+'/-/'+path.basename(name)+'-'+version+'.tgz',
    integrity:'sha512-'+Buffer.alloc(64,1).toString('base64'), version};
}

// 不读取电脑已安装的 CLI，所有包、回执与授权由临时目录中的夹具产生。
function fixture(t,options={}) {
  const root = options.root || fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'douya-m-')));
  const seen = [], changes = [];
  let product = '', at = 1_800_000_000_000;
  const run = async step => {
    const {phase,cwd} = step;
    seen.push(step);
    await options.before?.(step);
    if (step.signal.aborted) throw new Error('模拟中断');
    const version = options.version || '1.10.3';
    if (phase === 'resolve') {
      const project = JSON.parse(fs.readFileSync(path.join(cwd,'package.json'),'utf8'));
      [product] = Object.keys(project.dependencies);
      assert.deepEqual(project.dependencies,{[product]:'latest'});
      assert.ok(Object.hasOwn(profiles,product));
      const main = tarball(product,version);
      const lock = {lockfileVersion:3,packages:{'':project, ['node_modules/'+product]:main}};
      options.lock?.(lock,main);
      write(path.join(cwd,'package-lock.json'),lock);
    } else if (phase === 'install') {
      const [command,entry] = profiles[product];
      const base = path.join(cwd,'node_modules',product);
      const meta = {name:product,version,bin:{[command]:entry}};
      options.meta?.(meta);
      write(path.join(base,'package.json'),meta);
      write(path.join(base,entry),'模拟入口');
      if (command !== 'pi') {
        const native = product+'-'+platform;
        const folder = path.join(cwd,'node_modules',native);
        write(path.join(folder,'package.json'),command === 'codex'
          ? {name:product,version:version+'-'+platform}
          : {name:native,version});
        const arch = process.arch === 'arm64' ? 'aarch64' : 'x86_64';
        const suffix = {darwin:'apple-darwin',win32:'pc-windows-msvc',linux:'unknown-linux-musl'}[process.platform];
        const bin = command === 'codex' ? 'vendor/'+arch+'-'+suffix+'/bin/codex' : 'claude';
        write(path.join(folder,bin+(process.platform==='win32'?'.exe':'')),'模拟原生程序',0o700);
      }
      options.installed?.(base,entry);
    } else {
      assert.equal(phase,'verify');
      return options.output ?? ({codex:'codex-cli '+version, claude:version+' (Claude Code)', pi:version}
        [profiles[product][0]]+'\n');
    }
  };
  const m = createMaintenance({root,hostId:options.local?'':hostId,now:()=>at,
    authorized:options.authorized ?? ((d,r,a)=>r===grant.revision && grant.agents.includes(a)),
    run, timeoutMs:options.timeoutMs,
    change:job=>{changes.push(job); options.change?.(job,m);}});
  t.after(async()=>{
    await m.close();
    if (!options.root) fs.rmSync(root,{recursive:true,force:true});
  });
  return {m,root,seen,changes,move:ms=>{at+=ms;},
    post:async(r,d=device,g=grant,s)=> (await m.dispatch(d,r,g,s)).result};
}
async function accept(m,agentId='CODEX',action='install') {
  const job = m.requestLocal(agentId,action);
  m.approve(job.jobId);
  return m.wait(job.jobId);
}

test('手机只能提出已授权的固定安装意向，额外字段和错误目标在动盘前被拒绝', async t => {
  const {post,seen,root,m} = fixture(t);
  await assert.rejects(post(req(),device,{...grant,permissions:['chat']}),{code:'forbidden'});
  await assert.rejects(post(req(),device,{...grant,agents:['PI']}),{code:'forbidden'});
  await assert.rejects(post({...req(),hostId:randomUUID()}),{code:'forbidden'});
  for (const extra of ['command','url','version','path','args','env','install','approved','package']) {
    await assert.rejects(post({...req(),params:{action:'install',[extra]:'extra'}}),{code:'invalid_request'});
  }
  for (const change of [{seq:1},{taskId:'task'},{sessionId:'old'},{v:2},{id:''},{params:[]},
    {params:{action:'uninstall'}},{params:{}},{params:null},{approved:true}]) {
    await assert.rejects(post({...req(),...change}),{code:'invalid_request'});
  }
  await assert.rejects(post({...req(),method:'agents.approve'}),{code:'unsupported'});
  await assert.rejects(post(req('DSH'),device,{...grant,agents:['DSH']}),{code:'unsupported'});
  await assert.rejects(post(req(),device,grant,AbortSignal.abort()),{code:'cancelled'});
  assert.throws(()=>m.requestLocal('DSH','install'),{code:'unsupported'});
  assert.throws(()=>m.requestLocal('CODEX','update'),{code:'conflict'});
  assert.deepEqual(seen,[]);
  assert.deepEqual(m.list(),[]);
  assert.deepEqual(fs.readdirSync(root),[]);
});
test('断线重试只产生同一条申请，状态和取消按设备、项目、授权与助手隔离',async t=>{
  const {m,post,seen,changes} = fixture(t);
  const r = req(), job = await post(r);
  assert.equal(job.state,'pending');
  assert.equal(job.deviceId,undefined);
  assert.equal(job.revision,undefined);
  assert.equal(m.list()[0].deviceId,device);
  assert.equal(changes.length,1);
  assert.deepEqual(await post(r),job);
  assert.deepEqual(await post(ref(job)),job);
  await assert.rejects(post({...r,agentId:'PI'}),{code:'conflict'});
  await assert.rejects(post(req()),{code:'busy'});
  await assert.rejects(post(ref(job,'cancel'),randomUUID()),{code:'not_found'});
  await assert.rejects(post({...ref(job),agentId:'PI'}),{code:'not_found'});
  await assert.rejects(post(ref(job),device,{...grant,workspaceId:'project-2'}),{code:'not_found'});
  await assert.rejects(post(ref(job),device,{...grant,revision:randomUUID()}),{code:'forbidden'});
  await assert.rejects(m.wait(job.jobId),{code:'busy'});
  assert.equal((await post(ref(job,'cancel'))).state,'cancelled');
  assert.equal((await post(r)).state,'cancelled');
  assert.throws(()=>m.approve(job.jobId),{code:'conflict'});
  assert.deepEqual(seen,[]);
});
test('本地入口不能接收手机申请，电脑拒绝和过期的申请均不执行',async t=>{
  const {m,post,seen,move} = fixture(t,{local:true});
  await assert.rejects(post(req()),{code:'forbidden'});
  const one=m.requestLocal('PI','install');
  assert.equal(one.deviceId,'');
  assert.equal(m.deny(one.jobId).state,'denied');
  assert.throws(()=>m.approve(one.jobId),{code:'conflict'});
  const two=m.requestLocal('PI','install');
  move(301_000);
  assert.equal(m.list().find(j=>j.jobId===two.jobId).state,'expired');
  assert.throws(()=>m.approve(two.jobId),{code:'conflict'});
  assert.deepEqual(seen,[]);
});

for (const agentId of grant.agents) test(agentId+' 私有安装必须逐项批准，使用独立环境，并且只公布核准后的版本',async t=>{
  const {m,post,seen,changes,root,move} = fixture(t);
  const request=req(agentId), job=await post(request);
  assert.equal(managedBin(root,agentId),null);
  assert.equal(seen.length,0);
  move(4000);
  assert.equal(m.approve(job.jobId).state,'installing');
  move(700);
  const result=await m.wait(job.jobId);
  assert.equal(result.state,'ready',JSON.stringify(result));
  assert.equal(result.version,'1.10.3');
  assert.equal(result.previousVersion,'');
  assert.equal(result.elapsedMs,700);
  assert.deepEqual(changes.map(j=>j.state),['pending','installing','verifying','activating','ready']);
  assert.deepEqual(seen.map(s=>s.phase),['resolve','install','verify']);
  for(const {env,cwd,phase,args} of seen){
    for(const key of ['HOME','USERPROFILE','TMPDIR','NPM_CONFIG_USERCONFIG','NPM_CONFIG_GLOBALCONFIG',
      'NPM_CONFIG_CACHE','PI_CODING_AGENT_DIR','CODEX_HOME','CLAUDE_CONFIG_DIR']){
      assert.ok(env[key].startsWith(root+path.sep),key);
    }
    assert.ok(cwd.startsWith(root+path.sep));
    assert.equal(fs.existsSync(cwd),false);
    for(const key of ['NPM_TOKEN','OPENAI_API_KEY','ANTHROPIC_API_KEY','NODE_OPTIONS','NODE_PATH','HTTPS_PROXY']){
      assert.equal(env[key],undefined);
    }
    if (phase!=='verify') {
      assert.ok(args.includes('--ignore-scripts'));
      assert.ok(args.includes('--registry=https://registry.npmjs.org/'));
      assert.ok(args.includes('--global=false'));
      assert.ok(args.includes('--strict-ssl'));
      assert.ok(args.includes('--no-audit'));
      assert.ok(!args.includes('-g'));
      assert.ok(!args.includes('--force'));
    } else {
      assert.equal(args.at(-1),'--version');
    }
  }
  assert.equal(seen[0].args[0],'install');
  assert.ok(seen[0].args.includes('--package-lock-only'));
  assert.equal(seen[1].args[0],'ci');
  const bin=managedBin(root,agentId), entry=bin.args[0]||bin.file;
  assert.equal(bin.version,result.version);
  assert.ok(entry.startsWith(root+path.sep));
  assert.ok(fs.statSync(entry).isFile());
  assert.equal((await post(request)).state,'ready');
  assert.equal((await post(ref(job))).state,'ready');
  assert.equal(JSON.stringify(result).includes(root),false);
  assert.equal(JSON.stringify(changes).includes(grant.revision),false);
  await assert.rejects(post(req(agentId)),{code:'conflict'});
  assert.equal(seen.length,3);
  await m.close();
  assert.deepEqual(managedBin(root,agentId),bin);
});

test('更新保留旧会话的程序目录，同版本保持原指针，重启只恢复完成的版本',async t=>{
  const options={version:'1.9.0'};
  const {m,root} = fixture(t,options);
  await accept(m);
  const old=managedBin(root,'CODEX');
  const oldEntry=old.args[0]||old.file;
  assert.equal((await accept(m,'CODEX','update')).state,'ready');
  assert.deepEqual(managedBin(root,'CODEX'),old);
  options.version='1.10.0';
  const result=await accept(m,'CODEX','update');
  assert.equal(result.previousVersion,'1.9.0');
  assert.equal(result.version,'1.10.0');
  const current=managedBin(root,'CODEX');
  assert.notEqual(current.args[0]||current.file,oldEntry);
  assert.ok(fs.existsSync(oldEntry));
  options.version='1.8.0';
  const downgrade=await accept(m,'CODEX','update');
  assert.equal(downgrade.state,'failed');
  assert.equal(downgrade.code,'downgrade');
  assert.deepEqual(managedBin(root,'CODEX'),current);
  m.requestLocal('PI','install');
  await m.close();
  const next=fixture(t,{root});
  assert.deepEqual(next.m.list(),[]);
  assert.deepEqual(managedBin(root,'CODEX'),current);
  assert.equal(managedBin(root,'PI'),null);
});

test('拒绝未经锁定的包来源、异常版本和被替换的入口，旧版本保持可用',async t=>{
  const options={};
  const {root,m,seen} = fixture(t,options);
  await accept(m);
  const old=managedBin(root,'CODEX');
  const trial = async (operation, phase) => {
    const start=seen.length;
    Object.assign(options,operation,{version:'1.11.0'});
    const job=await accept(m,'CODEX','update');
    assert.equal(job.state,'failed',JSON.stringify(job));
    assert.equal(seen.length-start,phase);
    assert.deepEqual(managedBin(root,'CODEX'),old);
    assert.equal(JSON.stringify(job).includes('private-example'),false);
    for (const key of Object.keys(operation)) delete options[key];
  };
  await trial({lock:(_,main)=>{main.resolved='https://example.org/version.tgz';}},1);
  await trial({lock:(lock)=>{lock.packages['node_modules/side']={version:'1.0.0'};}},1);
  await trial({lock:(_,main)=>{main.integrity='';}},1);
  await trial({lock:(_,main)=>{main.version='1.12.0-beta';}},1);
  await trial({lock:(_,main)=>{main.engines={node:'>=999.0.0'};}},1);
  await trial({meta:meta=>{meta.name='@other/cli';}},2);
  await trial({meta:meta=>{meta.bin.codex='../other.js';}},2);
  await trial({meta:meta=>{meta.version='1.12.0';}},2);
  await trial({installed:(base,entry)=>fs.unlinkSync(path.join(base,entry))},2);
  await trial({output:'codex-cli 1.10.3'},3);
  await trial({output:'private-example 1.11.0'},3);
  await trial({before:()=>{throw new Error('private-example');}},1);
});
test('损坏的私有程序不能回退到电脑上的另一个安装',async t=>{
  const {root,m}=fixture(t);
  await accept(m,'PI');
  const bin=managedBin(root,'PI');
  fs.unlinkSync(bin.args[0]);
  assert.throws(()=>managedBin(root,'PI'),{code:'unavailable'});
  assert.throws(()=>m.requestLocal('PI','install'),{code:'unavailable'});
});

test('电脑在批准和切换前复核授权，撤销和迟到的成功回执不会激活新程序',async t=>{
  let allowed=true;
  const options={authorized:()=>allowed};
  const {m,post,root,seen}=fixture(t,options);
  const first=await post(req());
  allowed=false;
  assert.throws(()=>m.approve(first.jobId),{code:'forbidden'});
  assert.equal(seen.length,0);
  allowed=true;
  const second=await post(req());
  options.change=job=>{if(job.state==='activating') allowed=false;};
  m.approve(second.jobId);
  const result=await m.wait(second.jobId);
  assert.equal(result.state,'cancelled');
  assert.equal(result.code,'forbidden');
  assert.equal(managedBin(root,'CODEX'),null);
});
test('拒绝无电脑端复核回调的远端安装，即使本地可用',async t=>{
  const {root}=fixture(t);
  const m=createMaintenance({root,hostId});
  t.after(()=>m.close());
  await assert.rejects(m.dispatch(device,req(),grant),{code:'forbidden'});
  assert.deepEqual(m.list(),[]);
});
test('手机请求、电脑操作及第二个服务进程均不能在后台替换已经确认的目标',async t=>{
  const started=Promise.withResolvers(), release=Promise.withResolvers();
  const one=fixture(t,{before:async step=>{
    if(step.phase==='install'){started.resolve();await release.promise;}
  }});
  const two=fixture(t,{root:one.root});
  const job=await one.post(req());
  const waiting=two.m.requestLocal('CODEX','install');
  one.m.approve(job.jobId);
  await started.promise;
  try {
    const other=one.m.requestLocal('PI','install');
    assert.throws(()=>one.m.approve(other.jobId),{code:'busy'});
    assert.throws(()=>one.m.approve(job.jobId),{code:'conflict'});
    const parallel=await accept(two.m,'CLAUDE');
    assert.equal(parallel.code,'busy');
    assert.equal(two.seen.length,0);
    assert.equal((await one.post(ref(job))).state,'installing');
  } finally { release.resolve(); }
  assert.equal((await one.m.wait(job.jobId)).state,'ready');
  two.m.approve(waiting.jobId);
  assert.equal((await two.m.wait(waiting.jobId)).code,'stale');
  assert.equal(two.seen.length,0);
});
for (const action of ['cancel','remote','revoke','close','timeout']) {
  test(action+' 终止已批准的下载，等待取消完成并清理临时目录',async t=>{
    const started=Promise.withResolvers();
    const {m,root,seen,post} = fixture(t,{timeoutMs:action==='timeout'?80:2_000,
      before:async({signal})=>{
        started.resolve();
        await new Promise(resolve=>signal.addEventListener('abort',resolve,{once:true}));
      }});
    const job=await post(req());
    m.approve(job.jobId);
    await started.promise;
    const done=m.wait(job.jobId);
    if (action==='cancel') m.cancel(job.jobId);
    if (action==='remote') await post(ref(job,'cancel'));
    if (action==='revoke') await m.revoke(device);
    if (action==='close') await m.close();
    const result=await done;
    assert.equal(result.state,action==='timeout'?'failed':'cancelled');
    if(action==='timeout') assert.equal(result.code,'timeout');
    assert.equal(seen[0].signal.aborted,true);
    assert.equal(fs.existsSync(seen[0].cwd),false);
    assert.equal(seen.length,1);
    assert.equal(managedBin(root,'CODEX'),null);
  });
}
test('取消发生在激活回调时，原子切换不会提交，清理后可以重新申请',async t=>{
  const options={};
  const {root,m}=fixture(t,options);
  await accept(m);
  const old=managedBin(root,'CODEX');
  options.version='2.0.0';
  options.change=(job,ctl)=>{if(job.state==='activating') ctl.cancel(job.jobId);};
  assert.equal((await accept(m,'CODEX','update')).state,'cancelled');
  assert.deepEqual(managedBin(root,'CODEX'),old);
  delete options.change;
  assert.equal((await accept(m,'CODEX','update')).state,'ready');
  assert.equal(managedBin(root,'CODEX').version,'2.0.0');
});

test('Codex 的包装脚本和本机平台可执行文件都要保留在私有版本内',async t=>{
  const {m,root}=fixture(t);
  assert.equal((await accept(m)).state,'ready');
  const cli=managedBin(root,'CODEX');
  const folder=path.join(path.dirname(cli.args[0]),'..','..','codex-'+platform);
  fs.rmSync(path.join(folder,'vendor'),{recursive:true});
  assert.throws(()=>managedBin(root,'CODEX'),{code:'unavailable'});
});
test('原子指针提交失败时仍能使用旧版本，不公布新程序和路径',async t=>{
  const options={};
  const {m,root}=fixture(t,options);
  assert.equal((await accept(m,'PI')).state,'ready');
  const old=managedBin(root,'PI');
  options.version='1.11.1';
  const rename=fs.renameSync;
  const mock=t.mock.method(fs,'renameSync',(a,b)=>{
    if (b.startsWith(root+path.sep) && b.endsWith(path.sep+'active.json')) {
      throw Object.assign(new Error('模拟空间不足'),{code:'ENOSPC'});
    }
    return rename(a,b);
  });
  const result=await accept(m,'PI','update');
  mock.mock.restore();
  assert.equal(result.state,'failed');
  assert.equal(result.code,'no_space');
  assert.equal(result.version,'');
  assert.deepEqual(managedBin(root,'PI'),old);
  assert.equal(JSON.stringify(result).includes(root),false);
});
test('界面回调失败不影响安装，列表容量受限，重复状态查询不重启进程',async t=>{
  const {m,post,seen}=fixture(t,{change:()=>{throw new Error('模拟窗口关闭');}});
  for (let n=0;n<132;n++) m.deny(m.requestLocal('PI','install').jobId);
  assert.ok(m.list().length<=128);
  const intent=await post(req('PI'));
  m.approve(intent.jobId);
  assert.equal((await m.wait(intent.jobId)).state,'ready');
  for (let i=0;i<5;i++) assert.equal((await post(ref(intent))).state,'ready');
  assert.equal(seen.length,3);
});

test('已有私有版本丢失发布指针时阻止加载另一个系统安装',async t=>{
  const {root,m}=fixture(t);
  await accept(m,'PI');
  const marker=path.join(root,'managed-cli','PI','active.json');
  fs.unlinkSync(marker);
  assert.throws(()=>managedBin(root,'PI'),{code:'unavailable'});
  assert.equal(managedBin(root,'CLAUDE'),null);
});
test('批准在启动前撤回时不执行安装命令，远端不能使用本地记录',async t=>{
  const {m,post,seen}=fixture(t);
  const local=m.requestLocal('PI','install');
  await assert.rejects(post(ref(local)),{code:'not_found'});
  await assert.rejects(post(ref(local,'cancel')),{code:'not_found'});
  m.approve(local.jobId);
  m.cancel(local.jobId);
  assert.equal((await m.wait(local.jobId)).state,'cancelled');
  assert.equal(seen.length,0);
});
test('安装中失去权限后不发起版本校验和切换',async t=>{
  let allowed=true;
  const {m,post,root,seen}=fixture(t,{authorized:()=>allowed,
    before:step=>{if (step.phase==='install') allowed=false;}});
  const command=req('CLAUDE');
  const job=await post(command);
  m.approve(job.jobId);
  assert.equal((await m.wait(job.jobId)).code,'forbidden');
  assert.equal(managedBin(root,'CLAUDE'),null);
  assert.equal(seen.length,2);
  await assert.rejects(post(ref(job)),{code:'forbidden'});
});

function processFixture(t,source) {
  const root=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'douya-process-')));
  const npm=path.join(root,'synthetic','npm','bin','npm-cli.js');
  write(npm,source);
  // 把本次进程内的 npm 查找指向合成夹具，从未调用真实 npm 或本机已安装的助手。
  const candidate=path.join(path.dirname(process.execPath),process.platform==='win32'?'node_modules/npm/bin/npm-cli.js':'npm');
  const native=fs.realpathSync.native;
  t.mock.method(fs.realpathSync,'native',(file,...args)=>file===candidate ? npm : native(file,...args));
  const m=createMaintenance({root,hostId:''});
  t.after(async()=>{await m.close();fs.rmSync(root,{recursive:true,force:true});});
  const cp=require('node:child_process');
  const spawn=cp.spawn, spawned=[], first=Promise.withResolvers();
  t.mock.method(cp,'spawn',(exe,args,opts)=>{
    const ownChild=process.platform==='win32' && exe===path.join(process.env.SystemRoot,'System32','taskkill.exe') &&
      spawned.some(s=>String(s.child.pid)===args[1]);
    if (ownChild) return spawn(exe,args,opts);
    assert.equal(exe,process.execPath);
    assert.ok(args[0]===npm || args[0].startsWith(root+path.sep));
    const child=spawn(exe,args,opts);
    spawned.push({child,args,opts});
    child.once('spawn',()=>first.resolve(true));
    return child;
  });
  return {m,root,spawned,first};
}
test('合成 npm 和版本命令真实启动，使用独立目录且不经过系统 shell',async t=>{
  const product='@earendil-works/pi-coding-agent', version='1.2.3';
  const lock={lockfileVersion:3,packages:{'':{},['node_modules/'+product]:tarball(product,version)}};
  const {m,spawned,root}=processFixture(t,[
    "const fs=require('node:fs');",
    "if(process.argv[2]==='install'){",
    "fs.writeFileSync('package-lock.json',JSON.stringify("+JSON.stringify(lock)+"));",
    "}else if(process.argv[2]==='ci'){",
    "const folder='node_modules/@earendil-works/pi-coding-agent/';",
    "fs.mkdirSync(folder+'dist/bundle',{recursive:true});",
    "fs.writeFileSync(folder+'package.json',JSON.stringify({name:'"+product+"',version:'1.2.3',bin:{pi:'dist/bundle/cli.js'}}));",
    "fs.writeFileSync(folder+'dist/bundle/cli.js',\"console.log('1.2.3')\");",
    "}else process.exit(5);",
  ].join('\n'));
  const result=await accept(m,'PI');
  assert.equal(result.state,'ready',JSON.stringify(result));
  assert.equal(spawned.length,3);
  for (const {opts,child} of spawned) {
    assert.equal(opts.shell,false);
    assert.ok(opts.cwd.startsWith(root+path.sep));
    assert.equal(child.exitCode,0);
  }
  assert.equal(spawned.at(-1).args.at(-1),'--version');
  assert.equal(managedBin(root,'PI').version,version);
});
test('真实中止当前安装子进程并等待它退出，不遗留临时项目',async t=>{
  const {m,spawned,first}=processFixture(t,'setTimeout(()=>process.exit(1),30000);');
  const {jobId}=m.requestLocal('PI','install');
  m.approve(jobId);
  const done=m.wait(jobId);
  assert.equal(await Promise.race([first.promise,done.then(()=>false)]),true);
  m.cancel(jobId);
  assert.equal((await done).state,'cancelled');
  assert.equal(spawned.length,1);
  const {child,opts}=spawned[0];
  assert.ok(child.exitCode!==null || child.signalCode!==null);
  assert.equal(fs.existsSync(opts.cwd),false);
});
