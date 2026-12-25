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
async function setup(t,provider='openai',mock) {
  const token=randomUUID(), seen=[];
  let enabled=true, denied=0,requests=0;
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
  const local=await listen(t,(req,res)=>gateway.handle({req,res,token,model,live:()=>true,
    authorize:async()=>{requests++;return enabled?{provider,apiKey,baseUrl:upstream+'/prefix/v1'}:null;},
    onDenied:()=>{denied++;}}));
  async function invoke(protocol,stream=true,patch={}) {
    const path={chat:'/v1/chat/completions',messages:'/v1/messages',responses:'/v1/responses',
      gemini:'/v1beta/models/'+model+(stream?':streamGenerateContent?alt=sse':':generateContent')}[protocol];
    const auth=protocol==='messages'?{'x-api-key':token}:protocol==='gemini'?{'x-goog-api-key':token}:{authorization:'Bearer '+token};
    const response=await fetch(local+(patch.path || path),{method:patch.method || 'POST',
      headers:{'content-type':'application/json',cookie:'fixture=should-be-removed',...auth,...patch.headers},
      body:JSON.stringify(patch.body ?? sample(protocol,stream))});
    const text=await response.text();
    assert.ok(!text.includes(apiKey) && !text.includes(token) && !text.includes('internal'));
    return {status:response.status,text};
  }
  return {invoke,seen,disable:()=>{enabled=false;},counts:()=>({denied,requests})};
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
