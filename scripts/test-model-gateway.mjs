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
    if(provider==='anthropic') return chunked(res,[{type:'content_block_delta',delta:{type:'text_delta',text:'示例'}},
      {type:'message_delta',delta:{stop_reason:'end_turn'},usage:{output_tokens:2}}]);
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

test('超过回合内存上限时丢弃整个私有状态，不能发送部分思考记录',async t=>{
  const {invoke,seen}=await setup(t,'deepseek',(_,res)=>chunked(res,[
    {choices:[{delta:{reasoning_content:'internal'.repeat(65537),
      tool_calls:[chatTool('A','X')]},finish_reason:'tool_calls'}]}
  ]));
  const body=sample('responses',false);
  body.reasoning={effort:'high'};
  appendResult(body,await invoke('responses',false,{body}),'晴');
  await invoke('responses',false,{body});
  assert.equal(seen[0].payload.reasoning_effort,'high');
  assert.equal(seen[1].payload.thinking?.type,'disabled');
  assert.ok(!JSON.stringify(seen[1].payload).includes('internal'));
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
        {type:'content_block_start',index:0,content_block:{type:'tool_use',name,id:'A',input:{}}},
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
