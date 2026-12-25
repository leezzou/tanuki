// 只在 test-desktop-device.py 启动的空白容器内运行。DSH Go 主机及它的原生适配器保持原样。
// 替身只模拟公开 CLI 和 SDK 的消息，不访问网络、执行用户命令或打开实际账户。
import { createInterface } from 'node:readline';
import { appendFileSync, mkdirSync, readFileSync, statfsSync, writeFileSync } from 'node:fs';
import { networkInterfaces } from 'node:os';
import { randomUUID } from 'node:crypto';

if (process.platform !== 'linux' || process.getuid() !== 20003 || import.meta.filename !== '/runtime/fixture.mjs' ||
    statfsSync('/tmp').type !== 0x01021994 || Object.values(networkInterfaces()).flat().some(a => !a.internal)) {
  throw Error('isolation');
}

const mark = op => appendFileSync('/tmp/ops',op + '\n');
const write = (file, data) => writeFileSync(file, data, {flag:'wx',mode:0o700});

export function prepare() {
  const sdk = '/tmp/fixture/claude-sdk/node_modules/@anthropic-ai/claude-agent-sdk';
  mkdirSync(sdk,{recursive:true});
  mkdirSync('/tmp/workspace');
  write('/tmp/bin/codex','#!/bin/sh\nexec /tmp/node /runtime/fixture.mjs "$@"\n');
  write('/tmp/bin/claude',"#!/bin/sh\ntest \"$1\" = \"--version\" && echo '2.1.20 (Claude Code)' || exit 1\n");
  write(sdk+'/package.json',JSON.stringify({name:'@anthropic-ai/claude-agent-sdk',version:'0.3.346',type:'module',main:'sdk.mjs'}));
  write(sdk+'/sdk.mjs',"export {resolveSettings,query} from '/runtime/fixture.mjs';\n");
}

// 只统计操作次数，日志不包含路径、会话号、输入或模型正文。
export function verified() {
  const list = readFileSync('/tmp/ops','utf8').trim().split('\n');
  const count = op => list.filter(x => x === op).length;
  return count('codex') === 3 && count('claude') === 4 && count('cancel') === 2 &&
    count('refused') === 1 && count('allow') === 1 && count('deny') === 1 && list.length === 12;
}

// 合成 Codex app-server 的问答、暂停等待取消和请求许可。不会执行任何 shell 请求。
if (process.argv[1] === import.meta.filename) {
  if(process.argv[2]==='--version'){console.log('codex-cli 0.177.4');process.exit(0)}
  if(process.argv[2]!=='app-server')process.exit(3)
  const out = data => process.stdout.write(JSON.stringify(data)+'\n');
  const threadId = randomUUID(), model = 'synthetic-codex';
  const emit = (method,params) => out({method,params:{threadId,...params}});
  let turn=0, awaiting;
  function done(status='completed') { emit('turn/completed',{turn:{id:String(turn),status}}) }
  for await(const line of createInterface({input:process.stdin})) {
   const msg=JSON.parse(line); const {id,method,params}=msg;
   if (method === 'turn/start') mark('codex');
   if (method === 'turn/interrupt') mark('cancel');
   if(method==null && id===awaiting){
     if(!['decline','cancel'].includes(msg.result?.decision))throw Error('unsafe')
     mark('refused'); done(); continue
   }
   if(id===undefined)continue
   const reply = result=>out({id,result});
   if(method==='initialize')reply({userAgent:'fixture/0.177.4'});
   else if(method==='config/read')reply({config:{sandbox_mode:'read-only',approval_policy:'on-request'}});
   else if(method==='account/read')reply({account:{type:'apiKey'},requiresOpenaiAuth:false});
   else if(method==='getAuthStatus')reply({authMethod:'apikey', requiresOpenaiAuth:false});
   else if(method==='model/list')reply({data:[{id:model,model,displayName:model,supportedReasoningEfforts:[]}]});
   else if(method==='thread/start')reply({thread:{id:threadId,cwd:params.cwd,status:{type:'idle'},turns:[]},model,approvalPolicy:'on-request',sandbox:{type:'readOnly'},cwd:params.cwd});
   else if(method==='turn/start') {
      const turnId=String(++turn)
      const text=params.input.find(i=>i.type==='text').text
      if(!['hello','hold','ask'].includes(text)) throw Error('input')
      const item={type:'userMessage',id:'u'+turn,content:params.input,...(params.clientUserMessageId ? {clientId:params.clientUserMessageId}:{})}
      reply({turn:{id:turnId,status:'inProgress'}})
      emit('turn/started',{turn:{id:turnId,status:'inProgress'}})
      emit('item/started',{turnId,item});emit('item/completed',{turnId,item});
      if(text==='hold')continue
      if(text==='ask'){
        awaiting=100000+turn;
        out({id:awaiting,method:'item/commandExecution/requestApproval',params:{threadId,turnId,itemId:'c'+turn,command:'fixture',cwd:'/tmp/workspace'}})
        continue
      }
      const assistant={type:'agentMessage',id:'a'+turn,phase:'final_answer'};
      emit('item/started',{turnId,item:{...assistant,text:''}})
      emit('item/agentMessage/delta',{turnId,itemId:assistant.id,delta:'Hello'})
      emit('item/agentMessage/delta',{turnId,itemId:assistant.id,delta:' agent.'})
      emit('item/completed',{turnId,item:{...assistant,text:'Hello agent.'}})
      done();
   } else if(method==='turn/interrupt') {reply({});done('interrupted')}
   else reply({data:[]})
  }
}

// 仅由隔离主机在断线审计通过后设置。会话标识只在进程内比对，不落盘、不返回手机。
let checkResume;
export function expectResume(check) {
  if(checkResume || typeof check!=='function') throw Error('fixture');
  checkResume=check;
}

// 合成 Claude SDK。只回显当前消息或等待用户决定，用固定文本验证跨端传输。
export async function resolveSettings(){return {effective:{permissions:{defaultMode:'default'}}}}
export function query({prompt,options}) {
 const model='synthetic-claude'
 const row = {displayName:model,value:model}
 const accepted=[]
 let stop
 return {
   async initializationResult(){return {model,models:[row],capabilities:[]}},
   async supportedModels(){return [row]},
   async supportedCommands(){return []},
   async supportedAgents(){return []},
   async mcpServerStatus(){return []},
   async interrupt(){mark('cancel');if(stop)stop(); return {still_queued:[]}},
   close(){if(stop)stop()},
   async *[Symbol.asyncIterator]() {
     for await(const msg of prompt){
       mark('claude');
       const {sessionId:session_id}=options
       const text=msg.message.content
       if(text==='resume' && checkResume){
          // 重新启动另一条 SDK 流或自动补发旧消息均不能通过。
          if(accepted.join(',')!=='hello,ask,hold' || !checkResume(session_id,options.cwd)) throw Error('resume')
          mark('resumed')
       } else if(!['hello','hold','ask'].includes(text)) throw Error('input')
       accepted.push(text)
       yield {...msg,session_id,isReplay:true}
       const uuid=randomUUID(), id=randomUUID()
       if(text==='hold'){
          await new Promise(resolve=>{stop=resolve})
          yield {type:'result',subtype:'error_during_execution',is_error:true,session_id,errors:['interrupted'],duration_ms:1,duration_api_ms:1,num_turns:1,total_cost_usd:0,usage:{}}
          continue
       }
       if(text==='ask'){
          const result=await options.canUseTool('Read',{file_path:'/tmp/workspace/demo.kt'},{toolUseID:'toolu_'+id,requestId:randomUUID(),signal:options.abortController.signal})
          if (result.updatedPermissions !== undefined) throw Error('persistent');
          mark(result.behavior);
       }
       const answer=text==='resume'?'Resumed agent.':'Hello agent.'
       yield {type:'assistant',message:{id,role:'assistant',model,content:[{type:'text',text:answer}],stop_reason:'end_turn',usage:{}},parent_tool_use_id:null,uuid,session_id}
       yield {type:'result',subtype:'success',result:answer,is_error:false,session_id,duration_ms:1,duration_api_ms:1,num_turns:1,total_cost_usd:0,usage:{}}
     }
   }
 }
}
