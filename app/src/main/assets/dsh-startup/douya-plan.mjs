// 仅将宿主给出的本机渠道登记为 DSH 模型。令牌与远端连接始终留在 Android 宿主。
import {createHash} from 'node:crypto';

const textOnly=Symbol();
function requirePlan(ok) {
  if (!ok) throw Error('账号暂不可用，请在账号与模型中刷新');
}

function generation(options,gateway,deepSeek) {
  const messages=options.messages.map(message=>{
    const content=[];
    for (const part of message.content) {
      if (part.type==='text') content.push({type:'text',text:part.text});
      else if (part.type==='tool-call') {
        content.push({type:part.type,id:part.id,name:part.name,arguments:part.arguments});
      } else if (part.type==='image'||part.type==='file') throw textOnly;
    }
    return {role:message.role,toolCallId:message.toolCallId,content};
  });
  const request={model:options.model,system:options.system,messages,
    tools:options.tools??[],maxTokens:options.maxTokens};
  return deepSeek?gateway.outgoing('messages',request):gateway.responseRequest(request);
}

export async function* planChunks(events) {
  let text='',index=0,tools=false;
  function endText() {
    const end={type:'block-end',index:index++,block:{type:'text',text}};
    text='';
    return end;
  }
  for await (const event of events) {
    if (event.text) {
      if (!text) yield {type:'block-start',index,blockType:'text'};
      text+=event.text;
      yield {type:'text-delta',index,text:event.text};
    }
    if (event.call) {
      if (text) yield endText();
      const {id,name,arguments:args}=event.call;
      tools=true;
      yield {type:'block-start',index,blockType:'tool-call'};
      yield {type:'tool-call-delta',index,id,name,argumentsDelta:args};
      yield {type:'block-end',index:index++,block:{type:'tool-call',id,name,arguments:args}};
    }
    if (event.usage) {
      yield {type:'usage',usage:{inputTokens:event.usage.input,outputTokens:event.usage.output}};
    }
    if (event.finish) {
      if (text) yield endText();
      yield {type:'finish',reason:{kind:event.finish==='length'?'max-tokens':tools?'tool-calls':'stop'}};
      return;
    }
  }
  throw Error('账号渠道的回复中断');
}

export function planAdapter(ctx,address,host,gateway) {
  let catalog=new Map(), registration;
  async function* stream(options,expected) {
    const {provider,model,signal}=options;
    const selected=catalog.get(provider);
    requirePlan(selected && (!expected || expected===selected) && selected.models.has(model));
    const route={provider:'plan-dsh',address,host,id:selected.id,revision:selected.revision};
    const deepSeek=selected.id.startsWith('deepseek-');
    // 标记只走已核验的本机套接字。DSH 会保存 Error.message，不把标记、正文或异常写进去。
    const session=options.sessionId;
    if (selected.failureScope && typeof session==='string' && /^[\x21-\x7e]{1,128}$/.test(session)) {
      route.sessionTag=createHash('sha256').update(selected.failureScope+'/'+session).digest('hex');
    }
    let body,response;
    try { body=generation(options,gateway,deepSeek); }
    catch (error) {
      if (error===textOnly) throw Error('此渠道暂只支持文字与工具');
      throw Error('消息或工具格式不兼容，本次请求未发送');
    }
    try { response=await gateway.planStream(route,body,signal); }
    catch (error) {
      if (gateway.isTooLarge?.(error)) throw Error('账号请求过大，本次请求未发送');
      throw Error('无法连接账号渠道');
    }
    try {
      if (response.statusCode!==200 && route.sessionTag) throw Error('本机账号请求未完成');
      if (response.statusCode===429) throw Error(deepSeek?'请稍后重试或检查 DeepSeek 额度':'请在 ChatGPT 用量设置中检查额度');
      requirePlan(response.statusCode===200);
      try {
        yield* planChunks(deepSeek?gateway.translated(response,'messages'):gateway.responseEvents(response));
      } catch { throw Error('账号渠道的回复中断'); }
    } finally { response.destroy(); }
  }
  const adapter={
    providerInfo(provider) {
      requirePlan(catalog.has(provider));
      return {id:provider,name:catalog.get(provider).name};
    },
    providerRetryPolicy(){},
    imageRequestPricing(){},
    imageRequestTarget(){ throw Error('此渠道暂不支持图片'); },
    async listModels(provider) {
      const row=catalog.get(provider);
      requirePlan(row);
      return [...row.models].map(([id,name])=>({provider,id,name,inputModalities:['text']}));
    },
    async resolveModel(provider,id) {
      const row=catalog.get(provider);
      requirePlan(row?.models.has(id));
      return {provider,id,name:row.models.get(id),inputModalities:['text']};
    },
    async prepareCall(provider,model) {
      const selected=catalog.get(provider);
      return {model:await adapter.resolveModel(provider,model),stream:opts=>stream(opts,selected)};
    },
    stream,
  };
  return {
    update(rows) {
      requirePlan(Array.isArray(rows) && rows.length<=64);
      const next=new Map();
      for (const row of rows) {
        const {id,revision,name}=row;
        requirePlan(/^(?:plan|deepseek)-[a-f0-9]{32}$/.test(id) && /^[a-f0-9-]{36}$/.test(revision));
        requirePlan(typeof name==='string' && name.length && name.length<=48);
        const models=new Map(Object.entries(row.models));
        requirePlan(models.size && models.size<=1000 && [...models].every(([id,label])=>
          id && typeof label==='string' && label.length && label.length<=180));
        const route='douya-'+id;
        requirePlan(!next.has(route));
        const before=catalog.get(route);
        const failureScope=typeof row.failureScope==='string' &&
          /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/.test(row.failureScope)?row.failureScope:undefined;
        if (before?.revision===revision && before.name===name && before.failureScope===failureScope &&
            JSON.stringify([...before.models])===JSON.stringify([...models])) next.set(route,before);
        else next.set(route,{id,name,revision,models,failureScope});
      }
      const old=catalog;
      catalog=next;
      try {
        const routes=[...next.keys()];
        if (registration) registration.replace(routes);
        else if (routes.length) registration=ctx.llm.registerAdapter(routes,adapter);
      } catch(e) { catalog=old; throw e; }
    },
    close() {
      catalog.clear();
      registration?.();
      registration=undefined;
    }
  };
}
