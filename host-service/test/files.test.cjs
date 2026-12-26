'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 所有数据和目录均由测试独立创建。不对外发请求，不调用真实助手。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {createHash, randomUUID} = require('node:crypto');
const {setImmediate: tick} = require('node:timers/promises');
const {workspace} = require('../identity.cjs');
const {createFiles, fileLimits} = require('../files.cjs');

const hostId = randomUUID(), phone = randomUUID(), other = randomUUID();
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const data = bytes => Buffer.from(bytes).toString('base64');
const fails = (job, ...codes) => assert.rejects(job, cause => {
  assert.ok(codes.includes(cause.code),'应拒绝为 '+codes.join('/')+'，实际为 '+cause.code);
  assert.equal(cause.message, cause.code);
  return true;
});

function fixture(t) {
  const tmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'douya-files-')));
  const root = path.join(tmp,'server'), cwd = path.join(tmp,'project'), outside = path.join(tmp,'outside');
  for (const p of [root,cwd,outside]) fs.mkdirSync(p,{mode:0o700});
  const grant = {...workspace(root,cwd),revision:randomUUID(),agents:['CLAUDE'],
    permissions:['chat','files.read','files.write']};
  let clock = 1700000000000, files;
  t.after(async()=>{
    try { await files?.close(); } finally { fs.rmSync(tmp,{recursive:true,force:true}); }
  });
  const start = () => {files=createFiles({root,hostId,now:()=>clock});};
  start();
  const req = (method,params={},more={}) => ({
    v:1,hostId,id:randomUUID(),agentId:'',sessionId:'',taskId:'',seq:0,
    method:'files.'+method,params:{workspaceId:grant.workspaceId,...params},...more
  });
  async function run(r,auth=grant,device=phone,signal) {
    const {result,...envelope} = await files.dispatch(device,r,auth,signal);
    const {params,method,...head} = r;
    assert.deepEqual(envelope,head);
    return result;
  }
  const call = (method,params,auth,device,signal)=>run(req(method,params),auth,device,signal);
  const issue = (name,size,sha256)=>req('upload.begin',{path:name,size,...(sha256?{sha256}:{})});
  const chunk = (uploadId,offset,bytes)=>req('upload.chunk',{uploadId,offset,data:data(bytes)});
  const file = name=>path.join(cwd,name);
  return {tmp,root,cwd,outside,file,grant,req,run,call,issue,chunk,get files(){return files;},
    async restart(){await files.close();start();},advance(ms){clock+=ms;}};
}

test('只承认空目标信封及主机实际授予的项目、权限和设备，不回传路径或系统错误',async t=>{
  const {req,run,grant,issue,cwd,root} = fixture(t);
  assert.deepEqual(fileLimits(root,cwd),{maxFile:67108864,maxChunk:65536,maxPage:200,sameVolume:true});
  const list = req('list',{path:''});
  for(const extra of [{v:2},{sessionId:'else'},{agentId:'CLAUDE'},{taskId:'else'},{seq:1},
    {id:''},{entry:'extra'},{params:{...list.params,cwd}},{method:'host.info'}]) {
    await fails(run({...list,...extra}),'invalid_request','unsupported');
  }
  await fails(run({...list,hostId:randomUUID()}),'forbidden');
  await fails(run(list,grant,'not-a-device'),'forbidden');
  await fails(run(req('list',{path:'',workspaceId:'else'})),'forbidden');
  await fails(run(list,{...grant,permissions:['files.write']}),'forbidden');
  await fails(run(issue('new',0),{...grant,permissions:['files.read']}),'forbidden');
  await fails(run(list,{...grant,revision:''}),'forbidden');
  await fails(run(req('read',{path:'missing.txt'})),'not_found');
});

test('只显示普通项目项，过滤隐藏文件、账户凭据、目录逃逸、系统名和重解析点',async t=>{
  const {outside,file,call,run,issue} = fixture(t);
  const privateNames = ['.ssh','.git','.env','.npmrc','.douya-host','secret.json','db.password.txt',
    'secrets.yaml','GoogleService-Info.plist','credentials.json','API-key.env','server.pem','id_ed25519',
    'local.properties','authorized_keys','Browser Cookies','thing.sqlite','app.pfx','AppData','System32','autorun.inf'];
  for(const name of privateNames)fs.writeFileSync(file(name),'synthetic');
  fs.writeFileSync(path.join(outside,'file.txt'),'synthetic');
  fs.writeFileSync(file('可用文件.txt'),'ok');
  fs.mkdirSync(file('src'));
  fs.linkSync(path.join(outside,'file.txt'),file('alias.txt'));
  fs.symlinkSync(outside,file('link'),'junction');
  if(process.platform!=='win32')fs.symlinkSync('可用文件.txt',file('relative'));
  const page = await call('list',{path:''});
  assert.deepEqual(page.entries.map(e=>e.name).sort(),['src','可用文件.txt'].sort());
  assert.equal(page.entries.find(e=>e.name==='src').directory,true);
  assert.equal(page.entries.find(e=>e.name==='可用文件.txt').size,2);
  for(const path of [...privateNames,'..','../file','..\\outside/file','/tmp/name','a//b','./src',
    'C:/file','\\\\host\\share','src/a:stream','src/CON.txt','src/COM1','src/aux','x ','x.',
    'a\u0000b','\u202eexe','．env','src/NUL.txt','~1','x/'.repeat(40)+'name','link/file.txt',
    ...(process.platform==='win32'?[]:['relative'])]){
    await fails(call('read',{path}),'invalid_request','forbidden');
    await fails(run(issue(path,1)),'invalid_request','forbidden','conflict');
  }
  await fails(call('read',{path:'alias.txt'}),'forbidden');
  await fails(call('list',{path:'link'}),'forbidden');
  await fails(run(issue('link/create.txt',1)),'forbidden');
  assert.deepEqual(fs.readdirSync(outside),['file.txt']);
});

test('列表分页有界、游标限原目录和设备，变更后需要刷新',async t=>{
  const {file,call,grant}=fixture(t);
  fs.mkdirSync(file('sub'));
  for(let n=0;n<9;n++)fs.writeFileSync(file('fi'+n+'.js'),'x');
  const page=cursor=>call('list',{path:'',limit:3,cursor});
  let {entries,nextCursor}=await page('');
  assert.equal(entries.length,3);
  const first=nextCursor;
  assert.ok(first);
  await fails(call('list',{path:'sub',cursor:first}),'stale');
  await fails(call('list',{path:'',cursor:first},grant,other),'stale');
  while(nextCursor){
    const p=await page(nextCursor);entries=entries.concat(p.entries);nextCursor=p.nextCursor;
    assert.ok(entries.length<=10);
  }
  assert.equal(new Set(entries.map(x=>x.name)).size,10);
  fs.writeFileSync(file('new.txt'),'ok');
  await fails(page(first),'stale');
  await fails(call('list',{path:'',limit:201}),'capacity','invalid_request');
  await fails(call('list',{path:'',limit:0}),'invalid_request');
});

test('读取按原始字节分块，档案替换、设备或授权变更不能续读',async t=>{
  const {file,grant,call}=fixture(t);
  const path='demo.bin', bytes=Buffer.alloc(65540,0x37);
  bytes.set(Buffer.from('你好'),65533);
  fs.writeFileSync(file(path),bytes);
  const first=await call('read',{path});
  assert.equal(first.nextOffset,65536);
  assert.equal(first.eof,false);
  const more={path,offset:first.nextOffset,version:first.version};
  const last=await call('read',more);
  assert.deepEqual(Buffer.concat([Buffer.from(first.data,'base64'),Buffer.from(last.data,'base64')]),bytes);
  assert.equal(last.eof,true);
  assert.equal(last.nextOffset,bytes.length);
  await fails(call('read',{path,offset:1}),'invalid_request','stale');
  await fails(call('read',{path,limit:65537}),'capacity');
  await fails(call('read',more,{...grant,revision:randomUUID()}),'stale');
  await fails(call('read',more,grant,other),'stale');
  fs.renameSync(file(path),file('old.bin'));fs.writeFileSync(file(path),bytes);
  await fails(call('read',more),'stale');
  fs.writeFileSync(file('empty.txt'),'');
  const empty=await call('read',{path:'empty.txt'});
  assert.ok(empty.size===0 && empty.eof && empty.data==='');
  fs.truncateSync(file('empty.txt'),64*1024*1024+1);
  await fails(call('read',{path:'empty.txt'}),'capacity');
});

test('上传断点跨重启，块、建档、结束回执可重试，删除完成的文件不会触发重新发布',async t=>{
  const {file,call,run,issue,chunk,restart}=fixture(t);
  fs.mkdirSync(file('文档'));
  const name='文档/新文件.bin',bytes=Buffer.concat([Buffer.alloc(65536,19),Buffer.from('豆芽')]);
  const begin=issue(name,bytes.length,digest(bytes));
  const a=await run(begin);
  assert.deepEqual(a,{uploadId:a.uploadId,path:name,size:bytes.length,offset:0,done:false,sha256:digest(bytes)});
  const uploadId=a.uploadId, first=chunk(uploadId,0,bytes.subarray(0,65536));
  const pair=await Promise.all([run(first),run(first)]);
  assert.ok(pair.every(x=>x.offset===65536));
  assert.equal(fs.existsSync(file(name)),false);
  await restart();
  assert.deepEqual(await run(begin),pair[0]);
  assert.deepEqual(await call('upload.status',{uploadId}),pair[0]);
  assert.deepEqual(await run({...first,id:randomUUID()}),pair[0]);
  await fails(run({...begin,params:{...begin.params,path:'changed.bin'}}),'conflict');
  await fails(run({...first,params:{...first.params,data:data('other')}}),'conflict');
  await fails(run(chunk(uploadId,0,'other')),'conflict');
  await fails(run(chunk(uploadId,65537,'bytes')),'conflict');
  await fails(call('upload.finish',{uploadId}),'conflict');
  await run(chunk(uploadId,65536,bytes.subarray(65536)));
  const results=await Promise.all([call('upload.finish',{uploadId}),call('upload.finish',{uploadId})]);
  assert.deepEqual(results[0],results[1]);
  assert.deepEqual(results[0],{...a,offset:bytes.length,done:true});
  assert.deepEqual(fs.readFileSync(file(name)),bytes);
  assert.equal(fs.statSync(file(name)).nlink,1);
  await fails(call('upload.cancel',{uploadId}),'conflict');
  await restart();
  fs.unlinkSync(file(name));
  assert.deepEqual(await call('upload.finish',{uploadId}),results[0]);
  assert.deepEqual(await run(begin),results[0]);
  assert.equal(fs.existsSync(file(name)),false);
});

test('同名目的地只接受一个建档，已有和迟到的文件都不被覆盖',async t=>{
  const {file,grant,run,issue,call,chunk}=fixture(t);
  fs.writeFileSync(file('exists.txt'),'old');
  await fails(run(issue('exists.txt',0)),'conflict');
  const first=await run(issue('late.txt',4));
  await fails(run(issue('late.txt',4),grant,other),'conflict');
  await run(chunk(first.uploadId,0,'test'));
  fs.writeFileSync(file('late.txt'),'user version');
  await fails(call('upload.finish',{uploadId:first.uploadId}),'conflict');
  assert.equal(fs.readFileSync(file('late.txt'),'utf8'),'user version');
  const cancelled=await call('upload.cancel',{uploadId:first.uploadId});
  assert.deepEqual(cancelled,{cancelled:true});
  assert.deepEqual(await call('upload.cancel',{uploadId:first.uploadId}),cancelled);
  await fails(call('upload.finish',{uploadId:first.uploadId}),'stale','conflict');
  assert.equal(fs.readFileSync(file('late.txt'),'utf8'),'user version');
  const e=await run(issue('zero.bin',0));
  assert.equal((await call('upload.finish',{uploadId:e.uploadId})).sha256,digest(''));
  assert.equal(fs.readFileSync(file('zero.bin')).length,0);
});

test('校验大小、偏移、标准 Base64 和 SHA-256，损坏内容不会写入项目',async t=>{
  const {file,run,issue,call,chunk}=fixture(t);
  for(const n of [-1,0.1,Number.MAX_SAFE_INTEGER+1])await fails(run(issue('a',n)),'invalid_request');
  await fails(run(issue('a',67108865)),'capacity');
  await fails(run(issue('a',5,'not-a-digest')),'invalid_request');
  const {uploadId}=await run(issue('payload.bin',2,digest('ab')));
  for(const bad of ['','YQ','YQ=','YQ===','YWJj\n','YR==','-___','☃','===='])
    await fails(call('upload.chunk',{uploadId,offset:0,data:bad}),'invalid_request');
  await fails(run(chunk(uploadId,0,Buffer.alloc(65537))),'capacity');
  await fails(run(chunk(uploadId,0,'too long')),'conflict','capacity');
  await run(chunk(uploadId,0,'cd'));
  await fails(call('upload.finish',{uploadId}),'conflict');
  assert.equal(fs.existsSync(file('payload.bin')),false);
});

test('每次检查设备、项目、授权版本，撤权只取消该设备，重启后依旧拒绝',async t=>{
  const f=fixture(t);
  const {grant,run,issue,chunk,call,file,restart}=f;
  const {uploadId}=await run(issue('first.bin',1));
  const b=await run(issue('b.bin',0),grant,other);
  const noWrite={...grant,permissions:['files.read']},newGrant={...grant,revision:randomUUID()};
  for(const job of ['status','finish','cancel','chunk']){
    const args={uploadId,...(job==='chunk'?{offset:0,data:'YQ=='}:{})};
    await fails(call('upload.'+job,args,noWrite),'forbidden');
    await fails(call('upload.'+job,args,newGrant),'forbidden','stale');
    await fails(call('upload.'+job,args,grant,other),'forbidden','not_found');
  }
  await run(chunk(uploadId,0,'a'));
  const stopping=call('upload.finish',{uploadId});
  const rejected=fails(stopping,'forbidden','cancelled','stale');
  await f.files.revoke(phone);await rejected;
  assert.equal(fs.existsSync(file('first.bin')),false);
  await restart();
  await fails(call('list',{path:''}),'forbidden');
  await fails(call('upload.finish',{uploadId}),'forbidden');
  assert.equal((await call('upload.finish',{uploadId:b.uploadId},grant,other)).done,true);
});

test('上传中替换父目录或工作区根后拒绝提交，取消信号阻止新写入',async t=>{
  const {file,cwd,outside,call,run,chunk,issue}=fixture(t);
  fs.mkdirSync(file('target'));
  const {uploadId}=await run(issue('target/x',1));
  const signal=new AbortController();
  const request=chunk(uploadId,0,'x');
  const pending=run(request,undefined,undefined,signal.signal);
  signal.abort();
  await fails(pending,'cancelled');
  assert.equal((await call('upload.status',{uploadId})).offset,0);
  await run(request);
  fs.renameSync(file('target'),file('moved'));
  fs.symlinkSync(outside,file('target'),'junction');
  await fails(call('upload.finish',{uploadId}),'forbidden','stale');
  fs.unlinkSync(file('target'));fs.mkdirSync(file('target'));
  await fails(call('upload.finish',{uploadId}),'stale');
  assert.deepEqual(fs.readdirSync(outside),[]);
  assert.ok(!fs.existsSync(file('target/x')));
  fs.renameSync(cwd,cwd+'-old');
  fs.mkdirSync(cwd);
  await fails(call('list',{path:''}),'stale','forbidden');
});

test('容量有限，过期上传释放空间，旧回执不重开，关闭可重复',async t=>{
  const f=fixture(t);
  const {run,issue,call,advance}=f;
  const original=issue('one',67108864),first=await run(original);
  await run(issue('two',67108864));
  await fails(run(issue('three',1)),'capacity');
  advance(24*3600*1000+1);
  await fails(call('upload.status',{uploadId:first.uploadId}),'stale');
  await fails(run(original),'stale');
  await run(issue('three',1));
  await Promise.all([f.files.close(),f.files.close()]);
  await fails(call('list',{path:''}),'unavailable','cancelled');
});

test('授权项目本身落在敏感目录时也不能读取，普通文件的已知凭据格式跨块拦截',async t=>{
  const f=fixture(t);
  const {file,root,grant,call,run,issue,chunk}=f;
  for (const name of ['credentials','AppData','Library','system32','secrets','.android']) {
    const target=file(name);
    fs.mkdirSync(target);
    const scoped={...grant,...workspace(root,target)};
    await fails(call('list',{path:'',workspaceId:scoped.workspaceId},scoped),'forbidden');
  }
  const marker='-----BEGIN '+'PRIVATE KEY-----';
  fs.writeFileSync(file('data.txt'),'fixture\n'+marker);
  await fails(call('read',{path:'data.txt',limit:3}),'forbidden');
  const {uploadId}=await run(issue('data2.txt',Buffer.byteLength(marker)));
  await run(chunk(uploadId,0,marker.slice(0,14)));
  await fails(run(chunk(uploadId,14,marker.slice(14))),'forbidden');
  assert.ok(!fs.existsSync(file('data2.txt')));
});

test('临时文件已写但回执未提交时按持久化偏移续传，已确认的损坏块不能发布',async t=>{
  const {root,file,run,issue,chunk,call,restart}=fixture(t);
  const {uploadId}=await run(issue('safe.txt',5));
  await run(chunk(uploadId,0,'abc'));
  const temp=path.join(root,'file-parts',uploadId);
  fs.appendFileSync(temp,'X');
  await restart();
  assert.equal((await call('upload.status',{uploadId})).offset,3);
  await run(chunk(uploadId,3,'de'));
  await call('upload.finish',{uploadId});
  assert.equal(fs.readFileSync(file('safe.txt'),'utf8'),'abcde');
  assert.equal(fs.existsSync(temp),false);

  const broken=await run(issue('broken.txt',5));
  await run(chunk(broken.uploadId,0,'abcde'));
  fs.writeFileSync(path.join(root,'file-parts',broken.uploadId),'abcdf');
  await fails(call('upload.finish',{uploadId:broken.uploadId}),'stale');
  assert.equal(fs.existsSync(file('broken.txt')),false);
});

test('私有临时文件被替换或添加硬链接时不写入，也不清理别人的数据',async t=>{
  const {file,root,outside,run,issue,chunk,call}=fixture(t);
  const {uploadId}=await run(issue('a.txt',1));
  const temp=path.join(root,'file-parts',uploadId), other=path.join(outside,'other.txt');
  fs.linkSync(temp,other);
  await fails(run(chunk(uploadId,0,'x')),'stale','unavailable');
  assert.equal(fs.statSync(other).size,0);
  fs.unlinkSync(temp);
  fs.writeFileSync(temp,'synthetic unrelated file',{mode:0o600});
  await fails(call('upload.cancel',{uploadId}),'stale');
  assert.equal(fs.readFileSync(temp,'utf8'),'synthetic unrelated file');
  assert.ok(!fs.existsSync(file('a.txt')));
});

test('完整性核对让出执行时撤销权限，后续不能继续提交',async t=>{
  const {file,grant,run,call,issue,chunk}=fixture(t);
  const block=Buffer.alloc(8192,0x31),number=32;
  const {uploadId}=await run(issue('paused',block.length*number));
  for(let i=0;i<number;i++) await run(chunk(uploadId,i*block.length,block));
  const scoped={...grant,permissions:['files.write']};
  const result=fails(call('upload.finish',{uploadId},scoped),'forbidden');
  await tick();await tick();
  scoped.permissions=[];
  await result;
  assert.ok(!fs.existsSync(file('paused')));
  assert.equal((await call('upload.status',{uploadId})).done,false);
});

test('数据库归属与互斥独立验证，主机变化不能取用上一主机的断点',async t=>{
  const f=fixture(t);
  const {root,run,issue}=f;
  await run(issue('test',10));
  assert.throws(()=>createFiles({root,hostId}),{code:'busy'});
  await f.files.close();
  assert.throws(()=>createFiles({root,hostId:randomUUID()}),{code:'forbidden'});
  await f.restart();
});

// 在单独的合成主机进程中模拟骤停或本机目录替换，正式入口没有故障注入开关。
function interruptPublication() {
  const fs=require('node:fs');
  const child=require('node:child_process'), spawn=child.spawnSync;
  const o=JSON.parse(fs.readFileSync(0,'utf8'));
  child.spawnSync=(...args)=>{
    if(o.when==='before')process.exit(83);
    if(o.when==='switch') {
      fs.renameSync(o.target,o.moved);
      fs.symlinkSync(o.outside,o.target,'junction');
    }
    if(o.when==='collision') fs.writeFileSync(o.leaf,'user',{flag:'wx'});
    const result=spawn(...args);
    if(o.when==='after' && result.status===0)process.exit(83);
    return result;
  };
  const f=require('./files.cjs').createFiles({root:o.root,hostId:o.hostId,now:()=>o.now});
  f.dispatch(o.device,o.request,o.grant).then(()=>process.exit(91),err=>{
    process.exit((o.when==='switch' && err.code==='stale') ||
      (o.when==='collision' && err.code==='conflict') ? 83 : 92);
  });
}
async function interrupted(f,when) {
  const {file,root,outside,grant,issue,run,chunk,req}=f;
  fs.mkdirSync(file('folder'));
  const {uploadId}=await run(issue('folder/out.txt',4));
  await run(chunk(uploadId,0,'safe'));
  await f.files.close();
  const request=req('upload.finish',{uploadId});
  const leaf=file('folder/out.txt');
  const input=JSON.stringify({when,root,hostId,device:phone,request,grant,now:1700000000000,
    target:file('folder'),moved:file('moved'),outside,leaf});
  const result=require('node:child_process').spawnSync(process.execPath,
    ['-e','('+interruptPublication.toString()+')()'],{
      cwd:path.join(__dirname,'..'),input,timeout:15000,windowsHide:true,
      env:process.platform==='win32'?{SystemRoot:process.env.SystemRoot,USERPROFILE:f.tmp}:{HOME:f.tmp},
      stdio:['pipe','ignore','ignore']
    });
  assert.equal(result.status,83,'未到达预期中断点 '+when);
  await f.restart();
  return {uploadId,leaf,request};
}

for(const when of ['before','after','switch','collision']) {
  test('提交临界区 '+when+' 时中断，不跟随陌生目录、不覆盖并且不二次创建',async t=>{
    const f=fixture(t);
    const {leaf,uploadId,request}=await interrupted(f,when);
    if (when==='after') {
      assert.equal(fs.statSync(leaf).nlink,2);
      assert.equal((await f.call('upload.status',{uploadId})).done,true);
      assert.equal(fs.statSync(leaf).nlink,1);
      assert.equal(fs.readFileSync(leaf,'utf8'),'safe');
      fs.unlinkSync(leaf);
      assert.equal((await f.run(request)).done,true);
      assert.ok(!fs.existsSync(leaf));
    } else {
      await fails(f.run(request),'stale','conflict','forbidden');
      if (when==='collision') assert.equal(fs.readFileSync(leaf,'utf8'),'user');
      else assert.ok(!fs.existsSync(leaf));
      assert.deepEqual(fs.readdirSync(f.outside),[]);
    }
  });
}

test('已有别名在意外退出后内容变化，不能用原摘要确认完成',async t=>{
  const f=fixture(t);
  const {leaf,uploadId}=await interrupted(f,'after');
  fs.writeFileSync(leaf,'edit');
  await fails(f.call('upload.status',{uploadId}),'stale');
  assert.equal(fs.readFileSync(leaf,'utf8'),'edit');
  assert.equal(fs.statSync(leaf).nlink,1);
});

test('模拟项目和私有区不在同一个卷，仍可读但禁止创建孤立的上传',async t=>{
  const {root,cwd,call,run,issue,file,restart}=fixture(t);
  fs.writeFileSync(file('visible'),'ok');
  const original=fs.lstatSync;
  t.mock.method(fs,'lstatSync',function(p,options){
    const st=original(p,options);
    if(st && options?.bigint && (p===root || p===path.join(root,'file-parts'))) st.dev+=1n;
    return st;
  });
  await restart();
  assert.equal(fileLimits(root,cwd).sameVolume,false);
  assert.equal((await call('read',{path:'visible'})).data,data('ok'));
  await fails(run(issue('report.txt',1)),'unsupported');
  assert.deepEqual(fs.readdirSync(cwd),['visible']);
  assert.deepEqual(fs.readdirSync(path.join(root,'file-parts')),[]);
});

test('运行时重定向私有临时文件，撤权保留陌生项目并继续回收其他临时块',async t=>{
  const f=fixture(t);
  const {root,run,issue,call,restart}=f;
  const a=await run(issue('one',5)), b=await run(issue('two',4));
  const parts=path.join(root,'file-parts'), name=path.join(parts,a.uploadId);
  fs.renameSync(name,path.join(parts,'held-by-owner'));
  fs.writeFileSync(name,'user-data',{mode:0o600});
  await f.files.revoke(phone);
  assert.equal(fs.readFileSync(name,'utf8'),'user-data');
  assert.ok(!fs.existsSync(path.join(parts,b.uploadId)));
  await restart();
  await fails(call('list',{path:''}),'forbidden');
});

test('同一个操作号不可跨上传复用，撤权不影响已完成文件',async t=>{
  const f=fixture(t);
  const {run,issue,call,chunk,file}=f;
  const first=await run(issue('one',1)), second=await run(issue('two',1));
  const confirmed=chunk(first.uploadId,0,'x');
  await run(confirmed);
  await fails(run({...chunk(second.uploadId,0,'x'),id:confirmed.id}),'conflict');
  assert.equal((await call('upload.status',{uploadId:second.uploadId})).offset,0);
  await call('upload.finish',{uploadId:first.uploadId});
  await f.files.revoke(phone);
  assert.equal(fs.readFileSync(file('one'),'utf8'),'x');
  assert.equal((await call('read',{path:'one'},f.grant,other)).data,data('x'));
});
