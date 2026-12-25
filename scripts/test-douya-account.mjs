import test from 'node:test';
import assert from 'node:assert/strict';
import {planChunks} from '../app/src/main/assets/dsh-startup/douya-plan.mjs';
import {generation,replies} from '../app/src/main/assets/dsh-startup/douya-account.mjs';

const delta={type:'tool-call-delta',index:1,id:'a',name:'lookup',argumentsDelta:'{"city":"上海"}'};
const action={id:'a',name:'lookup',arguments:delta.argumentsDelta};
const end=(value=action,index=1)=>({type:'block-end',index,block:{type:'tool-call',...value}});
const start={type:'block-start',index:1,blockType:'tool-call'};
const finish=reason=>({type:'finish',reason});
const tools=finish({kind:'tool-calls'});
const collect=async stream=>{
  const result=[];
  for await (const event of replies(stream)) result.push(event);
  return result;
};

async function denied(stream) {
  const observed=[];
  await assert.rejects(async()=>{
    for await (const event of replies(stream)) if (event.call || event.finish) observed.push(event);
  });
  assert.deepEqual(observed,[],'整个响应正式结束前不能提前发出任何动作或完成事件');
}

test('账号桥对拒绝、中断、非工具结束和截断的响应不发出工具',async()=>{
  for (const reason of ['refusal','stop','max-tokens','length','aborted','cancelled','error','unknown',null,undefined]) {
    await denied([delta,finish(reason)]);
    await denied([delta,end(),finish({kind:reason})]);
  }
  await denied([delta,end()]);
  await denied([delta,end(),finish({kind:'tool-calls',failure:{code:'CONTENT_REFUSED'}})]);
  await denied([{type:'block-end',index:0,block:{type:'refusal'}},delta,end(),tools]);
  await denied([delta,end(),tools,finish('refusal')]);
  await denied([delta,end(),tools,delta]);
  await denied([delta,end(),{type:'error'},tools]);
  await denied((async function*(){
    yield end();
    yield {type:'usage',usage:{inputTokens:1,outputTokens:2}};
    throw Error('synthetic refusal');
  })());
});

test('账号桥只接收已封闭的工具块，批次内任何冲突都不允许部分派发',async()=>{
  for (const chunks of [
    [],[start],[delta],[delta,end(),{...start,index:2}],
    [delta,end({...action,id:'b'})],[delta,end({...action,name:'other'})],
    [delta,end({...action,arguments:'{"city":"北京"}'})],[delta,{...delta,id:'b',argumentsDelta:''},end()],
    [delta,{...delta,name:'other',argumentsDelta:''},end()],[delta,end(),delta],
    [delta,end(),end({...action,id:'b'})],[end(),end(action,2)],
    [end(),end({...action,id:'b',arguments:'{'},2)],
    [{...delta,argumentsDelta:'{'},end()],[{...delta,argumentsDelta:null},end()],
    [end({...action,name:''})],[end({...action,id:' '})],[end(action,-1)],[end(action,1.5)],
    [{type:'text-delta',index:1,text:'你好'},end()],
    [delta,{type:'block-end',index:1,block:{type:'text',text:'你好'}}],
    [start,{type:'reasoning-delta',index:1,text:'internal'},end()]
  ]) await denied([...chunks,tools]);
  for (const value of [null,undefined,{},'','null','true','1','[]','{}{}','"arg"','{"partial":']) {
    await denied([end({...action,arguments:value}),tools]);
  }
});

test('官方 DeepSeek 空首帧和分片、幂等快照、并行工具、用量以及下一轮结果归属',async()=>{
  const second={id:'b',name:'lookup',arguments:'{}'};
  const events=await collect([
    {type:'reasoning-delta',index:0,text:'internal'},
    start,{...delta,argumentsDelta:''},
    {type:'tool-call-delta',index:1,id:'a',argumentsDelta:'{"city":'},
    {...start,index:2},{...delta,index:2,id:'b',argumentsDelta:''},end(second,2),
    {type:'tool-call-delta',index:1,id:'a',argumentsDelta:'"上海"}'},end(),end(),
    {type:'usage',usage:{inputTokens:3,outputTokens:2}},
    {...tools,replayState:{hidden:true}}
  ]);
  assert.deepEqual(events,[{usage:{input:3,output:2}},{call:action},{call:second},{finish:'stop'}]);
  const calls=events.filter(e=>e.call).map(({call})=>({type:'tool-call',...call}));
  const req=generation('deepseek-account',{model:'fixture',messages:[
    {role:'user',content:[{type:'text',text:'查询'}]},
    {role:'assistant',content:calls},
    ...['b','a'].map(id=>({role:'tool',toolCallId:id,content:[{type:'text',text:'结果'}]}))
  ]},undefined);
  assert.deepEqual(req.messages[1].content,calls);
  assert.deepEqual(req.messages.slice(2).map(m=>m.source.callId),['b','a']);
});

test('兼容完整快照、重序列化的等价参数及旧版字符串结束原因',async()=>{
  for (const chunks of [
    [end()],[start,end()],[{...delta,argumentsDelta:'{ "city": "\\u4e0a海" }'},end()]
  ]) assert.deepEqual(await collect([...chunks,finish('tool-calls')]),[{call:action},{finish:'stop'}]);
});

test('普通文本即时流出，纯文本截断、正常结束和隐藏推理语义不变',async()=>{
  for (const [reason,expected] of [['stop','stop'],[{kind:'max-tokens'},'length'],['length','length']]) {
    const stream=replies([{type:'text-delta',index:0,text:'文字'},
      {type:'block-end',index:0,block:{type:'text',text:'文字'}},
      {type:'reasoning-delta',index:1,text:'internal'},finish(reason)]);
    assert.deepEqual((await stream.next()).value,{text:'文字'});
    assert.deepEqual((await stream.next()).value,{finish:expected});
    assert.equal((await stream.next()).done,true);
  }
});

test('受管账号渠道文字与工具混排可往返，未支持的输出块不改变纯文本回复',async()=>{
  const events=[{text:'查'},{text:'询'},{call:action},{finish:'stop'}];
  assert.deepEqual(await collect(planChunks(events)),events);
  assert.deepEqual(await collect([
    {type:'block-end',index:0,block:{type:'image'}},
    {type:'block-end',index:1,block:{type:'text',text:'完成'}},
    finish({kind:'stop'})
  ]),[{text:'完成'},{finish:'stop'}]);
});
