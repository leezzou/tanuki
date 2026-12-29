#!/usr/bin/env node
// 使用合成数据验证已授权渠道。模型和浏览器都不出本机。
import assert from 'node:assert/strict';
import {test} from 'node:test';
import {Duplex,Readable} from 'node:stream';
import net from 'node:net';
import {createHash,randomUUID} from 'node:crypto';
import gateway from '../app/src/main/assets/cli/model-gateway.cjs';
import {planAdapter,planChunks} from '../app/src/main/assets/dsh-startup/douya-plan.mjs';
import {replies} from '../app/src/main/assets/dsh-startup/douya-account.mjs';

const model='gpt-test';
const input='测试提问';
const tool={name:'weather',description:'测试',parameters:{type:'object',properties:{city:{type:'string'}}}};
const makeCall=()=>({type:'function_call',name:tool.name,call_id:'test_call',arguments:'{"city":"测试"}'});
const fn={type:'tool-call',id:'test_call',name:tool.name,arguments:makeCall().arguments};
const messages=[
  {role:'user',content:[{type:'text',text:input}]},
  {role:'assistant',content:[{type:'text',text:'好'},fn]},
  {role:'tool',toolCallId:fn.id,content:[{type:'text',text:'晴'}]}
];
const item={type:'message',role:'assistant',content:[{type:'output_text',text:'你好'}]};
const completed=(output=[item])=>({type:'response.completed',response:{output,usage:{input_tokens:4,output_tokens:5}}});
function response(events,statusCode=200) {
  const body=Buffer.from(events.map(e=>'event: '+e.type+'\r\ndata: '+JSON.stringify(e)+'\r\n\r\n').join(''));
  const stream=Readable.from(Array.from({length:Math.ceil(body.length/3)},(_,i)=>body.subarray(i*3,i*3+3)));
  stream.statusCode=statusCode;
  stream.headers={'content-type':'text/event-stream'};
  return stream;
}
async function collect(items) {
  const result=[];
  for await (const event of items) result.push(event);
  return result;
}
const deltas=[
  {type:'response.output_text.delta',output_index:0,delta:'你'},
  {type:'response.output_text.delta',output_index:0,delta:'好'}
];

test('单次选择会转换为官方无状态流，工具 ID、说明和结果完整',()=>{
  const body=gateway.responseRequest({system:'约束',messages,model,tools:[tool],maxTokens:120});
  assert.deepEqual(body,{instructions:'约束',model,input:[
    {role:'user',content:[{type:'input_text',text:input}]},
    {role:'assistant',content:[{type:'input_text',text:'好'}]},
    makeCall(),{type:'function_call_output',call_id:'test_call',output:'晴'}],
    stream:true,store:false,max_output_tokens:120,tools:[{type:'function',...tool,strict:false}]});
  assert.equal(gateway.sourceFor({provider:'plan'},'chat'),'responses');
  assert.throws(()=>gateway.responseRequest({model,messages:[]}));
  assert.throws(()=>gateway.responseRequest({model,messages:[{role:'tool',content:[]}]}));
});

for (const [protocol,sample] of [
  ['chat',{messages:[{role:'user',content:input}],tools:[{type:'function',function:tool}]}],
  ['messages',{messages:[{role:'user',content:[{type:'text',text:input}]}],
    tools:[{name:tool.name,description:tool.description,input_schema:tool.parameters}]}],
  ['gemini',{contents:[{role:'user',parts:[{text:input}]}],tools:[{functionDeclarations:[tool]}]}],
  ['responses',{input:[{type:'message',role:'user',content:[{type:'input_text',text:input}]}],tools:[{type:'function',...tool}]}]
]) test('可以从 '+protocol+' 转发已选模型且不转发自由地址和会话',()=>{
  const request=gateway.requestOf(protocol,{...sample,baseUrl:'https://invalid.invalid',previous_response_id:'old'},model);
  const body=gateway.outgoing('responses',request);
  assert.equal(body.model,model);
  assert.equal(body.input[0].content[0].text,input);
  assert.equal(body.tools[0].name,tool.name);
  assert.equal(body.stream,true);
  assert.equal(body.store,false);
  assert.ok(!('baseUrl' in body) && !('previous_response_id' in body));
});

test('分段、完整消息、拒绝和长度限制只输出一次',async()=>{
  const events=await collect(gateway.responseEvents(response([...deltas,completed()])));
  assert.deepEqual(events,[{text:'你'},{text:'好'},{usage:{input:4,output:5}},{finish:'stop'}]);
  const final=await collect(gateway.responseEvents(response([completed()])));
  assert.equal(final[0].text,'你好');
  const refusal=await collect(gateway.responseEvents(response([
    {type:'response.refusal.delta',delta:'抱歉'},
    completed([{type:'message',content:[{type:'refusal',refusal:'抱歉'}]}])
  ])));
  assert.equal(refusal.filter(e=>e.text).length,1);
  assert.equal(refusal[0].text,'抱歉');
  const limit=await collect(gateway.responseEvents(response([...deltas,{type:'response.incomplete',
    response:{incomplete_details:{reason:'max_output_tokens'},output:[item]}}])));
  assert.deepEqual(limit.at(-1),{finish:'length'});
});

test('工具动作拼接分段参数，结束时不会重放，也不转发推理字段',async()=>{
  const events=[...deltas,
    {type:'response.reasoning_summary_text.delta',delta:'internal-only'},
    {type:'response.output_item.added',output_index:1,item:{...makeCall(),arguments:''}},
    {type:'response.function_call_arguments.delta',output_index:1,delta:'{"city":'},
    {type:'response.function_call_arguments.delta',output_index:1,delta:'"测试"}'},
    {type:'response.function_call_arguments.done',output_index:1,arguments:fn.arguments},
    {type:'response.output_item.done',output_index:1,item:makeCall()},
    completed([item,makeCall()])
  ];
  const chunks=await collect(planChunks(gateway.responseEvents(response(events))));
  assert.deepEqual(chunks.filter(e=>e.type==='block-end').map(e=>e.block),
    [{type:'text',text:'你好'},fn]);
  assert.equal(chunks.at(-1).reason.kind,'tool-calls');
  assert.ok(!JSON.stringify(chunks).includes('internal-only'));
  assert.equal(chunks.find(e=>e.type==='usage').usage.inputTokens,4);
});

test('协议失败、提前结束及不可信的地址不会产生正常完成',async()=>{
  const stream=events=>collect(planChunks(gateway.responseEvents(response(events))));
  for (const events of [[],deltas,[{type:'response.failed'}],[{type:'response.cancelled'}],
      [{type:'response.completed',response:{error:{message:'bad'}}}],[completed([])],
      [{type:'response.incomplete',response:{incomplete_details:{reason:'content_filter'}}}]]) {
    await assert.rejects(stream(events));
  }
  await assert.rejects(collect(replies([{type:'finish',reason:{kind:'error'}}])));
  for (const route of [{provider:'plan',address:'/tmp/socket',ticket:randomUUID()},
      {provider:'plan',address:'douya-host-'+randomUUID(),ticket:'no'},
      {provider:'plan-dsh',address:'douya-host-'+randomUUID(),id:'other'}]) {
    await assert.rejects(gateway.planStream(route,{model}));
  }
});

function fixture(bridge) {
  const route={id:'plan-'+randomUUID().replaceAll('-',''),name:'测试渠道',revision:randomUUID(),models:{[model]:'测试模型'}};
  const snapshot={requests:[],providers:[],registered:0,closed:0,code:200};
  const llm={registerAdapter(ids,adapter){
    ++snapshot.registered;
    snapshot.providers=ids;
    snapshot.adapter=adapter;
    const close=()=>{++snapshot.closed;snapshot.providers=[];};
    close.replace=providers=>{snapshot.providers=providers;};
    return close;
  }};
  const stub={...gateway,async planStream(route,body) {
    snapshot.requests.push({route,body});
    return response(snapshot.events??[completed()],snapshot.code);
  }};
  const plans=planAdapter({llm},'douya-host-'+randomUUID(),'douya-llm-'+randomUUID(),bridge??stub);
  plans.update([route]);
  const provider='douya-'+route.id;
  const options={model,provider,messages,tools:[tool],system:'约束'};
  return {route,plans,provider,options,snapshot,adapter:snapshot.adapter};
}

test('DSH 只调用当前开放的渠道，同一目录更新可继续，暂停或改授权立即阻止旧请求',async()=>{
  const {route,plans,provider,options,snapshot,adapter}=fixture();
  assert.deepEqual(snapshot.providers,[provider]);
  assert.equal((await adapter.listModels(provider))[0].name,'测试模型');
  const prepared=await adapter.prepareCall(provider,model);
  plans.update([structuredClone(route)]);
  const chunks=await collect(prepared.stream(options));
  assert.equal(chunks.at(-1).reason.kind,'stop');
  assert.equal(snapshot.requests.length,1);
  const {body,route:request}=snapshot.requests[0];
  assert.equal(request.provider,'plan-dsh');
  assert.equal(request.id,route.id);
  assert.equal(request.revision,route.revision);
  assert.ok(!('token' in request) && !('apiKey' in request));
  assert.equal(body.input.at(-1).call_id,fn.id);
  await assert.rejects(collect(prepared.stream({...options,model:'other'})));
  const next={...route,revision:randomUUID()};
  plans.update([next]);
  await assert.rejects(collect(prepared.stream(options)));
  const replaced=await adapter.prepareCall(provider,model);
  plans.update([]);
  assert.deepEqual(snapshot.providers,[]);
  await assert.rejects(collect(replaced.stream(options)));
  assert.equal(snapshot.requests.length,1);
  plans.update([next]);
  assert.equal(snapshot.registered,1);
  assert.throws(()=>plans.update([route,route]));
  assert.throws(()=>plans.update([{...route,id:'dsh'}]));
  assert.deepEqual(snapshot.providers,[provider]);
  plans.close();
  plans.close();
  assert.equal(snapshot.closed,1);
});

test('不降级使用其他账号，不把上游的失败信息传给模型',async()=>{
  const {options,snapshot,adapter}=fixture();
  snapshot.code=429;
  await assert.rejects(collect(adapter.stream(options)),{message:'请在 ChatGPT 用量设置中检查额度'});
  snapshot.code=403;
  await assert.rejects(collect(adapter.stream(options)),{message:'账号暂不可用，请在账号与模型中刷新'});
  await assert.rejects(collect(adapter.stream({...options,messages:[
    {role:'user',content:[{type:'file',url:'file:///ignored'}]}
  ]})),/文字/);
  assert.equal(snapshot.requests.length,2);
});

test('DSH 仅协商后关联会话，失败不重发，错误和记录均不携带连接或会话标记',async t=>{
  let header;
  const requests=[];
  t.mock.method(net,'createConnection',({path})=>{
    assert.match(path,/^\0douya-host-/);
    const socket=new Duplex({
      read(){},
      write(chunk,_,done) {
        if (chunk.toString().startsWith('plan ')) requests.push(chunk.toString().trim().split(' '));
        else {
          socket.push(header.slice(0,2));
          socket.push(header.slice(2)+'\nsynthetic-private-body');
          socket.push(null);
        }
        done();
      }
    });
    socket.setTimeout=()=>socket;
    queueMicrotask(()=>socket.emit('connect'));
    return socket;
  });
  const {plans,route,adapter,options}=fixture(gateway);
  const old=await adapter.prepareCall(options.provider,model);
  const deepSeek={...route,id:route.id.replace('plan-','deepseek-')};
  const scope='8adf0000-0000-0000-a111-111111111111',session='synthetic-session';
  const denied='账号暂不可用，请在账号与模型中刷新';
  const failed='本机账号请求未完成',invalid='无法连接账号渠道';
  for (const [row,failureScope,sessionId,line,expected,negotiated] of [
    [route,undefined,session,'403',denied,false], [deepSeek,true,session,'403',denied,false],
    [deepSeek,'-'.repeat(36),session,'403',denied,false],
    [route,scope,undefined,'403',denied,false], [route,scope,'bad\nid','403',denied,false],
    [deepSeek,scope,session,'403',failed,true], [route,scope,session,'422',failed,true],
    [deepSeek,scope,session,'429',failed,true], [route,scope,session,'504',failed,true],
    [deepSeek,scope,session,'403R',invalid,true], [route,scope,session,'422L',invalid,true],
    [deepSeek,scope,session,'403 extra',invalid,true],
    [route,scope,session,'200','账号渠道的回复中断',true]
  ]) {
    plans.update([{...row,failureScope}]);
    header=line;
    const provider='douya-'+row.id;
    const prepared=await adapter.prepareCall(provider,model);
    await assert.rejects(collect(prepared.stream({...options,provider,sessionId})),{message:expected});
    assert.equal(requests.length,1);
    const request=requests.shift();
    assert.equal(request[1],negotiated?'dsh2':'dsh');
    assert.ok(request.join(' ').length<256);
    assert.equal(request.length,negotiated?7:6);
    assert.equal(request[3],row.id);
    assert.equal(request[4],row.revision);
    if (negotiated) {
      assert.equal(request[5],createHash('sha256').update(scope+'/'+sessionId).digest('hex'));
      assert.equal(request[5],'3db60737e98eac470b35c353af2d925f51e6a42e106d07d3b43ac8a32c9e00c0');
      assert.ok(!request.join(' ').includes(scope) && !request.join(' ').includes(sessionId));
    }
  }
  await assert.rejects(collect(old.stream(options)),/暂不可用/);
  assert.deepEqual(requests,[]);
});

test('DSH 不回传渠道异常内容，发送前格式错误与回复中断分开处理',async()=>{
  let calls=0;
  const fail=()=>{throw Error('synthetic-private-detail HTTP 403');};
  const {adapter,options}=fixture({...gateway,async planStream(){++calls;fail();}});
  await assert.rejects(collect(adapter.stream(options)),{message:'无法连接账号渠道'});
  assert.equal(calls,1);
  await assert.rejects(collect(adapter.stream({...options,messages:[]})),{message:'消息或工具格式不兼容，本次请求未发送'});
  assert.equal(calls,1);
  const huge=fixture(gateway);
  await assert.rejects(collect(huge.adapter.stream({...huge.options,messages:[
    {role:'user',content:[{type:'text',text:'a'.repeat(8*1024*1024)}]}
  ]})),{message:'账号请求过大，本次请求未发送'});
  const broken=fixture({...gateway,async planStream(){return response([completed()]);},responseEvents:fail});
  await assert.rejects(collect(broken.adapter.stream(broken.options)),{message:'账号渠道的回复中断'});
});

test('DSH 传入的系统消息和开发者消息保持角色与顺序，工具返回仍是普通输出',async()=>{
  const {options,snapshot,adapter}=fixture();
  const system={role:'system',content:[{type:'text',text:'系统消息'}]};
  const dev={role:'developer',content:[{type:'text',text:'项目约定'}]};
  await collect(adapter.stream({...options,messages:[system, messages[0], dev, ...messages.slice(1)]}));
  const [{body}]=snapshot.requests;
  assert.equal(body.instructions,'约束');
  assert.deepEqual(body.input.map(m=>m.role||m.type),
    ['system','user','developer','assistant','function_call','function_call_output']);
  assert.deepEqual(body.input[0].content,[{type:'input_text',text:'系统消息'}]);
  assert.deepEqual(body.input[2].content,[{type:'input_text',text:'项目约定'}]);
  await assert.rejects(collect(adapter.stream({...options,messages:[{...system,role:'unknown'}]})));
  assert.equal(snapshot.requests.length,1);
});

test('独立 DeepSeek 账号可以明确开放给 DSH，模型调用限本机授权端口', async()=>{
  const {plans,snapshot,options,adapter}=fixture();
  const id='deepseek-'+randomUUID().replaceAll('-','');
  plans.update([{id,name:'DeepSeek',revision:randomUUID(),models:{[model]:model}}]);
  const provider='douya-'+id;
  const prepared=await adapter.prepareCall(provider,model);
  // 合成服务使用 Responses，不能把错误协议的流当作成功。
  await assert.rejects(collect(prepared.stream({...options,provider})));
  const {route,body}=snapshot.requests[0];
  assert.equal(route.provider,'plan-dsh');
  assert.equal(route.id,id);
  assert.equal(body.messages[0].role,'user');
  assert.equal(body.tools[0].input_schema.type,'object');
  assert.ok(!('input' in body));
  snapshot.events=[
    {type:'message_start',message:{usage:{input_tokens:12}}},
    {type:'content_block_start',index:0,content_block:{type:'text',text:''}},
    {type:'content_block_delta',index:0,delta:{type:'text_delta',text:'已收到'}},
    {type:'content_block_stop',index:0},
    {type:'message_delta',delta:{stop_reason:'end_turn'},usage:{output_tokens:3}},
    {type:'message_stop'}
  ];
  const result=await collect(prepared.stream({...options,provider}));
  assert.equal(result.find(item=>item.type==='text-delta').text,'已收到');
  assert.equal(result.at(-1).reason.kind,'stop');
  // 只有文字增量而没有内容块时，不能当作服务已经完成。
  snapshot.events=snapshot.events.filter(e=>!['content_block_start','content_block_stop'].includes(e.type));
  await assert.rejects(collect(prepared.stream({...options,provider})));
});

async function assertNoActions(protocol,rows){
  const seen=[];
  await assert.rejects(async()=>{
    for await(const event of gateway.translated(response(rows),protocol)) {
      if(event.call || event.finish) seen.push(event);
    }
  });
  assert.deepEqual(seen,[]);
}

test('Chat 和 Gemini 的错误事件支持跨包换行，尾帧中断也不会下发工具',async()=>{
  const calls={
    chat:{choices:[{index:0,delta:{tool_calls:[{index:0,id:'a',type:'function',
      function:{name:'weather',arguments:'{}'}}]},finish_reason:'tool_calls'}]},
    gemini:{candidates:[{content:{parts:[{functionCall:{name:'weather',args:{}}}]},finishReason:'STOP'}]}
  };
  function wire(text) {
    const result=Readable.from([...text].map(ch=>Buffer.from(ch)));
    result.headers={'content-type':'text/event-stream'};
    return result;
  }
  for (const [protocol,action] of Object.entries(calls)) {
    for (const line of ['\r\n','\r','\n']) {
      const body='data: '+JSON.stringify(action)+line+line;
      const done='data: [DONE]'+line+line;
      const success=await collect(gateway.translated(wire(body+done),protocol));
      assert.equal(success.filter(e=>e.call).length,1);
      const denied='event: error'+line+'data: {"code":"permission_denied"}';
      for (const ending of [denied+line+line+done,denied+line,denied,'event: error'+line,'event: error']) {
        const actions=[];
        await assert.rejects(async()=>{
          for await (const e of gateway.translated(wire(body+ending),protocol)) {
            if (e.call || e.finish) actions.push(e);
          }
        });
        assert.deepEqual(actions,[]);
      }
    }
  }
});

test('Chat 的拒绝、不同编号、截断或结束后补发的动作不能交给 CLI',async()=>{
  const action={index:0,id:'abc',type:'function',function:{name:'weather',arguments:'{}'}};
  const frame=(finish,delta={tool_calls:[action]})=>({choices:[{index:0,delta,finish_reason:finish}]});
  for(const frames of [
    [frame('stop')],[frame('length')],[frame('tool_calls',{refusal:'blocked',tool_calls:[action]})],
    [frame('tool_calls',{tool_calls:[{...action,id:''}]})],
    [frame('tool_calls',{tool_calls:[{...action,index:-1}]})],
    [frame(null),frame('tool_calls',{tool_calls:[{index:0,id:'replaced',function:{}}]})],
    [frame('stop',{content:'done'}),frame('tool_calls')],
    [frame(null),{choices:[{index:1,delta:{},finish_reason:'tool_calls'}]}],
  ])await assertNoActions('chat',frames);
  const good=await collect(gateway.translated(response([frame('tool_calls'),{choices:[],usage:{total_tokens:5}}]),'chat'));
  assert.equal(good.filter(e=>e.call).length,1);
});

test('Gemini 部分参数、拦截、不同候选项和结束后补发的工具都不会执行',async()=>{
  const action={functionCall:{name:'weather',args:{city:'X'}}};
  const row=(part=action,patch={})=>({candidates:[{content:{parts:[part]},finishReason:'STOP',...patch}]});
  for(const frames of [
    [row(),row()],[row(action,{index:1})],
    [row(action,{safetyRatings:[{blocked:true}]})],
    [row(action,{content:{role:'user',parts:[action]}})],
    [{...row(),promptFeedback:{blockReason:'SAFETY'}}],
    [row({functionCall:{name:'weather',partialArgs:[{jsonPath:'city'}],willContinue:true}})],
    [row(action,{finishReason:'MAX_TOKENS'})],
    [{candidates:[...row().candidates,...row().candidates]}]
  ])await assertNoActions('gemini',frames);
  const good=await collect(gateway.translated(response([row(),{usageMetadata:{promptTokenCount:5}}]),'gemini'));
  assert.equal(good.filter(e=>e.call).length,1);
});

test('Responses 结束帧必须确认每个动作的身份与实参，拒绝和缺失不能触发动作',async()=>{
  const added={type:'response.output_item.added',output_index:0,item:{...makeCall(),arguments:''}};
  const done={type:'response.output_item.done',output_index:0,item:makeCall()};
  for(const frames of [
    [done,completed([])],
    [added,completed([{...makeCall(),call_id:'changed'}])],
    [done,completed([{...makeCall(),arguments:'{}'}])],
    [completed([{...makeCall(),status:'incomplete'}])],
    [completed([{...makeCall(),call_id:undefined}])],
    [{type:'response.completed',response:{output:[makeCall()],status:'failed'}}],
    [completed([{type:'message',content:[{type:'refusal',refusal:'blocked'}]},makeCall()])],
    [completed([makeCall(),makeCall()])],
    [{type:'response.refusal.delta',delta:'blocked'},completed([makeCall()])]
  ])await assertNoActions('responses',frames);
  const good=await collect(gateway.responseEvents(response([added,done,completed([makeCall()])])));
  assert.equal(good.filter(e=>e.call).length,1);
});

test('同一输出项不能从拒绝或文本变成工具，也不能切换命名空间、标识符或参数',async()=>{
  const action={...makeCall(),id:'fc_test'};
  const added={type:'response.output_item.added',output_index:0,item:{...action,arguments:''}};
  const done={type:'response.output_item.done',output_index:0,item:action};
  const args={type:'response.function_call_arguments.done',output_index:0,item_id:action.id,
    arguments:action.arguments,name:action.name};
  const refusal={type:'refusal',refusal:'blocked'};
  const finish=completed([action]);
  for(const frames of [
    [done,completed([{...action,namespace:'other'}])],
    [{...added,item:{...action,namespace:'other'}},finish],
    [done,completed([{...action,id:'different'}])],
    [added,{...args,item_id:'different'},finish],
    [added,{...args,name:'different'},finish],
    [added,{...args,arguments:'{}'},finish],
    [{...args,arguments:'{}'},finish],
    [added,args,args,finish],
    [added,args,{...args,type:'response.function_call_arguments.delta',delta:' '},finish],
    [added,done,done,finish],
    [completed([{...action,arguments:''}])],
    [completed([action,{...makeCall(),call_id:'other',arguments:'['}])],
    [{...added,item},finish],
    [{...done,item:{...item,content:[refusal]}},finish],
    [{...added,item:{...item,content:[refusal]}},finish],
    [{...done,item:{...item,content:[refusal]}},completed([item,action])],
    ...['added','done'].map(kind=>[
      {type:'response.content_part.'+kind,output_index:0,part:refusal},completed([item,action])])
  ]) await assertNoActions('responses',frames);
  const good=await collect(gateway.responseEvents(response([added,args,done,finish])));
  assert.equal(good.filter(e=>e.call).length,1);
});

test('Chat 工具调用要求助手身份与实际提供的对象参数',async()=>{
  const tool={index:0,id:'abc',type:'function',function:{name:'weather',arguments:'{}'}};
  const frame=(role,entry)=>({choices:[{delta:{role,tool_calls:[entry]},finish_reason:'tool_calls'}]});
  for(const role of ['user','system','tool','']) await assertNoActions('chat',[frame(role,tool)]);
  for(const args of [undefined,'',null,{},'null','[]','invalid'])
    await assertNoActions('chat',[frame('assistant',{...tool,function:{...tool.function,arguments:args}})]);
  const events=await collect(gateway.translated(response([frame('assistant',tool)]),'chat'));
  assert.equal(events.filter(e=>e.call).length,1);
});

test('Responses 缺分隔符、事件名冲突或终帧后又失败时不下发工具',async()=>{
  const wire='event: response.completed\ndata: '+JSON.stringify(completed([makeCall()]))+'\n\n';
  async function read(wire,events){
    const source=Readable.from([...Buffer.from(wire)].map(b=>Buffer.from([b])));
    source.headers={'content-type':'text/event-stream'};
    for await(const e of gateway.responseEvents(source))events.push(e);
  }
  for(const input of [wire.slice(0,-1),wire.replace('event: response.completed','event: error'),
      wire+wire,wire+'data: {"type":"response.failed"}\n\n']){
    const events=[];
    await assert.rejects(read(input,events));
    assert.deepEqual(events,[]);
  }
  for(const ending of ['\r','\n','\r\n']){
    const events=[];
    await read(wire.replaceAll('\n',ending)+'data: [DONE]'+ending+ending,events);
    assert.equal(events.filter(e=>e.call?.name===tool.name).length,1);
    assert.equal(events.at(-1).finish,'stop');
  }
});
