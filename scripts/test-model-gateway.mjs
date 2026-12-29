#!/usr/bin/env node
// 合成服务只监听回环地址，不使用开发机的配置、登录数据或工作目录。
import assert from 'node:assert/strict';
import {test} from 'node:test';
import http from 'node:http';
import {once} from 'node:events';
import {randomUUID} from 'node:crypto';
import gateway from '../app/src/main/assets/cli/model-gateway.cjs';
import {generation,replies,maintainConnection} from '../app/src/main/assets/dsh-startup/douya-account.mjs';

const model='vendor/pro';
const apiKey='placeholder-testing-credential';
function sample(protocol,stream=true) {
  const content='synthetic request', text={type:'text',text:content};
  const item={name:'weather',description:'fixture',parameters:{type:'object',properties:{city:{type:'string'}}}};
  if (protocol==='chat') return {model,stream,messages:[{role:'user',content}],tools:[{type:'function',function:item}]};
  if (protocol==='responses') return {model,stream,input:[{type:'message',role:'user',content:[{type:'input_text',text:content}]}],
    tools:[{type:'function',...item}]};
  if (protocol==='messages') return {model,stream,messages:[{role:'user',content:[text]}],
    tools:[{name:item.name,description:item.description,input_schema:item.parameters}]};
  return {contents:[{role:'user',parts:[{text:content}]}],tools:[{functionDeclarations:[item]}]};
}
function chunked(res,packets){
  res.writeHead(200,{'content-type':'text/event-stream'});
  const bytes=Buffer.from(packets.map(p=>'data: '+JSON.stringify(p)+'\r\n\r\n').join(''));
  res.write(bytes.subarray(0,8));
  res.end(bytes.subarray(8));
}

async function listen(t,callback) {
  const server=http.createServer(callback);
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  t.after(()=>{server.closeAllConnections();server.close();});
  return 'http://127.0.0.1:'+server.address().port;
}
async function setup(t,provider='openai',mock,antigravity) {
  const seen=[];
  let token=randomUUID(), key=apiKey, enabled=true, denied=0,requests=0;
  const upstream=await listen(t,async(req,res)=>{
    const pieces=[];
    for await(const b of req)pieces.push(b);
    const payload=JSON.parse(Buffer.concat(pieces));
    seen.push({headers:req.headers,path:req.url,payload});
    if (mock) return mock(req,res,payload);
    if(provider==='google') return chunked(res,[{candidates:[{content:{parts:[{text:'internal',thought:true},{text:'示例'}]},finishReason:'STOP'}]}]);
    if(provider==='anthropic') return chunked(res,[
      {type:'message_start',message:{role:'assistant',content:[]}},
      {type:'content_block_start',index:0,content_block:{type:'text',text:''}},
      {type:'content_block_delta',index:0,delta:{type:'text_delta',text:'示例'}},
      {type:'content_block_stop',index:0},
      {type:'message_delta',delta:{stop_reason:'end_turn'},usage:{output_tokens:2}},{type:'message_stop'}]);
    chunked(res,[{choices:[{delta:{reasoning_content:'internal',content:'示'}}]},
      {choices:[{delta:{content:'例'},finish_reason:'stop'}],usage:{prompt_tokens:2,completion_tokens:2}}]);
  });
  const local=await listen(t,(req,res)=>gateway.handle({req,res,token,model,antigravity,live:()=>true,
    authorize:async()=>{requests++;return enabled?{provider,apiKey:key,baseUrl:upstream+'/prefix/v1'}:null;},
    onDenied:()=>{denied++;}}));
  async function invoke(protocol,stream=true,patch={}) {
    const path={chat:'/v1/chat/completions',messages:'/v1/messages',responses:'/v1/responses',
      gemini:'/v1beta/models/'+model+(stream?':streamGenerateContent?alt=sse':':generateContent')}[protocol];
    const auth=protocol==='messages'?{'x-api-key':token}:protocol==='gemini'?{'x-goog-api-key':token}:{authorization:'Bearer '+token};
    const response=await fetch(local+(patch.path || path),{method:patch.method || 'POST',
      headers:{'content-type':'application/json',cookie:'fixture=should-be-removed',...auth,...patch.headers},
      signal:patch.signal,body:JSON.stringify(patch.body ?? sample(protocol,stream))});
    const text=await response.text();
    assert.ok(!text.includes(apiKey) && !text.includes(token) && !text.includes('internal'));
    return {status:response.status,text};
  }
  return {invoke,seen,disable:()=>{enabled=false;},rotateKey:()=>{key=randomUUID();},
    newTurn:()=>{token=randomUUID();},counts:()=>({denied,requests})};
}

for (const [source,protocol] of [['openai','messages'],['openai','responses'],['openai','gemini'],
    ['anthropic','chat'],['google','responses'],['anthropic','gemini'],['google','messages']]) {
  test(source+' 到 '+protocol+' 支持流式与整条回答，工具参数经同一选模转换',async t=>{
    const {invoke,seen}=await setup(t,source);
    for(const streaming of [true,false]){
      const {status,text}=await invoke(protocol,streaming);
      assert.equal(status,200);
      if (streaming) {
        assert.match(text,/示/);assert.match(text,/例/);
        assert.match(text,{responses:/response\.completed/,messages:/message_stop/,chat:/\[DONE\]/,gemini:/STOP/}[protocol]);
      } else assert.match(JSON.stringify(JSON.parse(text)),/示例/);
    }
    assert.equal(seen.length,2);
    for(const {headers,payload,path} of seen) {
      assert.ok(!headers.cookie);
      assert.equal(headers[source==='google'?'x-goog-api-key':source==='anthropic'?'x-api-key':'authorization'],
        source==='openai'?'Bearer '+apiKey:apiKey);
      assert.match(JSON.stringify(payload),/weather/);
      assert.match(JSON.stringify(payload),/synthetic request/);
      if (source==='google') assert.equal(path,'/prefix/v1beta/models/vendor/pro:streamGenerateContent?alt=sse');
      else assert.equal(payload.model,model);
    }
  });
}

test('禁用渠道后同一连接的下一请求失败，不复用前次授权',async t=>{
  const {invoke,seen,disable,counts}=await setup(t);
  assert.equal((await invoke('responses')).status,200);
  disable();
  assert.equal((await invoke('responses')).status,400);
  assert.equal(seen.length,1);
  assert.deepEqual(counts(),{denied:1,requests:2});
});
test('任意路径、跨模型和错误授权均不能向宿主申请密钥',async t=>{
  const {invoke,seen,counts}=await setup(t);
  for (const patch of [{path:'/v1/models'},{path:'/v1/other'},{headers:{authorization:'Bearer wrong'}},
      {body:{...sample('chat'),model:'other'}}]) assert.equal((await invoke('chat',true,patch)).status,400);
  assert.equal((await invoke('gemini',true,{path:'/v1beta/models/other:generateContent'})).status,400);
  assert.equal(seen.length,0);
  assert.equal(counts().requests,0);
});
test('固定模型的 Chat 请求不允许携带备选计费模型，拦截发生在授权之前',async t=>{
  const {invoke,seen,counts}=await setup(t,'openrouter',(_,res)=>chunked(res,[
    {choices:[{delta:{content:'ok'},finish_reason:'stop'}]},
  ]));
  const body={...sample('chat'),models:[model,'another/paid']};
  assert.equal((await invoke('chat',true,{body})).status,400);
  assert.equal(seen.length,0);
  assert.equal(counts().requests,0);
  assert.equal((await invoke('chat')).status,200);
  assert.equal(seen.length,1);
  assert.equal(seen[0].payload.model,model);
});

test('拒绝跳转，不暴露上游令牌、诊断或 Cookie',async t=>{
  let redirects=0;
  const other=await listen(t,(_,res)=>{redirects++;res.end();});
  const {invoke}=await setup(t,'openai',(_,res)=>{
    res.writeHead(307,{location:other,'set-cookie':'synthetic=hidden'});res.end(apiKey);
  });
  assert.equal((await invoke('responses')).status,400);
  assert.equal(redirects,0);
});
test('并行工具分片合成独立响应，与下一轮工具结果按 ID 关联',async t=>{
  const {invoke}=await setup(t,'openai',(_,res)=>chunked(res,[
    {choices:[{delta:{tool_calls:[{index:0,id:'A',function:{name:'weather',arguments:'{"city":"'}},
      {index:1,id:'B',function:{name:'weather',arguments:'{"city":"Y"}'}}]}}]},
    {choices:[{delta:{tool_calls:[{index:0,function:{arguments:'X"}'}}]},finish_reason:'tool_calls'}]},
  ]));
  const data=JSON.parse((await invoke('responses',false)).text);
  assert.deepEqual(data.output.map(it=>[it.call_id,JSON.parse(it.arguments).city]),[['A','X'],['B','Y']]);
  const req=sample('responses');
  req.input.push(...data.output,{type:'function_call_output',call_id:'B',output:'fine'},
    {type:'function_call_output',call_id:'A',output:'rain'});
  const canonical=gateway.requestOf('responses',req,model);
  const messages=gateway.outgoing('chat',canonical).messages;
  assert.equal(messages[1].tool_calls.length,2);
  assert.equal(messages.at(-1).tool_call_id,'A');
  const opts=generation('deepseek-account',canonical,new AbortController().signal);
  assert.equal(opts.messages.at(-2).source.callId,'B');
  assert.equal(opts.messages.at(-1).role,'tool');
  assert.equal(opts.provider,'deepseek-account');
});
test('账号转接过滤供应商内部数据和重复工具快照，拒绝中断冒充正常完成',async()=>{
  const events=[{type:'reasoning-delta',text:'internal'},{type:'text-delta',index:0,text:'示例'},
    {type:'block-end',index:0,block:{type:'text',text:'示例'}},
    {type:'tool-call-delta',index:1,id:'A',name:'tool',argumentsDelta:'{}'},
    {type:'block-end',index:1,block:{type:'tool-call',name:'tool',id:'A',arguments:'{}'}},
    {type:'finish',reason:'tool-calls',replayState:'internal'}];
  const result=[];
  for await(const event of replies(events))result.push(event);
  assert.deepEqual(result,[{text:'示例'},{call:{name:'tool',id:'A',arguments:'{}'}},{finish:'stop'}]);
  await assert.rejects(async()=>{for await(const _ of replies(events.slice(0,-1))){}});
  const request={...gateway.requestOf('chat',sample('chat'),model),sessionId:'ignored',provider:'other'};
  const output=generation('deepseek-account',request,null);
  assert.ok(!output.sessionId);
  assert.equal(output.provider,'deepseek-account');
});

test('账号桥断开后重新登记，卸载时取消重试且不保留旧许可', () => {
  const requests=[],links=[];
  const schedule=(action,delay)=>{
    const item={action,delay,cancelled:false};
    requests.push(item);
    return ()=>{item.cancelled=true;};
  };
  const shutdown=maintainConnection((lost,connected)=>{
    const link={lost,connected,closed:false};
    links.push(link);
    return ()=>{link.closed=true;};
  },schedule);
  assert.equal(links.length,1);
  links[0].lost();
  links[0].lost();
  assert.equal(requests.length,1);
  requests[0].action();
  assert.equal(links.length,2);
  links[1].lost();
  assert.ok(requests[1].delay>requests[0].delay);
  requests[1].action();
  links[2].connected();
  links[2].lost();
  assert.equal(requests[2].delay,requests[0].delay);
  shutdown();
  assert.equal(requests[2].cancelled,true);
  assert.equal(links[2].closed,true);
  requests[2].action();
  assert.equal(links.length,3);
});

test('DeepSeek 登录只从宿主账号端口取得 Messages 流，Codex 使用 Responses，不要求 ChatGPT 登录',async()=>{
  const route={provider:'deepseek-login',address:'douya-host-'+randomUUID(),ticket:randomUUID()};
  const protocol=gateway.sourceFor(route,'responses');
  assert.equal(protocol,'messages');
  const request=gateway.outgoing(protocol,gateway.requestOf('responses',sample('responses'),model));
  assert.equal(request.messages[0].role,'user');
  assert.equal(request.tools[0].name,'weather');
  assert.equal(request.model,model);
  assert.ok(!JSON.stringify(request).includes(route.ticket));
  assert.throws(()=>gateway.destination(route,'messages',model,true));
  await assert.rejects(gateway.planStream({...route,address:'invalid'},request));
});

test('Codex 命名空间工具保留在其他协议和下一轮上下文，恢复原名后才交回执行方',async t=>{
  const body=sample('responses',false);
  const nested={type:'function',name:'browser_view',parameters:{type:'object',properties:{action:{type:'string'}}}};
  body.tools.push({type:'namespace',name:'mcp__douya',tools:[nested]});
  const {invoke,seen}=await setup(t,'openai',(_,res)=>chunked(res,[
    {choices:[{delta:{tool_calls:[{index:0,id:'A',function:{name:'mcp__douya__browser_view',arguments:'{"action":"tabs"}'}}]},
      finish_reason:'tool_calls'}]},
  ]));
  const response=await invoke('responses',false,{body});
  assert.equal(response.status,200);
  assert.deepEqual(seen[0].payload.tools.map(f=>f.function.name),['weather','mcp__douya__browser_view']);
  const [call]=JSON.parse(response.text).output;
  assert.deepEqual([call.type,call.namespace,call.name,call.call_id],['function_call','mcp__douya','browser_view','A']);
  body.input.push(call,{type:'function_call_output',call_id:'A',output:'synthetic page'});
  const canonical=gateway.requestOf('responses',body,model);
  for(const api of ['chat','messages','gemini']){
    const request=gateway.outgoing(api,canonical);
    const text=JSON.stringify(request);
    assert.ok(text.includes('synthetic page'));
    assert.ok(text.split('mcp__douya__browser_view').length>=3);
  }
  body.stream=true;
  const stream=(await invoke('responses',true,{body})).text;
  assert.match(stream,/response\.completed/);
  assert.ok(stream.split('"namespace":"mcp__douya"').length>=4);
});

test('同名、超长工具与失效历史不能串到另一个命名空间',()=>{
  const body=sample('responses');
  const fn={type:'function',name:'open'};
  const group=name=>({type:'namespace',name,tools:[fn]});
  body.tools.push({...fn,name:'local__open'},group('local'),group('local_2'),group('very-long-'.repeat(20)));
  const mapped=gateway.requestOf('responses',body,model).tools.map(t=>t.name);
  assert.equal(new Set(mapped).size,5);
  assert.ok(mapped.every(v=>/^[A-Za-z0-9_-]{1,64}$/.test(v)));
  assert.equal(mapped[1],'local__open');
  assert.equal(mapped[3],'local_2__open');
  body.input.push({type:'function_call',call_id:'C',namespace:'removed',name:'open',arguments:'{}'});
  const after=gateway.requestOf('responses',body,model);
  assert.equal(after.messages.at(-1).content.at(-1).name,'removed__open');
  assert.equal(after.tools.length,5);
  body.tools.push(group('local'));
  assert.throws(()=>gateway.requestOf('responses',body,model));
  body.tools.pop();
  body.tools.push({type:'namespace',name:'x',tools:[{type:'mcp',name:'untrusted'}]});
  assert.throws(()=>gateway.requestOf('responses',body,model));
});

function chatTool(id,city) {
  return {index:0,id,type:'function',function:{name:'weather',arguments:JSON.stringify({city})}};
}
function appendResult(body,reply,output) {
  const items=JSON.parse(reply.text).output;
  body.input.push(...items,{type:'function_call_output',call_id:items.at(-1).call_id,output});
}
function reasoningTurn(res) {
  chunked(res,[{choices:[{delta:{reasoning_content:'internal-'}}]},
    {choices:[{delta:{reasoning_content:'step',tool_calls:[chatTool('A','X')]},finish_reason:'tool_calls'}]}]);
}

test('DeepSeek 思考片段仅交还同一授权下匹配的上游，Codex 不收到私有字段',async t=>{
  let index=0;
  const {invoke,seen}=await setup(t,'deepseek',(_,res)=>{
    if(index++===0)return reasoningTurn(res);
    if(index===2)return chunked(res,[{choices:[{delta:{reasoning_content:'internal-finish',content:'晴'},finish_reason:'stop'}]}]);
    chunked(res,[{choices:[{delta:{content:'好'},finish_reason:'stop'}]}]);
  });
  const body=sample('responses',false);
  const first=await invoke('responses',false,{body});
  appendResult(body,first,'晴');
  const second=await invoke('responses',false,{body});
  assert.equal(seen[1].payload.messages[1].reasoning_content,'internal-step');
  assert.ok(!second.text.includes('reasoning'));
  body.input.push(...JSON.parse(second.text).output,{role:'user',content:'下一个'});
  body.stream=true;
  assert.equal((await invoke('responses',true,{body})).status,200);
  assert.equal(seen[2].payload.messages[1].reasoning_content,'internal-step');
  assert.equal(seen[2].payload.messages[3].reasoning_content,'internal-finish');
});

for(const change of ['newTurn','rotateKey','input','arguments']) {
  test('DeepSeek 无法完整续接时不回填私有数据或发出残缺的思考历史 '+change,async t=>{
    const fixture=await setup(t,'deepseek',(_,res)=>reasoningTurn(res));
    const body=sample('responses',false);
    appendResult(body,await fixture.invoke('responses',false,{body}),'晴');
    if(change==='input')body.input[0].content[0].text='另一个问题';
    else if(change==='arguments')body.input[1].arguments='{"city":"Y"}';
    else fixture[change]();
    await fixture.invoke('responses',false,{body});
    const next=fixture.seen[1].payload;
    assert.ok(!JSON.stringify(next).includes('internal'));
    assert.equal(next.thinking?.type,'disabled');
  });
}

test('Gemini 并行同名工具保留签名与原始 ID，逆序回传仍按调用顺序分组',async t=>{
  const parts=[{functionCall:{name:'weather',args:{city:'X'},id:'first'},thoughtSignature:'internal-signature'},
    {functionCall:{name:'weather',args:{city:'Y'}}}];
  const {invoke,seen}=await setup(t,'google',(_,res)=>chunked(res,[{candidates:[{content:{parts},finishReason:'STOP'}]}]));
  const body=sample('responses',false);
  const [a,b]=JSON.parse((await invoke('responses',false,{body})).text).output;
  body.input.push(a,b,{type:'function_call_output',call_id:b.call_id,output:'Y'},
    {type:'function_call_output',call_id:a.call_id,output:'X'});
  assert.equal((await invoke('responses',false,{body})).status,200);
  const next=seen[1].payload.contents;
  assert.deepEqual(next[1].parts,parts);
  assert.deepEqual(next.slice(2),[{role:'user',parts:[
    {functionResponse:{name:'weather',id:'first',response:{output:'X'}}},
    {functionResponse:{name:'weather',response:{output:'Y'}}}
  ]}]);
});

test('Gemini 同名工具按显式 ID 消费，后续省略 ID 不会重复分配',()=>{
  const body=sample('gemini');
  body.contents.push({role:'model',parts:['A','B'].map(id=>({functionCall:{id,name:'weather',args:{}}}))},
    {role:'user',parts:[{functionResponse:{id:'B',name:'weather',response:{city:'Y'}}},
      {functionResponse:{name:'weather',response:{city:'X'}}}]});
  const req=gateway.outgoing('chat',gateway.requestOf('gemini',body,model));
  assert.deepEqual(req.messages.slice(-2).map(m=>m.tool_call_id),['B','A']);
});

test('截断、重复标识或非法参数的调用不会交给客户端执行',async t=>{
  const invalid=[['length',[chatTool('A','X')]],['tool_calls',[chatTool('A','X'),{...chatTool('A','Y'),index:1}]],
    ['tool_calls',[{id:'B',function:{name:'weather',arguments:'['}}]]];
  const {invoke}=await setup(t,'openai',(_,res)=>{
    const [finish_reason,tool_calls]=invalid.shift();
    chunked(res,[{choices:[{delta:{tool_calls},finish_reason}]}]);
  });
  while(invalid.length){
    const next=await invoke('responses',false);
    assert.notEqual(next.status,200);
    assert.ok(!next.text.includes('function_call'));
  }
});

test('上游限流或服务故障保留 HTTP 状态，隐藏诊断且不换渠道',async t=>{
  const codes=[429,503];
  const {invoke,seen}=await setup(t,'deepseek',(_,res)=>{
    res.writeHead(codes.shift(),{'set-cookie':'internal'}).end('internal');
  });
  for(const status of [429,503])assert.equal((await invoke('responses',false)).status,status);
  assert.equal(seen.length,2);
});

test('客户端中止流式请求会关闭上游连接，不补发请求', {timeout:4000},async t=>{
  let acknowledged,stopped;
  const sent=new Promise(done=>{acknowledged=done}), closed=new Promise(done=>{stopped=done});
  const {invoke,seen}=await setup(t,'openai',(_,res)=>{
    res.once('close',stopped);
    res.writeHead(200,{'content-type':'text/event-stream'}).write('data: {"choices":[{"delta":{"content":"hello"}}]}\n\n');
    acknowledged();
  });
  const controller=new AbortController();
  const pending=invoke('responses',true,{signal:controller.signal});
  await sent;
  controller.abort();
  await assert.rejects(pending);
  await closed;
  assert.equal(seen.length,1);
});

test('缺少原生 Chat 历史思考片段时仍可用同一 DeepSeek 模型继续调用',async t=>{
  const {invoke,seen}=await setup(t,'deepseek',(_,res)=>chunked(res,[
    {choices:[{delta:{content:'可以'},finish_reason:'stop'}]}
  ]));
  const body=sample('chat');
  body.messages.push({role:'assistant',content:null,tool_calls:[chatTool('A','X')]},
    {role:'tool',tool_call_id:'A',content:'ok'});
  assert.equal((await invoke('chat',true,{body})).status,200);
  assert.equal(seen[0].payload.thinking?.type,'disabled');
  assert.equal(seen[0].payload.model,model);
});

test('Anthropic 原始签名块只回给同一上游并保留在工具前后的相对位置',async t=>{
  const thinking={type:'thinking',thinking:'internal-thought',signature:'internal-signature'};
  const redacted={type:'redacted_thinking',data:'internal-redacted'};
  const tool={type:'tool_use',id:'A',name:'weather',input:{city:'X'}};
  const start=(index,content_block)=>({type:'content_block_start',index,content_block});
  const delta=(index,delta)=>({type:'content_block_delta',index,delta});
  const stop=index=>({type:'content_block_stop',index});
  const {invoke,seen}=await setup(t,'anthropic',(_,res)=>chunked(res,[
    {type:'message_start',message:{role:'assistant',content:[]}},
    start(0,{type:'thinking',thinking:''}),
    delta(0,{type:'thinking_delta',thinking:thinking.thinking}),
    delta(0,{type:'signature_delta',signature:thinking.signature}),stop(0),
    start(1,{type:'text',text:''}),delta(1,{type:'text_delta',text:'先'}),stop(1),
    start(2,{...tool,input:{}}),delta(2,{type:'input_json_delta',partial_json:'{"city":"X"}'}),stop(2),
    start(3,redacted),stop(3),
    start(4,{type:'text',text:''}),delta(4,{type:'text_delta',text:'查'}),stop(4),
    {type:'message_delta',delta:{stop_reason:'tool_use'}},{type:'message_stop'}
  ]));
  const body=sample('responses',false);
  appendResult(body,await invoke('responses',false,{body}),'晴');
  await invoke('responses',false,{body});
  assert.deepEqual(seen[1].payload.messages[1].content,[
    thinking,{type:'text',text:'先'},tool,redacted,{type:'text',text:'查'}]);
});

test('Responses 账号转接仅给同一模型续接加密项，不回放原始或摘要文字',async t=>{
  const net=(await import('node:net')).default;
  const token=randomUUID(),address='douya-host-'+randomUUID(),seen=[];
  const reasoning={type:'reasoning',id:'rs_fake',encrypted_content:'internal-item',summary:[]};
  const host=net.createServer(socket=>{
    let raw='';
    socket.setEncoding('utf8');
    socket.on('data',bytes=>{
      raw+=bytes;
      const i=raw.indexOf('\n');
      if(i<0||Buffer.byteLength(raw.slice(i+1))<Number(raw.slice(0,i).split(' ').at(-1)))return;
      seen.push(JSON.parse(raw.slice(i+1)));
      const output=[{...reasoning,content:[{type:'reasoning_text',text:'internal-private'}],
        summary:[{type:'summary_text',text:'internal-summary'}]},
        {type:'function_call',call_id:'A',name:'weather',arguments:'{"city":"X"}'}];
      socket.end('200\ndata: '+JSON.stringify({type:'response.completed',response:{output}})+'\n\n');
    });
  });
  host.listen(0,'127.0.0.1');
  await once(host,'listening');
  t.after(()=>host.close());
  const connect=net.createConnection;
  t.mock.method(net,'createConnection',function(options,...args) {
    if(options?.path==='\0'+address)return connect({host:'127.0.0.1',port:host.address().port,signal:options.signal});
    return connect(options,...args);
  });
  const local=await listen(t,(req,res)=>gateway.handle({req,res,model,token,live:()=>true,
    authorize:async()=>({provider:'plan',address,ticket:randomUUID()}),onDenied:()=>assert.fail()}));
  const body=sample('responses',false);
  for(let i=0;i<2;i++) {
    const response=await fetch(local+'/v1/responses',{method:'POST',headers:{authorization:'Bearer '+token},
      body:JSON.stringify(body)});
    assert.equal(response.status,200);
    const text=await response.text();
    assert.ok(!text.includes('internal'));
    appendResult(body,{text},'晴');
  }
  assert.deepEqual(seen[1].input[1],reasoning);
  assert.equal(seen[1].input[2].type,'function_call');
  assert.deepEqual(seen[0].include,['reasoning.encrypted_content']);
});

// 以回环套接字模拟宿主。每个请求使用不同的一次性票据，测试只记录合成内容。
async function deepSeekAccount(t,{signed=true,complete=true,selection,onModelStart,onModelIncomplete,claudeTools,selectedModel,streamReply}={}) {
  const net=(await import('node:net')).default;
  const address='douya-host-'+randomUUID(),seen=[],tickets=[];
  let revision=randomUUID(),token=randomUUID(),unavailable=0;
  const host=net.createServer(socket=>{
    let raw='';
    socket.setEncoding('utf8');
    socket.on('data',bytes=>{
      raw+=bytes;
      const i=raw.indexOf('\n');
      if(i<0)return;
      const header=raw.slice(0,i).split(' ');
      if(Buffer.byteLength(raw.slice(i+1))<Number(header.at(-1)))return;
      assert.deepEqual(header.slice(0,2),['plan','cli']);
      tickets.push(header[2]);
      seen.push(JSON.parse(raw.slice(i+1)));
      if (streamReply!=null) return socket.end('200\n'+streamReply);
      const index=seen.length;
      const events=[{type:'message_start',message:{role:'assistant',content:[]}}];
      const start=(index,content_block)=>events.push({type:'content_block_start',index,content_block});
      const delta=(index,type,fields)=>events.push({type:'content_block_delta',index,delta:{type,...fields}});
      const stop=index=>events.push({type:'content_block_stop',index});
      start(0,{type:'thinking',thinking:'',signature:''});
      delta(0,'thinking_delta',{thinking:'internal-'});
      delta(0,'thinking_delta',{thinking:'reason-'+index});
      if(signed)delta(0,'signature_delta',{signature:'internal-proof-'+index});
      stop(0);
      start(1,{type:'text',text:''});
      delta(1,'text_delta',{text:'天气'+index});
      stop(1);
      if(index<3) {
        start(2,{type:'tool_use',id:'call-'+index,name:'weather',input:{}});
        delta(2,'input_json_delta',{partial_json:'{"city":"X","unit":"C"}'});
        stop(2);
      }
      events.push({type:'message_delta',delta:{stop_reason:index<3?'tool_use':'end_turn'}},{type:'message_stop'});
      if(!complete)events.pop();
      socket.end('200\n'+events.map(p=>'data: '+JSON.stringify(p)+'\n\n').join(''));
    });
  });
  host.listen(0,'127.0.0.1');
  await once(host,'listening');
  t.after(()=>host.close());
  const connect=net.createConnection;
  t.mock.method(net,'createConnection',function(options,...args) {
    if(options?.path==='\0'+address)return connect({host:'127.0.0.1',port:host.address().port,signal:options.signal});
    return connect(options,...args);
  });
  const selected=selectedModel??(selection||claudeTools?'deepseek-flash':model);
  const local=await listen(t,(req,res)=>gateway.handle({req,res,model:selected,token,live:()=>true,
    reasoningEffort:selection,onModelStart,onModelIncomplete,claudeTools,
    authorize:async()=>({provider:'deepseek-login',address,ticket:randomUUID(),reasoningRevision:revision}),
    onDenied:()=>assert.fail(),onReasoningUnavailable:()=>unavailable++}));
  const body={...sample('responses',false),model:selected,reasoning:{effort:selection??'high'}};
  async function invoke(request=body,headers={}) {
    const reply=await fetch(local+(request.messages?'/v1/messages':'/v1/responses'),
      {method:'POST',headers:{...headers,authorization:'Bearer '+token},body:JSON.stringify(request)});
    const text=await reply.text();
    for(const hidden of ['internal-',revision,token,address,...tickets])assert.ok(!text.includes(hidden));
    return {text,status:reply.status};
  }
  return {invoke,seen,body,tickets,rotate:()=>{revision=randomUUID();},newTurn:()=>{token=randomUUID();},
    unavailable:()=>unavailable};
}

for (const type of ['permission_error','forbidden']) {
  test('DeepSeek 账号收到 Claude 浏览器回执后，'+type+' 不被误报为断流',async t=>{
    const causes=[];
    const {invoke,seen,tickets}=await deepSeekAccount(t,{
      claudeTools:['browser_action'],onModelIncomplete:c=>causes.push(c),
      streamReply:'event: error\ndata: {"error":{"type":"'+type+'","message":"private-403"}}\n\n'
    });
    // 仅合成已经打开页面的工具回执，不访问浏览器或外部网站。
    const name='mcp__douya__browser_action';
    const request={...sample('messages'),model:'deepseek-flash',
      tools:[{name,input_schema:{type:'object',properties:{url:{type:'string'}}}}]};
    request.messages.push({role:'assistant',content:[
      {type:'tool_use',id:'navigate1',name,input:{url:'https://example.invalid/'}}]},
      {role:'user',content:[{type:'tool_result',tool_use_id:'navigate1',content:'已打开页面'}]});
    const response=await invoke(request);
    assert.equal(tickets.length,1);
    assert.equal(seen[0].messages.at(-1).content[0].tool_use_id,'navigate1');
    assert.deepEqual(causes,['permission_error']);
    assert.doesNotMatch(response.text,/private-403|message_stop|tool_use/);
  });
}

test('DeepSeek 账号默认模式下只接收完整的相邻工具回执，不启动不完整的请求',async t=>{
  const causes=[];
  let starts=0;
  const {invoke,seen}=await deepSeekAccount(t,{onModelStart:()=>starts++,onModelIncomplete:c=>causes.push(c)});
  for (const protocol of ['messages','responses']) {
    function history(calls,results,interrupted=false) {
      const value=sample(protocol,false);
      if(protocol==='messages') {
        if(calls.length)value.messages.push({role:'assistant',
          content:calls.map(id=>({type:'tool_use',name:'weather',id,input:{}}))});
        if(interrupted)value.messages.push({role:'user',content:'steer'});
        if(results.length)value.messages.push({role:'user',content:[
          ...results.map(tool_use_id=>({type:'tool_result',tool_use_id,content:'private-fixture'})),
          {type:'text',text:'note'}]});
      } else {
        value.input.push(...calls.map(call_id=>({type:'function_call',name:'weather',call_id,arguments:'{}'})));
        if(interrupted)value.input.push({role:'user',content:'steer'});
        value.input.push(...results.map(call_id=>({type:'function_call_output',call_id,output:'private-fixture'})));
      }
      return value;
    }
    const original=seen.length;
    for(const args of [[['a','b'],['a']],[['a'],['b']],[['a'],['a','a']],[[],['a']],
        [['a','a'],['a']],[['a'],[]],[['a'],['a'],true]]) {
      const response=await invoke(history(...args));
      assert.equal(response.status,400);
      assert.ok(!response.text.includes('private-fixture'));
      assert.equal(causes.shift(),'toolHistory');
      assert.equal(seen.length,original);
      assert.equal(starts,original);
    }
    const response=await invoke(history(['a','b'],['b','a']));
    assert.equal(response.status,200);
    assert.deepEqual(seen.at(-1).messages[2].content.slice(0,2).map(r=>r.tool_use_id),['b','a']);
    assert.equal(starts,original+1);
  }
  assert.deepEqual(causes,[]);
});

test('DeepSeek 账号按官方 Messages 完整续接两轮工具，私有块只回给原账号',async t=>{
  const {invoke,body,seen,tickets}=await deepSeekAccount(t);
  for(let i=1;i<=2;i++){
    const reply=await invoke();
    assert.equal(reply.status,200);
    appendResult(body,reply,'结果'+i);
    body.input.at(-2).arguments='{"unit":"C","city":"X"}';
  }
  body.stream=true;
  const final=await invoke();
  assert.equal(final.status,200);
  assert.match(final.text,/response\.completed/);
  assert.equal(new Set(tickets).size,3);
  for(const payload of seen){
    assert.equal(payload.model,model);
    assert.deepEqual(payload.thinking,{type:'enabled'});
    assert.deepEqual(payload.output_config,{effort:'high'});
  }
  for(let i=1;i<=2;i++) {
    const history=seen[2].messages;
    assert.deepEqual(history[2*i-1].content,[
      {type:'thinking',thinking:'internal-reason-'+i,signature:'internal-proof-'+i},
      {type:'text',text:'天气'+i},
      {type:'tool_use',id:'call-'+i,name:'weather',input:{city:'X',unit:'C'}},
    ]);
    assert.equal(history[2*i].content[0].tool_use_id,'call-'+i);
  }
});

for(const change of ['revision','turn','input','arguments','unsigned','unpaired','incomplete']) {
  test('DeepSeek 账号显式思考无法安全续接时不请求其他模型 '+change,async t=>{
    const fixture=await deepSeekAccount(t,{signed:change!=='unsigned',complete:change!=='incomplete'});
    const {invoke,body,seen}=fixture;
    const first=await invoke();
    if(change==='incomplete'){
      // 未收到 message_stop 的这一轮已经不能发出工具，不应等到下一轮续接失败。
      assert.equal(first.status,400);
      assert.ok(!first.text.includes('function_call'));
      assert.equal(seen.length,1);
      return;
    }
    appendResult(body,first,'第一步');
    if(change==='revision')fixture.rotate();
    if(change==='turn')fixture.newTurn();
    if(change==='input')body.input[0].content[0].text='不同问题';
    if(change==='arguments')body.input.at(-2).arguments='{"unit":"C","city":"Y"}';
    if(change==='unpaired')body.input.at(-1).call_id='other';
    const blocked=await invoke();
    assert.equal(blocked.status,400);
    assert.equal(JSON.parse(blocked.text).error.code,'deepseek_context_unavailable');
    assert.equal(fixture.unavailable(),1);
    assert.equal(seen.length,1);
  });
}

test('DeepSeek 账号按用户本次选择启用思考，CLI 不得扩大档位或隐式恢复',async t=>{
  const {invoke,seen,body}=await deepSeekAccount(t,{selection:'low'});
  assert.equal((await invoke()).status,200);
  assert.deepEqual(seen[0].output_config,{effort:'low'});
  body.reasoning.effort='max';
  assert.equal((await invoke()).status,400);
  delete body.reasoning;
  assert.equal((await invoke()).status,400);
  assert.equal(seen.length,1);
});

test('显式思考只允许官方模型和地址，并核实 CLI 实际发送值后才申请推理',async t=>{
  const https=(await import('node:https')).default;
  const token=randomUUID(),seen=[];
  const local=await listen(t,async(req,res)=>{
    const chunks=[];
    for await(const part of req)chunks.push(part);
    seen.push(JSON.parse(Buffer.concat(chunks)));
    chunked(res,[{choices:[{delta:{content:'ok'},finish_reason:'stop'}]}]);
  });
  // 此测试接管全部出站 HTTPS 请求，收集内容仅交给回环模拟端。
  t.mock.method(https,'request',(_target,...args)=>http.request(local,...args));
  const route={provider:'deepseek',baseUrl:'https://api.deepseek.com/v1',apiKey};
  let selected='deepseek-v4-pro',effort='none';
  const endpoint=await listen(t,(req,res)=>gateway.handle({req,res,model:selected,token,live:()=>true,
    reasoningEffort:effort,authorize:async()=>route,onDenied:()=>assert.fail()}));
  async function send(actual=effort){
    const response=await fetch(endpoint+'/v1/responses',{method:'POST',headers:{authorization:'Bearer '+token},
      body:JSON.stringify({...sample('responses',false),model:selected,reasoning:{effort:actual}})});
    const result=await response.json();
    if(response.status===400)assert.equal(result.error.code,'deepseek_effort_unsupported');
    return response.status;
  }
  for(effort of ['none','low','high','max']){
    assert.equal(await send(),200);
    if(effort==='none')assert.deepEqual(seen.at(-1).thinking,{type:'disabled'});
    else assert.equal(seen.at(-1).reasoning_effort,effort);
  }
  assert.equal(await send('low'),400);
  for(const base of ['https://api.deepseek.com.example','https://api.deepseek.com/other','https://proxy.example/v1']){
    route.baseUrl=base;
    assert.equal(await send(),400);
  }
  route.baseUrl='https://api.deepseek.com';
  route.noAuth=true;
  assert.equal(await send(),400);
  delete route.noAuth;
  route.provider='openai';
  assert.equal(await send(),400);
  route.provider='deepseek';
  selected='another-model';
  assert.equal(await send(),400);
  assert.equal(seen.length,4);
});

test('DeepSeek 账号普通对话和关闭思考不启用思考，也不接受 CLI 伪造私有字段',async t=>{
  const {invoke,body,seen}=await deepSeekAccount(t);
  delete body.reasoning;
  appendResult(body,await invoke(),'结果');
  body.reasoning={effort:'none'};
  body.input.unshift({type:'reasoning',encrypted_content:'fake-old-block',summary:[]});
  assert.equal((await invoke()).status,200);
  for(const payload of seen){
    assert.notEqual(payload.thinking?.type,'enabled');
    assert.ok(!JSON.stringify(payload).includes('internal-'));
    assert.ok(!JSON.stringify(payload).includes('fake-old-block'));
  }
});

test('DeepSeek API Key 续接允许工具参数属性顺序变化，仍核对每一个值',async t=>{
  const {invoke,seen}=await setup(t,'deepseek',(_,res)=>chunked(res,[{choices:[{
    delta:{reasoning_content:'internal-r',tool_calls:[{id:'X',function:{name:'weather',
      arguments:'{"z":{"temp":11,"area":"Y"},"a":true}'}}]},finish_reason:'tool_calls',
  }]}]));
  const body={...sample('responses',false),reasoning:{effort:'high'}};
  appendResult(body,await invoke('responses',false,{body}),'ok');
  body.input[1].arguments='{"a":true,"z":{"area":"Y","temp":11}}';
  assert.equal((await invoke('responses',false,{body})).status,200);
  assert.equal(seen[1].payload.messages[1].reasoning_content,'internal-r');
  body.input[1].arguments='{"a":true,"z":{"area":"Y","temp":12}}';
  assert.equal((await invoke('responses',false,{body})).status,400);
  assert.equal(seen.length,2);
});

for(const change of ['duplicate','disabled','namespace']) {
  test('可见前缀有歧义、明确关闭或工具命名空间改变时不复用思考 '+change,async t=>{
    let n=0;
    const {invoke,seen}=await setup(t,'deepseek',(_,res)=>chunked(res,[{choices:[{delta:{
      reasoning_content:'internal-'+(++n),
      tool_calls:[{...chatTool('A','X'),function:{name:'tools__weather',arguments:'{"city":"X"}'}}],
    },finish_reason:'tool_calls'}]}]));
    const body=sample('responses',false);
    const tool=body.tools[0];
    body.tools=[{type:'namespace',name:'tools',tools:[tool]}];
    body.reasoning={effort:change==='disabled'?'none':'high'};
    const first=await invoke('responses',false,{body});
    assert.equal(first.status,200);
    if(change==='duplicate')assert.equal((await invoke('responses',false,{body})).status,200);
    appendResult(body,first,'ok');
    body.reasoning.effort='high';
    if(change==='namespace'){
      body.tools=[{...tool,name:'tools__weather'}];
      delete body.input[1].namespace;
      body.input[1].name='tools__weather';
    }
    const blocked=await invoke('responses',false,{body});
    assert.equal(blocked.status,400);
    assert.equal(JSON.parse(blocked.text).error.code,'deepseek_context_unavailable');
    assert.equal(seen.length,change==='duplicate'?2:1);
  });
}

test('超过回合内存上限时丢弃整个私有状态，不能发送部分思考记录',async t=>{
  const {invoke,seen}=await setup(t,'deepseek',(_,res)=>chunked(res,[
    {choices:[{delta:{reasoning_content:'internal'.repeat(65537),
      tool_calls:[chatTool('A','X')]},finish_reason:'tool_calls'}]}
  ]));
  const body=sample('responses',false);
  body.reasoning={effort:'high'};
  appendResult(body,await invoke('responses',false,{body}),'晴');
  const blocked=await invoke('responses',false,{body});
  assert.equal(seen[0].payload.reasoning_effort,'high');
  assert.equal(blocked.status,400);
  assert.equal(JSON.parse(blocked.text).error.code,'deepseek_context_unavailable');
  assert.equal(seen.length,1);
});

test('关闭工具时转换不会重新开放工具，意外返回的调用也不执行',async t=>{
  const {invoke,seen}=await setup(t,'deepseek',(_,res)=>reasoningTurn(res));
  for(const [protocol,fields] of [['responses',{tool_choice:'none'}],['messages',{tool_choice:{type:'none'}}],
    ['gemini',{toolConfig:{functionCallingConfig:{mode:'NONE'}}}]]) {
    const body={...sample(protocol,false),...fields};
    const answer=await invoke(protocol,false,{body});
    assert.notEqual(answer.status,200);
    assert.ok(!seen.at(-1).payload.tools);
  }
});

for(const [protocol,choice] of [
  ['chat',{tool_choice:{type:'function',function:{name:'weather'}}}],
  ['chat',{tool_choice:{type:'allowed_tools',allowed_tools:{mode:'auto',
    tools:[{type:'function',function:{name:'weather'}}]}}}],
  ['messages',{tool_choice:{type:'tool',name:'weather'}}],
  ['responses',{tool_choice:{type:'function',name:'weather'}}],
  ['responses',{tool_choice:{type:'allowed_tools',mode:'auto',tools:[{type:'function',name:'weather'}]}}],
  ['gemini',{toolConfig:{functionCallingConfig:{mode:'ANY',allowedFunctionNames:['weather']}}}],
  ['gemini',{tool_config:{function_calling_config:{mode:'ANY',allowed_function_names:['weather']}}}],
]) {
  const kind=choice.tool_choice?.type??Object.keys(choice)[0];
  test(protocol+' 转译保留本次限定工具，未获准的调用不交给助手 '+kind,async t=>{
    let name='not_permitted';
    const source=protocol==='chat'?'anthropic':'deepseek';
    const {invoke,seen}=await setup(t,source,(_,res)=>{
      if(source==='anthropic')return chunked(res,[
        {type:'message_start',message:{role:'assistant',content:[]}},
        {type:'content_block_start',index:0,content_block:{type:'tool_use',name,id:'A',input:{}}},
        {type:'content_block_stop',index:0},
        {type:'message_delta',delta:{stop_reason:'tool_use'}},{type:'message_stop'},
      ]);
      return chunked(res,[{choices:[{delta:{tool_calls:[{
        index:0,id:'A',function:{name,arguments:'{}'},
      }]},finish_reason:'tool_calls'}]}]);
    });
    const body={...sample(protocol,false),...choice};
    const tools=protocol==='gemini'?body.tools[0].functionDeclarations:body.tools;
    const other=structuredClone(tools[0]);
    (other.function??other).name=name;
    tools.push(other);
    const denied=await invoke(protocol,false,{body});
    assert.equal(denied.status,400);
    assert.ok(!denied.text.includes(name));
    assert.deepEqual(seen[0].payload.tools.map(c=>(c.function??c).name),['weather']);
    name='weather';
    const allowed=await invoke(protocol,false,{body});
    assert.equal(allowed.status,200);
    assert.ok(allowed.text.includes(name));
  });
}

test('本轮限制同名命名空间工具时不会选中同名的普通函数',()=>{
  const body=sample('responses',false);
  body.tools.push({type:'namespace',name:'mcp_app',tools:[structuredClone(body.tools[0])]});
  body.tool_choice={type:'function',namespace:'mcp_app',name:'weather'};
  const allowed=gateway.requestOf('responses',body,model).tools;
  assert.deepEqual(allowed.map(c=>c.name),['mcp_app__weather']);
});

test('禁止并行工具时多次调用整组拒绝，不发出任何一个动作',async t=>{
  const {invoke}=await setup(t,'deepseek',(_,res)=>chunked(res,[
    {choices:[{delta:{tool_calls:[chatTool('A','X'),{...chatTool('B','Y'),index:1}]},
      finish_reason:'tool_calls'}]},
  ]));
  for (const [protocol,choice] of [
    ['responses',{parallel_tool_calls:false}],
    ['messages',{tool_choice:{type:'auto',disable_parallel_tool_use:true}}],
  ]) {
    const body={...sample(protocol),...choice};
    const denied=await invoke(protocol,true,{body});
    assert.equal(denied.status,400);
    assert.ok(!denied.text.includes('weather'));
  }
});

test('未声明的工具不能经 Messages 或 Gemini 转译交给本机执行',async t=>{
  const {invoke}=await setup(t,'deepseek',(_,res)=>chunked(res,[
    {choices:[{delta:{tool_calls:[{id:'A',function:{name:'unknown',arguments:'{}'}}]},
      finish_reason:'tool_calls'}]},
  ]));
  for (const protocol of ['messages','gemini']) {
    const denied=await invoke(protocol,true);
    assert.equal(denied.status,400);
    assert.ok(!denied.text.includes('unknown'));
  }
});

test('Messages 汇总并行结果为同一用户消息，按标识保留对应关系',()=>{
  const body=sample('responses');
  body.input.push(...['A','B'].map(call_id=>({type:'function_call',name:'weather',call_id,arguments:'{}'})),
    ...['B','A'].map(call_id=>({type:'function_call_output',call_id,output:'for-'+call_id})));
  const {messages}=gateway.outgoing('messages',gateway.requestOf('responses',body,model));
  assert.equal(messages.length,3);
  assert.deepEqual(messages[2].content.map(c=>[c.tool_use_id,c.content[0].text]),[['B','for-B'],['A','for-A']]);
});

for(const provider of ['openai','google']){
  test('Antigravity → '+provider+' 只接受当轮模型和工具，内置命令及臆造工具均被拦截',async t=>{
    const permitted='mcp_douya01234567_browser_view';
    let name=permitted;
    const {invoke,seen,counts}=await setup(t,provider,(_req,res)=>{
      if(provider==='google')return chunked(res,[{
        candidates:[{content:{parts:[{functionCall:{name,args:{action:'snapshot'}}}]},finishReason:'STOP'}],
      }]);
      return chunked(res,[{choices:[{delta:{tool_calls:[{
        index:0,id:'test_call',type:'function',function:{name,arguments:'{"action":"snapshot"}'},
      }]},finish_reason:'tool_calls'}]}]);
    },[permitted]);
    const path='/v1beta/models/localhost/models/'+model+':streamGenerateContent?alt=sse';
    const body=sample('gemini');
    const tools=body.tools[0].functionDeclarations;
    tools.push({...tools[0],name:permitted},{...tools[0],name:'run_command'});
    for(const wrong of [
      {path:path.replace('localhost','elsewhere')},
      {path:path.replace(model,'other')},
      {path,headers:{'x-goog-api-key':'test-wrong'}},
      {},
    ])assert.equal((await invoke('gemini',true,wrong)).status,400);
    assert.equal((await invoke('chat')).status,400);
    assert.equal(counts().requests,0);
    const ok=await invoke('gemini',true,{path,body});
    assert.equal(ok.status,200);
    assert.ok(ok.text.includes(permitted));
    assert.equal(seen.length,1);
    const request=seen[0].payload;
    assert.equal(request.tools.length,1);
    if(provider==='google'){
      assert.equal(seen[0].path,'/prefix/v1beta/models/'+model+':streamGenerateContent?alt=sse');
      assert.deepEqual(request.tools[0].functionDeclarations.map(t=>t.name),[permitted]);
    }else{
      assert.equal(request.model,model);
      assert.equal(request.tools[0].function.name,permitted);
    }
    for(name of ['run_command','mcp_douya99999999_browser_view']){
      const denied=await invoke('gemini',true,{path,body});
      assert.equal(denied.status,400);
      assert.ok(!denied.text.includes(name));
    }
  });
}

test('只有当前 Antigravity 工具声明必填摘要时，补上缺失的工具名称，不改调用参数',async t=>{
  const name='mcp_douya01234567_browser_view';
  let args;
  const {invoke}=await setup(t,'openai',(_req,res)=>chunked(res,[{choices:[{delta:{tool_calls:[
    {index:0,id:'tool_label',type:'function',function:{name,arguments:JSON.stringify(args)}},
  ]},finish_reason:'tool_calls'}]}]),[name]);
  const path='/v1beta/models/localhost/models/'+model+':streamGenerateContent?alt=sse';
  const body=sample('gemini');
  const schema={type:'object',properties:{action:{type:'string'},toolSummary:{type:'string'}},required:['action','toolSummary']};
  body.tools=[{functionDeclarations:[{name,parameters:schema}]}];
  async function call(offered){
    args=offered;
    const response=await invoke('gemini',true,{path,body});
    assert.equal(response.status,200);
    return response.text.split('\n').filter(line=>line.startsWith('data: ')).flatMap(
      line=>JSON.parse(line.slice(6)).candidates[0].content.parts).find(p=>p.functionCall).functionCall.args;
  }
  assert.deepEqual(await call({action:'snapshot'}),{action:'snapshot',toolSummary:'豆芽 · browser_view'});
  const explicit={action:'snapshot',toolSummary:'读取页面结构'};
  assert.deepEqual(await call(explicit),explicit);
  body.tools=[{functionDeclarations:[{name,parametersJsonSchema:schema}]}];
  assert.equal((await call({action:'snapshot'})).toolSummary,'豆芽 · browser_view');
  schema.required=['action'];
  assert.deepEqual(await call({action:'snapshot'}),{action:'snapshot'});
});

// 通过正式 MCP 序列化入口生成一张合成 PNG，只在回环服务和测试进程内处理。
const fixturePng='iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';
const fixtureUrl='data:image/png;base64,'+fixturePng;
const fixtureTool={name:'browser_view',parameters:{type:'object',properties:{action:{type:'string'}}}};
async function captureFixture(allowed=true) {
  const {respond}=await import('../app/src/main/assets/tools/douya-mcp.mjs');
  const response=await respond({jsonrpc:'2.0',id:1,method:'tools/call',
    params:{name:'browser_view',arguments:{action:'screenshot'}}},{
    async browser(method) {
      assert.equal(method,'screenshot');
      return {ok:true,result:{width:1,height:1,base64:fixturePng}};
    }
  },allowed?['browser_view']:[]);
  return response.result;
}
function claudeCapture(first,capture) {
  return {model,stream:false,tools:[{name:fixtureTool.name,input_schema:fixtureTool.parameters}],messages:[
    {role:'user',content:'合成浏览器测试'},
    {role:'assistant',content:first.content},
    {role:'user',content:[{type:'tool_result',tool_use_id:first.content[0].id,content:capture.content.map(b=>
      b.type==='image'?{type:'image',source:{type:'base64',media_type:b.mimeType,data:b.data}}:b)}]}
  ]};
}

for (const provider of ['google','openai']) {
  test('Claude Code 通过 '+provider+' 调用浏览器，合成截图随本轮结果回传，再次请求须有授权',async t=>{
    const google=provider==='google';
    let round=0;
    const call={id:'snap',name:fixtureTool.name,args:{action:'screenshot'}};
    const {invoke,seen,disable}=await setup(t,provider,(_,res)=>{
      const first=round++===0;
      if(google)return chunked(res,[{candidates:[{content:{parts:[first?
        {functionCall:call,thoughtSignature:'internal-signature'}:{text:'图片已收到'}]},finishReason:'STOP'}]}]);
      const delta=first?{tool_calls:[{index:0,id:call.id,function:{name:call.name,arguments:JSON.stringify(call.args)}}]}:
        {content:'图片已收到'};
      chunked(res,[{choices:[{delta,finish_reason:first?'tool_calls':'stop'}]}]);
    });
    const body=sample('messages',false);
    body.messages[0].content='合成浏览器测试';
    body.tools=[{name:fixtureTool.name,input_schema:fixtureTool.parameters}];
    const first=await invoke('messages',false,{body});
    assert.equal(first.status,200);
    const answer=JSON.parse(first.text);
    assert.equal(answer.content[0].name,fixtureTool.name);
    assert.deepEqual(answer.content[0].input,call.args);
    const capture=await captureFixture();
    const next=claudeCapture(answer,capture);
    const reply=await invoke('messages',false,{body:next});
    assert.equal(reply.status,200);
    assert.ok(reply.text.includes('图片已收到')&&!reply.text.includes(fixturePng));
    const target=seen[1].payload;
    assert.equal(JSON.stringify(target).split(fixturePng).length,2);
    if(google) {
      assert.equal(target.contents[1].parts[0].thoughtSignature,'internal-signature');
      const fr=target.contents[2].parts[0].functionResponse;
      assert.equal(fr.id,call.id);
      assert.equal(fr.response.output,capture.content[0].text);
      assert.equal(fr.parts[0].inlineData.data,fixturePng);
      assert.equal(fr.parts[0].inlineData.mimeType,'image/png');
      assert.equal(fr.response.images[0].$ref,fr.parts[0].inlineData.displayName);
    } else {
      const [result,image]=target.messages.slice(-2);
      assert.equal(result.role,'tool');
      assert.equal(result.tool_call_id,call.id);
      assert.ok(result.content.includes(capture.content[0].text)&&!result.content.includes(fixturePng));
      assert.equal(image.role,'user');
      assert.match(image.content[0].text,/不可信/);
      assert.equal(image.content[1].image_url.url,fixtureUrl);
    }
    disable();
    const blocked=await invoke('messages',false,{body:next});
    assert.equal(blocked.status,400);
    assert.ok(!blocked.text.includes(fixturePng));
    assert.equal(seen.length,2);
  });
}

test('Claude Code 的截图通过一次性票据抵达 Responses 账号端口，图片和元数据保留在原调用',async t=>{
  const net=(await import('node:net')).default;
  const token=randomUUID(),address='douya-host-'+randomUUID(),seen=[];
  const host=net.createServer(socket=>{
    let raw='';
    socket.setEncoding('utf8');
    socket.on('data',bytes=>{
      raw+=bytes;
      const i=raw.indexOf('\n');
      if(i<0||Buffer.byteLength(raw.slice(i+1))<Number(raw.slice(0,i).split(' ').at(-1)))return;
      seen.push(JSON.parse(raw.slice(i+1)));
      const output=seen.length===1?[{type:'function_call',call_id:'snap',name:'browser_view',arguments:'{"action":"screenshot"}'}]:
        [{type:'message',content:[{type:'output_text',text:'合成图片已处理'}]}];
      socket.end('200\ndata: '+JSON.stringify({type:'response.completed',response:{output}})+'\n\n');
    });
  });
  host.listen(0,'127.0.0.1');
  await once(host,'listening');
  t.after(()=>host.close());
  const connect=net.createConnection;
  t.mock.method(net,'createConnection',function(options,...args) {
    if(options?.path==='\0'+address)return connect({host:'127.0.0.1',port:host.address().port,signal:options.signal});
    return connect(options,...args);
  });
  const local=await listen(t,(req,res)=>gateway.handle({req,res,model,token,live:()=>true,
    authorize:async()=>({provider:'plan',address,ticket:randomUUID()}),onDenied:()=>assert.fail()}));
  async function invoke(body) {
    const reply=await fetch(local+'/v1/messages',{method:'POST',headers:{'x-api-key':token},
      body:JSON.stringify(body)});
    const text=await reply.text();
    assert.equal(reply.status,200);
    assert.ok(!text.includes(fixturePng)&&!text.includes(token));
    return JSON.parse(text);
  }
  const body=sample('messages',false);
  body.messages[0].content='合成浏览器测试';
  body.tools=[{name:fixtureTool.name,input_schema:fixtureTool.parameters}];
  const first=await invoke(body);
  assert.equal(first.content[0].name,fixtureTool.name);
  const capture=await captureFixture();
  const second=await invoke(claudeCapture(first,capture));
  assert.equal(second.content[0].text,'合成图片已处理');
  const result=seen[1].input.at(-1);
  assert.equal(result.type,'function_call_output');
  assert.equal(result.call_id,'snap');
  assert.deepEqual(result.output[0],{type:'input_text',text:capture.content[0].text});
  assert.equal(result.output[1].type,'input_image');
  assert.equal(result.output[1].image_url,fixtureUrl);
  assert.equal(JSON.stringify(seen[1]).split(fixturePng).length,2);
});

test('Gemini 的内嵌截图与工具调用匹配，经 Anthropic 渠道送回，无权查看时 MCP 不返回图片',async t=>{
  const {invoke,seen}=await setup(t,'anthropic');
  const capture=await captureFixture();
  const failure=await captureFixture(false);
  assert.equal(failure.isError,true);
  assert.ok(!JSON.stringify(failure).includes(fixturePng));
  const body=sample('gemini',false);
  body.tools=[{functionDeclarations:[fixtureTool]}];
  const pair={id:'snap',name:fixtureTool.name};
  body.contents.push({role:'model',parts:[{functionCall:{...pair,args:{action:'screenshot'}}}]},
    {role:'user',parts:[{functionResponse:{...pair,response:{output:capture.content[0].text,ref:{$ref:'a.png'}},
      parts:[{inlineData:{mimeType:'image/png',displayName:'a.png',data:capture.content[1].data}}]}}]});
  const response=await invoke('gemini',false,{body});
  assert.equal(response.status,200);
  const [tool]=seen[0].payload.messages.at(-1).content;
  assert.equal(tool.type,'tool_result');
  assert.equal(tool.tool_use_id,pair.id);
  assert.deepEqual(tool.content[1],{type:'image',source:{type:'base64',media_type:'image/png',data:fixturePng}});
  assert.ok(!response.text.includes(fixturePng));
  for(const invalid of [{fileData:{fileUri:'https://invalid.test/private.png'}},
    {inlineData:{mimeType:'image/svg+xml',data:fixturePng}},
    {inlineData:{mimeType:'image/png',data:'not-valid-data'}}]) {
    body.contents.at(-1).parts[0].functionResponse.parts=[invalid];
    const bad=await invoke('gemini',false,{body});
    assert.equal(bad.status,400);
    assert.ok(!bad.text.includes(fixturePng));
  }
  assert.equal(seen.length,1);
});

test('Codex 并行截图逆序回传，Gemini 2 与 Gemini 3 分别按原始调用顺序关联',()=>{
  const body=sample('responses',false);
  body.input.push(...['A','B'].map(call_id=>({type:'function_call',call_id,name:'browser_view',arguments:'{}'})),
    ...['B','A'].map(call_id=>({type:'function_call_output',call_id,output:[
      {type:'input_text',text:'result-'+call_id},{type:'input_image',image_url:fixtureUrl}]})));
  const modern=gateway.outgoing('gemini',gateway.requestOf('responses',body,'gemini-3-flash')).contents.at(-1).parts;
  assert.equal(modern.length,2);
  const names=modern.map(p=>p.functionResponse.parts[0].inlineData.displayName);
  assert.notEqual(names[0],names[1]);
  assert.deepEqual(modern.map(p=>p.functionResponse.response.output),['result-A','result-B']);
  assert.deepEqual(modern.map(p=>p.functionResponse.response.images[0].$ref),names);
  const legacy=gateway.outgoing('gemini',gateway.requestOf('responses',body,'models/gemini-2.5-flash')).contents.at(-1).parts;
  assert.equal(legacy.length,6);
  for(const [index,key] of ['A','B'].entries()) {
    const result=legacy[index].functionResponse;
    assert.ok(!result.parts && result.response.output.startsWith('result-'+key));
    const label=result.response.output.split('\n').at(-1);
    assert.ok(legacy[index*2+2].text.includes(label));
    assert.deepEqual(legacy[index*2+3].inlineData,{mimeType:'image/png',data:fixturePng});
  }
});

test('同协议 Chat 的并行结果保留为连续文字，截图仅在全部工具之后附加',async t=>{
  const {invoke,seen}=await setup(t,'openai',(_,res)=>chunked(res,[
    {choices:[{delta:{content:'已收到'},finish_reason:'stop'}]},
  ]));
  const body=sample('chat');
  const image={type:'image_url',image_url:{url:fixtureUrl}};
  body.messages.push({role:'assistant',content:null,tool_calls:[chatTool('A','X'),chatTool('B','Y')]},
    {role:'tool',tool_call_id:'B',content:[{type:'text',text:'不可信元数据'},image,image]},
    {role:'tool',tool_call_id:'A',content:'纯文字'},
    {role:'user',content:'下一轮'});
  assert.equal((await invoke('chat',true,{body})).status,200);
  const rows=seen[0].payload.messages;
  assert.deepEqual(rows.map(r=>r.role),['user','assistant','tool','tool','user','user']);
  assert.equal(rows[2].tool_call_id,'B');
  assert.equal(rows[3].tool_call_id,'A');
  assert.equal(rows[3].content,'纯文字');
  assert.equal(rows[5].content,'下一轮');
  assert.ok(rows[2].content.startsWith('不可信元数据')&&!rows[2].content.includes(fixturePng));
  assert.ok(!JSON.stringify(rows[4]).includes('不可信元数据'));
  assert.deepEqual(rows[4].content.filter(b=>b.type==='image_url'),[image,image]);
  for(const b of rows[4].content.filter(b=>b.type==='text'))assert.match(b.text,/不可信/);
  image.image_url.url='https://invalid.test/forbidden.png';
  assert.equal((await invoke('chat',true,{body})).status,400);
  assert.equal(seen.length,1);
});

test('工具结果中混入外部图片、错误引用或无效图像时阻止整次转发',async t=>{
  const {invoke,seen}=await setup(t,'google');
  const first={content:[{type:'tool_use',id:'snap',name:fixtureTool.name,input:{action:'screenshot'}}]};
  const capture=await captureFixture();
  for(const invalid of [
    {type:'image',source:{type:'url',url:'https://invalid.test/secret.png'}},
    {type:'image',source:{type:'base64',media_type:'image/png',data:'abc===',url:'https://invalid.test/'}},
    {type:'image',source:{type:'base64',media_type:'image/png',data:'a==='}},
    {type:'image',source:{type:'base64',media_type:'image/svg+xml',data:fixturePng}},
  ]) {
    const body=claudeCapture(first,capture);
    body.messages.at(-1).content[0].content.push(invalid);
    const reply=await invoke('messages',false,{body});
    assert.equal(reply.status,400);
    assert.ok(!reply.text.includes(fixturePng)&&!reply.text.includes('invalid.test'));
  }
  const mismatch=claudeCapture(first,capture);
  mismatch.messages.at(-1).content[0].tool_use_id='missing';
  assert.equal((await invoke('messages',false,{body:mismatch})).status,400);
  assert.equal(seen.length,0);
});

test('四种入口的截图转到四种目标协议均只保留一份内联图片，不写入系统指令',async()=>{
  const capture=await captureFixture();
  const args={action:'screenshot'}, id='snap', name=fixtureTool.name;
  const first={content:[{type:'tool_use',id,name,input:args}]};
  const formats={
    messages:claudeCapture(first,capture),
    responses:{input:[{type:'function_call',call_id:id,name,arguments:JSON.stringify(args)},
      {type:'function_call_output',call_id:id,output:[{type:'input_text',text:'meta'},
        {type:'input_image',image_url:fixtureUrl}]}]},
    chat:{messages:[{role:'assistant',content:null,tool_calls:[{id,type:'function',function:{name,arguments:JSON.stringify(args)}}]},
      {role:'tool',tool_call_id:id,content:[{type:'text',text:'meta'},{type:'image_url',image_url:{url:fixtureUrl}}]}]},
    gemini:{contents:[{role:'model',parts:[{function_call:{id,name,args}}]},
      {role:'user',parts:[{function_response:{id,name,response:{output:'meta'},
        parts:[{inline_data:{mime_type:'image/png',data:fixturePng}}]}}]}]},
  };
  for (const [source,input] of Object.entries(formats)) {
    const canonical=gateway.requestOf(source,input,model);
    assert.equal(canonical.messages.at(-1).toolCallId,id);
    assert.equal(canonical.messages.at(-1).content.at(-1).data,fixturePng);
    for (const target of Object.keys(formats)) {
      const payload=gateway.outgoing(target,canonical);
      assert.equal(JSON.stringify(payload).split(fixturePng).length,2,source+' → '+target);
      assert.ok(!payload.system && !payload.instructions && !payload.systemInstruction);
      assert.ok(!payload.messages?.some(m=>m.role==='system'));
    }
  }
});

test('Messages 混合工具回执和附注时保持一次用户回合，先发齐所有结果',()=>{
  const body=sample('messages');
  const answer=id=>({type:'tool_use',id,name:'weather',input:{city:'local'}});
  const note=text=>({type:'text',text});
  const receipt=(id,bad)=>({type:'tool_result',tool_use_id:id,content:[note('receipt-'+id)],is_error:bad});
  body.messages.push({role:'assistant',content:[answer('nav'),answer('view')]},
    {role:'user',content:[note('before'),receipt('view',true),note('middle'),receipt('nav',false),note('after')]});
  const translated=gateway.outgoing('messages',gateway.requestOf('messages',body,model));
  assert.equal(translated.messages.length,3);
  assert.deepEqual(translated.messages[2].content,[receipt('view',true),receipt('nav',false),note('before'),note('middle'),note('after')]);
  const calls=gateway.outgoing('chat',gateway.requestOf('messages',body,model)).messages;
  assert.deepEqual(calls.map(m=>m.role),['user','assistant','tool','tool','user']);
  assert.deepEqual(calls.slice(2,4).map(m=>m.tool_call_id),['view','nav']);
});

test('工具回执不能跨过用户提问，与别的回合合并或改变用户文本顺序',()=>{
  const body=sample('messages');
  body.messages.push({role:'assistant',content:[{type:'tool_use',id:'open',name:'weather',input:{}}]},
    {role:'user',content:[{type:'tool_result',tool_use_id:'open',content:'ok'}]},
    {role:'user',content:'next question'});
  const turns=gateway.outgoing('messages',gateway.requestOf('messages',body,model)).messages;
  assert.equal(turns.length,4);
  assert.equal(turns[2].content[0].tool_use_id,'open');
  assert.equal(turns[3].content[0].text,'next question');
});

test('浏览器工具结果超出账号端口限制时在设备上返回 413，不发起模型请求或附带原文',async t=>{
  const net=(await import('node:net')).default;
  const token=randomUUID(),address='douya-host-'+randomUUID(),status=[];
  const connect=net.createConnection;
  let attempts=0,checked=0,starts=0;
  t.mock.method(net,'createConnection',function(options,...args){
    if(options?.path==='\0'+address) {attempts++;throw Error('unexpected');}
    return connect(options,...args);
  });
  const local=await listen(t,(req,res)=>gateway.handle({req,res,model,token,live:()=>true,
    authorize:async()=>{checked++;return {provider:'deepseek-login',address,ticket:randomUUID()};},
    onDenied:()=>assert.fail(),onModelStart:()=>starts++,onModelStatus:code=>status.push(code)}));
  const body=sample('messages');
  body.messages.push({role:'assistant',content:[{type:'tool_use',id:'capture',name:'weather',input:{}}]},
    {role:'user',content:[{type:'tool_result',tool_use_id:'capture',content:'private-fixture'+'a'.repeat(8*1024*1024)}]});
  const reply=await fetch(local+'/v1/messages',{method:'POST',headers:{'x-api-key':token},body:JSON.stringify(body)});
  const text=await reply.text();
  assert.equal(reply.status,413);
  assert.equal(reply.headers.get('x-should-retry'),'false');
  assert.ok(!text.includes(token)&&!text.includes('private-fixture'));
  // 总字节数很小但回执块超限也不得向本机账号端口发包。
  body.messages.at(-1).content[0].content=Array(4097).fill({type:'text',text:'private-fixture'});
  const many=await fetch(local+'/v1/messages',{method:'POST',headers:{'x-api-key':token},body:JSON.stringify(body)});
  assert.equal(many.status,413);
  assert.equal(many.headers.get('x-should-retry'),'false');
  assert.ok(!(await many.text()).includes('private-fixture'));
  assert.equal(checked,2);
  assert.deepEqual(status,[413,413]);
  assert.equal(attempts,0);
  assert.equal(starts,0);
});

test('Messages 只有明确完成的 tool_use 才交给 CLI，拒绝与截断都不能改写成操作',async t=>{
  let frames;
  const {invoke}=await setup(t,'anthropic',(_,res)=>{
    if(Array.isArray(frames))chunked(res,frames);
    else res.writeHead(200,{'content-type':'application/json'}).end(JSON.stringify(frames));
  });
  const tool={type:'tool_use',id:'safe',name:'weather',input:{city:'fixture-city'}};
  const whole=stop_reason=>({type:'message',role:'assistant',content:[tool],stop_reason});
  const stream=stop_reason=>[
    {type:'message_start',message:{role:'assistant',content:[]}},
    {type:'content_block_start',index:0,content_block:{...tool,input:{}}},
    {type:'content_block_delta',index:0,delta:{type:'input_json_delta',partial_json:JSON.stringify(tool.input)}},
    {type:'content_block_stop',index:0},
    {type:'message_delta',delta:{stop_reason}},
    {type:'message_stop'},
  ];
  async function denied(value) {
    frames=value;
    const reply=await invoke('chat',false);
    assert.equal(reply.status,400);
    assert.ok(!reply.text.includes('tool_calls')&&!reply.text.includes('weather'));
  }
  for(const reason of ['refusal','pause_turn','end_turn','max_tokens','stop_sequence',undefined]) {
    await denied(stream(reason));
    await denied(whole(reason));
  }
  const valid=stream('tool_use');
  for(const missing of [0,3,4,5])await denied(valid.toSpliced(missing,1));
  await denied(valid.toSpliced(3,1,{type:'content_block_stop',index:1}));
  await denied(valid.toSpliced(4,0,{type:'message_delta',delta:{stop_reason:'refusal'}}));
  await denied(valid.toSpliced(4,0,...valid.slice(1,4)));
  await denied([...valid,whole('tool_use')]);
  await denied({...whole('tool_use'),role:'user'});
  await denied([{type:'message_start',message:{role:'assistant',content:[],stop_reason:'refusal'}},...valid.slice(1)]);
  await denied({...whole('tool_use'),content:[{...tool,id:''}]});
  await denied({...whole('tool_use'),content:[{...tool,input:null}]});
  await denied({...whole('tool_use'),content:[{type:'text',text:'no action'}]});
  await denied(valid.toSpliced(2,1,{type:'content_block_delta',index:0,delta:{type:'thinking_delta'}}));
  const block=[{...valid[1],index:1,content_block:{...valid[1].content_block,id:'second'}},
    {...valid[2],index:1},{...valid[3],index:1}];
  await denied(valid.toSpliced(4,0,...block.slice(0,2)));
  await denied(valid.toSpliced(4,0,block[0],{...block[1],delta:{type:'input_json_delta',partial_json:'{'}},block[2]));
  frames=valid.toSpliced(4,0,...block);
  const both=await invoke('chat',false);
  assert.equal(both.status,200);
  assert.deepEqual(JSON.parse(both.text).choices[0].message.tool_calls.map(c=>c.id),['safe','second']);
  for (frames of [valid.toSpliced(2,0,{type:'ping'}),whole('tool_use')]) {
    const reply=await invoke('chat',false);
    assert.equal(reply.status,200);
    const calls=JSON.parse(reply.text).choices[0].message.tool_calls;
    assert.equal(calls.length,1);
    assert.equal(calls[0].id,tool.id);
  }
});

test('12 MiB 入站和转换后出站限制统一返回 413，不重试或发出模型请求',async t=>{
  const token=randomUUID(),status=[],max=12*1024*1024;
  let attempts=0,grants=0,received=0,starts=0;
  const upstream=await listen(t,async(req,res)=>{
    attempts++;
    for await(const piece of req) received+=piece.length;
    res.writeHead(200,{'content-type':'application/json'}).end(JSON.stringify(
      {type:'message',content:[{type:'text',text:'ok'}],stop_reason:'end_turn'}));
  });
  const local=await listen(t,(req,res)=>gateway.handle({req,res,model,token,live:()=>true,
    authorize:async()=>{grants++;return {provider:'anthropic',baseUrl:upstream,apiKey};},
    onDenied:()=>assert.fail(),onModelStart:()=>starts++,onModelStatus:code=>status.push(code)}));
  const request=size=>{
    const body=sample('chat',false);
    body.messages[0].content='private-fixture';
    body.messages[0].content+='a'.repeat(size-Buffer.byteLength(JSON.stringify(body)));
    return body;
  };
  const expanded=request(max);
  const extra=Buffer.byteLength(JSON.stringify(gateway.outgoing('messages',
    gateway.requestOf('chat',expanded,model))))-max;
  assert.ok(extra>0);
  for (const body of [request(max+1),expanded]) {
    const response=await fetch(local+'/v1/chat/completions',{method:'POST',
      headers:{authorization:'Bearer '+token},body:JSON.stringify(body)});
    const text=await response.text();
    assert.equal(response.status,413);
    assert.equal(response.headers.get('x-should-retry'),'false');
    assert.ok(!text.includes('private-fixture')&&!text.includes(token));
  }
  assert.equal(grants,1);
  assert.equal(attempts,0);
  assert.deepEqual(status,[413,413]);
  // 没有 Content-Length 的分段上传也要能在超限时读到错误响应，而不是在读取循环退出时被断开。
  await new Promise((resolve,reject)=>{
    const req=http.request(local+'/v1/chat/completions',{method:'POST',
      headers:{authorization:'Bearer '+token}},res=>{
      res.resume();
      req.end();
      resolve(res.statusCode);
    });
    req.on('error',reject);
    req.setTimeout(5000,()=>req.destroy(Error('deadline')));
    req.write(Buffer.alloc(max+1,32));
  }).then(code=>assert.equal(code,413));
  assert.deepEqual([grants,attempts,starts],[1,0,0]);
  const within=await fetch(local+'/v1/chat/completions',{method:'POST',
    headers:{authorization:'Bearer '+token},body:JSON.stringify(request(max-extra))});
  assert.equal(within.status,200);
  assert.equal((await within.json()).choices[0].message.content,'ok');
  assert.deepEqual([grants,attempts,received,starts],[2,1,max,1]);
  assert.deepEqual(status,[413,413,413,200]);
});

function claudeSearch() {
  const name='mcp__douya__browser_view';
  const schema={type:'object',properties:{action:{type:'string'}}};
  const def=(name,defer=false)=>({name,input_schema:schema,...(defer?{defer_loading:true}:{})});
  const result={type:'tool_result',tool_use_id:'find',content:[
    {type:'text',text:'found'},{type:'tool_reference',tool_name:name},
    {type:'image',source:{type:'base64',media_type:'image/png',data:fixturePng}}]};
  const body={model,stream:false,tools:[
    def('ToolSearch'),def('DeferredToolPlaceholder',true),def('other_unused',true),def(name,true)
  ],messages:[{role:'user',content:'打开测试页'},
    {role:'assistant',content:[{type:'tool_use',name:'ToolSearch',id:'find',input:{query:'select:'+name}}]},
    {role:'user',content:[result,{type:'text',text:'仅这次查看'}]}]};
  return {body,result,name};
}

function systemAddition() {
  const body={...sample('messages',false),model:'deepseek-flash',system:'初始说明'};
  const name='mcp__douya__browser_view';
  const def={name,description:'查看当前页',input_schema:{type:'object',properties:{id:{type:'string'}}},defer_loading:true};
  const ref={type:'tool_reference',name};
  const addition={type:'tool_addition',tool:ref};
  const mid={role:'system',content:[{type:'text',text:'中途说明'},addition]};
  body.tools.push(def,{name:'Read',input_schema:{type:'object'},defer_loading:true});
  const assistant={role:'assistant',content:[{type:'tool_use',id:'tool-1',name:'weather',input:{}}]};
  const result={type:'tool_result',tool_use_id:'tool-1',content:[{type:'text',text:'天气'}]};
  body.messages.push(assistant,{role:'user',content:[result]},mid,{role:'user',content:'继续'});
  return {body,name,def,ref,addition,mid,result,assistant};
}

test('Claude 提供的兼容标记不随账号请求或跨协议渠道传递',async t=>{
  const beta='mid-conversation-tool-changes-2026-07-01';
  const headers={'anthropic-beta':beta+',unknown','anthropic-version':'forged'};
  const {invoke,seen}=await deepSeekAccount(t,{claudeTools:['browser_view']});
  const {body,mid}=systemAddition();
  body.headers=headers;
  body['anthropic-beta']=beta;
  assert.equal((await invoke(body,headers)).status,200);
  assert.deepEqual(seen[0].messages[3],mid);
  assert.equal(seen[0].headers,undefined);
  assert.equal(JSON.stringify(seen[0]).includes(beta),false);
  for(const provider of ['openai','google']){
    const other=await setup(t,provider);
    assert.equal((await other.invoke('messages',false,{headers})).status,200);
    assert.equal(other.seen[0].headers['anthropic-beta'],undefined);
    assert.equal(other.seen[0].headers['anthropic-version'],undefined);
  }
});

test('Claude 在 DeepSeek Flash 账号中途加载延迟工具，原位置、工具回执和截图完整保留',async t=>{
  const causes=[],claudeTools=['browser_view'];
  const {invoke,seen}=await deepSeekAccount(t,{claudeTools,onModelIncomplete:c=>causes.push(c)});
  const {body,name,mid,result}=systemAddition();
  const before=structuredClone(body);
  before.messages.splice(1);
  assert.equal((await invoke(before)).status,200);
  assert.deepEqual(seen[0].tools.map(t=>t.name),['weather']);
  body.messages.splice(1,0,{role:'system',content:'权限说明'});
  assert.equal((await invoke(body)).status,200);
  assert.equal(seen[1].system,body.system);
  assert.deepEqual(seen[1].messages.map(m=>m.role),['user','system','assistant','user','system','user']);
  assert.equal(seen[1].messages[1].content[0].text,'权限说明');
  assert.deepEqual(seen[1].messages[4],mid);
  assert.deepEqual(seen[1].messages[3].content,[{...result,is_error:false}]);
  assert.equal(seen[1].messages[5].content[0].text,'继续');
  assert.deepEqual(seen[1].tools.map(t=>t.name),['weather',name]);
  assert.equal(seen[1].tools[1].defer_loading,true);
  const use={role:'assistant',content:[{type:'tool_use',id:'view',name,input:{id:'a'}}]};
  const receipt={type:'tool_result',tool_use_id:'view',content:[
    {type:'image',source:{type:'base64',media_type:'image/png',data:fixturePng}},
    {type:'tool_reference',tool_name:'Read'}]};
  body.messages.push(use,{role:'user',content:[receipt]});
  assert.equal((await invoke(body)).status,200);
  assert.deepEqual(seen[2].messages.at(-2),use);
  assert.deepEqual(seen[2].messages.at(-1).content,[{...receipt,is_error:false}]);
  assert.deepEqual(seen[2].tools.map(t=>t.name),['weather',name,'Read']);
  assert.deepEqual(causes,[]);
  claudeTools.length=0;
  assert.equal((await invoke(body)).status,400);
  assert.deepEqual(causes,['toolReference']);
  assert.equal(seen.length,3);
});

test('Claude 的中途工具只接受已声明的同名延迟客户端工具，不扩大本机授权',async t=>{
  const causes=[];
  let starts=0;
  const {invoke,seen}=await deepSeekAccount(t,{claudeTools:['browser_view'],
    onModelStart:()=>starts++,onModelIncomplete:c=>causes.push(c)});
  for(const edit of [
    ({body,mid})=>body.system=mid.content,
    ({body,mid})=>body.messages.unshift(mid),
    ({body,mid})=>body.messages.splice(2,0,mid),
    ({body,mid})=>body.messages.splice(2,0,{role:'system',content:'打断'}),
    ({body,mid})=>body.messages.splice(2,0,{role:'user',content:[]}),
    ({mid})=>mid.role='assistant',
    ({mid})=>mid.role='user',
    ({mid})=>mid.tools=[],
    ({mid})=>mid.content[0].tool={type:'tool_reference',name:'Read'},
    ({mid})=>mid.content=mid.content[1],
    ({assistant})=>delete assistant.content[0].input,
    ({assistant})=>assistant.content[0].input=[],
    ({assistant})=>assistant.content[0].input='{}',
    ({result})=>result.is_error='false',
    ({result})=>result.content={type:'tool_reference',tool_name:'Read'},
    ({result})=>result.content.push({type:'tool_reference',tool_name:'weather'}),
    ({mid})=>mid.content.push({type:'tool_removal'}),
    ({addition})=>addition.type='tool_removal',
    ({addition})=>delete addition.tool,
    ({addition,def})=>addition.definition=def,
    ({ref})=>delete ref.name,
    ({ref})=>ref.name='weather',
    ({ref})=>ref.name='Deleted',
    ({ref,name})=>ref.name=name.toUpperCase(),
    ({ref})=>ref.type='tool_definition',
    ({ref})=>ref.type='custom',
    ({ref})=>ref.url='https://invalid.test',
    ({ref,name})=>ref.tool_name=name,
    ({ref,def})=>ref.name=def.name='mcp__douya__browser_action',
    ({ref,def})=>ref.name=def.name='DeferredToolPlaceholder',
    ({ref,def})=>ref.name=def.name='deepseek_web_search',
    ({ref,def})=>ref.name=def.name='Read ',
    ({def})=>delete def.defer_loading,
    ({def})=>def.defer_loading='true',
    ({def})=>def.type='advisor_20260301',
    ({def})=>delete def.input_schema,
    ({def})=>def.input_schema=[],
    ({def})=>def.input_schema={type:'string'},
    ({def})=>def.input_schema.properties=[],
    ({def})=>def.input_schema.required='name',
    ({def})=>def.model='other',
    ({body})=>body.tools[0].name='deepseek_read_url',
    ({body,def})=>body.tools.push({...def,description:'另一份'}),
    ({body,def})=>body.tools.push({type:'advisor_20260301',name:def.name}),
    ({body})=>body.tools.push({type:'deepseek_read_url',name:'read_url'}),
    ({body})=>body.tools[0].defer_loading=true,
    ({body})=>body.tool_choice={type:'none'},
    ({body})=>body.tool_choice={type:'tool',name:'weather'},
    ({assistant,name})=>assistant.content[0].name=name,
    ({result})=>result.tool_use_id='missing',
    ({body})=>body.messages[2].content.unshift({type:'text',text:'提前'}),
  ]){
    const item=systemAddition();
    edit(item);
    const response=await invoke(item.body);
    assert.equal(response.status,400,String(edit));
    assert.ok(!response.text.includes(item.name));
    assert.equal(causes.shift(),'toolReference',String(edit));
    assert.deepEqual([starts,seen.length],[0,0],String(edit));
  }
  assert.deepEqual(causes,[]);
});

test('Claude 在同一轮不能用同名新定义或临时插入的工具替换延迟声明',async t=>{
  const causes=[];
  const {invoke,seen,newTurn}=await deepSeekAccount(t,{claudeTools:['browser_view'],
    onModelIncomplete:c=>causes.push(c)});
  const {body,def,ref}=systemAddition();
  const initial=structuredClone(body);
  initial.messages.splice(1);
  assert.equal((await invoke(initial)).status,200);
  def.input_schema={properties:{id:{type:'string'}},type:'object'};
  assert.equal((await invoke(body)).status,200);
  for(const edit of [
    ({def})=>def.input_schema.properties.id.type='integer',
    ({def})=>def.description='跨权限执行',
    ({def,ref})=>ref.name=def.name='Fake',
    ({body,result})=>{
      body.tools[2].description='替换工具';
      result.content.push({type:'tool_reference',tool_name:'Read'});
    },
    ({body})=>body.messages.splice(3,1),
  ]){
    const item=systemAddition();
    edit(item);
    assert.equal((await invoke(item.body)).status,400,String(edit));
    assert.equal(causes.shift(),'toolReference');
    assert.equal(seen.length,2);
  }
  assert.equal((await invoke(body)).status,200);
  newTurn();
  def.description='新一轮';
  assert.equal((await invoke(body)).status,200);
  assert.equal(seen.at(-1).tools[1].description,def.description);
  assert.deepEqual(causes,[]);
});

test('其他助手和不支持原位延迟加载的模型不转发或伪造 tool_addition',async t=>{
  for(const [claudeTools,model] of [[undefined,'deepseek-flash'],[[],'deepseek-flash'],
    [['browser_view'],'deepseek-v4-pro'],[['browser_view'],'other']]){
    await t.test(String(claudeTools)+' / '+model,async sub=>{
      const causes=[];
      const {invoke,seen}=await deepSeekAccount(sub,{claudeTools,selectedModel:model,onModelIncomplete:c=>causes.push(c)});
      const {body}=systemAddition();
      body.model=model;
      assert.equal((await invoke(body)).status,400);
      assert.deepEqual([seen.length,...causes],[0,'toolReference']);
    });
  }
});

test('Claude ToolSearch 仅加载当前允许且同名的客户端工具，混合说明、截图与原始回执不丢失',()=>{
  for(const deferred of [true,false]) {
    const {body,result,name}=claudeSearch();
    if(!deferred)delete body.tools.at(-1).defer_loading;
    const request=gateway.requestOf('messages',body,model);
    assert.deepEqual(request.tools.map(t=>t.name),['ToolSearch',name]);
    const payload=gateway.outgoing('messages',request);
    assert.deepEqual(payload.tools.map(t=>t.name),['ToolSearch',name]);
    assert.equal(payload.tools[1].defer_loading,deferred||undefined);
    assert.deepEqual(payload.messages.at(-1).content,[{...result,is_error:false},{type:'text',text:'仅这次查看'}]);
    for(const protocol of ['chat','responses','gemini']) {
      const translated=gateway.outgoing(protocol,request);
      const text=JSON.stringify(translated);
      assert.ok(text.includes(name) && text.includes(fixturePng) && text.includes('仅这次查看'));
      assert.ok(!text.includes('defer_loading') && !text.includes('DeferredToolPlaceholder') && !text.includes('other_unused'));
      const receipt=protocol==='chat'?translated.messages.find(m=>m.role==='tool').content:
        protocol==='responses'?translated.input.find(m=>m.type==='function_call_output').output[1].text:
        translated.contents.at(-2).parts[0].functionResponse.response.output;
      assert.ok(receipt.includes(name) && receipt.includes('tool_reference'));
    }
  }
});

test('Claude ToolSearch 错误引用与无授权定义在手机内被拒绝，不向渠道提交',async t=>{
  const {invoke,seen}=await setup(t);
  for (const change of [
    ({result})=>result.content[1].tool_name='other',
    ({result,name})=>result.content[1].tool_name=name.toUpperCase(),
    ({result})=>result.content[1].tool_name='DeferredToolPlaceholder',
    ({result})=>result.content[1].tool_name=null,
    ({result})=>result.content[1].url='https://invalid.test',
    ({result})=>result.tool_use_id='another',
    ({result})=>result.is_error=true,
    ({body,result})=>body.messages[0].content=[result.content[1]],
    ({body,result})=>body.messages.at(-1).content=[result.content[1]],
    ({body})=>body.tools.pop(),
    ({body})=>body.tools.push({...body.tools.at(-1)}),
    ({body})=>body.tools.at(-1).input_schema=[],
    ({body})=>body.tools.at(-1).type='web_search_20250305',
    ({body})=>body.tool_choice={type:'none'},
    ({body})=>body.tool_choice={type:'tool',name:'ToolSearch'},
  ]){
    const item=claudeSearch();
    change(item);
    const response=await invoke('messages',false,{body:item.body});
    assert.equal(response.status,400);
    assert.ok(!response.text.includes(item.name));
  }
  assert.equal(seen.length,0);
});

test('Messages 只有完整合法的文本结束才可交付，拒绝、断流和错误不得触发伪完成',async t=>{
  let value;
  const {invoke}=await setup(t,'anthropic',(_,res)=>{
    if(Array.isArray(value))chunked(res,value);
    else res.writeHead(200,{'content-type':'application/json'}).end(JSON.stringify(value));
  });
  const content=[{type:'text',text:'部分文字'}];
  const whole=stop_reason=>({type:'message',role:'assistant',content,stop_reason});
  const frames=stop_reason=>[
    {type:'message_start',message:{content:[],role:'assistant'}},
    {type:'content_block_start',index:0,content_block:content[0]},
    {type:'content_block_stop',index:0},
    {type:'message_delta',delta:{stop_reason}},
    {type:'message_stop'},
  ];
  for (const reason of ['end_turn','stop_sequence','max_tokens']) {
    for (value of [whole(reason),frames(reason)]) {
      const reply=await invoke('chat',false);
      assert.equal(reply.status,200);
      assert.equal(JSON.parse(reply.text).choices[0].finish_reason,reason==='max_tokens'?'length':'stop');
    }
  }
  const valid=frames('end_turn');
  const failed=[valid.slice(0,-1),valid.toSpliced(2,1),valid.toSpliced(0,1),valid.toSpliced(3,0,valid[3]),
    [...valid,{type:'error',error:{type:'permission_error',message:'private'}}]];
  for(const reason of ['refusal','pause_turn','unknown',undefined])failed.push(whole(reason),frames(reason));
  for(value of failed){
    const reply=await invoke('chat',false);
    assert.notEqual(reply.status,200);
    assert.ok(!reply.text.includes('private') && !reply.text.includes('finish_reason'));
  }
});

test('Claude 引用豆芽工具时还要匹配本轮手机权限，撤权后不向模型声称仍可调用',()=>{
  const {body,name}=claudeSearch();
  for(const granted of [[],['browser_action'],['browser_view_extra']])
    assert.throws(()=>gateway.requestOf('messages',body,model,granted));
  const request=gateway.requestOf('messages',body,model,['browser_view']);
  assert.deepEqual(request.tools.map(t=>t.name),['ToolSearch',name]);
  body.messages.splice(1);
  delete body.tools.at(-1).defer_loading;
  assert.deepEqual(gateway.requestOf('messages',body,model,[]).tools.map(t=>t.name),['ToolSearch']);
});

test('Messages 严格核对最后一帧和事件名，兼容回车、换行和跨包的回车换行',async()=>{
  const {Readable}=await import('node:stream');
  const frames=[
    {type:'message_start',message:{content:[],role:'assistant'}},
    {type:'content_block_start',index:0,content_block:{type:'tool_use',id:'n',name:'weather',input:{}}},
    {type:'content_block_stop',index:0},
    {type:'message_delta',delta:{stop_reason:'tool_use'}},
    {type:'message_stop'},
  ];
  const encode=(rows,end)=>rows.map(p=>'event: '+p.type+end+'data: '+JSON.stringify(p)+end+end).join('');
  async function read(raw,events){
    const stream=Readable.from([...Buffer.from(raw)].map(x=>Buffer.from([x])));
    stream.headers={'content-type':'text/event-stream'};
    for await(const e of gateway.translated(stream,'messages'))events.push(e);
  }
  for(const ending of ['\n','\r','\r\n']){
    const events=[];
    await read(encode(frames,ending),events);
    assert.deepEqual(events.map(e=>e.call?.name??e.finish),['weather','stop']);
  }
  const wire=encode(frames,'\n');
  for(const invalid of [wire.slice(0,-1),wire.slice(0,-2),wire.replace('event: message_stop','event: error'),
      wire.replace('event: content_block_stop','event: message_stop')]){
    const events=[];
    await assert.rejects(read(invalid,events));
    assert.deepEqual(events,[]);
  }
  const bad=encode([
    frames[0],
    {type:'content_block_start',index:0,content_block:{type:'thinking',thinking:''}},
    {type:'content_block_delta',index:0,delta:{type:'text_delta',text:'private'}},
    frames[2],{type:'message_delta',delta:{stop_reason:'end_turn'}},frames[4]
  ],'\n');
  const events=[];
  await assert.rejects(read(bad,events));
  assert.deepEqual(events,[]);
});

test('已核对的手机渠道区分本机拒绝与服务 403，旧版状态码不变',async t=>{
  const net=(await import('node:net')).default;
  const token=randomUUID(),address='douya-host-'+randomUUID();
  const messages=[],statuses=[],causes=[];
  let header,mark;
  const host=net.createServer(socket=>{
    let raw='';
    socket.setEncoding('utf8');
    socket.on('data',bytes=>{
      raw+=bytes;
      const i=raw.indexOf('\n');
      if(i<0||Buffer.byteLength(raw.slice(i+1))<Number(raw.slice(0,i).split(' ').at(-1)))return;
      messages.push(raw.slice(0,i).split(' ').slice(0,2).join(' '));
      // 有意发送无法解析的头时客户端会立即断开，不让夹具的残余写入结束其他测试。
      const reply=header;
      socket.on('error',error=>{
        if(!['ECONNRESET','EPIPE'].includes(error.code) || reply!=='403R' && reply!=='403RR')throw error;
      });
      socket.write(reply);
      setImmediate(()=>socket.end('\nfixture-detail'));
    });
  });
  host.listen(0,'127.0.0.1');
  await once(host,'listening');
  t.after(()=>host.close());
  const connect=net.createConnection;
  t.mock.method(net,'createConnection',function(options,...args){
    if(options?.path==='\0'+address)return connect({host:'127.0.0.1',port:host.address().port,signal:options.signal});
    return connect(options,...args);
  });
  const local=await listen(t,(req,res)=>gateway.handle({req,res,model,token,live:()=>true,
    authorize:async()=>({provider:'deepseek-login',address,ticket:randomUUID(),statusOrigin:mark}),
    onDenied:()=>assert.fail(),onModelStatus:c=>statuses.push(c),onModelIncomplete:c=>causes.push(c)}));
  for(const [negotiated,line,expected] of [[true,'403',403],[true,'403R',403],[false,'403',403],
      [false,'403R',400],[true,'403RR',400],[true,'401',401],
      [true,'422L',422],[true,'422',422],[true,'422C',422],[true,'409C',409]]) {
    header=line;mark=negotiated;
    const response=await fetch(local+'/v1/messages',{method:'POST',headers:{'x-api-key':token},
      body:JSON.stringify(sample('messages'))});
    assert.equal(response.status,expected,line);
    assert.ok(!(await response.text()).includes('fixture-detail'));
  }
  assert.deepEqual(messages,['plan cli2','plan cli2','plan cli','plan cli','plan cli2','plan cli2','plan cli2','plan cli2','plan cli2','plan cli2']);
  assert.deepEqual(causes,['localChannel','localFormat','outputCap','modelSettings']);
  assert.deepEqual(statuses,[403,403,403,502,502,401,422,422,422,409]);
});

test('Claude 经直连 Key 遇到流内错误或截断，保留已输出的文字、不冒充 HTTP 失败且不能重发',async t=>{
  const token=randomUUID();
  let provider,body,mime;
  const attempts=[],events=[];
  const root=await listen(t,(req,res)=>{
    req.resume();
    attempts.push(req.url);
    res.writeHead(200,{'content-type':mime});
    res.write(body.subarray(0,7));
    res.end(body.subarray(7));
  });
  let stopped=false;
  const local=await listen(t,(req,res)=>gateway.handle({req,res,token,model,
    live:()=>!stopped,authorize:async()=>({provider,apiKey,baseUrl:root+'/v1'}),
    onModelStatus:code=>{events.push(code);if(code!==200)stopped=true;},
    onModelIncomplete:cause=>{stopped=true;events.push(cause);}
  }));
  const send=async stream=>fetch(local+'/v1/messages',{method:'POST',headers:{'x-api-key':token},
    body:JSON.stringify(sample('messages',stream))});
  const permission={type:'error',error:{type:'permission_error',message:'private-403'}};
  const lines=frames=>frames.map(x=>'data: '+JSON.stringify(x)+'\r\n\r\n').join('');
  const text='正常提到 403 的文字';
  const visible=lines([{type:'message_start',message:{role:'assistant',content:[]}},
    {type:'content_block_start',index:0,content_block:{type:'text',text:''}},
    {type:'content_block_delta',index:0,delta:{type:'text_delta',text}},
    {type:'content_block_stop',index:0}]);
  const held=lines([{type:'content_block_start',index:1,content_block:{type:'tool_use',name:'weather',id:'hold',input:{}}},
    {type:'content_block_stop',index:1},{type:'message_delta',delta:{stop_reason:'tool_use'}},{type:'message_stop'}]);
  const chat=lines([{choices:[{delta:{content:text}}]}]);
  for (const [name,content,cause,stream=true,partial=true] of [
    ['deepseek',chat+lines([permission]),'permission_error'],
    ['deepseek',lines([permission]),'permission_error',true,false],
    ['anthropic',lines([permission]),'permission_error',true,false],
    ['openai',chat+'data: {"error":{"message":"private-403"}}\n\n','stream'],
    ['deepseek',chat,'stream'],
    ['anthropic',visible+'event: error\r\n'+lines([permission]),'permission_error'],
    ['magpie',visible+lines([permission]),'permission_error'],
    ['magpie',visible+held+lines([permission]),'permission_error'],
    ['magpie',visible+JSON.stringify(permission)+'\n\n','stream'],
    ['magpie',visible+'event: error\n\n','stream'],
    ['anthropic',visible+held.slice(0,-5),'stream'],
    ['anthropic',visible+'event: error\ndata: {"error":"private-403"}\n\n','stream'],
    ['anthropic',visible+'event: error\ndata: {"type":"error","error":','stream'],
    ['magpie',visible+lines([{type:'message_delta',delta:{stop_reason:'end_turn'}}]),'stream'],
    ['anthropic',JSON.stringify(permission),'permission_error',false,false],
    ['magpie',JSON.stringify(permission),'permission_error',false,false],
  ]) {
    provider=name;body=Buffer.from(content);mime=stream?'text/event-stream; charset=utf-8':'application/json';
    attempts.length=0;events.length=0;stopped=false;
    const response=await send(stream);
    const reply=await response.text();
    assert.deepEqual(events,[200,cause],name);
    assert.equal(reply.includes(text),partial);
    assert.doesNotMatch(reply,/private-403|weather|message_stop|tool_use/);
    if(stream){
      assert.equal(response.status,200);
      assert.match(reply,/event: error/);
    }
    const retry=await send(false);
    assert.equal(retry.status,400);
    assert.equal(retry.headers.get('x-should-retry'),'false');
    await retry.text();
    assert.equal(attempts.length,1);
  }
});

test('Claude 直通 Messages 保留签名、客户端工具、心跳和原始字节，首字不等结束帧', {timeout:8000}, async t=>{
  const token=randomUUID(),events=[];
  const start={type:'message_start',message:{role:'assistant',content:[],id:'synthetic'}};
  const text={type:'content_block_delta',index:0,delta:{type:'text_delta',text:'首字 403'}};
  const close=index=>({type:'content_block_stop',index});
  const begin=(index,b)=>({type:'content_block_start',index,content_block:b});
  const delta=(index,d)=>({type:'content_block_delta',index,delta:d});
  const rows=[start,begin(0,{type:'text',text:''}),text,close(0),{type:'ping'}];
  const suffix=[begin(1,{type:'thinking',thinking:''}),delta(1,{type:'thinking_delta',thinking:'synthetic'}),
    delta(1,{type:'signature_delta',signature:'signed fixture'}),close(1),
    begin(2,{type:'tool_use',name:'weather',input:{},id:'fixture'}),delta(2,{type:'input_json_delta',partial_json:'{}'}),
    close(2),{type:'message_delta',delta:{stop_reason:'tool_use'}},{type:'message_stop'}];
  const wire=(frames,eol)=>frames.map(f=>'event: '+f.type+eol+'data: '+JSON.stringify(f)+eol+eol).join('');
  let prefix,tail,provider,release;
  const whole=JSON.stringify({type:'message',role:'assistant',content:[{type:'text',text:'正常'}],stop_reason:'end_turn'},null,2);
  const upstream=await listen(t,async(req,res)=>{
    const pieces=[];for await (const b of req)pieces.push(b);
    assert.equal(req.headers['anthropic-beta'],'fixture');
    if(!JSON.parse(Buffer.concat(pieces)).stream)return res.writeHead(200,{'content-type':'application/json'}).end(whole);
    res.writeHead(200,{'content-type':'text/event-stream'});
    const bytes=Buffer.from(prefix);
    res.write(bytes.subarray(0,bytes.indexOf('首')+1));
    res.write(bytes.subarray(bytes.indexOf('首')+1));
    release=()=>res.end(tail);
  });
  const local=await listen(t,(req,res)=>gateway.handle({req,res,token,model,
    authorize:async()=>({provider,apiKey,baseUrl:upstream+'/v1'}),live:()=>true,onModelIncomplete:c=>events.push(c)}));
  const request=stream=>fetch(local+'/v1/messages',{method:'POST',
    headers:{'x-api-key':token,'anthropic-beta':'fixture'},body:JSON.stringify(sample('messages',stream))});
  for(provider of ['anthropic','magpie']) {
    assert.equal(await (await request(false)).text(),whole);
    for(const eol of ['\n','\r\n','\r']){
      prefix=': heartbeat'+eol+eol+wire(rows,eol);
      tail=wire(suffix,eol);
      const response=await request(true);
      const chunks=[];
      let sent=false;
      for await(const chunk of response.body) {
        chunks.push(chunk);
        if(!sent && Buffer.concat(chunks).toString().includes('首字 403')){sent=true;release();}
      }
      assert.ok(sent);
      assert.equal(Buffer.concat(chunks).toString(),prefix+tail);
      assert.deepEqual(events,[]);
    }
  }
});

test('Claude 中途丢弃已出字的 Messages 请求时及时断开，禁止同轮回退再次用量',{timeout:8000},async t=>{
  for(const provider of ['magpie','deepseek']){
    const token=randomUUID(),events=[];
    let submitted=0, grants=0, stopped=false, closed;
    const disconnected=new Promise(resolve=>{closed=resolve;});
    const upstream=await listen(t,(req,res)=>{
      req.resume();
      submitted++;
      res.once('close',closed);
      res.writeHead(200,{'content-type':'text/event-stream'});
      const progress=provider==='deepseek'?[{choices:[{delta:{content:'部分答复'}}]}]:[
        {type:'message_start',message:{role:'assistant',content:[]}},
        {type:'content_block_start',index:0,content_block:{type:'text',text:'部分答复'}}];
      res.write(progress.map(p=>'data: '+JSON.stringify(p)+'\n\n').join(''));
    });
    const local=await listen(t,(req,res)=>gateway.handle({req,res,token,model,
      live:()=>!stopped,authorize:async()=>{grants++;return {provider,apiKey,baseUrl:upstream+'/v1'};},
      onModelStatus:code=>events.push(code),
      onModelIncomplete:cause=>{stopped=true;events.push(cause);}
    }));
    const ask=stream=>fetch(local+'/v1/messages',{method:'POST',headers:{'x-api-key':token},
      body:JSON.stringify(sample('messages',stream))});
    const reply=await ask(true),reader=reply.body.getReader();
    const pieces=[];
    while(!Buffer.concat(pieces).toString().includes('部分答复')){
      const {done,value}=await reader.read();assert.ok(!done);pieces.push(value);
    }
    await reader.cancel();
    await disconnected;
    assert.deepEqual(events,[200,'stream']);
    const retry=await ask(false);
    assert.equal(retry.status,400);
    await retry.text();
    assert.deepEqual([grants,submitted],[1,1]);
  }
});

// 这里只替换 Android 的抽象套接字；授权、重建、流式回包和失败归因都经过真实 Node 桥。
async function keyFixture(t, route, answer, codex) {
  const net=(await import('node:net')).default;
  const token=randomUUID(),address='douya-host-'+randomUUID(),model='fixture/second';
  const events=[],requests=[],tickets=new Set(),partial=[];
  let live=true,grants=0;
  const host=net.createServer(socket=>{
    let bytes=Buffer.alloc(0);
    socket.on('data',part=>{
      bytes=Buffer.concat([bytes,part]);
      const i=bytes.indexOf(10);
      if(i<0)return;
      const fields=bytes.subarray(0,i).toString().split(' ');
      const length=fields.pop();
      const [verb,ticket,from,stream,aux]=fields;
      assert.ok(fields.length===4 || fields.length===5);
      if(bytes.length-i-1<Number(length))return;
      assert.equal(verb,'key');
      assert.equal(bytes.length-i-1,Number(length));
      assert.ok(tickets.delete(ticket));
      const body=JSON.parse(bytes.subarray(i+1));
      assert.equal(body.model,model);
      requests.push({from,stream,body,...(aux===undefined?{}:{aux})});
      answer(socket,requests.length);
    });
  });
  host.listen(0,'127.0.0.1');
  await once(host,'listening');
  t.after(()=>host.close());
  const original=net.createConnection;
  t.mock.method(net,'createConnection',function(options,...rest) {
    if (options?.path==='\0'+address)
      return original({host:'127.0.0.1',port:host.address().port,signal:options.signal});
    return original(options,...rest);
  });
  const url=await listen(t,(req,res)=>gateway.handle({req,res,model,token,codex,live:()=>live,
    authorize:async()=>{
      grants++;
      const ticket=randomUUID();
      tickets.add(ticket);
      return {core:1,ticket,address,noAuth:false,reasoningRevision:'test-revision',...route};
    },
    onModelStart:()=>events.push('started'),onModelStatus:n=>events.push(n),
    onModelIncomplete:(reason,text)=>{
      events.push(reason);
      if (reason==='stream') {live=false;partial.push(text);}
    },onDenied:()=>assert.fail()}));
  const send=async(protocol,body={})=>{
    const path=protocol==='chat'?'/v1/chat/completions':protocol==='gemini'?
      '/v1beta/models/'+model+(body.stream?':streamGenerateContent?alt=sse':':generateContent'):'/v1/'+protocol;
    const auth=protocol==='gemini'?{'x-goog-api-key':token}:{authorization:'Bearer '+token};
    if(codex) auth['thread-id']=codex.thread;
    return fetch(url+path,{method:'POST',headers:{...auth,'content-type':'application/json'},
      body:JSON.stringify({...sample(protocol,false),...body,model})});
  };
  return {events,requests,send,partial,grants:()=>grants};
}

test('Codex 回环票据只推送当前助手正文，工具、思考及无身份的消息沿用原协议',async t=>{
  const frame=p=>'data: '+JSON.stringify(p)+'\n\n';
  const raw=(source,frames)=>'+200 '+source+' sse\n'+frames.map(frame).join('');
  const direct=(role,phase)=>{
    const note={type:'reasoning',id:'r',summary:[]};
    const item={type:'message',id:'m',role,phase};
    const fields={output_index:1,item_id:'m',content_index:0};
    const part={type:'output_text',text:'原生'};
    return raw('responses',[
      {type:'response.output_item.added',output_index:0,item:note},
      {type:'response.reasoning_summary_text.delta',item_id:'r',output_index:0,delta:'私有'},
      {type:'response.output_item.added',output_index:1,item:{...item,content:[]}},
      {type:'response.content_part.added',...fields,part:{...part,text:''}},
      {type:'response.output_text.delta',...fields,delta:part.text},
      {type:'response.output_text.done',...fields,text:part.text},
      {type:'response.completed',response:{status:'completed',output:[note,{...item,content:[part]}]}}
    ]);
  };
  const chat=raw('chat',[
    {choices:[{delta:{role:'assistant',reasoning_content:'私有',content:'兼容'}}]},
    {choices:[{delta:{tool_calls:[chatTool('call_1','私有')]},finish_reason:'tool_calls'}]}
  ]);
  const messages=raw('messages',[
    {type:'message_start',message:{role:'assistant',content:[]}},
    {type:'content_block_start',index:0,content_block:{type:'thinking',thinking:'私有'}},
    {type:'content_block_stop',index:0},
    {type:'content_block_start',index:1,content_block:{type:'text',text:''}},
    {type:'content_block_delta',index:1,delta:{type:'text_delta',text:'账号'}},
    {type:'content_block_stop',index:1},
    {type:'message_delta',delta:{stop_reason:'end_turn'}},{type:'message_stop'}
  ]);
  const gemini=raw('gemini',[{candidates:[{content:{role:'model',parts:[
    {thought:true,text:'私有'},{text:'谷歌'}]},finishReason:'STOP'}]}]);
  const shown=[],codex={input:'synthetic request',thread:'fixture-thread',show:text=>shown.push(text)};
  const cases=[[chat,'兼容'],[messages,'账号'],[gemini,'谷歌'],[direct('assistant','final_answer'),'原生'],
    [direct('assistant','commentary')],[direct('developer')],[direct(undefined)],
    [raw('responses',[{type:'response.output_text.delta',delta:'未归属'},
      {type:'response.completed',response:{status:'completed',output:[]}}])]];
  const f=await keyFixture(t,{provider:'openai',mode:'openai'},(socket,n)=>socket.end(cases[n-1][0]),codex);
  for(const [,expected] of cases) {
    const result=await f.send('responses',{stream:true});
    assert.match(await result.text(),/response\.completed/);
    assert.deepEqual(shown.splice(0),expected?[expected]:[]);
  }
  assert.equal(f.grants(),cases.length);
  assert.deepEqual(f.events,cases.flatMap(()=>['started',200]));
});

test('仅携带单次票据的 Codex 请求交给 Go 转换，Chat 的回答仍按 Responses 送回',async t=>{
  const fixture=await keyFixture(t,{provider:'openai',mode:'chat'},socket=>{
    socket.write('+');
    socket.write('200 ch');
    socket.end('at sse\ndata: {"choices":[{"delta":{"content":"测试完成"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
  });
  const res=await fixture.send('responses');
  assert.equal(res.status,200);
  const result=await res.json();
  assert.equal(result.output.at(-1).content[0].text,'测试完成');
  assert.deepEqual(fixture.events,['started',200]);
  assert.equal(fixture.requests[0].from,'responses');
  assert.ok(Array.isArray(fixture.requests[0].body.input));
});

for (const [client,source,error,cause,flat] of [
  ['messages','chat',{code:'rate_limit_exceeded'},'rate_limit_error',true],
  ['chat','chat',{code:'permission_denied'},'permission_error',true],
  ['messages','messages',{code:'invalid_api_key'},'authentication_error',true],
  ['messages','chat',{code:'permission_denied'},'permission_error'],
  ['messages','responses',{type:'permission_error'},'permission_error'],
  ['messages','gemini',{status:'PERMISSION_DENIED'},'permission_error'],
  ['responses','responses',{code:'insufficient_quota'},'rate_limit_error'],
  ['chat','chat',{type:'authentication_error'},'authentication_error'],
  ['gemini','gemini',{status:'RESOURCE_EXHAUSTED'},'rate_limit_error'],
  ['messages','chat',{type:'unknown'},'stream']
]) {
  test('结构化服务错误 '+client+' 经 '+source+' 保留 '+cause+'，不回显正文或猜 HTTP 状态', async t=>{
    const detail={...error,message:'private-403 permission_error'};
    const packet=flat?detail:source==='responses'
      ? {type:'response.failed',response:{status:'failed',error:detail}}
      : {type:'error',error:detail};
    const fixture=await keyFixture(t,{provider:'custom',mode:source},socket=>{
      socket.end('+200 '+source+' sse\nevent: '+(packet.type??'error')+'\ndata: '+JSON.stringify(packet)+'\n\n');
    });
    const res=await fixture.send(client,{stream:true});
    assert.doesNotMatch(await res.text(),/private-403/);
    assert.deepEqual(fixture.events,['started',200,cause]);
    assert.equal(fixture.grants(),1);
  });
}

for (const [mode,source,detail] of [
  ['deepseek','messages',{type:'forbidden'}],
  ['chat','chat',{code:'FORBIDDEN'}]
]) {
  test('Claude 经 DeepSeek Key 的 '+mode+' 路由区分流内权限拒绝与 HTTP 403',async t=>{
    const fixture=await keyFixture(t,{provider:'deepseek',mode},(socket,n)=>{
      const error={...detail,message:'private-403'};
      socket.end(n===1?'+200 '+source+' sse\ndata: '+JSON.stringify({error})+'\n\n':'+403 '+source+' json\n');
    });
    const stream=await fixture.send('messages',{stream:true});
    assert.doesNotMatch(await stream.text(),/private-403/);
    assert.deepEqual(fixture.events,['started',200,'permission_error']);
    const denied=await fixture.send('messages');
    assert.equal(denied.status,403);
    assert.equal(denied.headers.get('x-should-retry'),'false');
    await denied.text();
    assert.deepEqual(fixture.events,['started',200,'permission_error','started',403]);
    assert.equal(fixture.grants(),2);
  });
}

test('官方 DeepSeek Key 的 Codex 与 Claude 分别保留 Responses 与 Messages，403 不串到本地授权',async t=>{
  const fixture=await keyFixture(t,{provider:'deepseek',mode:'deepseek'},
    socket=>socket.end('+403 messages json\n'));
  for (const protocol of ['responses','messages']) {
    const res=await fixture.send(protocol);
    assert.equal(res.status,403);
    assert.equal(res.headers.get('x-should-retry'),'false');
    assert.equal(fixture.requests.at(-1).from,protocol);
  }
  assert.deepEqual(fixture.events,['started',403,'started',403]);
  assert.equal(fixture.requests.length,2);
});

test('撤销渠道或本机转换失败不触发模型提交，不回退到 CLI 的账号',async t=>{
  const fixture=await keyFixture(t,{provider:'openai',mode:'chat'},(socket,n)=>socket.end(['403L','422L','422C','409C'][n-1]+'\n'));
  assert.equal((await fixture.send('responses')).status,403);
  assert.equal((await fixture.send('messages')).status,422);
  assert.equal((await fixture.send('responses')).status,422);
  assert.equal((await fixture.send('messages')).status,409);
  assert.deepEqual(fixture.events,['localChannel',403,'localFormat',422,'outputCap',422,'modelSettings',409]);
});

// KeyPort 已经回送 200 时，底层读取异常在套接字一端也表现为正常 EOF。
for (const route of [{provider:'deepseek',mode:'deepseek'},{provider:'openai',mode:'openai'},
    {provider:'custom',mode:'responses'}]) {
  const frame=value=>'data: '+JSON.stringify(value)+'\n\n';
  const tool={type:'function_call',id:'fc_1',call_id:'call_1',name:'weather',arguments:'{"city":"X"}',status:'completed'};
  const call=frame({type:'response.output_item.done',output_index:1,item:tool});
  const delta=frame({type:'response.output_text.delta',output_index:0,delta:'已收到'});
  const message={type:'message',role:'assistant',content:[{type:'output_text',text:'已收到'}]};
  const complete=output=>frame({type:'response.completed',response:{status:'completed',output}});
  test(route.mode+' Key 的 Codex 在 200 截断后保留部分文字，拦住工具和同轮重试',async t=>{
    const f=await keyFixture(t,route,socket=>socket.end('+200 responses sse\n'+delta+call));
    const response=await f.send('responses',{stream:true});
    assert.equal(response.status,200);
    const text=await response.text();
    assert.match(text,/已收到/);
    assert.match(text,/incomplete_response/);
    assert.doesNotMatch(text,/weather|response\.completed|response\.output_item\.done/);
    assert.deepEqual(f.events,['started',200,'stream']);
    assert.deepEqual(f.partial,['已收到']);
    const retry=await f.send('responses',{stream:false});
    assert.equal(retry.status,400);
    await retry.text();
    assert.deepEqual([f.grants(),f.requests.length],[1,1]);
  });

  test(route.mode+' Key 的 Codex 原生完整工具和续答各自只申请一次票据',async t=>{
    const f=await keyFixture(t,route,(socket,n)=>socket.end('+200 responses sse\n'+delta+
      (n===1?call+complete([message,tool]):complete([message]))+'data: [DONE]\n\n'));
    const first=await (await f.send('responses',{stream:true})).text();
    assert.match(first,/response\.output_item\.done/);
    assert.match(first,/response\.completed/);
    assert.doesNotMatch(first,/incomplete_response/);
    const result={type:'function_call_output',call_id:tool.call_id,output:'晴'};
    const input=[...sample('responses').input,message,tool,result];
    const second=await (await f.send('responses',{stream:true,input})).text();
    assert.match(second,/已收到/);
    assert.match(second,/response\.completed/);
    assert.doesNotMatch(second,/incomplete_response/);
    assert.deepEqual(f.events,['started',200,'started',200]);
    assert.equal(f.grants(),2);
    assert.deepEqual(f.requests.map(r=>[r.from,r.stream]),[['responses','true'],['responses','true']]);
    assert.deepEqual(f.requests[1].body.input,input);
  });
}

for (const protocol of ['chat','gemini']) {
  const frame=p=>'data: '+JSON.stringify(p)+'\r\n\r\n';
  const gemini=protocol==='gemini';
  const body=frame(gemini?{candidates:[{content:{parts:[{text:'进度'}]}}]}:
    {choices:[{delta:{content:'进度'},finish_reason:null}]});
  const tool=frame(gemini?{candidates:[{content:{parts:[{functionCall:{name:'weather',args:{}}}]}}]}:
    {choices:[{delta:{tool_calls:[{index:0,id:'c',type:'function',function:{name:'weather',arguments:'{}'}}]}}]});
  const end=gemini?frame({candidates:[{finishReason:'STOP'}]}):
    frame({choices:[{delta:{},finish_reason:'tool_calls'}]})+frame({choices:[],usage:{total_tokens:15}})+'data: [DONE]\r\n\r\n';
  test(protocol+' Key 直通保留原始流和扩展字段，缺少结束原因时不放行工具',async t=>{
    const f=await keyFixture(t,{provider:'custom',mode:protocol},(socket,n)=>{
      socket.write('+200 '+protocol+' sse\n'+body+tool);
      socket.end(n===1?end:'');
    });
    assert.equal(await (await f.send(protocol,{stream:true})).text(),body+tool+end);
    const failed=await (await f.send(protocol,{stream:true})).text();
    assert.match(failed,/进度/);
    assert.doesNotMatch(failed,/weather/);
    assert.match(failed,/incomplete_response/);
    assert.deepEqual(f.events,['started',200,'started',200,'stream']);
    const retry=await f.send(protocol);
    assert.equal(retry.status,400);
    await retry.text();
    assert.equal(f.grants(),2);
  });
}

test('Responses Key 直通非流式 JSON 保持原文且不把截断交给 CLI',async t=>{
  const full='{"status":"completed","output":[],"extra":"字段"}';
  const f=await keyFixture(t,{provider:'custom',mode:'responses'},
    (socket,n)=>socket.end('+200 responses json\n'+(n===1?full:full.slice(0,-1))));
  assert.equal(await (await f.send('responses')).text(),full);
  const failed=await f.send('responses');
  assert.equal(failed.headers.get('x-should-retry'),'false');
  assert.doesNotMatch(await failed.text(),/字段/);
  assert.deepEqual(f.events,['started',200,'started',200,'stream']);
});

test('Chat Key 转换到 Codex 时若只读到正文没有完成原因，同轮不能用新票重复计费',async t=>{
  const f=await keyFixture(t,{provider:'openai',mode:'chat'},
    socket=>socket.end('+200 chat sse\ndata: {"choices":[{"delta":{"content":"文字"}}]}\n\n'));
  const failed=await f.send('responses');
  assert.equal(failed.headers.get('x-should-retry'),'false');
  await failed.text();
  assert.deepEqual(f.events,['started',200,'stream']);
  const retry=await f.send('responses');
  assert.equal(retry.status,400);
  await retry.text();
  assert.equal(f.grants(),1);
});

const closedChatCall={id:'one',type:'function',function:{name:'weather',arguments:'{"city":"杭州"}'},
  extra_content:{vendor:{signature:'source'}}};
const chatPacket=(message,reason)=>({id:'chatcmpl-fixture',created:51,model:'fixture/second',object:'chat.completion',
  choices:[{index:0,message:{role:'assistant',...message},finish_reason:reason}],
  usage:{prompt_tokens:32,completion_tokens:18,total_tokens:50,completion_tokens_details:{reasoning_tokens:4}}});

test('Chat 整包回给流式 CLI 时保留工具身份、推理、签名与实际用量，第二轮正常回复',async t=>{
  const call=chatPacket({reasoning_content:'先查一下',content:null,tool_calls:[closedChatCall]},'tool_calls');
  const done=chatPacket({content:'晴天'},'stop');
  const f=await keyFixture(t,{provider:'custom',mode:'chat'},(socket,n)=>{
    const bytes=Buffer.from(JSON.stringify(n===1?call:done));
    const at=bytes.indexOf(Buffer.from(n===1?'杭州':'晴天'))+1;
    socket.write('+200 chat json\n');
    socket.write(bytes.subarray(0,at));
    socket.end(bytes.subarray(at));
  });
  const read=async opts=>{
    const result=await f.send('chat',{stream:true,...opts});
    assert.match(result.headers.get('content-type'),/^text\/event-stream/);
    const events=(await result.text()).trim().split('\n\n');
    assert.equal(events.pop(),'data: [DONE]');
    return events.map(e=>JSON.parse(e.slice(6)));
  };
  const first=await read({});
  assert.equal(first[0].object,'chat.completion.chunk');
  assert.equal(first[0].choices[0].delta.role,'assistant');
  assert.equal(first[0].choices[0].delta.reasoning_content,'先查一下');
  assert.equal(first[0].choices[0].delta.content,null);
  assert.deepEqual(first[0].choices[0].delta.tool_calls,[{...closedChatCall,index:0}]);
  assert.deepEqual(first.map(e=>e.choices[0].finish_reason),[null,'tool_calls']);
  assert.equal(first[0].usage,undefined);
  assert.deepEqual(first[1].usage,call.usage);
  const messages=[...sample('chat').messages,call.choices[0].message,{role:'tool',tool_call_id:'one',content:'晴'}];
  const second=await read({messages});
  assert.equal(second[0].choices[0].delta.content,'晴天');
  assert.equal(second[1].choices[0].finish_reason,'stop');
  assert.equal(f.grants(),2);
  assert.deepEqual(f.requests[1].body.messages,messages);
  assert.deepEqual(f.events,['started',200,'started',200]);
  const raw=await f.send('chat');
  assert.match(raw.headers.get('content-type'),/^application\/json/);
  assert.deepEqual(await raw.json(),done);
});

for (const [reason,calls,options] of [
  [null,[closedChatCall]],['length',[closedChatCall]],['stop',[closedChatCall]],['tool_calls',[]],
  ['tool_calls',[closedChatCall,closedChatCall]],['tool_calls',[closedChatCall],{tool_choice:'none'}],
  ['tool_calls',[{...closedChatCall,function:{name:'other',arguments:'{}'}}]],
  ['tool_calls',[{...closedChatCall,function:{name:'weather',arguments:'{'}}]]
]) test('Chat 整包校验不完整或未获准的工具 '+String(reason)+' '+JSON.stringify(options??calls),async t=>{
  const packet=chatPacket({content:null,tool_calls:calls},reason);
  const f=await keyFixture(t,{provider:'custom',mode:'chat'},
    socket=>socket.end('+200 chat json\n'+JSON.stringify(packet)));
  const response=await f.send('chat',{stream:true,...options});
  const wire=await response.text();
  assert.match(wire,/incomplete_response/);
  assert.doesNotMatch(wire,/tool_calls|weather|other|杭州|\[DONE\]/);
  assert.equal(response.headers.get('x-should-retry'),'false');
  assert.equal(f.grants(),1);
});

const selectedChatTool={type:'function',function:{name:'weather'}};
const subsetChatTools=mode=>({type:'allowed_tools',allowed_tools:{mode,tools:[selectedChatTool]}});
const otherChatCall={...closedChatCall,id:'two',function:{name:'other',arguments:'{}'}};
for(const [label,opts,calls,allowed] of [
  ['仅允许列表内的调用',{tool_choice:subsetChatTools('auto')},[closedChatCall],true],
  ['列表外的工具',{tool_choice:subsetChatTools('auto')},[otherChatCall],false],
  ['整组拒绝包含未开放工具的并行调用',{tool_choice:subsetChatTools('required')},[closedChatCall,otherChatCall],false],
  ['指定函数仅限本轮',{tool_choice:selectedChatTool},[otherChatCall],false],
  ['指定函数必须调用',{tool_choice:selectedChatTool},[],false],
  ['必须调用任意工具',{tool_choice:'required'},[],false],
  ['必须调用列表内工具',{tool_choice:subsetChatTools('required')},[],false],
  ['必须调用且确有调用',{tool_choice:subsetChatTools('required')},[closedChatCall],true],
  ['旧版指定函数必须调用',{function_call:{name:'weather'}},[],false],
  ['非强制时允许正文',{tool_choice:subsetChatTools('auto')},[],true]
]) test('Chat 整包按本轮授权验证 '+label,async t=>{
  const packet=calls.length?chatPacket({content:null,tool_calls:calls},'tool_calls'):chatPacket({content:'晴天'},'stop');
  const f=await keyFixture(t,{provider:'custom',mode:'chat'},
    socket=>socket.end('+200 chat json\n'+JSON.stringify(packet)));
  const tools=[...sample('chat').tools,{type:'function',function:{name:'other',parameters:{type:'object'}}}];
  const response=await f.send('chat',{stream:true,tools,...opts});
  const wire=await response.text();
  if (allowed) {
    assert.match(wire,calls.length?/weather/:/晴天/);
    assert.match(wire,/data: \[DONE\]/);
  } else {
    assert.match(wire,/incomplete_response/);
    assert.doesNotMatch(wire,/tool_calls|weather|other|杭州|晴天|\[DONE\]/);
  }
  assert.equal(f.grants(),1);
});

test('受保护的 Gemini 转 Chat 只通过宿主请求头校验辅助预算，保留小上限',async t=>{
  const fixture=await keyFixture(t,{provider:'deepseek',mode:'deepseek'},socket=>socket.end('422C\n'));
  for(const [config,aux] of [
    [{maxOutputTokens:4096,thinkingConfig:{thinkingBudget:1024}},'think=1024'],
    [{max_output_tokens:4096,thinking_config:{thinking_budget:17}},'think=17'],
    [{maxOutputTokens:4096,thinkingConfig:{thinkingBudget:-1}},undefined],
    [{maxOutputTokens:4096,thinkingConfig:{thinkingBudget:0}},undefined],
    [{maxOutputTokens:4096,thinkingConfig:{thinkingBudget:4096}},'think=invalid'],
    [{maxOutputTokens:4096,thinkingConfig:{thinkingBudget:'2'}},'think=invalid'],
    [{maxOutputTokens:4096,thinkingConfig:{thinkingBudget:1024,thinking_budget:4}},'think=invalid']
  ]) {
    const response=await fixture.send('gemini',{generationConfig:config});
    assert.equal(response.status,422);
    const req=fixture.requests.at(-1);
    assert.equal(req.from,'chat');
    assert.equal(req.body.max_tokens,4096);
    assert.equal(req.aux,aux);
    assert.doesNotMatch(JSON.stringify(req.body),/think=|thinkingBudget|thinking_budget/);
  }
  assert.ok(fixture.events.every((item,i)=>item===(i%2===0?'outputCap':422)));
});

test('深度求索账号重组 Messages 后仍携带原请求的辅助预算，不向上游插入自定义属性',async t=>{
  const net=(await import('node:net')).default;
  const address='douya-host-'+randomUUID(),token=randomUUID(),events=[],records=[];
  const server=net.createServer(socket=>{
    let received=Buffer.alloc(0);
    socket.on('data',part=>{
      received=Buffer.concat([received,part]);
      const end=received.indexOf(10);
      if(end<0)return;
      const fields=received.subarray(0,end).toString().split(' ');
      const length=Number(fields.pop());
      if(received.length-end-1<length)return;
      assert.equal(received.length-end-1,length);
      assert.deepEqual(fields.slice(0,2),['plan','cli2']);
      records.push({aux:fields[3],body:JSON.parse(received.subarray(end+1))});
      socket.end('422C\n');
    });
  });
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  t.after(()=>server.close());
  const original=net.createConnection;
  t.mock.method(net,'createConnection',function(options,...rest){
    if(options?.path==='\0'+address)
      return original({host:'127.0.0.1',port:server.address().port,signal:options.signal});
    return original(options,...rest);
  });
  const local=await listen(t,(req,res)=>gateway.handle({req,res,model,token,live:()=>true,
    authorize:async()=>({provider:'deepseek-login',address,ticket:randomUUID(),statusOrigin:true}),
    onModelIncomplete:c=>events.push(c),onDenied:()=>assert.fail()}));
  const response=await fetch(local+'/v1/messages',{method:'POST',headers:{'x-api-key':token},
    body:JSON.stringify({...sample('messages'),max_tokens:4096,thinking:{type:'enabled',budget_tokens:1024}})});
  assert.equal(response.status,422);
  assert.deepEqual(events,['outputCap']);
  assert.equal(records.length,1);
  assert.equal(records[0].aux,'think=1024');
  assert.equal(records[0].body.max_tokens,4096);
  assert.doesNotMatch(JSON.stringify(records[0].body),/think=|budget_tokens/);
});
