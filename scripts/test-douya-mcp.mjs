import test from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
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
