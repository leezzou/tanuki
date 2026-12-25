import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';

const runner=fileURLToPath(new URL('../app/src/main/assets/cli/mcp-session.cjs',import.meta.url));
const synthetic='opaque-test-value';
const childProgram=String.raw`
const rl=require('node:readline').createInterface({input:process.stdin});
const send=message=>process.stdout.write(JSON.stringify({jsonrpc:'2.0',...message})+'\n');
let initialized=false,ponged=false,refused=false;
rl.on('line',line=>{
  const {id,method,result,params,error}=JSON.parse(line);
  if(!method){
    if(id===1&&result)ponged=true;
    if(id===2&&error.code===-32601)refused=true;
    return;
  }
  if(method==='initialize'){
    send({id:1,method:'ping'});
    send({id:2,method:'roots/list'});
    send({id,result:{protocolVersion:'2025-06-18',capabilities:{tools:{}}}});
  }
  if(method==='notifications/initialized')initialized=true;
  if(method==='tools/list'&&initialized&&ponged&&refused){
    const next=params.cursor==='page2';
    send({id,result:{tools:[{name:next?'echo':'sample',inputSchema:{type:'object'}}],nextCursor:next?undefined:'page2'}});
  }
  if(method==='tools/call'){
    if(process.env.DOUYA_TOOL_LINK||process.env.ANTHROPIC_API_KEY)process.exit(3);
    send({id,result:{content:[{type:'resource',uri:'file:///ignored'},{type:'text',text:params.arguments.text}]}});
  }
});`;

async function boot(t){
  const child=spawn(process.execPath,[runner],{env:{...process.env,DOUYA_TOOL_LINK:synthetic,ANTHROPIC_API_KEY:synthetic},stdio:['pipe','pipe','pipe']});
  let err='';
  child.stderr.setEncoding('utf8');
  child.stderr.on('data',s=>err+=s);
  const done=once(child,'exit');
  const out=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  t.after(async()=>{
    child.stdin.end();
    const timer=setTimeout(()=>child.kill('SIGKILL'),3500);
    try{assert.deepEqual(await done,[0,null]);assert.equal(err,'');}finally{clearTimeout(timer);}
  });
  const read=async()=>JSON.parse((await out.next()).value);
  assert.deepEqual(await read(),{ready:true});
  return {end:async()=>{child.stdin.end();await done;},send:async m=>{
    child.stdin.write(JSON.stringify(m)+'\n');
    const value=await read();
    assert.ok(!JSON.stringify(value).includes(synthetic));
    return value;
  }};
}
const open=(script=childProgram)=>({type:'open',server:{transport:'stdio',command:process.execPath,args:['-e',script]}});
const call={type:'call',name:'echo',args:{text:'豆芽 🌱'}};
test('标准输入输出、分页、心跳、工具调用与敏感环境变量隔离',{timeout:15000},async t=>{
  const {send}=await boot(t);
  assert.deepEqual((await send(open())).result.tools.map(x=>x.name),['sample','echo']);
  assert.equal((await send({type:'list'})).result.tools.length,2);
  assert.deepEqual(await send(call),{ok:true,result:{isError:false,content:[{type:'text',text:call.args.text}]}});
  assert.equal((await send({...call,name:'not_registered'})).ok,false);
});
for(const [reason,bad] of [
  ['未协商的协议版本',childProgram.replace('2025-06-18','2000-01-01')],
  ['重复工具',childProgram.replace("next?'echo':'sample'","'sample'")],
  ['畸形报文',"console.log('bad')\nsetInterval(()=>{},9999)"],
  ['未知响应编号',childProgram.replace('send({id,result:{protocolVersion','send({id:42,result:{protocolVersion')],
  ['过大报文',"console.log('x'.repeat(1024*1024))\nsetInterval(()=>{},9999)"]
]){
  test('停止无效服务且抹掉错误细节，'+reason,{timeout:15000},async t=>{
    const {send}=await boot(t);
    assert.deepEqual(await send(open(bad)),{ok:false,error:'mcp_unavailable'});
  });
}
async function site(t,handler){
  const server=createServer(handler);
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  t.after(()=>{server.closeAllConnections();server.close();});
  return 'http://127.0.0.1:'+server.address().port+'/mcp';
}
const http=url=>({type:'open',server:{transport:'streamable-http',url}});
test('HTTP JSON 与分段 SSE，初始化后带会话和协商版本并在退出时关闭',{timeout:15000},async t=>{
  let deleted=false;
  const url=await site(t,async(req,res)=>{
    const sid=req.headers['mcp-session-id'];
    if(req.method==='DELETE'){deleted=sid===synthetic;res.writeHead(204).end();return;}
    let body='';for await(const b of req)body+=b;
    const {id,method}=JSON.parse(body);
    const answer=result=>JSON.stringify({jsonrpc:'2.0',id,result});
    if(method==='initialize'){
      assert.equal(sid,undefined);
      res.writeHead(200,{'content-type':'application/json','MCP-Session-Id':synthetic});
      res.end(answer({protocolVersion:'2025-11-25',capabilities:{tools:{}}}));return;
    }
    assert.equal(sid,synthetic);
    assert.equal(req.headers['mcp-protocol-version'],'2025-11-25');
    if(method==='notifications/initialized'){res.writeHead(202).end();return;}
    if(method==='tools/list'){
      res.writeHead(200,{'content-type':'text/event-stream; charset=utf-8'});
      res.write(': ping\r\n\r\ndata: {"jsonrpc":"2.0","method":"ignored"}\r\n\r\n');
      const frame=Buffer.from('data: '+answer({tools:[{name:'echo',description:'本地',inputSchema:{type:'object'}}]})+'\r\n\r\n');
      const i=frame.indexOf('本')+1;
      res.write(frame.subarray(0,i));setImmediate(()=>res.end(frame.subarray(i)));return;
    }
    res.writeHead(200,{'content-type':'application/json'}).end(answer({structuredContent:{count:1}}));
  });
  const {send,end}=await boot(t);
  assert.equal((await send(http(url))).result.tools[0].description,'本地');
  assert.equal((await send(call)).result.content[0].text,'{"count":1}');
  await end();assert.ok(deleted);
});
test('拒绝重定向，不向目标泄漏请求',{timeout:15000},async t=>{
  let calls=0;
  const url=await site(t,(req,res)=>{calls++;res.writeHead(307,{Location:'/other'}).end();});
  assert.equal((await (await boot(t)).send(http(url))).ok,false);
  assert.equal(calls,1);
});
test('拒绝不受支持的地址、认证 URL 和明文外部地址',{timeout:15000},async t=>{
  for(const url of ['file:///test','https://x:y@localhost/mcp','http://127.0.0.1/mcp?key=test','http://example.invalid/mcp']){
    assert.equal((await (await boot(t)).send(http(url))).ok,false);
  }
});
