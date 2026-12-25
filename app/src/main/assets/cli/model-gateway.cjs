'use strict';

// 仅拼接到手机本机的 Node 桥。每个请求由宿主重新核验，再按目标 CLI 的原生协议返回结果。
const managedGateway = (() => {
  const http = require('node:http');
  const https = require('node:https');
  const {randomUUID} = require('node:crypto');
  const {once} = require('node:events');
  const limit = 12*1024*1024;
  const ensure = ok => { if (!ok) throw Error('channel'); };
  const array = v => Array.isArray(v) ? v : [];
  const object = v => v && !Array.isArray(v) && typeof v==='object' ? v : {};
  const serialize = v => typeof v==='string' ? v : JSON.stringify(v ?? {});
  const id = prefix => prefix+'_'+randomUUID().replaceAll('-','');
  const clean = v => { ensure(typeof v==='string'); return v; };
  const parameters = v => v && typeof v==='object'?v:{type:'object',properties:{}};
  const tool = (name,description,schema) => ({name:clean(name),description:description ?? '',parameters:parameters(schema)});
  const txt = text => ({type:'text',text:clean(text)});
  const call = (key,name,args) => ({type:'tool-call',id:key || id('call'),name:clean(name),arguments:serialize(args)});
  const functionInfo = c => ({name:c.name,arguments:c.arguments});
  const argumentsFor = c => {
    const args=JSON.parse(c.arguments || '{}');
    ensure(args && typeof args==='object' && !Array.isArray(args));
    return args;
  };
  const img = (mime,data)=>{
    ensure(/^image\/(png|jpeg|gif|webp)$/.test(mime) && typeof data==='string' && /^[a-zA-Z0-9+/=]+$/.test(data));
    return {type:'image',mime,data};
  };
  function blocks(value) {
    if (typeof value==='string') return [txt(value)];
    return array(value).flatMap(p=>{
      if (['text','input_text','output_text'].includes(p.type)) return [txt(p.text)];
      if (['image_url','input_image'].includes(p.type)) {
        const match = String(p.image_url?.url ?? p.image_url).match(/^data:(image\/[a-z]+);base64,(.+)$/);
        ensure(match);
        return [img(match[1],match[2])];
      }
      if (p.type==='image') return [img(p.source.media_type,p.source.data)];
      if (['thinking','redacted_thinking','reasoning'].includes(p.type)) return [];
      if (p.type==='refusal') return [txt(p.refusal)];
      throw Error('unsupported_content');
    });
  }
  const plain = parts=>parts.map(b=>{ensure(b.type==='text');return b.text;}).join('\n');
  // Codex 的 Responses 协议把 MCP 工具按命名空间分组。其他协议只接受扁平名称。
  // 只在当前请求内建立双向映射，同名、超长、非法字符和历史引用不靠分割字符串猜测。
  function responseCatalog(body) {
    const names=new Map(), aliases=new Map(), entries=[];
    const key=(ns,name)=>JSON.stringify([ns,name]);
    function add(ns, name, definition) {
      clean(name);
      ensure(name.length>0 && name.length<=1024 && ns.length<=1024);
      const pair=key(ns,name);
      if(aliases.has(pair)) {
        ensure(!definition);
        return;
      }
      let alias=ns?ns+'__'+name:name;
      if(names.has(alias)||!/^[A-Za-z0-9_-]{1,64}$/.test(alias)){
        const suffix=require('node:crypto').createHash('sha256').update(pair).digest('hex').slice(0,24);
        alias='dy_'+suffix+'_'+name.replace(/[^A-Za-z0-9_-]/g,'_').slice(-36);
      }
      ensure(!names.has(alias));
      aliases.set(pair,alias);
      if(definition) {
        ensure(entries.length<1024);
        const schema=definition.type==='custom'?{type:'object',properties:{input:{type:'string'}},required:['input']}:definition.parameters;
        entries.push(tool(alias,definition.description,schema));
      }
      names.set(alias,{name,namespace:ns||undefined,custom:definition?.type==='custom',listed:!!definition});
    }
    const all=array(body.tools);
    for(const t of all) if(t.type==='function'||t.type==='custom')add('',t.name,t);
    for(const group of all)if(group.type==='namespace') {
      const ns=clean(group.name);
      ensure(ns && Array.isArray(group.tools));
      for(const t of group.tools) {
        ensure(t.type==='function'||t.type==='custom');
        add(ns,t.name,t);
      }
    }
    for (const item of array(body.input)) if(item.type==='function_call'||item.type==='custom_tool_call')
      add(item.namespace==null?'':clean(item.namespace),item.name);
    return {entries,names,alias:item=>aliases.get(key(item.namespace??'',item.name))};
  }

  function toolsOff(body) {
    const config=body.toolConfig??body.tool_config;
    return body.tool_choice==='none'||body.tool_choice?.type==='none'||
      (config?.functionCallingConfig??config?.function_calling_config)?.mode==='NONE';
  }
  // 工具目录可能为缓存而保留全部定义，本轮只开放其中一部分。跨协议时先取交集。
  function permittedTools(body,tools,catalog) {
    if (toolsOff(body)) return [];
    const config=body.toolConfig??body.tool_config;
    const functions=config?.functionCallingConfig??config?.function_calling_config;
    const names=functions?.allowedFunctionNames??functions?.allowed_function_names;
    if (names!=null) {
      ensure(Array.isArray(names));
      const allowed=new Set(names.map(clean));
      tools=tools.filter(t=>allowed.has(t.name));
    }
    const choice=body.tool_choice;
    const type=typeof choice==='string'?choice:choice?.type;
    if (choice==null || ['auto','any','required'].includes(type)) return tools;
    const selected=type==='allowed_tools'?(choice.allowed_tools??choice).tools:[choice];
    ensure(Array.isArray(selected));
    const allowed=new Set();
    for (const ref of selected) {
      ensure(['tool','function','custom'].includes(ref.type));
      const name=clean((ref.function??ref.custom??ref).name);
      allowed.add(catalog?catalog.alias({name,namespace:ref.namespace}):name);
    }
    return tools.filter(t=>allowed.has(t.name));
  }
  function requestOf(protocol,body,model) {
    const messages=[], tools=[], system=[];
    const add = (role,content,extra={})=>{
      if (role==='system' || role==='developer') system.push(plain(content));
      else {
        ensure(['user','assistant','tool'].includes(role));
        if (content.length) messages.push({role,content,...extra});
      }
    };
    const result = (key,content,isError=false) => add('tool',content.length?content:[txt('')],{toolCallId:clean(key),isError});
    const out = {model,messages,tools};
    let catalog;
    if (protocol==='chat') {
      for (const m of array(body.messages)) {
        const content = blocks(m.content);
        if (m.role==='tool') result(m.tool_call_id,content);
        else {
          for (const c of array(m.tool_calls)) content.push(call(c.id,c.function.name,c.function.arguments));
          add(m.role,content);
        }
      }
      for (const c of array(body.tools)) if (c.type==='function') tools.push(tool(c.function.name,c.function.description,c.function.parameters));
    } else if (protocol==='responses') {
      catalog=responseCatalog(body);
      tools.push(...catalog.entries);
      if (body.instructions) system.push(clean(body.instructions));
      if (typeof body.input==='string') add('user',[txt(body.input)]);
      for (const m of array(body.input)) {
        if (m.type==='reasoning') continue;
        if (m.type==='function_call' || m.type==='custom_tool_call') {
          const b=call(m.call_id,catalog.alias(m),m.type==='function_call'?m.arguments:{input:m.input});
          if (messages.at(-1)?.role==='assistant') messages.at(-1).content.push(b);
          else add('assistant',[b]);
        } else if (m.type==='function_call_output' || m.type==='custom_tool_call_output') {
          result(m.call_id,Array.isArray(m.output)?blocks(m.output):[txt(serialize(m.output))]);
        } else if (m.role) add(m.role,blocks(m.content));
        else throw Error('unsupported_input');
      }
    } else if (protocol==='messages') {
      if (body.system) system.push(plain(blocks(body.system)));
      for (const m of array(body.messages)) {
        if (typeof m.content==='string') {add(m.role,[txt(m.content)]);continue;}
        let content=[];
        for (const b of array(m.content)) {
          if (b.type==='tool_result') {
            add(m.role,content);content=[];
            result(b.tool_use_id,blocks(b.content),b.is_error===true);
          } else if (b.type==='tool_use') content.push(call(b.id,b.name,b.input));
          else content.push(...blocks([b]));
        }
        add(m.role,content);
      }
      for (const c of array(body.tools)) if (c.name && c.input_schema) tools.push(tool(c.name,c.description,c.input_schema));
    } else if (protocol==='gemini') {
      const byName=new Map();
      const sys = body.systemInstruction ?? body.system_instruction;
      if (sys) for (const p of array(sys.parts)) if (p.text) system.push(clean(p.text));
      for (const m of array(body.contents)) {
        let content=[];
        const role = m.role==='model'?'assistant':'user';
        for (const b of array(m.parts)) {
          const fc=b.functionCall ?? b.function_call, fr=b.functionResponse ?? b.function_response;
          if (b.thought) continue;
          if (fc) {
            const item=call(fc.id,fc.name,fc.args);
            if (!byName.has(fc.name)) byName.set(fc.name,[]);
            byName.get(fc.name).push(item.id);
            content.push(item);
          } else if (fr) {
            add(role,content);content=[];
            const ids=byName.get(fr.name);
            const index=fr.id ? ids?.indexOf(fr.id) : 0;
            ensure(ids?.length && index>=0);
            result(ids.splice(index,1)[0],[txt(serialize(fr.response))]);
          } else if (b.inlineData || b.inline_data) {
            const image=b.inlineData ?? b.inline_data;
            content.push(img(image.mimeType ?? image.mime_type,image.data));
          } else if (typeof b.text==='string') content.push(txt(b.text));
          else throw Error('unsupported_part');
        }
        add(role,content);
      }
      for (const t of array(body.tools)) for (const c of array(t.functionDeclarations ?? t.function_declarations))
        tools.push(tool(c.name,c.description,c.parametersJsonSchema ?? c.parameters));
    } else throw Error('unsupported_protocol');
    ensure(messages.length && messages.length<=4096 && tools.length<=1024);
    out.tools=permittedTools(body,tools,catalog);
    const gen = body.generationConfig ?? body.generation_config ?? body;
    if (system.length) out.system=system.join('\n\n');
    const max=gen.max_output_tokens ?? gen.max_completion_tokens ?? gen.max_tokens ?? gen.maxOutputTokens;
    if (Number.isSafeInteger(max) && max>0) out.maxTokens=max;
    if (Number.isFinite(gen.temperature)) out.temperature=gen.temperature;
    const stop=gen.stop ?? gen.stop_sequences ?? gen.stopSequences;
    if (stop?.length) out.stop=typeof stop==='string'?[stop]:stop;
    return out;
  }

  function responseRequest(request) {
    const {system,model,messages,tools,maxTokens}=request;
    const input=[];
    for (const m of messages) {
      if (m.role==='tool') {
        ensure(typeof m.toolCallId==='string' && m.toolCallId);
        input.push({type:'function_call_output',call_id:m.toolCallId,output:plain(m.content)});
        continue;
      }
      // DSH 将系统指令和开发者更新作为独立消息发送，按原顺序交给 Responses。
      ensure(['user','assistant','system','developer'].includes(m.role));
      const first=input.length;
      let parts=[];
      const flush=()=>{ if (parts.length) input.push({role:m.role,content:parts}); parts=[]; };
      for (const b of m.content) {
        if (b.type==='tool-call') {
          ensure(m.role==='assistant' && b.id && b.name && typeof b.arguments==='string');
          flush();
          input.push({type:'function_call',call_id:b.id,name:b.name,arguments:b.arguments});
        } else if (b.type==='image') {
          ensure(m.role==='user' && b.mime && b.data);
          parts.push({type:'input_image',image_url:'data:'+b.mime+';base64,'+b.data});
        } else {
          ensure(b.type==='text' && typeof b.text==='string');
          parts.push({type:'input_text',text:b.text});
        }
      }
      flush();
      for(const [i,item] of m[replay]?.opaque??[])input.splice(first+i,0,item);
    }
    ensure(input.length);
    return {model,input,stream:true,store:false,instructions:system||undefined,
      tools:tools?.length ? tools.map(item=>({type:'function',name:item.name,
        description:item.description,parameters:item.parameters,strict:false})) : undefined,
      max_output_tokens:maxTokens};
  }

  // 账号调用只发给本机抽象套接字。参数里没有可替换的 HTTP 上游、凭据或额外请求头。
  async function planStream(route,body,signal) {
    const {createConnection}=require('node:net');
    const {PassThrough}=require('node:stream');
    const uuid=/^[a-f0-9-]{36}$/;
    ensure(/^douya-host-[a-f0-9-]{36}$/.test(route.address));
    let request;
    if ((route.provider==='plan' || route.provider==='deepseek-login') && uuid.test(route.ticket)) {
      request='plan cli '+route.ticket;
    } else {
      ensure(route.provider==='plan-dsh' && /^douya-llm-[a-f0-9-]{36}$/.test(route.host) &&
        /^(?:plan|deepseek)-[a-f0-9]{32}$/.test(route.id) && uuid.test(route.revision));
      request=['plan','dsh',route.host,route.id,route.revision].join(' ');
    }
    const payload=Buffer.from(JSON.stringify(body));
    ensure(payload.length<=8*1024*1024 && !signal?.aborted);
    return new Promise((resolve,reject)=>{
      const socket=createConnection({path:'\0'+route.address,signal});
      let result,header='';
      const fail=()=>{
        if (result) result.destroy(Error('channel'));
        else reject(Error('channel'));
        socket.destroy();
      };
      socket.setTimeout(210000,fail);
      socket.once('error',fail);
      socket.once('close',()=>{ if (!result) reject(Error('channel')); });
      socket.once('connect',()=>{
        socket.write(request+' '+payload.length+'\n');
        socket.write(payload);
      });
      function read(bytes) {
        const index=bytes.indexOf(10);
        if (index<0) {
          header+=bytes.toString('ascii');
          if (header.length>3) fail();
          return;
        }
        header+=bytes.subarray(0,index).toString('ascii');
        if (!/^[1-5][0-9]{2}$/.test(header)) return fail();
        socket.off('data',read);
        result=new PassThrough();
        result.statusCode=Number(header);
        result.headers={'content-type':'text/event-stream'};
        result.once('close',()=>socket.destroy());
        result.on('error',()=>{});
        if (index+1<bytes.length) result.write(bytes.subarray(index+1));
        socket.pipe(result);
        resolve(result);
      }
      socket.on('data',read);
    });
  }

  async function* responseEvents(response,record) {
    let output=false,terminal=false;
    const calls=new Map(), delivered=new Set();
    const key=(index)=>String(index ?? 0);
    for await (const event of packets(response,'responses')) {
      ensure(!event.error && !['error','response.failed','response.cancelled'].includes(event.type));
      const id=key(event.output_index);
      const item=event.item;
      if (event.type==='response.output_text.delta' || event.type==='response.refusal.delta') {
        if (typeof event.delta==='string' && event.delta) {
          output=true;
          delivered.add(id);
          yield {text:event.delta};
        }
      }
      if (event.type==='response.output_item.added' && item?.type==='function_call') {
        calls.set(id,{id:item.call_id,name:item.name,arguments:item.arguments || ''});
      }
      if (event.type==='response.function_call_arguments.delta') {
        const entry=calls.get(id);
        ensure(entry && typeof event.delta==='string');
        entry.arguments+=event.delta;
      }
      if (event.type==='response.function_call_arguments.done' && calls.has(id)) {
        calls.get(id).arguments=event.arguments;
      }
      if (event.type==='response.output_item.done' && item?.type==='function_call') {
        calls.set(id,call(item.call_id,item.name,item.arguments));
      }
      if (event.type==='response.completed' || event.type==='response.incomplete') {
        const final=event.response;
        const cut=event.type==='response.incomplete';
        ensure(final && !final.error && (!cut || final.incomplete_details?.reason==='max_output_tokens'));
        for (const [i,b] of array(final.output).entries()) {
          const name=key(i);
          if (record && b.type==='reasoning' && typeof b.encrypted_content==='string')
            (record.opaque??=[]).push([i,{type:'reasoning',id:b.id,summary:[],encrypted_content:b.encrypted_content}]);
          if (b.type==='function_call') calls.set(name,call(b.call_id,b.name,b.arguments));
          if (b.type==='message' && !delivered.has(name)) {
            for (const part of array(b.content)) {
              const text=part.type==='output_text'?part.text:part.type==='refusal'?part.refusal:null;
              if (text) { output=true;yield {text}; }
            }
          }
        }
        ensure((output || calls.size) && !(cut && calls.size));
        for (const c of calls.values()) {
          ensure(c.id && c.name && typeof c.arguments==='string');
          yield {call:call(c.id,c.name,c.arguments)};
        }
        if (final.usage) yield {usage:{input:final.usage.input_tokens||0,output:final.usage.output_tokens||0}};
        terminal=true;
        yield {finish:cut?'length':'stop'};
        break;
      }
    }
    ensure(terminal);
  }

  // 仅在当前 CLI 回合的回环服务内保存必要的上游续接字段。绑定授权、协议及完整消息前缀。
  // 桥不把这些字段交给其他协议的客户端，也不写到磁盘或诊断日志。
  const memories=new WeakMap(), replay=Symbol();
  const digest=x=>require('node:crypto').createHash('sha256').update(JSON.stringify(x)).digest('hex');
  function continuity(server,token,protocol,route,request) {
    if (!server || !['google','deepseek','anthropic','plan'].includes(route.provider)) return;
    const scope=digest([token,protocol,route.provider,route.baseUrl,route.address,route.apiKey,request.model]);
    let cache=memories.get(server);
    if (!cache) server.once('close',()=>memories.delete(server));
    if (cache?.scope!==scope) {
      cache={scope,entries:new Map(),size:0};
      memories.set(server,cache);
    }
    let prefix=digest([scope,request.system]);
    function advance(m) {
      const parts=m.content.map(b=>b.type==='tool-call'?[b.id,b.name,argumentsFor(b)]:b);
      return prefix=digest([prefix,m.role,m.toolCallId,m.isError===true,parts]);
    }
    for(const m of request.messages) {
      const k=advance(m);
      if (m.role==='assistant') m[replay]=cache.entries.get(k);
    }
    const record={};
    function complete(text,calls) {
      if (!record.blocks?.some(b=>b?.signature||b?.data)) delete record.blocks;
      if (!Object.keys(record).length) return;
      const k=advance({role:'assistant',content:[...(text?[txt(text)]:[]),...calls]});
      const size=Buffer.byteLength(JSON.stringify(record));
      if (size>524288 || cache.entries.has(k)) return;
      while (cache.entries.size>=64 || cache.size+size>524288) {
        const [old,value]=cache.entries.entries().next().value;
        cache.size-=Buffer.byteLength(JSON.stringify(value));
        cache.entries.delete(old);
      }
      cache.entries.set(k,record);
      cache.size+=size;
    }
    return {record,complete};
  }

  // 签名块只能放回原位置。只缓存可见文本的长度和工具占位，正文、参数来自已经核对过的历史。
  function keepBlock(record,i,b,d) {
    if (!record||!Number.isInteger(i)||i<0||i>=4096) return;
    const a=record.blocks??=[];
    if (b?.type==='thinking') a[i]={type:b.type,thinking:b.thinking||'',signature:b.signature||''};
    if (b?.type==='redacted_thinking') a[i]={type:b.type,data:b.data};
    if (b?.type==='text') a[i]=b.text?.length||0;
    if (b?.type==='tool_use') a[i]='tool';
    if (d?.type==='text_delta') a[i]=(a[i]||0)+d.text.length;
    if (d?.type==='thinking_delta') a[i].thinking+=d.thinking;
    if (d?.type==='signature_delta') a[i].signature+=d.signature;
  }
  function restoreBlocks(m,blocks) {
    const layout=m[replay]?.blocks;
    if (!layout) return blocks;
    const text=blocks.filter(b=>b.type==='text').map(b=>b.text).join('');
    const tools=blocks.filter(b=>b.type==='tool_use');
    let i=0;
    const result=layout.map(x=>{
      if (typeof x!=='number') return x==='tool'?tools.shift():x;
      const part=txt(text.slice(i,i+x));
      i+=x;
      return part;
    });
    ensure(i===text.length && !tools.length && !result.includes(undefined));
    return result;
  }

  function outgoing(protocol,request) {
    if (protocol==='responses') return responseRequest(request);
    const {system,model,messages,tools,temperature,maxTokens,stop}=request;
    if (protocol==='dsh') return request;
    const modelTools = tools.length ? tools : undefined;
    if (protocol==='gemini') {
      const contents=[], pending=new Map();
      for(let i=0;i<messages.length;i++) {
        const m=messages[i];
        if (m.role==='tool') {
          const results=new Map();
          for(;;) {
            const out=messages[i];
            ensure(pending.has(out.toolCallId)&&!results.has(out.toolCallId));
            results.set(out.toolCallId,plain(out.content));
            if(messages[i+1]?.role!=='tool') break;
            i++;
          }
          // 无 ID 的并行同名工具由顺序配对，必须先收齐再按原调用顺序回传。
          ensure(pending.size===results.size);
          contents.push({role:'user',parts:[...pending].map(([key,ref])=>({
            functionResponse:{...ref,response:{output:results.get(key)}}
          }))});
          pending.clear();
          continue;
        }
        let n=0;
        const parts=m.content.map(b=>{
          if (b.type==='image') return {inlineData:{mimeType:b.mime,data:b.data}};
          if (b.type!=='tool-call') return {text:b.text};
          const proof=m[replay]?.gemini?.[n++];
          const ref={name:b.name,...(proof?.id?{id:b.id}:{})};
          ensure(!pending.has(b.id));
          pending.set(b.id,ref);
          return {functionCall:{...ref,args:argumentsFor(b)},thoughtSignature:proof?.signature};
        });
        contents.push({role:m.role==='assistant'?'model':'user',parts});
      }
      return {contents,systemInstruction:system?{parts:[{text:system}]}:undefined,
        tools:modelTools?[{functionDeclarations:modelTools}]:undefined,
        generationConfig:{maxOutputTokens:maxTokens,temperature,stopSequences:stop}};
    }
    if (protocol==='messages') {
      const value=b=>b.type==='image'?{type:'image',source:{type:'base64',media_type:b.mime,data:b.data}}:b;
      const turns=[];
      for(const m of messages) {
        if(m.role==='tool') {
          if (turns.at(-1)?.content[0]?.type!=='tool_result') turns.push({role:'user',content:[]});
          turns.at(-1).content.push({type:'tool_result',tool_use_id:m.toolCallId,
            content:m.content.map(value),is_error:m.isError});
        } else turns.push({role:m.role,content:restoreBlocks(m,m.content.map(b=>b.type==='tool-call'?
              {type:'tool_use',id:b.id,name:b.name,input:argumentsFor(b)}:value(b)))});
      }
      return {model,system,stream:true,max_tokens:maxTokens ?? 8192,temperature,stop_sequences:stop,
        tools:modelTools?.map(c=>({name:c.name,description:c.description,input_schema:c.parameters})),messages:turns};
    }
    ensure(protocol==='chat');
    const rows = system?[{role:'system',content:system}]:[];
    for (const m of messages) {
      const calls=m.content.filter(b=>b.type==='tool-call');
      const parts=m.content.filter(b=>b.type!=='tool-call');
      const content=parts.some(b=>b.type==='image')?parts.map(b=>b.type==='image'?
        {type:'image_url',image_url:{url:'data:'+b.mime+';base64,'+b.data}}:b):plain(parts);
      rows.push({role:m.role,content:content || (calls.length?null:''),tool_call_id:m.toolCallId,
        reasoning_content:m[replay]?.reason,
        tool_calls:calls.length?calls.map(c=>({id:c.id,type:'function',function:functionInfo(c)})):undefined});
    }
    return {model,stream:true,temperature,max_tokens:maxTokens,stop,messages:rows,
      tools:modelTools?.map(c=>({type:'function',function:c}))};
  }

  async function* packets(response,protocol) {
    response.setEncoding('utf8');
    const mime=String(response.headers['content-type'] ?? '');
    const ndjson=protocol==='dsh', json=!ndjson && mime.includes('application/json');
    let buffer='',event='',total=0;
    for await (const chunk of response) {
      total += Buffer.byteLength(chunk);
      ensure(total<=32*1024*1024);
      buffer+=chunk;
      if (json) continue;
      const lines=buffer.split('\n');
      buffer=lines.pop();
      for (const line of lines) {
        if (ndjson) { if (line.trim()) yield JSON.parse(line);continue; }
        if (line.startsWith('data:')) event+=line.slice(5).trimStart()+'\n';
        else if (!line.trim() && event) {
          if (event.trim()==='[DONE]') return;
          yield JSON.parse(event);event='';
        }
      }
    }
    if (json) {
      const item=JSON.parse(buffer);
      if (Array.isArray(item)) yield* item;
      else yield item;
    } else if (ndjson && buffer.trim()) yield JSON.parse(buffer);
    else {
      if (buffer.startsWith('data:')) event+=buffer.slice(5);
      if (event.trim() && event.trim()!=='[DONE]') yield JSON.parse(event);
    }
  }

  // 只在上游确认完成后发送结束帧。工具名和参数可能分散在任意多个 TCP 包里。
  async function* translated(response,protocol,record) {
    if (protocol==='responses') {yield* responseEvents(response,record);return;}
    const pending=new Map();
    let finish='',hasOutput=false,input=0,output=0;
    for await(const p of packets(response,protocol)) {
      ensure(!p.error && p.type!=='error');
      if (protocol==='dsh') {
        yield p;
        if (p.finish) return;
      } else if (protocol==='chat') {
        const first=p.choices?.[0];
        const d = first?.delta ?? first?.message;
        if(record && record.reason!==null && typeof d?.reasoning_content==='string') {
          const value=(record.reason??'')+d.reasoning_content;
          record.reason=value.length>524288 ? null : value;
        }
        if (typeof d?.content==='string' && d.content) {hasOutput=true;yield {text:d.content};}
        for(const [i,c] of array(d?.tool_calls).entries()){
          const index=c.index ?? i;
          const item=pending.get(index) ?? {id:'',name:'',arguments:''};
          if (c.id) item.id=c.id;
          if (c.function?.name) item.name+=c.function.name;
          if (c.function?.arguments) item.arguments+=c.function.arguments;
          pending.set(index,item);
        }
        if (first?.finish_reason) {
          ensure(['stop','length','tool_calls','function_call'].includes(first.finish_reason));
          finish=first.finish_reason==='length'?'length':'stop';
        }
        if (p.usage) {input=p.usage.prompt_tokens;output=p.usage.completion_tokens;}
      } else if(protocol==='messages') {
        const b=p.content_block, d=p.delta;
        keepBlock(record,p.index,b,d);
        if (b?.type==='text' && b.text) {hasOutput=true;yield {text:b.text};}
        if (p.type==='content_block_start' && b?.type==='tool_use')
          pending.set(p.index,{id:b.id,name:b.name,arguments:'',initial:b.input});
        if (p.type==='content_block_delta' && d?.type==='input_json_delta')
          pending.get(p.index).arguments+=d.partial_json;
        if (p.type==='content_block_delta' && d?.type==='text_delta' && d.text) {hasOutput=true;yield {text:d.text};}
        if (p.type==='message_start') input=p.message?.usage?.input_tokens;
        if (p.type==='message_delta') {
          output=p.usage?.output_tokens;
          if (d?.stop_reason) finish=d.stop_reason==='max_tokens'?'length':'stop';
        }
        if (p.type==='message') {
          for(const [index,item] of array(p.content).entries()){
            keepBlock(record,index,item);
            if(item.type==='text'){hasOutput=true;yield {text:item.text};}
            if(item.type==='tool_use')pending.set(index,call(item.id,item.name,item.input));
          }
          input=p.usage?.input_tokens;output=p.usage?.output_tokens;
          finish=p.stop_reason==='max_tokens'?'length':'stop';
        }
      } else {
        const choice=p.candidates?.[0];
        for (const part of array(choice?.content?.parts)) {
          if (part.thought) continue;
          if (part.text) {hasOutput=true;yield {text:part.text};}
          const fc=part.functionCall ?? part.function_call;
          if (fc) {
            pending.set(pending.size,call(fc.id,fc.name,fc.args));
            if(record) (record.gemini??=[]).push({id:!!fc.id,signature:part.thoughtSignature??part.thought_signature});
          }
        }
        if (choice?.finishReason) {
          ensure(['STOP','MAX_TOKENS'].includes(choice.finishReason));
          finish=choice.finishReason==='MAX_TOKENS'?'length':'stop';
        }
        if(p.usageMetadata){input=p.usageMetadata.promptTokenCount;output=p.usageMetadata.candidatesTokenCount;}
      }
    }
    ensure(finish && (hasOutput || pending.size) && !(finish==='length' && pending.size));
    for (const c of pending.values()) yield {call:call(c.id,c.name,c.arguments||c.initial)};
    if (input || output) yield {usage:{input:input||0,output:output||0}};
    yield {finish};
  }

  // 保持各 CLI 原生的流式事件顺序。未要求流式时仅在结束后生成一份完整响应。
  async function sendReply(res,events,protocol,stream,model,body,signal,complete) {
    const key=id('msg'), rid=id('resp'), cid=id('chatcmpl'), created=Math.floor(Date.now()/1000);
    const calls=[], items=[];
    let text='', started=false, hasText=false, index=0, sequence=0, input=0, output=0;
    const headers=()=>res.writeHead(200,{'content-type':stream?'text/event-stream':'application/json','cache-control':'no-store'});
    const write=async data=>{
      if (signal.aborted) throw Error('aborted');
      if (!res.headersSent) headers();
      if (!res.write(data)) await once(res,'drain',{signal});
    };
    const emit=async (data,type='')=>{
      if (!stream) return;
      if (type) data={type,...data};
      if (protocol==='responses') data.sequence_number=sequence++;
      await write((type?'event: '+type+'\n':'')+'data: '+JSON.stringify(data)+'\n\n');
    };
    const answer=(delta,reason=null,extra={})=>emit({id:cid,model,object:'chat.completion.chunk',created,
      choices:[{index:0,delta,finish_reason:reason}],...extra});
    const usage=()=>({input_tokens:input,output_tokens:output});
    const outputText=value=>({type:'output_text',text:value,annotations:[]});
    const message=(status,content)=>({id:key,type:'message',role:'assistant',status,content});
    const response=status=>({id:rid,object:'response',created_at:created,model,status,output:items,
      ...(status==='in_progress'?{}:{usage:{...usage(),total_tokens:input+output}})});
    const google=(parts,extra={})=>({modelVersion:model,candidates:[{index:0,content:{role:'model',parts},...extra}],
      usageMetadata:{promptTokenCount:input,candidatesTokenCount:output,totalTokenCount:input+output}});
    const start=async ()=>{
      if (started) return;
      started=true;
      if (protocol==='chat') await answer({role:'assistant',content:''});
      if (protocol==='messages') await emit({message:{type:'message',id:key,model,role:'assistant',content:[],
        stop_reason:null,stop_sequence:null,usage:usage()}},'message_start');
      if (protocol==='responses') {
        await emit({response:response('in_progress')},'response.created');
        await emit({response:response('in_progress')},'response.in_progress');
      }
    };
    for await (const e of events) {
      if (e.usage) {input=e.usage.input||0;output=e.usage.output||0;continue;}
      if (e.call) {calls.push(e.call);continue;}
      if (e.text) {
        await start();
        if(!hasText) {
          hasText=true;
          if (protocol==='messages') await emit({index,content_block:txt('')},'content_block_start');
          if (protocol==='responses') {
            await emit({output_index:0,item:message('in_progress',[])},'response.output_item.added');
            await emit({output_index:0,item_id:key,content_index:0,part:outputText('')},'response.content_part.added');
          }
        }
        text+=e.text;
        if (protocol==='messages') await emit({index,delta:{type:'text_delta',text:e.text}},'content_block_delta');
        if (protocol==='responses') await emit({item_id:key,output_index:0,content_index:0,delta:e.text},'response.output_text.delta');
        if (protocol==='chat') await answer({content:e.text});
        if (protocol==='gemini') await emit(google([{text:e.text}]));
      }
      if(!e.finish) continue;
      ensure(hasText || calls.length);
      const truncated=e.finish==='length';
      const catalog=protocol==='responses'?responseCatalog(body):null;
      if (calls.length) {
        // 结束原因、调用标识和所有参数都确认后才能发出首个动作。
        ensure(!truncated && !toolsOff(body) && new Set(calls.map(c=>c.id)).size===calls.length);
        for (const c of calls) {
          ensure(typeof c.id==='string' && c.name);
          const args=argumentsFor(c);
          if(catalog) {
            const entry=catalog.names.get(c.name);
            ensure(entry?.listed && (!entry.custom || typeof args.input==='string'));
          }
        }
      }
      if (!truncated && !signal.aborted) complete?.(text,calls);
      await start();
      let final;
      if (protocol==='chat') {
        const tools=calls.map(c=>({type:'function',id:c.id,function:functionInfo(c)}));
        for (const [i,item] of tools.entries()) await answer({tool_calls:[{index:i,...item}]});
        const reason=calls.length?'tool_calls':truncated?'length':'stop';
        const cost={prompt_tokens:input,completion_tokens:output,total_tokens:input+output};
        await answer({},reason,{usage:cost});
        if (stream) await write('data: [DONE]\n\n');
        final={id:cid,object:'chat.completion',created,model,usage:cost,choices:[{index:0,finish_reason:reason,
          message:{role:'assistant',content:text || null,...(calls.length?{tool_calls:tools}:{})}}]};
      } else if (protocol==='messages') {
        const content=hasText?[txt(text)]:[];
        if (hasText) await emit({index:index++},'content_block_stop');
        for(const c of calls) {
          const item={type:'tool_use',id:c.id,name:c.name,input:{}};
          await emit({index,content_block:item},'content_block_start');
          await emit({index,delta:{type:'input_json_delta',partial_json:c.arguments||'{}'}},'content_block_delta');
          await emit({index:index++},'content_block_stop');
          content.push({...item,input:argumentsFor(c)});
        }
        const end={stop_reason:calls.length?'tool_use':truncated?'max_tokens':'end_turn',stop_sequence:null};
        await emit({delta:end,usage:usage()},'message_delta');
        await emit({},'message_stop');
        final={id:key,type:'message',role:'assistant',model,content,...end,usage:usage()};
      } else if (protocol==='gemini') {
        const parts=calls.map(c=>({functionCall:{id:c.id,name:c.name,args:argumentsFor(c)}}));
        final=google(stream||!hasText?parts:[{text},...parts],{finishReason:truncated?'MAX_TOKENS':'STOP'});
        await emit(final);
      } else if (protocol==='responses') {
        if(hasText) {
          const ref={item_id:key,output_index:0,content_index:0};
          await emit({...ref,text},'response.output_text.done');
          const part=outputText(text);
          await emit({...ref,part},'response.content_part.done');
          const item=message('completed',[part]);
          items.push(item);
          await emit({output_index:index++,item},'response.output_item.done');
        }
        for (const c of calls) {
          const entry=catalog.names.get(c.name);
          const isCustom=entry.custom;
          const type=isCustom?'custom_tool_call':'function_call', field=isCustom?'input':'arguments';
          const item={id:id(isCustom?'ctc':'fc'),type,name:entry.name,namespace:entry.namespace,call_id:c.id,status:'in_progress',[field]:''};
          const ref={output_index:index,item_id:item.id};
          await emit({output_index:index,item},'response.output_item.added');
          const value=isCustom?clean(argumentsFor(c).input):c.arguments || '{}';
          const prefix='response.'+type+'_'+field;
          await emit({...ref,delta:value},prefix+'.delta');
          await emit({...ref,[field]:value},prefix+'.done');
          const complete={...item,[field]:value,status:'completed'};
          await emit({output_index:index++,item:complete},'response.output_item.done');
          items.push(complete);
        }
        final=response(truncated?'incomplete':'completed');
        if (truncated) final.incomplete_details={reason:'max_output_tokens'};
        await emit({response:final},'response.'+final.status);
      }
      if (!stream) {headers();res.end(JSON.stringify(final));}
      else res.end();
      return;
    }
    throw Error('incomplete');
  }

  async function readBody(req) {
    const pieces=[];let total=0;
    for await (const piece of req) {
      total+=piece.length;
      ensure(total<=limit);
      pieces.push(piece);
    }
    return object(JSON.parse(Buffer.concat(pieces).toString('utf8')));
  }

  function sourceFor(route,protocol) {
    const name=route.provider;
    if (name==='dsh') return 'dsh';
    if (name==='plan') return 'responses';
    if (name==='deepseek-login') return 'messages';
    if (name==='magpie') return protocol;
    if (name==='anthropic') return 'messages';
    if (name==='google') return 'gemini';
    ensure(['openai','deepseek','openrouter','mistral','groq'].includes(name));
    if (name==='openai' && protocol==='responses' && new URL(route.baseUrl).hostname==='api.openai.com') return protocol;
    return 'chat';
  }

  function headersFor(route,protocol) {
    const h={'content-type':'application/json',accept:'text/event-stream, application/json','accept-encoding':'identity'};
    if (protocol==='messages') h['anthropic-version']='2023-06-01';
    if (protocol==='dsh') h.authorization='Bearer '+route.ticket;
    else if(route.noAuth!==true) {
      ensure(typeof route.apiKey==='string' && route.apiKey);
      if (protocol==='messages') h['x-api-key']=route.apiKey;
      else if (protocol==='gemini') h['x-goog-api-key']=route.apiKey;
      else h.authorization='Bearer '+route.apiKey;
    }
    return h;
  }

  const geminiModel=model=>/^(models|tunedModels)\//.test(model)?model:'models/'+model;
  function destination(route,protocol,model,stream) {
    if (protocol==='dsh') {
      ensure(/^douya-llm-[a-f0-9-]{36}$/.test(route.address));
      return {socketPath:'\0'+route.address,path:'/generate'};
    }
    const base=clean(route.baseUrl).replace(/\/+$/,'');
    const url=new URL(base);
    ensure(!url.username && !url.password && !url.search && !url.hash &&
      (url.protocol==='https:' || (url.protocol==='http:' && ['localhost','127.0.0.1','[::1]'].includes(url.hostname))));
    const root=base.replace(/\/v1(?:beta)?$/,'');
    if (protocol==='messages') return new URL(root+'/v1/messages');
    if (protocol==='gemini') return new URL(root+'/v1beta/'+geminiModel(model)+
        (stream?':streamGenerateContent?alt=sse':':generateContent'));
    return new URL(base+(protocol==='responses'?'/responses':'/chat/completions'));
  }

  function post(target,headers,value,signal) {
    const payload=Buffer.from(JSON.stringify(value));
    ensure(payload.length<=limit);
    const client=target.protocol==='https:'?https:http;
    const options={method:'POST',signal,agent:false,headers:{...headers,'content-length':payload.length}};
    return new Promise((resolve,reject)=>{
      const request=target.socketPath?client.request({...target,...options},resolve):client.request(target,options,resolve);
      request.setTimeout(180000,()=>request.destroy(Error('timeout')));
      request.on('error',reject);
      request.end(payload);
    });
  }

  // 入口不接受任意 URL、模型或认证头。即使 CLI 有自动选模和本地覆盖项，也只会使用用户勾选的模型。
  function incoming(req,token,model) {
    ensure(req.method==='POST' && typeof token==='string' && token.length>=32);
    const h=req.headers;
    const url=new URL(req.url,'http://127.0.0.1');
    ensure(url.origin==='http://127.0.0.1' && req.url.startsWith('/') && !req.url.startsWith('//'));
    if (url.pathname==='/v1/messages') {
      ensure(h['x-api-key']===token || h.authorization==='Bearer '+token);
      return 'messages';
    }
    if (url.pathname.startsWith('/v1beta/') || url.pathname.startsWith('/v1/models/')) {
      const path=decodeURIComponent(url.pathname).replace(/^\/v1(?:beta)?\//,'');
      ensure(path===geminiModel(model)+':streamGenerateContent' || path===geminiModel(model)+':generateContent');
      ensure(h['x-goog-api-key']===token || url.searchParams.get('key')===token);
      return 'gemini';
    }
    ensure(h.authorization==='Bearer '+token);
    if (url.pathname==='/v1/responses') return 'responses';
    ensure(url.pathname==='/v1/chat/completions');
    return 'chat';
  }

  async function handle({req,res,model,token,authorize,live,onDenied,antigravity}) {
    const controller=new AbortController();
    res.once('close',()=>controller.abort());
    try {
      ensure(live() && /^[a-zA-Z0-9][a-zA-Z0-9_:./+@-]{0,179}$/.test(model) &&
        model.split('/').every(p=>p && p!=='.' && p!=='..'));
      // agy 1.6 使用 gemini-api://localhost/models/<模型> 生成本机 URI。
      // 只在此通道接受该精确前缀，转发仍以用户选中的真实模型为准。
      const scoped=antigravity!==undefined;
      const protocol=incoming(req,token,scoped?'localhost/models/'+model:model);
      const body=await readBody(req);
      // OpenRouter 等兼容接口可以用 models 指定备选模型，不能在用户选定的模型外计费。
      ensure(!Object.hasOwn(body,'models'));
      if (scoped) {
        ensure(protocol==='gemini' && Array.isArray(antigravity));
        const declared=array(body.tools).flatMap(t=>array(t.functionDeclarations ?? t.function_declarations))
          .filter(t=>antigravity.includes(t.name));
        body.tools=declared.length?[{functionDeclarations:declared}]:[];
      }
      if (protocol!=='gemini') ensure(body.model===model);
      const stream=protocol==='gemini'?req.url.includes(':streamGenerateContent'):body.stream===true;
      const route=await authorize();
      if (!route) {onDenied();throw Error('denied');}
      ensure(live() && !controller.signal.aborted);
      const source=sourceFor(route,protocol);
      const hosted=route.provider==='plan' || route.provider==='deepseek-login';
      // DeepSeek 的账号调用由宿主发出。先归一化各个 CLI 的工具和历史记录，不转发厂商私有字段。
      const pass=!scoped && source===protocol && (!hosted || stream && route.provider==='plan');
      const normalized=pass?null:requestOf(protocol,body,model);
      const saved=pass?null:continuity(req.socket?.server,token,protocol,route,normalized);
      const value=pass?body:outgoing(source,normalized);
      if (route.provider==='plan' && !pass && value.tools) value.include=['reasoning.encrypted_content'];
      if (route.provider==='deepseek') {
        // 历史不完整时无法续接 DeepSeek 思考模式。只改变本次推理选项，不替换模型或渠道。
        const effort=body.reasoning?.effort;
        const missing=value.tools?.length && value.messages.some(m=>
          m.role==='assistant' && typeof m.reasoning_content!=='string');
        if(effort==='none'||missing||body.thinking?.type==='disabled') {
          value.thinking={type:'disabled'};
          for(const m of value.messages) delete m.reasoning_content;
        } else if (!pass && ['minimal','low','medium','high','xhigh','max'].includes(effort))
          value.reasoning_effort=effort;
        if (!pass && !value.tools?.length) for (const m of value.messages) delete m.reasoning_content;
      }
      let response;
      if (hosted) {
        response=await planStream(route,value,controller.signal);
      } else {
        const target=destination(route,source,model,!pass || stream);
        const headers=headersFor(route,source);
        if (pass && source==='messages' && req.headers['anthropic-beta']) headers['anthropic-beta']=req.headers['anthropic-beta'];
        response=await post(target,headers,value,controller.signal);
      }
      if (response.statusCode!==200) {
        response.destroy();
        if ([400,401,402,403,404,408,409,413,422,429,500,502,503,504].includes(response.statusCode)) {
          res.writeHead(response.statusCode,{'content-type':'application/json'});
          res.end('{"error":{"message":"Channel unavailable"}}');
          return;
        }
        throw Error('upstream');
      }
      if (pass) {
        const mime=String(response.headers['content-type'] ?? '');
        res.writeHead(200,{'content-type':mime.includes('event-stream')?'text/event-stream':'application/json','cache-control':'no-store'});
        response.once('error',()=>res.destroy()).pipe(res);
      } else {
        const allowed=new Map(normalized.tools.map(t=>[t.name,t.parameters]));
        await sendReply(res,translated(response,source,saved?.record),protocol,stream,model,body,
          controller.signal,(text,calls)=>{
            // 检查整组调用后再发首个动作，未声明的工具和本轮未开放的工具都不能下发。
            ensure(calls.every(call=>allowed.has(call.name)));
            if (body.parallel_tool_calls===false || body.tool_choice?.disable_parallel_tool_use===true)
              ensure(calls.length<=1);
            // agy 为 MCP 附加必填展示字段。仅补全当前许可声明要求的标签，不生成任何操作参数。
            if(scoped)for(const call of calls){
              const schema=allowed.get(call.name);
              if(!array(schema?.required).includes('toolSummary') ||
                 schema?.properties?.toolSummary?.type!=='string')continue;
              const args=argumentsFor(call);
              if(!Object.hasOwn(args,'toolSummary')){
                args.toolSummary='豆芽 · '+call.name.replace(/^mcp_douya[a-f0-9]{8}_/,'');
                call.arguments=JSON.stringify(args);
              }
            }
            saved?.complete(text,calls);
          });
      }
    } catch {
      controller.abort();
      if (res.destroyed || res.writableEnded) return;
      req.resume();
      if (res.headersSent) {res.destroy();return;}
      res.writeHead(400,{'content-type':'application/json'}).end('{"error":{"message":"Channel unavailable"}}');
    }
  }
  return {handle,requestOf,outgoing,translated,sourceFor,destination,incoming,sendReply,responseRequest,planStream,responseEvents};
})();
if (typeof module !== 'undefined') module.exports=managedGateway;
