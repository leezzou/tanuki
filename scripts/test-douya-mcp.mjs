import test from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {bridgeArgument} from './cli-test-argument.mjs';
import {invoke,respond,tools} from '../app/src/main/assets/tools/douya-mcp.mjs';

test('工具集只通过本机接口操作，列出能力时不扫描手机',async()=>{
  const calls=[];
  const io={browser:async (method,args)=>{calls.push([method,args]);return {clientId:'hidden',ok:true,result:{authorized:false}};},
    files:async()=>({ok:true,result:{readAllowed:true,writeAllowed:false}}),
    control:async()=>{throw Error('不可用');}};
  const value=await invoke('status',{},io);
  assert.deepEqual(calls,[['status',{}]]);
  assert.match(value.content[0].text,/authorized.*false/);
  assert.doesNotMatch(JSON.stringify(value),/hidden/);
  assert.match(value.content[0].text,/writeAllowed.*false/);
  assert.ok(tools.every(t=>t.inputSchema.additionalProperties===false));
  for(const name of ['browser_view','browser_action','android_screen','android_click','shared_files'])assert.ok(tools.some(t=>t.name===name));
});

test('工具清单与调用权限分离，不能通过查看接口执行或转交身份', async()=>{
  let calls=0;
  const io={browser:async()=>{calls++;return {ok:false,error:'control_revoked'};}};
  for(const [name,args] of [
    ['browser_view',{action:'click'}],['browser_action',{action:'request_control'}],
    ['browser_action',{action:'navigate',clientId:'x'}],['android_click',{id:'../../screen'}],
    ['shared_files',{action:'delete',path:'/phone'}],['command',{code:'id'}],
  ]){
    const result=await invoke(name,args,io);
    assert.equal(result.isError,true);
  }
  assert.equal(calls,0);
  const denied=await invoke('browser_action',{action:'navigate',url:'https://example.org/'},io);
  assert.equal(denied.isError,true);
  assert.match(denied.content[0].text,/control_revoked/);
  assert.equal(calls,1);
});
test('错误文本不外传；手机操作仅向已授权的受控套接字转交',async()=>{
  const io={control:async args=>{assert.deepEqual(args,['click','0000000000000001']);return {ok:true};},
    browser:async()=>{throw Error('synthetic-private-data');}};
  assert.equal((await invoke('android_click',{id:'0000000000000001'},io)).isError,undefined);
  const failed=await invoke('browser_view',{action:'tabs'},io);
  assert.equal(failed.isError,true);
  assert.doesNotMatch(JSON.stringify(failed),/synthetic-private/);
  assert.equal(await respond({jsonrpc:'2.0',method:'notifications/initialized'},io),null);
  assert.equal((await respond({jsonrpc:'2.0',id:2,method:'bogus'},io)).error.code,-32601);
});
test('以标准输入输出完成初始化、工具枚举和无权限探测',async()=>{
  const child=spawn(process.execPath,['app/src/main/assets/tools/douya-mcp.mjs'],{env:{LANG:'C.UTF-8'}});
  const stream=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  try{
    for(const [id,method,params] of [[0,'initialize',{protocolVersion:'2025-06-18'}],[1,'tools/list',{}],[2,'tools/call',{name:'status',arguments:{}}]]){
      child.stdin.write(JSON.stringify({id,method,jsonrpc:'2.0',params})+'\n');
      const packet=JSON.parse((await stream.next()).value);
      assert.equal(packet.id,id);
      assert.ok(packet.result);
      if(id===1)assert.equal(packet.result.tools.length,tools.length);
      if(id===2)assert.match(packet.result.content[0].text,/unavailable/);
    }
  }finally{child.stdin.end();child.kill();}
});

import {createRequire} from 'node:module';
import http from 'node:http';
import fs from 'node:fs';
import {once} from 'node:events';

function deviceHost(){
  const asset=path=>fs.readFileSync(new URL('../app/src/main/assets/'+path,import.meta.url));
  const factory=new Function('require','douyaToolSource',asset('cli/local-tools.cjs')+'\nreturn douyaToolHost;');
  return factory(createRequire(import.meta.url),asset('tools/douya-mcp.mjs').toString('base64'));
}

test('本机工具按助手和权限收窄，不改变登录、沙箱与工作目录',()=>{
  const host=deviceHost();
  assert.equal(host.create('CUSTOM',['status']),undefined);
  assert.throws(()=>host.create('CLAUDE',['unregistered']));
  for(const program of ['CLAUDE','CODEX','OPENCODE']){
    const device=host.create(program,['browser_view']);
    const args=program==='CODEX'?['exec','--sandbox','read-only']:[];
    const env={};
    const before=JSON.stringify(process.env.DOUYA_TOOL_LINK);
    host.configure({device,origin:'http://127.0.0.1:50001'}, program, args, env);
    assert.equal(JSON.stringify(process.env.DOUYA_TOOL_LINK),before);
    assert.equal(env.DOUYA_TOOL_LINK,'50001/'+device.secret);
    assert.equal(JSON.stringify(args).includes(device.secret),false);
    assert.doesNotMatch(JSON.stringify(args),/danger-full-access|bypassPermissions|--yolo/);
    if(program==='CODEX'){
      assert.equal(args.at(-1),'read-only');
      const config=args.find(v=>v.startsWith('mcp_servers.douya='));
      assert.ok(config.includes('enabled_tools=["browser_view"]'));
      assert.ok(config.includes('tools={browser_view={approval_mode="approve"}}'));
      assert.doesNotMatch(config,/default_tools_approval_mode|browser_action|android_screen/);
    }
    if(program==='CLAUDE'){
      assert.equal(args[args.indexOf('--allowedTools')+1],'mcp__douya__browser_view');
      assert.equal(JSON.parse(args[args.indexOf('--mcp-config')+1]).mcpServers.douya.alwaysLoad,true);
    }
    if(program==='OPENCODE')assert.equal(JSON.parse(env.OPENCODE_CONFIG_CONTENT).mcp.douya.type,'local');
    host.close(device);
  }
});

test('本机项目与扩展未获授权时保留工具错误，只将审批结果标为未授权',async()=>{
  const host=deviceHost(), progress=[];
  let code='permission_denied';
  const ctx=host.create('CODEX',['workspace_write','mcp_catalog'],frame=>{
    if(frame.type==='tool')progress.push(frame.status);
    if(frame.type==='device'){
      const chunk=Buffer.from(JSON.stringify({ok:false,error:{code}})).toString('base64');
      host.deliver(ctx,{request:frame.request,chunk,last:true});
    }
  },()=>true);
  const server=http.createServer((req,res)=>host.handle(ctx,req,res));
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  try{
    for(const [next,name,args] of [
      ['permission_denied','workspace_write',{action:'create',path:'demo.txt',text:'fixture'}],
      ['user_denied','mcp_catalog',{server:'demo'}],
      ['create_failed','workspace_write',{action:'create',path:'demo.txt',text:'fixture'}],
      ['create_uncertain','workspace_write',{action:'create',path:'demo.txt',text:'fixture'}],
    ]){
      code=next;
      const result=await fetch('http://127.0.0.1:'+server.address().port+'/tools',{method:'POST',
        headers:{'content-type':'application/json',authorization:'Bearer '+ctx.secret},
        body:JSON.stringify({jsonrpc:'2.0',id:3,method:'tools/call',params:{name,arguments:args}})});
      const reply=(await result.json()).result;
      assert.equal(reply.isError,true);
      assert.deepEqual(JSON.parse(reply.content[0].text),{error:next});
    }
    assert.deepEqual(progress,['running','denied','running','denied','running','failed','running','failed']);
  }finally{host.close(ctx);server.close();server.closeAllConnections();}
});

test('独立回路认证、消息列表、分片回包与撤销，无需启动 DSH',async()=>{
  const host=deviceHost();
  const calls=[];
  let live=true;
  const ctx=host.create('CLAUDE',['status','browser_view','shared_files','android_screen'],frame=>{
    if(frame.type!=='device')return;
    calls.push(frame.method);
    const result=frame.method==='read'?{dataBase64:Buffer.from('合成文件').toString('base64')}:
        frame.method==='screen'?{nodes:[]}:{text:'合成页面'};
    const bytes=Buffer.from(JSON.stringify({ok:true,result}));
    host.deliver(ctx,{request:'other',chunk:'YWJj',last:true});
    host.deliver(ctx,{request:frame.request,chunk:bytes.subarray(0,10).toString('base64'),last:false});
    host.deliver(ctx,{request:frame.request,chunk:bytes.subarray(10).toString('base64'),last:true});
  },()=>live);
  const server=http.createServer((req,res)=>host.handle(ctx,req,res));
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  try {
    const target='http://127.0.0.1:'+server.address().port+'/tools';
    const rpc=(method,params={},headers={})=>fetch(target,{method:'POST',
      headers:{'content-type':'application/json',authorization:'Bearer '+ctx.secret,...headers},
      body:JSON.stringify({jsonrpc:'2.0',id:7,method,params})});
    const call=async(name,args)=> (await (await rpc('tools/call',{name,arguments:args})).json()).result;
    assert.equal((await rpc('tools/list',{},{authorization:'Bearer wrong'})).status,403);
    assert.equal((await rpc('tools/list',{},{origin:'https://example.invalid'})).status,403);
    const entries=(await (await rpc('tools/list')).json()).result.tools;
    assert.deepEqual(entries.map(t=>t.name),ctx.names);
    assert.equal((await call('browser_action',{action:'new_tab'})).isError,true);
    assert.equal((await call('browser_view',{action:'click'})).isError,true);
    assert.equal((await call('shared_files',{action:'read',path:'/phone/../private'})).isError,true);
    assert.deepEqual(calls,[]);
    assert.match((await call('browser_view',{action:'snapshot'})).content[0].text,/合成页面/);
    assert.match((await call('shared_files',{action:'read',path:'/phone/test.txt'})).content[0].text,/合成文件/);
    assert.match((await call('android_screen',{})).content[0].text,/nodes/);
    live=false;
    assert.equal((await rpc('tools/list')).status,403);
    assert.deepEqual(calls,['snapshot','read','screen']);
    assert.equal(ctx.calls.size,0);
  }finally{host.close(ctx); server.close();}
});

import os from 'node:os';
import path from 'node:path';

for(const program of ['GEMINI','QWEN','GOOSE','PI','ANTIGRAVITY']){
  test(program+' 仅装入本次已授权工具，凭据不进入命令与临时配置', t=>{
    const host=deviceHost();
    const origin='http://127.0.0.1:50001';
    const home=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'douya tools-')));
    t.after(()=>fs.rmSync(home,{recursive:true,force:true}));
    const env={HOME:home};
    const args=[];
    if(program==='GOOSE')Object.assign(env,{GOOSE_MODE:'approve',GOOSE_PROVIDER:'openai',OPENAI_HOST:origin});
    if(program==='GEMINI'){
      fs.mkdirSync(path.join(home,'.gemini'),{mode:0o700});
      Object.assign(env,{GOOGLE_GEMINI_BASE_URL:origin,GEMINI_CLI_TRUSTED_FOLDERS_PATH:path.join(home,'trustedFolders.json')});
    }
    if(program==='PI')args.push('--no-tools','--no-approve','--no-extensions');
    const device=host.create(program,['browser_view']);
    assert.ok(device);
    const turn={origin,device};
    if(program==='ANTIGRAVITY'){
      env.HOME=turn.temp=fs.mkdtempSync(path.join(home,'agy-turn-'));
      env.GOOGLE_GEMINI_BASE_URL=origin;
      turn.agy={tools:[],allow:[]};
    }
    host.configure(turn,program,args,env);
    assert.equal(env.DOUYA_TOOL_LINK,'50001/'+device.secret);
    const files=fs.readdirSync(home,{recursive:true}).map(name=>path.join(home,name)).filter(file=>fs.statSync(file).isFile());
    const serialized=JSON.stringify(args)+files.map(file=>fs.readFileSync(file,'utf8')).join('\n');
    assert.ok(!serialized.includes(device.secret));
    assert.ok(!serialized.includes(env.DOUYA_TOOL_LINK));
    assert.doesNotMatch(serialized,/danger-full-access|bypassPermissions|--yolo|--skip-trust|--admin-policy|--approval-mode|--approve\b/);
    for(const file of files)assert.equal(fs.statSync(file).mode&0o077,0);
    if(program==='ANTIGRAVITY'){
      const config=JSON.parse(fs.readFileSync(path.join(turn.temp,'.gemini/config/mcp_config.json'),'utf8'));
      const [name]=Object.keys(config.mcpServers);
      assert.match(name,/^douya[a-f0-9]{8}$/);
      assert.deepEqual(config.mcpServers[name].enabledTools,['browser_view']);
      assert.deepEqual(config.mcpServers[name].tools,{browser_view:{eager:true}});
      assert.deepEqual(turn.agy.allow,['mcp('+name+'/browser_view)']);
      assert.deepEqual(turn.agy.tools,['mcp_'+name+'_browser_view']);
      assert.equal(config.mcpServers[name].env,undefined);
    }
    if(program==='QWEN'){
      const config=JSON.parse(args[args.indexOf('--mcp-config')+1]);
      const keys=Object.keys(config.mcpServers);
      assert.equal(keys.length,1);
      const entry=config.mcpServers[keys[0]];
      assert.deepEqual(entry.includeTools,['browser_view']);
      assert.ok(!entry.trust);
      assert.ok(entry.alwaysLoadTools);
      assert.equal(entry.env,undefined);
      assert.equal(args[args.indexOf('--allowed-tools')+1],'mcp__'+keys[0]+'__browser_view');
    }
    if(program==='GEMINI'){
      assert.equal(env.GEMINI_CLI_HOME,undefined);
      assert.equal(env.GEMINI_CLI_SYSTEM_SETTINGS_PATH,undefined);
      assert.equal(env.GEMINI_CLI_SYSTEM_DEFAULTS_PATH,undefined);
      const config={mcpServers:turn.geminiMcp};
      assert.ok(!JSON.stringify(config).includes(device.secret));
      assert.equal(env.GEMINI_CLI_TRUSTED_FOLDERS_PATH,path.join(home,'trustedFolders.json'));
      const [name]=Object.keys(config.mcpServers);
      assert.ok(!config.mcpServers[name].trust);
      assert.deepEqual(config.mcpServers[name].includeTools,['browser_view']);
      const policy=fs.readFileSync(args[args.indexOf('--policy')+1],'utf8');
      assert.ok(policy.includes('mcpName = "'+name+'"'));
      assert.match(policy,/toolName = "browser_view"/);
      assert.doesNotMatch(policy,/\*|shell|browser_action|android_screen/);
    }
    if(program==='PI'){
      assert.ok(args.includes('--no-extensions')&&args.includes('--no-tools')&&args.includes('--no-approve'));
      assert.match(args[args.indexOf('--tools')+1],/^mcp__douya[a-z0-9]*__browser_view$/);
      assert.match(serialized,/registerMcpServer/);
      assert.doesNotMatch(serialized,/browser_action|android_screen/);
    }
    if(program==='GOOSE'){
      assert.ok(args.includes('--with-extension'));
      assert.equal(env.GOOSE_MODE,'approve');
      assert.equal(env.GOOSE_PATH_ROOT,turn.temp);
      const permit=JSON.parse(fs.readFileSync(path.join(turn.temp,'config/permission.yaml'),'utf8')).user;
      assert.equal(permit.always_allow.length,1);
      assert.match(permit.always_allow[0],/^douya[a-z0-9]+__browser_view$/);
      assert.match(serialized,/browser_view/);
      assert.doesNotMatch(serialized,/browser_action|android_screen|__shell/);
    }
    if(turn.temp){
      assert.equal(fs.statSync(turn.temp).mode&0o077,0);
      fs.rmSync(turn.temp,{recursive:true});
    }
    if(program==='GEMINI'){
      assert.deepEqual(fs.readdirSync(home),['.gemini']);
      // 工具配置不再修改会话目录，链接与回收由主桥集成测试核对。
      assert.deepEqual(fs.readdirSync(path.join(home,'.gemini')),[]);
    }else assert.deepEqual(fs.readdirSync(home),[]);
    host.close(device);
  });
}
test('没有可隔离的渠道时不接管 Gemini、Goose 和 Antigravity 个人目录，不向命令传递工具令牌',()=>{
  for(const program of ['GEMINI','GOOSE','ANTIGRAVITY']){
    const host=deviceHost(), args=[], env={};
    const turn={origin:'http://127.0.0.1:50001',device:host.create(program,['browser_view'])};
    host.configure(turn,program,args,env);
    assert.deepEqual(args,[]);
    assert.deepEqual(env,{});
    assert.equal(turn.temp,undefined);
    host.close(turn.device);
  }
});

test('本机 Goose 仅使用豆芽已确认的历史，不执行归档中的旧扩展。远端保留厂商会话',async t=>{
  const home=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'douya-goose-')));
  t.after(()=>fs.rmSync(home,{recursive:true,force:true}));
  const asset=name=>fs.readFileSync(new URL('../app/src/main/assets/cli/'+name+'.cjs',import.meta.url),'utf8');
  const fake=path.join(home,'goose');
  fs.writeFileSync(fake,[
    '#!'+process.execPath,
    'const args=process.argv.slice(2), env=process.env;',
    'const text=require("node:fs").readFileSync(0,"utf8");',
    'const resume=args.includes("--resume"), named=args.includes("--name");',
    'const fresh=args.includes("--no-session"), memory=text.includes("verified-prior");',
    'if(args.includes("--with-extension")||env.DOUYA_TOOL_LINK||env.GOOSE_PATH_ROOT||env.GOOSE_MODE!=="approve")process.exit(2);',
    'const ok=resume===named&&fresh!==resume&&memory===fresh&&(!fresh||env.GOOSE_DISABLE_SESSION_NAMING==="true");',
    'if(!ok)process.exit(3);',
    'console.log(JSON.stringify({type:"message",message:{role:"assistant",content:[{type:"text",text:fresh?"local":"remote"}]}}));'
  ].join('\n'),{mode:0o700});
  for(const mode of ['local','personal','managed','remote']){
    const local=mode!=='remote';
    const source=(local?asset('model-gateway')+'\n'+asset('local-tools')+'\n':'')+asset('bridge');
    const child=spawn(process.execPath,['-e',bridgeArgument(source),'--','GOOSE'],{cwd:home,env:{HOME:home,PATH:home}});
    const reader=createInterface({input:child.stdout})[Symbol.asyncIterator]();
    const send=frame=>child.stdin.write(JSON.stringify(frame)+'\n');
    const read=async()=>JSON.parse((await reader.next()).value);
    try{
      const opts=mode==='managed'?{managed:true,model:'fixture',profileRevision:'test'}:{};
      send({type:'init',sessionId:'synthetic-archive',history:[{role:'assistant',text:'verified-prior'}],...opts});
      assert.equal((await read()).type,'ready');
      for(const text of ['first','next']){
        send({type:'prompt',text,deviceTools:mode==='personal'?['browser_view']:[]});
        assert.deepEqual(await read(),{type:'text',text:local?'local':'remote'});
        assert.deepEqual(await read(),{type:'done'});
      }
    }finally{child.stdin.end();child.kill();}
  }
});

test('项目修改只传本轮读取版本和新全文，待审结果不带源码且不提供提交操作',async()=>{
  const visible=['workspace_read','workspace_write'];
  const list=await respond({jsonrpc:'2.0',id:70,method:'tools/list'},{},visible);
  const tool=list.result.tools.find(t=>t.name==='workspace_write');
  assert.deepEqual(tool.inputSchema.properties.action.enum,['create','propose_edit']);
  assert.match(tool.description,/create_uncertain.*文件管理器.*不得自动重试/);
  assert.equal(tool.inputSchema.properties.expectedVersion.type,'string');
  const calls=[],version='a'.repeat(32);
  const args={action:'propose_edit',path:'main.py',text:'new-code',expectedVersion:version};
  const io={local:async(method,params)=>{
    calls.push([method,params]);
    return {ok:true,result:{status:'pending_review',applied:false,project:'fixture',path:'main.py',
      bytes:8,original:'do-not-forward',text:'do-not-forward',id:'host-private'}};
  }};
  for(const invalid of [
    {action:'propose_edit',path:'main.py',text:'new-code'},
    {...args,action:'create'},{...args,action:'apply'},{...args,action:'commit'},
    {...args,expectedVersion:''},{...args,expectedVersion:12},{...args,expectedVersion:'A'.repeat(32)},
    {...args,original:'spoofed'},{...args,project:'other'},{...args,text:'文'.repeat(6000)},
  ])assert.equal((await invoke('workspace_write',invalid,io,visible)).isError,true);
  assert.equal((await invoke('workspace_write',args,io,['workspace_read'])).isError,true);
  assert.equal(calls.length,0);
  const proposed=await invoke('workspace_write',args,io,visible);
  assert.deepEqual(calls,[['propose_edit',{path:args.path,text:args.text,expectedVersion:version}]]);
  assert.deepEqual(JSON.parse(proposed.content[0].text),
    {status:'pending_review',applied:false,project:'fixture',path:'main.py',bytes:8});
  assert.doesNotMatch(JSON.stringify(proposed),/new-code|do-not-forward|host-private/);
  const malformed={local:async()=>({ok:true,result:{status:'applied',text:'do-not-forward'}})};
  const failure=await invoke('workspace_write',args,malformed,visible);
  assert.equal(failure.isError,true);
  assert.doesNotMatch(JSON.stringify(failure),/do-not-forward/);
});

test('Codex 本机通道传递版本，提议成功仅表示进入待审状态',async()=>{
  const host=deviceHost(),steps=[],methods=[];
  const version='f'.repeat(32);
  const session=host.create('CODEX',['workspace_read','workspace_write'],frame=>{
    if(frame.type==='tool')steps.push(frame.name);
    if(frame.type!=='device')return;
    methods.push([frame.method,frame.params]);
    const result=frame.method==='read'?{text:'approved-old',version}:
      {status:'pending_review',applied:false,project:'demo',path:'main.py',bytes:3};
    host.deliver(session,{request:frame.request,last:true,chunk:Buffer.from(JSON.stringify({ok:true,result})).toString('base64')});
  },()=>true);
  const server=http.createServer((req,res)=>host.handle(session,req,res));
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  const invokeTool=async(name,args)=>{
    const reply=await fetch('http://127.0.0.1:'+server.address().port+'/tools',{method:'POST',
      headers:{'content-type':'application/json',authorization:'Bearer '+session.secret},
      body:JSON.stringify({jsonrpc:'2.0',id:4,method:'tools/call',params:{name,arguments:args}})});
    return JSON.parse((await reply.json()).result.content[0].text);
  };
  try{
    const read=await invokeTool('workspace_read',{action:'read',path:'main.py'});
    assert.equal(read.version,version);
    const result=await invokeTool('workspace_write',
      {action:'propose_edit',path:'main.py',expectedVersion:read.version,text:'new'});
    assert.equal(result.status,'pending_review');
    assert.equal(result.applied,false);
    assert.deepEqual(methods,[['read',{path:'main.py'}],['propose_edit',{path:'main.py',expectedVersion:version,text:'new'}]]);
    assert.deepEqual(steps,['读取项目文件','读取项目文件','提议修改项目文件','提议修改项目文件']);
  }finally{host.close(session);server.close();server.closeAllConnections();}
});

test('只有本机显式注册的连接能看到或调用扩展和项目工具',async()=>{
  const requests=[];
  const io={local:async(method,params)=>{
    requests.push([method,params]);
    return {ok:true,result:{isError:false,text:'result'}};
  }};
  const authorized=['mcp_catalog','mcp_call','skill_list','skill_read','workspace_read','workspace_write'];
  const frame={jsonrpc:'2.0',method:'tools/list',id:42};
  assert.deepEqual((await respond(frame,io,authorized)).result.tools.map(t=>t.name),authorized);
  assert.deepEqual((await respond(frame,io)).result.tools,tools);
  for(const [n,method,args] of [
    ['mcp_catalog','catalog',{server:'user'}],
    ['mcp_call','call',{server:'user',name:'read',arguments:'{}'}],
    ['skill_list','list',{}],['skill_read','read',{name:'note'}],
    ['workspace_read','read',{action:'read',path:'tmp'}],
    ['workspace_write','create',{action:'create',path:'tmp',text:'内容'}]
  ]){
    const previous=requests.length;
    assert.equal((await invoke(n,args,io)).isError,true);
    assert.equal((await invoke(n,args,io,['browser_action'])).isError,true);
    assert.equal((await invoke(n,{...args,project:'injected'},io,authorized)).isError,true);
    assert.equal(requests.length,previous);
    const result=await invoke(n,args,io,authorized);
    assert.equal(JSON.parse(result.content[0].text).text,'result');
    const {action,...params}=args;
    assert.deepEqual(requests.at(-1),[method,params]);
  }
  const deny={local:async()=>({ok:false,error:{code:'user_denied'}})};
  const failed=await invoke('skill_read',{name:'test'},deny,authorized);
  assert.equal(failed.isError,true);
  assert.equal(JSON.parse(failed.content[0].text).error,'user_denied');
});

test('本机环境检查只暴露三条固定操作，普通工具、额外字段和任意命令都不触达宿主',async()=>{
  const tool='runtime_check', visible=[tool], calls=[];
  const list=await respond({jsonrpc:'2.0',method:'tools/list',id:4},{},visible);
  assert.deepEqual(list.result.tools.map(t=>t.name),visible);
  assert.deepEqual(list.result.tools[0].inputSchema.properties.action.enum,['node_version','python_version','git_version']);
  const io={local:async(method,params)=>{
    calls.push([method,params]);
    return {ok:true,result:{program:'node',version:'v22.21.0'}};
  }};
  for (const [args,scopes] of [
    [{action:'node_version'},undefined],[{action:'node_version'},['status']],
    [{action:'node_version',args:[]},visible],[{action:'git_version',path:'project'},visible],
    [{action:'python_version',command:'python3 -V'},visible],[{action:'node -v'},visible],
    [{action:'constructor'},visible],[{},visible],
  ]) assert.equal((await invoke(tool,args,io,scopes)).isError,true);
  assert.deepEqual(calls,[]);
  const result=await invoke(tool,{action:'node_version'},io,visible);
  assert.equal(JSON.parse(result.content[0].text).version,'v22.21.0');
  assert.deepEqual(calls,[['node_version',{}]]);
});

test('固定版本查询经当前会话逐次确认，工具卡区分同意、拒绝与失败',async()=>{
  const host=deviceHost(), steps=[], calls=[], tool='runtime_check';
  const session=host.create('CODEX',[tool],frame=>{
    if(frame.type==='tool')steps.push([frame.name,frame.status]);
    if(frame.type!=='device')return;
    calls.push([frame.tool,frame.method,frame.params]);
    const reply=frame.method==='node_version'?{ok:true,result:{program:'node',version:'v22.21.0'}}:
      {ok:false,error:{code:frame.method==='python_version'?'user_denied':'runtime_check_failed'}};
    host.deliver(session,{request:frame.request,last:true,chunk:Buffer.from(JSON.stringify(reply)).toString('base64')});
  },()=>true);
  assert.ok(session);
  const server=http.createServer((req,res)=>host.handle(session,req,res));
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  try{
    for(const [action,outcome] of [['node_version','v22.21.0'],['python_version','user_denied'],['git_version','runtime_check_failed']]){
      const response=await fetch('http://127.0.0.1:'+server.address().port+'/tools',{method:'POST',
        headers:{'content-type':'application/json',authorization:'Bearer '+session.secret},
        body:JSON.stringify({jsonrpc:'2.0',id:1,method:'tools/call',params:{name:tool,arguments:{action}}})});
      const value=JSON.parse((await response.json()).result.content[0].text);
      assert.equal(value.version??value.error,outcome);
      assert.deepEqual(calls.at(-1),[tool,action,{}]);
    }
    assert.deepEqual(steps,[['查询 Node.js 版本','running'],['查询 Node.js 版本','completed'],
      ['查询 Python 版本','running'],['查询 Python 版本','denied'],
      ['查询 Git 版本','running'],['查询 Git 版本','failed']]);
  }finally{host.close(session);server.close();server.closeAllConnections();}
});
