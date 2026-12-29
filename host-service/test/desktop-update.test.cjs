// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const {createHash}=require('node:crypto');
const fs=require('node:fs');
const https=require('node:https');
const os=require('node:os');
const path=require('node:path');
const {Readable}=require('node:stream');
const {EventEmitter}=require('node:events');
const {deflateRawSync,crc32}=require('node:zlib');
const update=require('../desktop-update.cjs');
const site='https://github.com/leezzou/tanuki/releases';
const api='https://api.github.com/repos/leezzou/tanuki/releases';
const digest=data=>createHash('sha256').update(data).digest('hex');
const stamp=(version,channel='workspacecheck')=>({schemaVersion:1,version,channel});
const name='douya-host-macos-arm64.zip';
const sums='RELEASE-SHA256SUMS';
const version='0.1.100';
const listPage=api+'?per_page=20&page=';

// 按发布脚本的标准 ZIP 目录构造极小的合成包，内容均为测试字节，不加载其中的文件。
function bundle({target='macos-arm64',tag=version,arch='arm64',channel,extra=''}={}) {
  const files={
    'host-service/release.json':JSON.stringify(stamp(tag,channel)),
    'runtime/origin.json':JSON.stringify({platform:'darwin',arch}),
    'host-service/host.cjs':'fixture', 'runtime/bin/node':'fixture', 'start.command':'fixture',
    'host-service/portable.cjs':'fixture','host-service/desktop-update.cjs':'fixture','SHA256SUMS':'fixture',
  };
  if(extra) files[extra]='fixture';
  const records=[],locals=[];
  let offset=0;
  for(const [file,text] of Object.entries(files)) {
    const filename=Buffer.from('Douya-Host-'+target+'/'+file);
    const data=Buffer.from(text), payload=deflateRawSync(data);
    const header=Buffer.alloc(30);
    header.writeUInt32LE(0x04034b50); header.writeUInt16LE(20,4); header.writeUInt16LE(8,8);
    header.writeUInt32LE(crc32(data),14); header.writeUInt32LE(payload.length,18);
    header.writeUInt32LE(data.length,22); header.writeUInt16LE(filename.length,26);
    const central=Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50); central.writeUInt16LE(788,4); header.copy(central,6,4,30);
    central.writeUInt32LE(0x81a40000,38); central.writeUInt32LE(offset,42);
    records.push(central,filename);
    locals.push(header,filename,payload);
    offset+=header.length+filename.length+payload.length;
  }
  const index=Buffer.concat(records);
  const end=Buffer.alloc(22);end.writeUInt32LE(0x06054b50);
  end.writeUInt16LE(records.length/2,8);end.writeUInt16LE(records.length/2,10);
  end.writeUInt32LE(index.length,12);end.writeUInt32LE(offset,16);
  return Buffer.concat([...locals,index,end]);
}
function release(data=bundle(),manifest) {
  const tag='v'+version;
  const others=['macos','windows','linux'].flatMap(os=>['x64','arm64'].map(arch=>'douya-host-'+os+'-'+arch+'.zip'))
    .filter(zip=>zip!==name);
  const list=Buffer.from((manifest ?? digest(data)+'  '+name+'\n'+digest('source')+'  Tanuki-'+version+'-source.zip\n')+
    others.map(zip=>digest(zip)+'  '+zip+'\n').join(''));
  const asset=(filename,id,bytes)=>({name:filename,id,url:api+'/assets/'+id,state:'uploaded',
    browser_download_url:site+'/download/'+tag+'/'+filename,digest:'sha256:'+digest(bytes),size:bytes.length});
  return {data,list,meta:{id:24,url:api+'/24',html_url:site+'/tag/'+tag,tag_name:tag,draft:false,prerelease:true,
    assets:[asset(name,11,data),asset(sums,12,list),...others.map((zip,i)=>asset(zip,13+i,Buffer.from(zip)))]}};
}

function fixture(t) {
  const home=fs.mkdtempSync(path.join(os.tmpdir(),'douya-check-'));
  const kit=path.join(home,'kit');
  fs.mkdirSync(kit);
  t.after(()=>fs.rmSync(home,{recursive:true,force:true}));
  const calls=[],lines=[],questions=[];
  const state={...release(),home,kit,calls,lines,questions,answer:'y'};
  function local(value=stamp('0.1.99'),platform='darwin',arch='arm64') {
    fs.writeFileSync(path.join(kit,'release.json'),JSON.stringify(value));
    return update.current(kit,platform,arch);
  }
  state.current=local;
  state.files=()=>fs.readdirSync(home,{recursive:true}).filter(item=>!item.startsWith('kit'));
  state.run=async(info=local(),overrides={})=>update.check(info,{
    print:s=>lines.push(s), ask:async q=>{questions.push(q);return state.answer;},...overrides,
  });
  t.mock.method(os,'homedir',()=>home);
  // 模拟 Node HTTPS 响应，测试不调用外网、服务、账号或全局浏览器。
  t.mock.method(https,'get',(requested,options,success)=>{
    const url=String(requested);
    calls.push({url,options});
    const req=Object.assign(new EventEmitter(),{setTimeout(){}});
    queueMicrotask(()=>{
      if(state.error){req.emit('error',state.error);return;}
      let data;
      if(url.startsWith(listPage)) {
        const offset=20*(Number(url.slice(listPage.length))-1);
        data=Buffer.from(JSON.stringify((state.feed || [state.meta]).slice(offset,offset+20)));
      }
      else if(url===api+'/assets/12') data=state.list;
      else if(url===api+'/assets/11'||url===state.redirect) data=state.data;
      else return req.emit('error',Error('未定义的请求'));
      const redirect=url===api+'/assets/11' && state.redirect;
      const stream=Readable.from((async function*() {
        yield data.subarray(0,50);
        if (url===(state.interruptAt || api+'/assets/11') && state.interrupt) {
          await new Promise(resolve=>setImmediate(resolve));
          state.interrupt();
        }
        yield data.subarray(50);
      })());
      stream.statusCode=redirect?302:state.status||200;
      stream.headers=redirect?{location:redirect}:{'content-length':String(data.length),...state.headers};
      success(stream);
    });
    return req;
  });
  return state;
}

test('六个系统包按运行平台选择，不支持的平台或未标记源码只给官方页',async t=>{
  const f=fixture(t);
  for(const [platform,system] of [['win32','windows'],['darwin','macos'],['linux','linux']]) {
    for(const arch of ['x64','arm64']) assert.equal(f.current(stamp('0.1.71'),platform,arch).asset,'douya-host-'+system+'-'+arch+'.zip');
  }
  for(const record of [update.current(f.home),f.current(stamp('0.1.71'),'linux','ia32'),
    f.current(stamp('0.1.71','other')),f.current(stamp('0.1.071')),f.current({...stamp('1.2.3'),url:'invalid'})]) {
    await f.run(record);
  }
  assert.equal(f.calls.length,0);
  assert.equal(f.questions.length,0);
  assert(f.lines.some(s=>s.includes(site)));
});

test('整数 patch 升级先核对发布摘要，只有确认才接收并留下本平台 ZIP',async t=>{
  const f=fixture(t);
  f.answer='';
  await f.run();
  assert.deepEqual(f.calls.map(c=>c.url),[listPage+1,api+'/assets/12']);
  assert.deepEqual(f.files(),[]);
  f.answer='y';
  f.redirect='https://release-assets.githubusercontent.com/github-production-release-asset/123/11111111-2222-3333-4444-555555555555?key=dont-print';
  await f.run();
  assert.equal(f.calls.at(-1).url,f.redirect);
  const outputs=f.files().filter(x=>x.endsWith('.zip'));
  assert.equal(outputs.length,1);
  assert.deepEqual(fs.readFileSync(path.join(f.home,outputs[0])),f.data);
  const text=f.lines.join('\n');
  for(const s of [version,'100%',digest(f.data),'start.command','新文件夹','SHA-256']) assert(text.includes(s),s);
  assert(!text.includes('dont-print'));
  for(const {options} of f.calls) {
    assert.equal(options.rejectUnauthorized,true);
    assert.equal(options.minVersion,'TLSv1.2');
    assert(!Object.keys(options.headers).some(h=>/cookie|authorization/i.test(h)));
  }
});

test('同版和低版不降级，正式渠道不取预发布，草稿和非法版本跳过',async t=>{
  const f=fixture(t);
  f.feed=[{...f.meta,tag_name:'v2.1.1',draft:true},{...f.meta,tag_name:'v2.1.1-beta'},f.meta];
  for(const value of [version,'1.0.0']) await f.run(f.current(stamp(value)));
  assert.equal(f.questions.length,0);
  assert.equal(f.lines.filter(s=>s.includes('没有更高版本')).length,2);
  const stable=f.current(stamp('0.1.99','production'));
  await f.run(stable);
  assert.equal(f.calls.at(-1).url,listPage+1);
  assert.equal(f.questions.length,0);
  Object.assign(f,release(bundle({channel:'production'})));
  f.meta.prerelease=false;
  delete f.feed;
  await f.run(stable);
  assert.equal(f.files().filter(s=>s.endsWith(name)).length,1);
});

test('仓库、附件标识、大小、摘要或发布清单不符时仅显示官方页',async t=>{
  const f=fixture(t);
  const data=bundle(),row=digest(data)+'  '+name+'\n',src=digest('source')+'  Tanuki-'+version+'-source.zip\n';
  for(const change of [
    ()=>{f.meta.url='https://example.invalid/24';},()=>{f.meta.html_url+='?not-public';},
    ()=>{f.meta.assets[0].url+='/wrong';},()=>{f.meta.assets[0].browser_download_url+='#invalid';},
    ()=>{f.meta.assets[0].size=193*1024*1024;},()=>{delete f.meta.assets[1].digest;},
    ()=>{f.meta.assets.push(f.meta.assets[0]);},()=>{f.list[0]^=1;},
    ()=>Object.assign(f,release(data,row+row+src)),()=>Object.assign(f,release(data,row)),
    ()=>Object.assign(f,release(data,digest('other')+'  '+name+'\n'+src)),
  ]) {
    Object.assign(f,release());
    change();
    await f.run();
    assert.equal(f.questions.length,0);
    assert.equal(f.lines.at(-1),site);
  }
  assert(!f.calls.some(r=>r.url.endsWith('/11')));
  assert.deepEqual(f.files(),[]);
});

test('仅允许 GitHub 的 HTTPS 附件跳转，不输出服务器文本或私有参数',async t=>{
  const f=fixture(t);
  const withUser=new URL('https://release-assets.githubusercontent.com');
  withUser.username='synthetic';
  const tail='/github-production-release-asset/123/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee?private=synthetic';
  for(const prefix of ['http://release-assets.githubusercontent.com','https://example.invalid',
    'https://release-assets.githubusercontent.com.example.invalid','https://release-assets.githubusercontent.com:8888',
    withUser.href.slice(0,-1),'https://release-assets.githubusercontent.com/other']) {
    f.redirect=prefix+tail;
    await f.run();
    assert.equal(f.calls.at(-1).url,api+'/assets/11');
    assert.deepEqual(f.files(),[]);
  }
  f.error=Object.assign(Error('synthetic'),{code:'ECONNRESET'});
  await f.run();
  delete f.error;
  f.status=429;
  await f.run();
  const text=f.lines.join('\n');
  assert(!text.includes('synthetic'));
  assert(text.includes('网络') && text.includes('限制'));
});

test('拦截损坏、截短、标错架构、错误渠道或版本及非便携包，清理临时文件',async t=>{
  const f=fixture(t);
  for(const zip of [bundle({arch:'x64'}),bundle({target:'macos-x64'}),bundle({extra:'../other'}),
      bundle({tag:'0.0.9'}),bundle({channel:'production'}),Buffer.from('not-a-zip'),null,undefined]) {
    Object.assign(f,release(zip||bundle()));
    if(zip===null) f.data[20]^=1;
    if(zip===undefined) f.data=f.data.subarray(0,-1);
    await f.run();
    assert.equal(f.calls.at(-1).url,api+'/assets/11');
    assert.deepEqual(f.files(),[]);
  }
  assert(!f.lines.some(s=>s.includes('核验通过')));
});

test('下载中取消后没有临时文件，不覆盖同名文件或删除非本次创建的文件',async t=>{
  const f=fixture(t);
  await f.run(f.current(),{cancel:(done,phase)=>new Promise(resolve=>{
    if(phase==='下载') f.interrupt=resolve;
    else done.addEventListener('abort',resolve,{once:true});
  })});
  delete f.interrupt;
  assert.equal(f.calls.at(-1).url,api+'/assets/11');
  assert(f.lines.some(s=>s.includes('已取消')));
  assert.deepEqual(f.files(),[]);
  const create=fs.promises.mkdtemp;
  for(const file of [name,'.download.part']) {
    let previous;
    const mock=t.mock.method(fs.promises,'mkdtemp',async prefix=>{
      const dir=await create(prefix);
      previous=path.join(dir,file);
      fs.writeFileSync(previous,'previous');
      return dir;
    });
    await f.run();
    mock.mock.restore();
    assert.equal(fs.readFileSync(previous,'utf8'),'previous');
  }
});

test('只能从电脑前台主动检查，返回后仍停留原菜单，停止任务仍要确认',async t=>{
  const host=require('../host.cjs');
  const f=fixture(t);
  assert.deepEqual(host.parse(['--version']),{hostVersion:true});
  assert.deepEqual(host.parse(['--check-update']),{checkDesktop:true});
  assert.throws(()=>host.parse(['--headless','--check-update']));
  assert.deepEqual(host.parse(['--update','PI']),{update:'PI'});
  const entries=['u','','u','q','n','q','y'];
  const questions=[];
  const ui={root:f.home,defaultLaunch:true,print:()=>{},stopped:()=>false,
    checkDesktop:()=>f.run(),ask:async text=>{questions.push(text);assert(entries.length);return entries.shift();}};
  f.answer='n';
  assert.equal(await host.openHost(host.parse([]),ui),null);
  assert.equal(f.questions.length,1);
  const server={address:'127.0.0.1',port:48428,stats:()=>({active:1})};
  await host.menu({server,config:{agents:['CODEX']},memory:{}},ui);
  assert.equal(f.questions.length,2);
  assert.equal(questions.filter(s=>s.includes('中断并停止')).length,2);
  assert.equal(entries.length,0);
  assert.deepEqual(f.files(),[]);
});

function keyboard(t) {
  const {PassThrough}=require('node:stream');
  const input=new PassThrough(),output=new PassThrough();
  input.isTTY=output.isTTY=true;
  input.setRawMode=on=>{input.isRaw=on;};
  const stop=new AbortController();
  const ui=require('../key-menu.cjs').terminal(input,output,stop.signal);
  t.after(()=>{stop.abort();ui.dialog.close();input.destroy();output.destroy();});
  return {input,stop,ui};
}

test('读取发布列表或摘要时按回车取消，只中止这一轮检查，继续处理原服务和停止确认',{timeout:5000},async t=>{
  const host=require('../host.cjs');
  const {input,stop,ui}=keyboard(t);
  const f=fixture(t);
  const checks=[listPage+1,api+'/assets/12'];
  const actions=['u','u','q','n','q','y'],prompts=[];
  const server={address:'127.0.0.1',port:48428,stats:()=>({active:1})};
  await host.menu({server,config:{agents:['CODEX']},memory:{}},{
    print:()=>{},stopped:()=>stop.signal.aborted,ask:text=>{
      prompts.push(text);
      assert.ok(actions.length);
      const result=ui.ask(text);
      input.write(actions.shift()+'\r');
      return result;
    },
    checkDesktop:()=>{
      f.interruptAt=checks.shift();
      f.interrupt=()=>input.write('\r');
      return f.run(f.current(),{signal:stop.signal,cancel:(signal,phase)=>ui.ask(phase+'时按回车取消\n',signal)});
    },
  });
  assert.equal(f.lines.filter(s=>s.includes('已取消检查')).length,2);
  assert.deepEqual(f.calls.map(c=>c.url),[listPage+1,listPage+1,api+'/assets/12']);
  assert.equal(f.questions.length,0);
  assert.equal(prompts.filter(s=>s.includes('中断并停止')).length,2);
  assert.equal(actions.length,0);
  assert.equal(stop.signal.aborted,false);
  assert.deepEqual(f.files(),[]);
});

test('检查和下载完成时均撤销取消提示，后续键盘仍可输入且不会吞掉停止确认',{timeout:5000},async t=>{
  const {input,stop,ui}=keyboard(t);
  const f=fixture(t);
  const prompts=[];
  await f.run(f.current(),{cancel:(signal,phase)=>{
    prompts.push(phase);
    return ui.ask(phase+'时按回车取消\n',signal);
  }});
  assert.deepEqual(prompts,['检查','下载']);
  const pending=ui.ask('操作 ');
  input.write('q\r');
  assert.equal(await pending,'q');
  assert.equal(stop.signal.aborted,false);
});

test('跨页跳过纯手机补丁和正文链接，遇到残缺电脑端版本只报错，不回退',async t=>{
  const f=fixture(t);
  function phone(patch) {
    const tag_name='v0.1.'+patch;
    return {...f.meta,id:patch,url:api+'/'+patch,html_url:site+'/tag/'+tag_name,tag_name,
      assets:[{name:'app-update.json'},{name:sums}],body:'https://example.invalid/older'};
  }
  f.answer='n';
  f.feed=[...Array.from({length:21},(_,i)=>phone(121-i)),f.meta];
  await f.run();
  assert.deepEqual(f.calls.map(c=>c.url),[listPage+1,listPage+2,api+'/assets/12']);
  assert.equal(f.questions.length,1);
  f.feed=[phone(102),phone(101),f.meta];
  for(const filename of ['douya-host.zip','douya-host-linux-x64.zip',name]){
    f.feed[1].assets=[{name:filename}];
    f.calls.length=0;
    await f.run();
    assert.deepEqual(f.calls.map(c=>c.url),[listPage+1]);
    assert.equal(f.questions.length,1);
    assert.equal(f.lines.at(-1),site);
  }
  assert.deepEqual(f.files(),[]);
});

test('发布清单中其他平台摘要不一致或缺少任一平台时禁止下载',async t=>{
  const f=fixture(t);
  f.meta.assets.at(-1).digest='sha256:'+digest('other');
  await f.run();
  f.meta.assets.pop();
  await f.run();
  assert.equal(f.questions.length,0);
  assert(f.lines.some(s=>s.includes('摘要不一致')));
  assert(f.lines.some(s=>s.includes('不完整')));
  assert.deepEqual(f.files(),[]);
});
