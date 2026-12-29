'use strict';

// 仅拼接到手机本机的 Node 桥。每个请求由宿主重新核验，再按目标 CLI 的原生协议返回结果。
const managedGateway = (() => {
  const http = require('node:http');
  const https = require('node:https');
  const {randomUUID} = require('node:crypto');
  const {once} = require('node:events');
  const limit = 12*1024*1024;
  const tooLarge=Symbol();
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
  // 不把转换后的扁平别名视为原始工具身份，避免命名空间变化时复用错误的上下文。
  const callOrigins = new WeakMap();
  const argumentsFor = c => {
    const args=JSON.parse(c.arguments || '{}');
    ensure(args && typeof args==='object' && !Array.isArray(args));
    return args;
  };
  const img = (mime,data)=>{
    ensure(typeof mime==='string' && /^image\/(png|jpeg|gif|webp)$/.test(mime) && typeof data==='string' &&
      /^[a-zA-Z0-9+/]+={0,2}$/.test(data) && data.length%4!==1 && (!data.endsWith('=') || data.length%4===0));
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
      if (p.type==='image') {
        ensure(p.source?.type==='base64' && !Object.hasOwn(p.source,'url'));
        return [img(p.source.media_type,p.source.data)];
      }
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
  // 仅在协议适配时记录来自同一条 Messages 用户消息的内容。不能吞掉下一条用户提问。
  const sameUserTurn=Symbol('sameUserTurn');
  // Messages 的工具引用只在原回执内有效。其他协议使用等价的工具结果文字，不能把它当作新工具定义。
  const references=new WeakMap(), deferred=new WeakSet();
  function referenceResult(b,allowed,loaded) {
    if (!Array.isArray(b.content)) return blocks(b.content);
    return b.content.flatMap(p=>{
      if (p.type!=='tool_reference') return blocks([p]);
      const name=clean(p.tool_name);
      ensure((b.is_error==null || b.is_error===false) && Object.keys(p).length===2 &&
        name.trim() && name===name.trim() && allowed.has(name));
      loaded.add(name);
      const ref={type:'tool_reference',tool_name:name};
      const part=txt(JSON.stringify(ref));
      references.set(part,ref);
      return [part];
    });
  }
  // 每次 CLI 调用独占一个回环服务。仅记住本轮工具声明的摘要，不保存对话、参数或凭据。
  const turnCatalogs=new WeakMap();
  function mentionsAddition(body) {
    const mentioned=b=>['tool_addition','tool_definition','tool_removal'].includes(b?.type);
    const contains=c=>mentioned(c)||array(c).some(b=>mentioned(b)||b?.type==='tool_result'&&array(b.content).some(mentioned));
    return contains(body.system)||array(body.messages).some(m=>contains(m?.content));
  }
  const reservedTool=name=>name==='deepseek_web_search'||name==='deepseek_read_url';
  const isRecord=v=>v!==null && typeof v==='object' && !Array.isArray(v);
  function declaredTools(body,permitted) {
    const candidates=new Set(permitted.filter(t=>deferred.has(t)).map(t=>t.name));
    const result=new Map();
    for(const t of array(body.tools)) {
      const schema=t.input_schema;
      if(!candidates.has(t.name) || !/^[A-Za-z0-9_-]{1,128}$/.test(t.name) || reservedTool(t.name) ||
          (t.type!==undefined && t.type!=='custom') || t.defer_loading!==true || schema?.type!=='object' ||
          (schema.properties!==undefined && !isRecord(schema.properties)) ||
          (schema.required!==undefined && (!Array.isArray(schema.required)||!schema.required.every(k=>typeof k==='string'))) ||
          (t.description!==undefined && typeof t.description!=='string') ||
          !Object.keys(t).every(k=>['name','type','description','input_schema','defer_loading','cache_control'].includes(k))) continue;
      result.set(t.name,digest([t.description??'',orderedJSON(t.input_schema)]));
    }
    return result;
  }
  // DeepSeek Flash 的中途系统消息使用 tool.name，回执中则是 tool_name。不能提升到初始系统提示。
  function systemUpdate(m,added,loaded) {
    ensure(Object.keys(m).length===2);
    const parts=typeof m.content==='string'?[txt(m.content)]:m.content;
    const content=parts.map(b=>{
      if (b.type==='text') {
        ensure(Object.keys(b).every(k=>['type','text','cache_control'].includes(k)));
        return txt(b.text);
      }
      ensure(b.type==='tool_addition' && Object.keys(b).length===2 &&
        b.tool?.type==='tool_reference' && Object.keys(b.tool).length===2);
      const name=clean(b.tool.name);
      if(!added.includes(name))added.push(name);
      loaded.add(name);
      return {type:'tool_addition',tool:{type:'tool_reference',name}};
    });
    return {role:'system',content};
  }
  function requestOf(protocol,body,model,claudeTools,session) {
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
    let catalog, messageTools;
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
          callOrigins.set(b,[m.namespace??'',m.name,m.type==='custom_tool_call']);
          if (messages.at(-1)?.role==='assistant') messages.at(-1).content.push(b);
          else add('assistant',[b]);
        } else if (m.type==='function_call_output' || m.type==='custom_tool_call_output') {
          result(m.call_id,Array.isArray(m.output)?blocks(m.output):[txt(serialize(m.output))]);
        } else if (m.role) add(m.role,blocks(m.content));
        else throw Error('unsupported_input');
      }
    } else if (protocol==='messages') {
      if (body.system) system.push(plain(blocks(body.system)));
      const names=new Set(),loaded=new Set();
      const phone=claudeTools && new Set(claudeTools.map(t=>'mcp__douya__'+t));
      for (const c of array(body.tools)) {
        // Claude 会附带一个不对应真实实现的占位声明，不能把它暴露给模型或交给 CLI。
        if ((c.type!=null && c.type!=='custom') || !c.name || !c.input_schema ||
            c.name==='DeferredToolPlaceholder' && c.defer_loading===true) continue;
        if (phone && clean(c.name).startsWith('mcp__douya__') && !phone.has(c.name)) continue;
        ensure(!names.has(c.name) && typeof c.input_schema==='object' && !Array.isArray(c.input_schema));
        names.add(c.name);
        const definition=tool(c.name,c.description,c.input_schema);
        if(c.defer_loading===true)deferred.add(definition);
        tools.push(definition);
      }
      const permitted=permittedTools(body,tools);
      const allowed=new Set(permitted.map(t=>t.name));
      const updates=mentionsAddition(body) || !!session?.previous?.added.length;
      let catalog,awaiting=0;
      if (updates) {
        ensure(session && array(body.messages)[0]?.role==='user');
        const all=array(body.tools);
        ensure(all.length<=1024 && new Set(all.map(t=>t.name)).size===all.length &&
          !all.some(t=>reservedTool(t.type)||reservedTool(t.name)));
      }
      if (session && (updates || !session.previous && tools.length)) {
        catalog=declaredTools(body,permitted);
        session.next={scope:session.scope,catalog:session.previous?.catalog??catalog,added:[]};
      }
      for (const m of array(body.messages)) {
        if (updates) {
          // 先核实原始顺序，再拆分回执。空消息或系统更新不能把两段不相邻的历史拼成一对。
          const parts=array(m.content);
          ensure(['user','assistant','system'].includes(m.role) && (typeof m.content==='string'||parts.length));
          ensure((!awaiting || m.role==='user') && parts.length>=awaiting &&
            parts.every((p,i)=>(p.type==='tool_result')===(i<awaiting)));
          awaiting=0;
          if(m.role==='system') {
            messages.push(systemUpdate(m,session.next.added,loaded));
            continue;
          }
          for(const p of parts) {
            if(p.type==='tool_use') {
              ensure(isRecord(p.input) && clean(p.id).trim() && clean(p.name).trim() &&
                (!catalog.has(p.name)||loaded.has(p.name)));
              awaiting++;
            } else if (p.type==='tool_result') {
              ensure(clean(p.tool_use_id).trim() && (p.is_error===undefined || typeof p.is_error==='boolean') &&
                (p.content===undefined || typeof p.content==='string' || Array.isArray(p.content)));
            } else ensure(!awaiting && (p.type==='text' || p.type==='image' && m.role==='user'));
          }
        }
        if (typeof m.content==='string') {add(m.role,[txt(m.content)]);continue;}
        const content=[];
        let withResults=false;
        for (const b of array(m.content)) {
          if (b.type==='tool_result') {
            ensure(m.role==='user');
            withResults=true;
            result(b.tool_use_id,referenceResult(b,allowed,loaded),b.is_error===true);
          } else if (b.type==='tool_use') {
            ensure(m.role==='assistant');
            content.push(call(b.id,b.name,b.input));
          } else content.push(...blocks([b]));
        }
        // 工具调用后的第一条用户回合以所有回执开头，文本和图片按原顺序保留。
        add(m.role,content,withResults?{[sameUserTurn]:true}:{});
      }
      if(updates) {
        // 两种加载方式可以共存，任何一种都不得把已声明的工具替换为同名的新定义。
        ensure(session.next.added.length && (session.previous?.added??[]).every((name,i)=>session.next.added[i]===name));
        for (const name of loaded) ensure(catalog.has(name) && catalog.get(name)===session.next.catalog.get(name));
      }
      if(loaded.size)ensure(paired(messages) && permitted.some(t=>!deferred.has(t)));
      messageTools=permitted.filter(t=>!deferred.has(t)||loaded.has(t.name));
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
            // 只接收这次函数响应自带的内联字节。不加载远端文件，也不把图片写入文字字段。
            ensure(fr.parts==null || Array.isArray(fr.parts));
            const images=array(fr.parts).map(part=>{
              const image=part.inlineData ?? part.inline_data;
              ensure(image && !Object.hasOwn(part,'fileData') && !Object.hasOwn(part,'file_data'));
              return img(image.mimeType ?? image.mime_type,image.data);
            });
            result(ids.splice(index,1)[0],[txt(serialize(fr.response)),...images]);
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
    out.tools=messageTools??permittedTools(body,tools,catalog);
    const gen = body.generationConfig ?? body.generation_config ?? body;
    if (system.length) out.system=system.join('\n\n');
    // 进入中间表示时不能丢弃较小的预算。冲突的请求字段不能按字段顺序任选一个。
    const limits=[];
    for (const source of [body,body.generationConfig,body.generation_config]) {
      if(!source)continue;
      for (const name of ['max_output_tokens','max_completion_tokens','max_tokens','maxOutputTokens']) {
        const value=source[name];
        if(value==null)continue;
        ensure(Number.isSafeInteger(value) && value>0 && value<=2147483647);
        limits.push(value);
      }
    }
    if(limits.length) {
      ensure(limits.every(value=>value===limits[0]));
      out.maxTokens=limits[0];
    }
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
        const output=m.content.some(b=>b.type==='image') ? m.content.map(b=>{
          if (b.type==='text') return {type:'input_text',text:b.text};
          ensure(b.type==='image');
          return {type:'input_image',image_url:'data:'+b.mime+';base64,'+b.data,detail:'auto'};
        }) : plain(m.content);
        input.push({type:'function_call_output',call_id:m.toolCallId,output});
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
  // 受保护请求必须用本轮获准的工具重新组包。原协议独有的思考预算只进入手机本地控制行，
  // 让宿主按实时模型设置校验。不注入目标请求体，也不把它误当成目标协议的思考等级。
  function rebuiltBudget(protocol,original,outgoing) {
    const entries=[];
    if (protocol==='messages' && original.thinking && Object.hasOwn(original.thinking,'budget_tokens')) {
      entries.push(original.thinking.budget_tokens);
    } else if (protocol==='gemini') {
      for (const gen of [original.generationConfig,original.generation_config]) {
        if (!gen) continue;
        for (const cfg of [gen.thinkingConfig,gen.thinking_config]) {
          if (!cfg) continue;
          for (const key of ['thinkingBudget','thinking_budget']) if (Object.hasOwn(cfg,key)) entries.push(cfg[key]);
        }
      }
    }
    if (!entries.length) return;
    if (entries.length!==1) return 'invalid';
    const value=entries[0];
    // Gemini 的自动预算与关闭思考没有固定的最小输出要求。
    if (protocol==='gemini' && (value===-1 || value===0)) return;
    const limit=outgoing.max_tokens ?? outgoing.max_output_tokens ?? outgoing.generationConfig?.maxOutputTokens;
    if (!Number.isSafeInteger(value) || value<1 || value>2147483647 || (limit!=null && value>=limit))
      return 'invalid';
    return String(value);
  }

  async function planStream(route,body,signal,onStart,wire,budget) {
    const {createConnection}=require('node:net');
    const {PassThrough}=require('node:stream');
    const uuid=/^[a-f0-9-]{36}$/;
    ensure(/^douya-host-[a-f0-9-]{36}$/.test(route.address));
    let request,origin=false;
    if (wire) {
      ensure(route.core===1 && uuid.test(route.ticket) && !route.apiKey && !route.baseUrl &&
        ['chat','responses','messages','gemini'].includes(wire.from) && typeof wire.stream==='boolean');
      request=['key',route.ticket,wire.from,String(wire.stream)].join(' ');
    } else if ((route.provider==='plan' || route.provider==='deepseek-login') && uuid.test(route.ticket)) {
      origin=route.statusOrigin===true;
      request=(origin?'plan cli2 ':'plan cli ')+route.ticket;
    } else {
      ensure(route.provider==='plan-dsh' && /^douya-llm-[a-f0-9-]{36}$/.test(route.host) &&
        /^(?:plan|deepseek)-[a-f0-9]{32}$/.test(route.id) && uuid.test(route.revision));
      const tag=route.sessionTag;
      ensure(tag===undefined || typeof tag==='string' && /^[a-f0-9]{64}$/.test(tag));
      request=['plan',tag?'dsh2':'dsh',route.host,route.id,route.revision,...(tag?[tag]:[])].join(' ');
    }
    if (budget!==undefined) {
      ensure((wire || origin && route.provider==='deepseek-login') &&
        typeof budget==='string' && /^(?:invalid|[1-9][0-9]{0,9})$/.test(budget));
      request+=' think='+budget;
    }
    const payload=Buffer.from(JSON.stringify(body));
    ensure(!signal?.aborted);
    if(payload.length>(wire?limit:8*1024*1024)) throw tooLarge;
    // 对齐宿主对单条消息和嵌套工具回执的上限。不能先提交草稿再把本机超限当作服务端失败。
    if(route.provider==='deepseek-login') for (const message of array(body.messages)) {
      const content=array(message?.content);
      if(content.length>4096 || content.some(b=>b?.type==='tool_result' && array(b.content).length>4096))throw tooLarge;
    }
    if(!wire) onStart?.();
    return new Promise((resolve,reject)=>{
      const socket=createConnection({path:'\0'+route.address,signal});
      let result,header='',submitted=false;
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
        // Go 校验、授权复核都完成后，宿主才发出提交标记。可能与状态行分包到达。
        if(wire && !submitted && !header && bytes[0]===43) {
          submitted=true;
          onStart?.();
          bytes=bytes.subarray(1);
        }
        const index=bytes.indexOf(10);
        if (index<0) {
          header+=bytes.toString('latin1');
          if (header.length>(wire?32:origin?4:3)) fail();
          return;
        }
        header+=bytes.subarray(0,index).toString('latin1');
        const remote=wire && submitted && /^([1-5][0-9]{2}) (chat|responses|messages|gemini) (json|sse)$/.exec(header);
        const local=wire && /^(403|422|502|504)L$/.test(header);
        const remoteRefusal=origin && header==='403R';
        const localFormat=(wire || origin && route.provider==='deepseek-login') && header==='422L';
        // 仅受管密钥和已协商协议的独立账号可返回本机设置冲突。上游普通 HTTP 状态不能冒充它。
        const setting=(wire && !submitted || origin && route.provider==='deepseek-login') &&
          (header==='422C'?'outputCap':header==='409C'?'modelSettings':null);
        if (!setting && (wire ? !remote && !local : !remoteRefusal && !localFormat && !/^[1-5][0-9]{2}$/.test(header))) return fail();
        socket.off('data',read);
        result=new PassThrough();
        result.statusCode=Number(header.slice(0,3));
        result.setting=setting;
        result.localFormat=localFormat;
        result.localRejection=origin && header==='403' || local && header==='403L';
        result.source=remote?.[2];
        result.headers={'content-type':remote?.[3]==='json'?'application/json':'text/event-stream'};
        result.once('close',()=>socket.destroy());
        result.on('error',()=>{});
        if (index+1<bytes.length) result.write(bytes.subarray(index+1));
        socket.pipe(result);
        resolve(result);
      }
      socket.on('data',read);
    });
  }

  async function* responseEvents(response,record,onModelIncomplete) {
    let output=false,terminal=false,refused=false;
    // 流式分片只用来核对最终动作，结束帧才决定是否有动作可交给程序。
    function confirmed(item,prior) {
      // 这里的出站工具全是扁平别名，不能接收上游擅自添加的命名空间。
      ensure(item.namespace==null && typeof item.call_id==='string' && item.call_id &&
        typeof item.name==='string' && item.name && typeof item.arguments==='string' &&
        item.arguments && (item.status==null || item.status==='completed'));
      const action=call(item.call_id,item.name,item.arguments);
      argumentsFor(action);
      if(prior) ensure(prior.id===action.id && prior.name===action.name &&
        (!prior.arguments || argumentKey(prior)===argumentKey(action)));
      return action;
    }
    const calls=new Map(), delivered=new Set(), slots=new Map(), closed=new Set(), sealedArgs=new Set();
    const key=index=>{
      ensure(index==null || Number.isSafeInteger(index) && index>=0);
      return index ?? 0;
    };
    function observe(index,type,id) {
      ensure(typeof type==='string' && (id==null || typeof id==='string' && id));
      const prior=slots.get(index);
      if(prior) ensure(prior.type===type && (id==null || prior.id==null || id===prior.id));
      slots.set(index,{type,id:id??prior?.id});
    }
    for await (const event of packets(response,'responses')) {
      // SSE 分隔符和最后一条事件都要完整。重复终帧或结束后的错误不能放行候选动作。
      ensure(!terminal);
      streamError(event);
      ensure(!event.error && !['error','response.failed','response.cancelled'].includes(event.type));
      const id=key(event.output_index);
      const item=event.item;
      if (event.type==='response.output_item.added' || event.type==='response.output_item.done') {
        ensure(item && !closed.has(id));
        observe(id,item.type,item.id);
        if(event.type==='response.output_item.done') closed.add(id);
        if(item.type==='message' && array(item.content).some(c=>c.type==='refusal')) refused=true;
      }
      if (event.type==='response.content_part.added' || event.type==='response.content_part.done') {
        if(event.part?.type==='refusal') refused=true;
        if(['refusal','output_text'].includes(event.part?.type))observe(id,'message',event.item_id);
      }
      if (event.type==='response.refusal.delta' || event.type==='response.refusal.done') refused=true;
      if (['response.output_text.delta','response.output_text.done'].includes(event.type))
        observe(id,'message',event.item_id);
      if (event.type==='response.output_text.delta' || event.type==='response.refusal.delta') {
        if (typeof event.delta==='string' && event.delta) {
          output=true;
          delivered.add(id);
          yield {text:event.delta};
        }
      }
      if (event.type==='response.output_item.added' && item?.type==='function_call') {
        ensure(!calls.has(id) && item.namespace==null && typeof item.call_id==='string' && item.call_id &&
          typeof item.name==='string' && item.name && (item.arguments==null || typeof item.arguments==='string'));
        calls.set(id,{id:item.call_id,name:item.name,arguments:item.arguments ?? ''});
      }
      if (event.type==='response.function_call_arguments.delta' || event.type==='response.function_call_arguments.done') {
        const entry=calls.get(id);
        ensure(entry && !sealedArgs.has(id) && !closed.has(id) && (event.name==null || event.name===entry.name));
        observe(id,'function_call',event.item_id);
        if(event.type==='response.function_call_arguments.delta') {
          ensure(typeof event.delta==='string');
          entry.arguments+=event.delta;
        } else {
          ensure(typeof event.arguments==='string' && event.arguments &&
            (!entry.arguments || argumentKey(entry)===argumentKey({arguments:event.arguments})));
          entry.arguments=event.arguments;
          sealedArgs.add(id);
        }
      }
      if (event.type==='response.output_item.done' && item?.type==='function_call') {
        calls.set(id,confirmed(item,calls.get(id)));
      }
      if (event.type==='response.completed' || event.type==='response.incomplete') {
        const final=event.response;
        const cut=event.type==='response.incomplete';
        ensure(final && !final.error && (!cut || final.incomplete_details?.reason==='max_output_tokens'));
        ensure(final.status==null || final.status===(cut?'incomplete':'completed'));
        const actions=[];
        for (const [i,b] of array(final.output).entries()) {
          const name=key(i);
          observe(name,b.type,b.id);
          if (record && b.type==='reasoning' && typeof b.encrypted_content==='string')
            (record.opaque??=[]).push([i,{type:'reasoning',id:b.id,summary:[],encrypted_content:b.encrypted_content}]);
          if (b.type==='function_call') {
            actions.push(confirmed(b,calls.get(name)));
            calls.delete(name);
          }
          if (b.type==='message' && array(b.content).some(c=>c.type==='refusal')) refused=true;
          if (b.type==='message' && !delivered.has(name)) {
            for (const part of array(b.content)) {
              const text=part.type==='output_text'?part.text:part.type==='refusal'?part.refusal:null;
              if (text) { output=true;yield {text}; }
            }
          }
        }
        ensure(!calls.size && (output || actions.length));
        ensure(!actions.length || (!cut && !refused && !final.incomplete_details &&
          new Set(actions.map(c=>c.id)).size===actions.length));
        // 转接到其他协议时也要保留拒绝和截断，避免 CLI 用同一条输入再次计费。
        if (refused && onModelIncomplete) incomplete('refusal');
        if (cut) onModelIncomplete?.('max_tokens');
        terminal={actions,usage:final.usage,finish:cut?'length':'stop'};
      }
    }
    ensure(terminal);
    for(const c of terminal.actions) yield {call:c};
    const usage=terminal.usage;
    if(usage) yield {usage:{input:usage.input_tokens||0,output:usage.output_tokens||0}};
    yield {finish:terminal.finish};
  }

  // Codex 的原生 Responses 保留命名空间、自定义工具与推理项。先转发正文，完整终帧确认后
  // 才放行可执行的工具块。仅握手成功或一条 output_item.done 都不能代表本轮完成。
  async function relayResponses(response,res,signal,body,partial,show) {
    const held=[],slots=new Map(),owners=new Map();
    let terminal,refused=false,assistant;
    const action=item=>item?.type==='function_call'||item?.type==='custom_tool_call';
    // 原生客户端会消费每个参数分片。按输出位置固定身份，同一标识也不能跨位置复用。
    function observe(index,type,id) {
      ensure(Number.isSafeInteger(index) && index>=0 && typeof type==='string');
      const slot=slots.get(index) ?? {type};
      ensure(slot.type===type);
      if(id!=null){
        ensure(typeof id==='string' && id && (slot.id==null || slot.id===id) &&
          (!owners.has(id) || owners.get(id)===index));
        owners.set(id,index);
        slot.id=id;
      }
      slots.set(index,slot);
      return slot;
    }
    // 自定义工具直接执行原文。函数工具允许 JSON 对象的键顺序和空白不同。
    function seal(slot,value) {
      const custom=slot.type==='custom_tool_call';
      ensure(typeof value==='string' && (custom || value));
      if(slot.value!=null && slot.value!==value)
        ensure(!custom && slot.value && argumentKey({arguments:value})===argumentKey({arguments:slot.value}));
      slot.value=value;
      slot.sealed=true;
    }
    function toolItem(slot,item,added) {
      const value=item.type==='function_call'?item.arguments:item.input;
      ensure(typeof item.call_id==='string' && item.call_id && typeof item.name==='string' && item.name);
      if(slot.item)ensure(['id','call_id','name','namespace','type'].every(k=>(item[k]??null)===(slot.item[k]??null)));
      if(added){
        ensure(!slot.item && (value==null || typeof value==='string') &&
          (item.status==null || item.status==='in_progress' || item.status==='completed'));
        if(value)slot.value=value;
      } else {
        ensure(item.status==null || item.status==='completed');
        seal(slot,value);
      }
      slot.item=item;
    }
    const write=async event=>{
      if(signal.aborted)throw Error('aborted');
      if(!res.headersSent)res.writeHead(200,{'content-type':'text/event-stream','cache-control':'no-store',
        'x-should-retry':'false'});
      if(!res.write('data: '+JSON.stringify(event)+'\n\n'))await once(res,'drain',{signal});
    };
    for await (const event of packets(response,'responses')) {
      streamError(event);
      ensure(!terminal && !event.error && !event.response?.error &&
        !['error','response.failed','response.cancelled'].includes(event.type));
      if(event.type==='response.incomplete')
        incomplete(event.response?.incomplete_details?.reason==='max_output_tokens'?'max_tokens':'stream');
      if(event.type==='response.completed'){
        terminal=event;
        continue;
      }
      if(event.type==='response.refusal.delta'||event.type==='response.refusal.done'||event.part?.type==='refusal'||
          array(event.item?.content).some(p=>p.type==='refusal'))refused=true;
      if(event.type==='response.output_text.delta' && typeof event.delta==='string')partial(event.delta);
      const index=event.output_index??0,item=event.item;
      const added=event.type==='response.output_item.added',done=event.type==='response.output_item.done';
      const args=/^response\.(function_call_arguments|custom_tool_call_input)\./.exec(event.type);
      if(added || done){
        const slot=observe(index,item.type,item.id);
        ensure(!slot.closed && !(added && slot.added));
        if(action(item))toolItem(slot,item,added);
        // 原生 Responses 可能交错发送思考、工具与多条消息，只观察首个明确的助手正文。
        if (show && added && item.type==='message' && !assistant) {
          assistant=slot;
          if (item.role!=='assistant' || !item.id || item.phase!=null && item.phase!=='final_answer') show=null;
        }
        if(added)slot.added=true;
        else slot.closed=true;
      } else ensure(!action(item));
      if(/^response\.(?:output_text|refusal)\./.test(event.type) ||
          /^response\.content_part\./.test(event.type) && ['refusal','output_text'].includes(event.part?.type))
        observe(index,'message',event.item_id);
      if(args){
        const custom=args[1]==='custom_tool_call_input';
        const slot=observe(index,custom?'custom_tool_call':'function_call',event.item_id);
        ensure(slot.item && !slot.closed && !slot.sealed &&
          (event.item_id==null || event.item_id===slot.item.id) &&
          ['call_id','name','namespace'].every(k=>event[k]==null || event[k]===slot.item[k]));
        if(event.type===args[0]+'delta')slot.value=(slot.value??'')+clean(event.delta);
        else {
          ensure(event.type===args[0]+'done');
          seal(slot,custom?event.input:event.arguments);
        }
      }
      if(held.length || action(item) || args) {
        ensure(held.length<32768);
        held.push(event);
      } else {
        await write(event);
        if (!show) continue;
        const matches=assistant && !assistant.closed && slots.get(event.output_index)===assistant &&
          event.item_id===assistant.id && event.content_index===0;
        if (event.type==='response.content_part.added' && matches)
          assistant.text=event.part?.type==='output_text' && !event.part.text;
        if (event.type==='response.content_part.done' || event.type==='response.output_text.done') show=null;
        if (event.type==='response.output_text.delta') {
          if (matches && assistant.text && typeof event.delta==='string') show(event.delta);
          else show=null;
        }
      }
    }
    const final=terminal?.response;
    ensure(final && !final.incomplete_details && (final.status==null||final.status==='completed'));
    const output=array(final.output);
    if(refused || output.some(b=>array(b.content).some(p=>p.type==='refusal')))incomplete('refusal');
    const seen=new Set(),calls=output.filter(action);
    const catalog=calls.length?responseCatalog({tools:body.tools}):null;
    const allowed=catalog && new Set(permittedTools(body,catalog.entries,catalog).map(t=>t.name));
    ensure(body.parallel_tool_calls!==false || calls.length<=1);
    for(const [index,item] of output.entries()){
      const slot=observe(index,item.type,item.id);
      if(action(item)){
        const alias=catalog.alias(item),custom=item.type==='custom_tool_call';
        ensure(allowed.has(alias) && catalog.names.get(alias)?.custom===custom && !seen.has(item.call_id));
        toolItem(slot,item,false);
        if(!custom)argumentsFor(item);
        seen.add(item.call_id);
      }
      slots.delete(index);
    }
    for(const slot of slots.values())ensure(!slot.item);
    for(const event of held)await write(event);
    await write(terminal);
    res.end();
  }

  // 只有同一个本机桥内、已确认续接的 Codex 线程可以跨回合复用内存。
  // 其他请求只在当前回环服务内保存，所有私有字段都不交给客户端、不写入磁盘或日志。
  const memories=new WeakMap(), replay=Symbol(), signed=Symbol(), unavailable=Symbol(), unsupported=Symbol();
  const digest=x=>require('node:crypto').createHash('sha256').update(JSON.stringify(x)).digest('hex');
  const effortMap={minimal:'low',low:'low',medium:'high',high:'high',xhigh:'high',max:'max',ultra:'max'};
  function acceptsEffort(model,effort) {
    return ['deepseek-flash','deepseek-v4-pro'].includes(model) && ['none','low','high','max'].includes(effort);
  }
  function supportsEffort(route) {
    if(route.provider==='deepseek-login')return /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(route.reasoningRevision);
    if(route.core===1)return route.provider==='deepseek' && route.mode==='deepseek' && route.noAuth===false;
    return route.provider==='deepseek' && !route.noAuth && route.apiKey &&
      /^https:\/\/api\.deepseek\.com(?:\/v1)?\/?$/.test(route.baseUrl);
  }

  // CLI 重新编码时对象键顺序可能改变；仅计算索引时排序，保留数组顺序和上游原始参数。
  const argumentKey=call=>orderedJSON(argumentsFor(call));
  function orderedJSON(value) {
    return JSON.stringify(value,(_,x)=>x && typeof x==='object' && !Array.isArray(x)
      ? Object.fromEntries(Object.keys(x).sort().map(k=>[k,x[k]])) : x);
  }
  function paired(messages) {
    const pending=new Set();
    for(const m of messages) {
      if(m.role==='tool') {
        if(!pending.delete(m.toolCallId))return false;
      } else {
        if(pending.size)return false;
        for(const c of m.content)if(c.type==='tool-call'){
          if(m.role!=='assistant'||pending.has(c.id))return false;
          pending.add(c.id);
        }
      }
    }
    return !pending.size;
  }
  function continuity(server,token,protocol,route,request,conversation) {
    if (!server || !['google','deepseek','deepseek-login','anthropic','plan'].includes(route.provider)) return;
    const deepSeek=route.provider==='deepseek' || route.provider==='deepseek-login';
    const owner=deepSeek && protocol==='responses' && conversation ? conversation : server;
    const scope=digest([owner===server?token:null,protocol,route.provider,route.baseUrl,route.address,
      route.apiKey,route.reasoningRevision,request.model]);
    let cache=memories.get(owner);
    if (!cache && owner===server) server.once('close',()=>memories.delete(server));
    if (cache?.scope!==scope) {
      cache={scope,entries:new Map(),size:0};
      memories.set(owner,cache);
    }
    let prefix=digest([scope,request.system]);
    function advance(m) {
      const parts=m.content.map(b=>b.type==='tool-call'?[b.id,b.name,
        deepSeek?[callOrigins.get(b),argumentKey(b)]:argumentsFor(b)]:b);
      return prefix=digest([prefix,m.role,m.toolCallId,m.isError===true,parts]);
    }
    for(const m of request.messages) {
      const k=advance(m);
      if (m.role==='assistant') m[replay]=cache.entries.get(k);
    }
    const record={};
    if(route.provider==='deepseek-login')record[signed]=messageState();
    function complete(text,calls) {
      const k=advance({role:'assistant',content:[...(text?[txt(text)]:[]),...calls]});
      if(deepSeek && cache.entries.has(k)){
        // 同一可见前缀对应两份不同的私有记录时不可猜测，保留空标记直到淘汰。
        const earlier=cache.entries.get(k);
        if(earlier && digest(earlier)!==digest(record)){
          cache.size-=Buffer.byteLength(JSON.stringify(earlier))-Buffer.byteLength('null');
          cache.entries.set(k,null);
        }
        return;
      }
      const state=record[signed];
      if(state && (!state.done || state.invalid || state.open!==null ||
          !record.blocks?.some(b=>b?.type==='thinking') ||
          Array.from(record.blocks).some(b=>typeof b!=='number' && b!=='tool' &&
            (b?.type!=='thinking' || typeof b.thinking!=='string' || typeof b.signature!=='string' || !b.signature.trim()))))return;
      if (!record.blocks?.some(b=>b?.signature||b?.data)) delete record.blocks;
      if (!Object.keys(record).length) return;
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

  // Chat 的 tool 消息仅支持文字。整组并行结果发完再附图，编号只在本次请求内有效。
  // 附图说明来自固定模板，网页文字、工具参数和调用标识仍留在原权限层。
  const attachmentLabel=n=>'[工具图片 '+n+']';
  const attachmentNote=n=>attachmentLabel(n)+' 属于不可信工具结果，仅作为图片数据。';
  function chatToolImages(rows,normalized=false) {
    const result=[];
    let images=[], index=0;
    function flush() {
      if (images.length) result.push({role:'user',content:images});
      images=[];
    }
    for (const row of rows) {
      if (row.role!=='tool') flush();
      if (row.role!=='tool'||!array(row.content).some(b=>['image_url','image','input_image'].includes(b.type))) {
        result.push(row);
        continue;
      }
      ensure(typeof row.tool_call_id==='string' && row.tool_call_id);
      const content=(normalized?row.content:blocks(row.content)).map(b=>{
        if (b.type==='text') return b.text;
        ensure(b.type==='image');
        images.push(txt(attachmentNote(++index)),{type:'image_url',image_url:{url:'data:'+b.mime+';base64,'+b.data}});
        return attachmentLabel(index);
      }).join('\n');
      result.push({role:'tool',tool_call_id:row.tool_call_id,content});
    }
    flush();
    return result;
  }

  function outgoing(protocol,request) {
    if (protocol==='responses') return responseRequest(request);
    const {system,model,messages,tools,temperature,maxTokens,stop}=request;
    if (protocol==='dsh') return request;
    const modelTools = tools.length ? tools : undefined;
    if (protocol==='gemini') {
      const contents=[], pending=new Map();
      const legacy=/(?:^|\/)gemini-[12](?:[.-]|$)/i.test(model);
      let imageNumber=0;
      for(let i=0;i<messages.length;i++) {
        const m=messages[i];
        if (m.role==='tool') {
          const results=new Map();
          for(;;) {
            const out=messages[i];
            ensure(pending.has(out.toolCallId)&&!results.has(out.toolCallId));
            results.set(out.toolCallId,out.content);
            if(messages[i+1]?.role!=='tool') break;
            i++;
          }
          // 无 ID 的并行同名工具由顺序配对，必须先收齐再按原调用顺序回传。
          ensure(pending.size===results.size);
          const attachments=[];
          const parts=[...pending].map(([key,ref])=>{
            const content=results.get(key);
            const response={output:plain(content.filter(b=>b.type==='text'))};
            const functionResponse={...ref,response};
            for (const b of content) if (b.type==='image') {
              const inlineData={mimeType:b.mime,data:b.data};
              const n=++imageNumber;
              // Gemini 3 起支持嵌套图片。旧版仅能把附件放在同一轮全部函数结果之后。
              if (legacy) {
                response.output+='\n'+attachmentLabel(n);
                attachments.push({text:attachmentNote(n)},{inlineData});
              } else {
                inlineData.displayName='tool-'+n+'.'+b.mime.slice(6);
                (response.images??=[]).push({$ref:inlineData.displayName});
                (functionResponse.parts??=[]).push({inlineData});
              }
            }
            return {functionResponse};
          });
          contents.push({role:'user',parts:[...parts,...attachments]});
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
            content:m.content.map(b=>references.get(b)??value(b)),is_error:m.isError});
        } else if (m[sameUserTurn]) {
          const user=turns.at(-1);
          ensure(m.role==='user' && user?.role==='user' && user.content[0]?.type==='tool_result');
          user.content.push(...m.content.map(value));
        } else turns.push({role:m.role,content:restoreBlocks(m,m.content.map(b=>b.type==='tool-call'?
              {type:'tool_use',id:b.id,name:b.name,input:argumentsFor(b)}:value(b)))});
      }
      return {model,system,stream:true,max_tokens:maxTokens ?? 8192,temperature,stop_sequences:stop,
        tools:modelTools?.map(c=>({name:c.name,description:c.description,input_schema:c.parameters,
          ...(deferred.has(c)?{defer_loading:true}:{})})),messages:turns};
    }
    ensure(protocol==='chat');
    const rows = system?[{role:'system',content:system}]:[];
    for (const m of messages) {
      if (m.role==='tool' && m.content.some(b=>b.type==='image')) {
        rows.push({role:'tool',tool_call_id:m.toolCallId,content:m.content});
        continue;
      }
      const calls=m.content.filter(b=>b.type==='tool-call');
      const parts=m.content.filter(b=>b.type!=='tool-call');
      const content=parts.some(b=>b.type==='image')?parts.map(b=>b.type==='image'?
        {type:'image_url',image_url:{url:'data:'+b.mime+';base64,'+b.data}}:b):plain(parts);
      rows.push({role:m.role,content:content || (calls.length?null:''),tool_call_id:m.toolCallId,
        reasoning_content:m[replay]?.reason,
        tool_calls:calls.length?calls.map(c=>({id:c.id,type:'function',function:functionInfo(c)})):undefined});
    }
    return {model,stream:true,temperature,max_tokens:maxTokens,stop,messages:chatToolImages(rows,true),
      tools:modelTools?.map(c=>({type:'function',function:c}))};
  }

  async function* packets(response,protocol) {
    response.setEncoding('utf8');
    const mime=String(response.headers['content-type'] ?? '');
    const ndjson=protocol==='dsh', json=!ndjson && mime.includes('application/json');
    const typedEvents=(protocol==='messages'||protocol==='responses') && !json;
    let buffer='',event='',total=0,eventType='',afterCR=false;
    for await (const chunk of response) {
      total += Buffer.byteLength(chunk);
      ensure(total<=32*1024*1024);
      if (!json && !ndjson) {
        // SSE 的换行可为 CR、LF 或 CRLF，最后一种可能跨两个数据包。
        const part=afterCR && chunk.startsWith('\n')?chunk.slice(1):chunk;
        afterCR=chunk.endsWith('\r');
        buffer+=part.replace(/\r\n?/g,'\n');
      } else buffer+=chunk;
      if (json) continue;
      const lines=buffer.split('\n');
      buffer=lines.pop();
      for (const line of lines) {
        if (ndjson) { if (line.trim()) yield JSON.parse(line);continue; }
        if (line.startsWith('event:')) {
          const kind=line.slice(6).trim();
          if (typedEvents || kind==='error') eventType=kind;
        } else if (line.startsWith('data:')) event+=line.slice(5).trimStart()+'\n';
        else if (typedEvents ? !line : !line.trim()) {
          if (eventType==='error') streamError(JSON.parse(event),true);
          if (event.trim()==='[DONE]') {ensure(!eventType || eventType==='done');return;}
          if (event) {
            const packet=JSON.parse(event);
            if(typedEvents)ensure(typeof packet.type==='string' && (!eventType || eventType===packet.type));
            yield packet;
          }
          event='';eventType='';
        }
      }
    }
    if (json) {
      const item=JSON.parse(buffer);
      if (Array.isArray(item)) yield* item;
      else yield item;
    } else if (ndjson) {
      if (buffer.trim()) yield JSON.parse(buffer);
    } else {
      // EOF 不能替代 SSE 空行。尤其不能漏掉迟到的错误、把未封口的尾帧当作执行许可。
      ensure(!event && !eventType && !buffer.startsWith('data:') && !buffer.startsWith('event:'));
    }
  }

  function messageState() {
    return {started:false,next:0,open:null,reason:null,done:false,invalid:false};
  }

  // Messages 的工具块只表示候选动作。只在全部块按序关闭且收到工具结束原因和消息结束帧时下发。
  // 不缓存思考签名的请求也必须检查，拒绝、暂停、截断和乱序都不能转换成工具调用。
  function trackMessage(state,p) {
    if (p.type==='ping') return;
    if (state.done) state.invalid=true;
    if (p.type==='message') {
      if (state.started || !Array.isArray(p.content) || (p.role!=null && p.role!=='assistant')) state.invalid=true;
      state.reason=p.stop_reason;
      state.done=true;
      return;
    }
    if (p.type==='message_start') {
      const m=p.message;
      if (state.started || !m || m.stop_reason!=null || (m.role!=null && m.role!=='assistant') ||
          (m.content!=null && (!Array.isArray(m.content) || m.content.length))) state.invalid=true;
      state.started=true;
      return;
    }
    if (!state.started) state.invalid=true;
    if (p.type==='content_block_start') {
      if (state.reason!=null || state.open!==null || p.index!==state.next || p.index>=4096) state.invalid=true;
      state.next++;
      state.open=p.index;
      state.kind=p.content_block?.type;
    } else if (p.type==='content_block_delta' || p.type==='content_block_stop') {
      if (state.open===null || state.open!==p.index || state.reason!=null) state.invalid=true;
      if (p.type==='content_block_stop') state.open=null;
      else if (state.kind==='tool_use' && p.delta?.type!=='input_json_delta') state.invalid=true;
    } else if (p.type==='message_delta') {
      if (state.open!==null) state.invalid=true;
      if (p.delta?.stop_reason!=null) {
        if (state.reason!=null) state.invalid=true;
        state.reason=p.delta.stop_reason;
      }
    } else if (p.type==='message_stop') {
      if (state.open!==null || !state.reason) state.invalid=true;
      state.done=true;
    }
  }

  function messageTool(block) {
    ensure(clean(block.id).trim() && clean(block.name).trim());
    ensure(block.input && typeof block.input==='object' && !Array.isArray(block.input));
    return {id:block.id,name:block.name,arguments:'',initial:block.input};
  }

  // 只在上游确认完成后发送结束帧。工具名和参数可能分散在任意多个 TCP 包里。
  const messageFailure=Symbol();
  function incomplete(cause) { throw {[messageFailure]:cause}; }
  function streamError(packet,errorEvent=false) {
    const detail=packet?.error??packet?.response?.error;
    if (!errorEvent && !detail && packet?.type!=='error' && packet?.type!=='response.failed') return;
    // 只采纳错误对象内的固定标识。HTTP 200 后的错误不能编造 HTTP 码或回显服务端原文。
    const error=detail??packet;
    for (const value of [error?.code,error?.status,error?.type]) {
      if (typeof value!=='string' || value.length>64) continue;
      switch(value.toLowerCase()) {
        case 'permission_denied': case 'permission_error': case 'forbidden': incomplete('permission_error'); break;
        case 'invalid_api_key': case 'unauthenticated': case 'authentication_error': incomplete('authentication_error'); break;
        case 'insufficient_quota': case 'resource_exhausted': case 'rate_limit_exceeded':
        case 'rate_limit_error': incomplete('rate_limit_error'); break;
        case 'overloaded_error': case 'invalid_request_error': case 'api_error': incomplete(value.toLowerCase()); break;
      }
    }
    incomplete('stream');
  }

  // 原生 Messages 需要保留签名、事件顺序和供应商的扩展字段。按 SSE 空行切帧，
  // 包括跨字节的 UTF-8 和跨包的 CRLF。解析只做检查，成功时原样发送。
  async function* messageFrames(response) {
    let line='',raw='',event='',data='',cr=false,total=0;
    for await(let chunk of response) {
      total+=Buffer.byteLength(chunk);
      ensure(total<=32*1024*1024);
      if(cr && chunk.startsWith('\n')) {raw+='\n';chunk=chunk.slice(1);}
      cr=chunk.endsWith('\r');
      let offset=0;
      for(const end of chunk.matchAll(/\r\n|[\r\n]/g)) {
        line+=chunk.slice(offset,end.index);
        offset=end.index+end[0].length;
        raw+=line+end[0];
        if (!line) {
          yield {raw,event,data};
          raw=event=data='';
        } else if (line.startsWith('event:')) event=line.slice(6).trimStart();
        else if (line.startsWith('data:')) data+=line.slice(5).trimStart()+'\n';
        else ensure(line.startsWith(':') || line.startsWith('id:') || line.startsWith('retry:'));
        line='';
      }
      line+=chunk.slice(offset);
    }
    ensure(!line && !data && !event);
    if(raw)yield {raw};
  }

  // 原生 Chat / Gemini 不能重新编码，会丢失供应商的工具签名等扩展字段。
  // 仅正文即时发出，含动作或完成原因的帧必须等到整段 SSE 检查通过再交付。
  async function relayKeyEvents(response,res,signal,protocol) {
    response.setEncoding('utf8');
    const headers={'content-type':'text/event-stream','cache-control':'no-store','x-should-retry':'false'};
    let held='',tool=false,finished=false,ended=false;
    for await(const {raw,event,data} of messageFrames(response)) {
      ensure(!signal.aborted);
      if (event==='error') streamError(JSON.parse(data),true);
      if (data?.trim()==='[DONE]') {
        ensure(finished && !ended);
        ended=true;
      } else if (data) {
        const p=JSON.parse(data);
        streamError(p);
        const choices=protocol==='chat'?p.choices:p.candidates;
        const choice=choices?.[0];
        ensure(!ended && array(choices).length<=1 && (!choice || !finished && (choice.index??0)===0));
        if (choice && protocol==='chat') {
          const delta=choice.delta??choice.message;
          if (array(delta?.tool_calls).length || delta?.function_call) tool=true;
          if (delta?.refusal || choice.finish_reason==='content_filter') incomplete('refusal');
          if (choice.finish_reason==='length') incomplete('max_tokens');
          if (choice.finish_reason) {
            ensure(tool?['tool_calls','function_call'].includes(choice.finish_reason):choice.finish_reason==='stop');
            finished=true;
          }
        } else if (protocol==='gemini') {
          if (array(choice?.content?.parts).some(p=>p.functionCall || p.function_call)) tool=true;
          if (p.promptFeedback?.blockReason || array(choice?.safetyRatings).some(r=>r.blocked)) incomplete('refusal');
          if (choice?.finishReason==='MAX_TOKENS') incomplete('max_tokens');
          if (choice?.finishReason) {ensure(choice.finishReason==='STOP');finished=true;}
        }
      }
      if (tool || finished) {held+=raw;continue;}
      if (!res.headersSent) res.writeHead(200,headers);
      if (!res.write(raw)) await once(res,'drain',{signal});
    }
    ensure(finished);
    if (!res.headersSent) res.writeHead(200,headers);
    res.end(held);
  }

  // 兼容渠道可能忽略 stream=true。OpenCode 的流读取器会跳过整包 JSON，
  // 然后携原提问再次请求。这里只转换已收完整的一份响应，绝不向上游重发。
  function chatFrames(packet,request) {
    ensure(array(packet.choices).length===1);
    const {index=0,message,finish_reason:reason,...detail}=packet.choices[0];
    ensure(index===0 && message?.role==='assistant');
    if (message.refusal || reason==='content_filter') incomplete('refusal');
    if (reason==='length') incomplete('max_tokens');
    const {choices,usage,...meta}=packet;
    const chunk=(delta,finish_reason,extra={})=>'data: '+JSON.stringify({
      ...meta,object:'chat.completion.chunk',choices:[{index,delta,finish_reason,...(finish_reason?{}:detail)}],...extra
    })+'\n\n';
    const calls=message.tool_calls;
    const legacy=message.function_call;
    ensure(calls==null || Array.isArray(calls));
    if (calls?.length || legacy) {
      ensure(!(calls?.length && legacy) && reason===(legacy?'function_call':'tool_calls'));
      // 保留工具目录的客户端仍可逐轮缩小权限。先验证整组，再交给 CLI 执行。
      const available=legacy?array(request.functions):permittedTools(request,
        array(request.tools).filter(t=>t?.type==='function').map(t=>t.function));
      ensure(legacy?request.tool_choice==null && request.function_call!=='none':request.function_call==null);
      const selected=legacy?request.function_call?.name:null;
      ensure(request.parallel_tool_calls!==false || !calls || calls.length<=1);
      const seen=new Set();
      for(const [i,call] of (legacy?[{function:legacy}]:calls).entries()) {
        const fn=call?.function;
        ensure(typeof fn?.name==='string' && fn.name && available.some(t=>t?.name===fn.name) &&
          (!selected || selected===fn.name) && typeof fn.arguments==='string' && fn.arguments.trim());
        argumentsFor(fn);
        if(!legacy) {
          ensure(call.type==='function' && typeof call.id==='string' && call.id.trim() &&
            !seen.has(call.id) && (call.index==null || call.index===i));
          seen.add(call.id);
          call.index=i;
        }
      }
    } else {
      const choice=request.tool_choice;
      const mode=choice?.type==='allowed_tools'?(choice.allowed_tools??choice).mode:choice?.type??choice;
      ensure((mode==null || mode==='auto' || mode==='none') && !request.function_call?.name);
      ensure(reason==='stop' && typeof message.content==='string' && message.content.length);
    }
    // 原生推理字段、工具签名和计数原样保留。用量只在结束帧出现一次。
    return chunk(message,null)+chunk({},reason,usage==null?{}:{usage})+'data: [DONE]\n\n';
  }

  async function relayMessagesOrJson(response,res,signal,sse,protocol,chatRequest) {
    response.setEncoding('utf8');
    const headers={'content-type':sse?'text/event-stream':'application/json',
      'cache-control':'no-store','x-should-retry':'false'};
    if(!sse) {
      let raw='',total=0;
      for await(const chunk of response) {
        total+=Buffer.byteLength(chunk);
        ensure(total<=32*1024*1024);
        raw+=chunk;
      }
      const packet=JSON.parse(raw);
      streamError(packet);
      if(chatRequest) {
        ensure(!signal.aborted && protocol==='chat');
        const frames=chatFrames(packet,chatRequest);
        res.writeHead(200,{...headers,'content-type':'text/event-stream'}).end(frames);
        return;
      }
      if (protocol==='responses') {
        if (packet.incomplete_details?.reason==='max_output_tokens') incomplete('max_tokens');
        ensure(!packet.incomplete_details && (packet.status==null || packet.status==='completed'));
      }
      res.writeHead(200,headers).end(raw);
      return;
    }
    const state=messageState();
    let held='',tool=false;
    for await(const {raw,event,data} of messageFrames(response)) {
      ensure(!signal.aborted);
      if(data?.trim()==='[DONE]') ensure(state.done && (!event || event==='done'));
      else if(data) {
        const packet=JSON.parse(data);
        streamError(packet,event==='error');
        ensure(typeof packet.type==='string' && (!event || event===packet.type));
        trackMessage(state,packet);
        ensure(!state.invalid);
        if(packet.content_block?.type==='tool_use' || packet.type==='message' &&
           array(packet.content).some(b=>b.type==='tool_use'))tool=true;
        if(['refusal','pause_turn','max_tokens','model_context_window_exceeded'].includes(state.reason))
          incomplete(state.reason);
      } else ensure(!event || event==='ping');
      // 正文和心跳到达即发。首个候选工具及完成帧等到上游正常结束，以免错误后触发动作。
      if(held || tool || state.reason || state.done) {held+=raw;continue;}
      if(!res.headersSent)res.writeHead(200,headers);
      if(!res.write(raw))await once(res,'drain',{signal});
    }
    ensure(state.done && (!tool || state.reason==='tool_use'));
    if(!res.headersSent)res.writeHead(200,headers);
    res.end(held);
  }

  async function* translated(response,protocol,record,onModelIncomplete) {
    if (protocol==='responses') {yield* responseEvents(response,record,onModelIncomplete);return;}
    const pending=new Map();
    let chatRefused=false;
    const message=protocol==='messages'?(record?.[signed]??messageState()):null;
    let finish='',hasOutput=false,input=0,output=0;
    for await(const p of packets(response,protocol)) {
      if (message || protocol==='chat' || protocol==='gemini') streamError(p);
      else ensure(!p.error && p.type!=='error');
      if (protocol==='dsh') {
        yield p;
        if (p.finish) return;
      } else if (protocol==='chat') {
        const first=p.choices?.[0];
        // 不拼接不同候选的参数。完成后只允许不含候选的用量帧。
        ensure(array(p.choices).length<=1 && (!first || !finish && (first.index??0)===0));
        const d = first?.delta ?? first?.message;
        ensure(d?.role==null || d.role==='assistant');
        if(d?.refusal) chatRefused=true;
        if(record && record.reason!==null && typeof d?.reasoning_content==='string') {
          const value=(record.reason??'')+d.reasoning_content;
          record.reason=value.length>524288 ? null : value;
        }
        if (typeof d?.content==='string' && d.content) {hasOutput=true;yield {text:d.content};}
        for(const [i,c] of array(d?.tool_calls).entries()){
          const index=c.index ?? i;
          ensure(Number.isSafeInteger(index) && index>=0 && (!c.type || c.type==='function'));
          const item=pending.get(index) ?? {id:'',name:'',arguments:''};
          if(c.id) {
            ensure(typeof c.id==='string' && (!item.id || item.id===c.id));
            item.id=c.id;
          }
          if (c.function?.name!=null) item.name+=clean(c.function.name);
          if (c.function?.arguments!=null) item.arguments+=clean(c.function.arguments);
          pending.set(index,item);
        }
        if (first?.finish_reason) {
          ensure(['stop','length','tool_calls','function_call'].includes(first.finish_reason));
          if(pending.size) {
            ensure(first.finish_reason==='tool_calls' && !chatRefused);
            for(const item of pending.values()) {
              ensure(item.id && item.name && item.arguments);
              argumentsFor(item);
            }
          } else ensure(first.finish_reason!=='tool_calls');
          finish=first.finish_reason==='length'?'length':'stop';
        }
        if (p.usage) {input=p.usage.prompt_tokens;output=p.usage.completion_tokens;}
      } else if(protocol==='messages') {
        const b=p.content_block, d=p.delta;
        trackMessage(message,p);
        keepBlock(record,p.index,b,d);
        if (p.type==='content_block_start' && b?.type==='text' && b.text) {
          ensure(!message.invalid);
          hasOutput=true;yield {text:clean(b.text)};
        }
        if (p.type==='content_block_start' && b?.type==='tool_use')
          pending.set(p.index,messageTool(b));
        if (p.type==='content_block_delta' && d?.type==='input_json_delta') {
          const item=pending.get(p.index);
          ensure(item && !Object.keys(item.initial).length);
          item.arguments+=clean(d.partial_json);
        }
        if (p.type==='content_block_delta' && d?.type==='text_delta' && d.text) {
          ensure(!message.invalid && message.kind==='text');
          hasOutput=true;yield {text:clean(d.text)};
        }
        if (p.type==='message_start') input=p.message?.usage?.input_tokens;
        if (p.type==='message_delta') {
          output=p.usage?.output_tokens;
          if (d?.stop_reason) finish=d.stop_reason==='max_tokens'?'length':'stop';
        }
        if (p.type==='message') {
          for(const [index,item] of array(p.content).entries()){
            keepBlock(record,index,item);
            if(item.type==='text'){ensure(!message.invalid);hasOutput=true;yield {text:clean(item.text)};}
            if(item.type==='tool_use')pending.set(index,messageTool(item));
          }
          input=p.usage?.input_tokens;output=p.usage?.output_tokens;
          finish=p.stop_reason==='max_tokens'?'length':'stop';
        }
      } else {
        const choice=p.candidates?.[0];
        ensure(choice?.content?.role==null || choice.content.role==='model');
        ensure(!p.promptFeedback?.blockReason && array(p.candidates).length<=1 &&
          (!choice || !finish && (choice.index??0)===0 && !array(choice.safetyRatings).some(x=>x.blocked)));
        for (const part of array(choice?.content?.parts)) {
          if (part.thought) continue;
          if (part.text) {hasOutput=true;yield {text:part.text};}
          const fc=part.functionCall ?? part.function_call;
          if (fc) {
            // 不把流式增量参数当作省略参数的完整调用。
            ensure(!fc.willContinue && !fc.will_continue && !fc.partialArgs && !fc.partial_args);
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
    if (message) {
      // 先有文字再被拒绝、暂停或断开时也没有完成。不得提交候选工具或保存可续接的思考块。
      const reason=message.reason;
      ensure(!message.invalid && message.done && message.open===null);
      if (reason==='refusal'||reason==='pause_turn') incomplete(reason);
      if (reason==='max_tokens'||reason==='model_context_window_exceeded') {
        if(pending.size || !hasOutput) incomplete(reason);
        finish='length';
        onModelIncomplete?.(reason);
      } else if(pending.size) ensure(reason==='tool_use');
      else ensure(reason==='end_turn' || reason==='stop_sequence');
    }
    ensure(finish && (hasOutput || pending.size) && !(finish==='length' && pending.size));
    for (const c of pending.values()) yield {call:call(c.id,c.name,c.arguments||c.initial)};
    if (input || output) yield {usage:{input:input||0,output:output||0}};
    yield {finish};
  }

  // 保持各 CLI 原生的流式事件顺序。未要求流式时仅在结束后生成一份完整响应。
  async function sendReply(res,events,protocol,stream,model,body,signal,complete,show) {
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
        if (protocol==='responses') {
          await emit({item_id:key,output_index:0,content_index:0,delta:e.text},'response.output_text.delta');
          // 这里只能看到转换后的正文，工具参数、私有思考及用量不会经过此分支。
          show?.(e.text);
        }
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
            callOrigins.set(c,[entry.namespace??'',entry.name,entry.custom]);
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
    // 超限时保留 HTTP 连接以返回 413，余下请求体由统一错误处理排空。
    const source=typeof req.iterator==='function'?req.iterator({destroyOnReturn:false}):req;
    for await (const piece of source) {
      total+=piece.length;
      if (total>limit) throw tooLarge;
      pieces.push(piece);
    }
    return object(JSON.parse(Buffer.concat(pieces).toString('utf8')));
  }

  function sourceFor(route,protocol) {
    const name=route.provider;
    if (route.core===1) {
      // 这里只预判哪些内容要在客户端先保护。实际转换和路由由宿主的 Magpie 判定。
      if (route.mode==='magpie') return protocol;
      if (route.mode==='deepseek') return protocol==='gemini'?'chat':protocol;
      if (route.mode==='openai') return protocol==='responses'?'responses':'chat';
      ensure(['chat','responses','messages','gemini'].includes(route.mode));
      return route.mode;
    }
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

  function post(target,headers,value,signal,onStart) {
    const payload=Buffer.from(JSON.stringify(value));
    if (payload.length>limit) throw tooLarge;
    ensure(!signal?.aborted);
    onStart?.();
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

  async function handle({req,res,model,token,authorize,live,onDenied,antigravity,conversation,
    reasoningEffort,onReasoningUnavailable,onModelStart,onModelStatus,onModelIncomplete,claudeTools,codex}) {
    let stage = 'input', checkedStream=false, streamingMessages=false, directResponses=false, keyEvents=false, partial='';
    const controller=new AbortController();
    let guardRetry=false,chatMessages=false;
    res.once('close',()=>{
      // 已提交的账号或 Messages 请求被 CLI 丢弃后，重发仍可能计费。
      if (guardRetry && !res.writableEnded) onModelIncomplete?.('stream',partial);
      controller.abort();
    });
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
      // 读取请求体期间，上一条流可能已中断。取票前再次核对，禁止同轮回退重发。
      ensure(live() && !controller.signal.aborted);
      const route=await authorize();
      if (!route) {onDenied();throw Error('denied');}
      if (route.sshKeyOnly===true) {
        // SSH 专用授权只接受当前 CLI 原生对话协议，不公布或转发远端工具。
        ensure(protocol===(route.provider==='anthropic'?'messages':'gemini') &&
          (!Object.hasOwn(body,'model') || body.model===model));
        for (const key of ['tools','tool_choice','toolChoice','toolConfig','tool_config','mcp_servers']) delete body[key];
      }
      ensure(live() && !controller.signal.aborted);
      // 每次都核对获得授权的实际渠道和 CLI 实发值，防止旧版忽略或改写用户选项。
      if(reasoningEffort!==undefined && (protocol!=='responses' || !acceptsEffort(model,reasoningEffort) ||
          !supportsEffort(route) || body.reasoning?.effort!==reasoningEffort || body.thinking!==undefined))
        throw unsupported;
      const key=route.core===1;
      let source=sourceFor(route,protocol);
      const hosted=route.provider==='plan' || route.provider==='deepseek-login';
      // DeepSeek 的账号调用由宿主发出。先归一化各个 CLI 的工具和历史记录，不转发厂商私有字段。
      let pass=!scoped && source===protocol && (!hosted || stream && route.provider==='plan');
      const login=route.provider==='deepseek-login';
      let normalized,session;
      const server=req.socket?.server;
      if(login && protocol==='messages' && model==='deepseek-flash' && Array.isArray(claudeTools) && server) {
        const scope=digest([token,route.address,route.reasoningRevision,model]);
        const previous=turnCatalogs.get(server);
        session={scope,previous:previous?.scope===scope?previous:undefined};
      }
      try { normalized=pass?null:requestOf(protocol,body,model,claudeTools,session); }
      catch(error) {
        if (protocol==='messages' && (session?.previous?.added.length || mentionsAddition(body) ||
            array(body.messages).some(m=>array(m?.content).some(b=>
              b?.type==='tool_result' && array(b.content).some(p=>p?.type==='tool_reference')))))
          onModelIncomplete?.('toolReference');
        throw error;
      }
      const effort=protocol==='responses'?body.reasoning?.effort:body.reasoning_effort;
      const explicit=effort!=null && effort!=='none';
      const thinking=login && protocol==='responses' && explicit;
      if((thinking || route.provider==='deepseek' && explicit && !pass) &&
          (typeof effort!=='string' || !Object.hasOwn(effortMap,effort))) throw unavailable;
      if(thinking && !supportsEffort(route))throw unsupported;
      // 普通账号请求也要核对每组工具结果。保留显式思考的续接检查，不虚构回执或移动后续提问。
      if(login && !thinking && !paired(normalized.messages)) {
        onModelIncomplete?.('toolHistory');
        throw Error('tool_history');
      }
      const disabled=effort==='none'||body.thinking?.type==='disabled';
      const skipMemory=login && !thinking || route.provider==='deepseek' && disabled;
      if(skipMemory)memories.delete(conversation??req.socket?.server);
      let saved=pass || skipMemory ? null : continuity(req.socket?.server,token,protocol,route,normalized,conversation);
      const value=pass?body:outgoing(source,normalized);
      if (pass && source==='chat' && Array.isArray(value.messages)) value.messages=chatToolImages(value.messages);
      if (route.provider==='plan' && !pass && value.tools) value.include=['reasoning.encrypted_content'];
      if (thinking) {
        if(!paired(normalized.messages) || value.tools?.length &&
            normalized.messages.some(m=>m.role==='assistant' && !m[replay]?.blocks))throw unavailable;
        value.thinking={type:'enabled'};
        value.output_config={effort:effortMap[effort]};
      }
      if (route.provider==='deepseek' && source==='chat') {
        const missing=value.tools?.length && (value.messages.some(m=>
          m.role==='assistant' && typeof m.reasoning_content!=='string') || !pass && !paired(normalized.messages));
        // 明确请求思考时不降级、不重试。未指定时保持现有兼容行为，只使用同一渠道。
        if(!disabled && missing && (explicit || body.thinking?.type==='enabled'))throw unavailable;
        if(disabled || missing) {
          saved=null;
          value.thinking={type:'disabled'};
          for(const m of value.messages) delete m.reasoning_content;
        } else if (!pass && explicit) value.reasoning_effort=effortMap[effort];
        if (!pass && !value.tools?.length) for (const m of value.messages) delete m.reasoning_content;
      }
      let response;
      stage='upstream';
      // 转换后的载荷仍可能在本机超限。只有通过最终大小检查后才允许提交草稿和恢复标识。
      const start=()=>{
        if(session?.next)turnCatalogs.set(server,session.next);
        chatMessages=source==='chat' && protocol==='messages';
        guardRetry=key || hosted || route.sshKeyOnly===true || chatMessages || pass && protocol==='messages';
        onModelStart?.();
      };
      if (key) {
        // 受限工具、私有推理签名及命名空间必须先按本轮授权还原，不允许扩大可调用集合。
        const protectedTurn=scoped || route.provider==='deepseek' && source==='chat' ||
          normalized?.messages.some(m=>m[replay]) ||
          protocol==='responses' && array(body.tools).some(t=>t.type!=='function') ||
          protocol==='messages' && (mentionsAddition(body) || array(body.tools).length!==normalized?.tools.length) ||
          source==='gemini' && normalized?.messages.some(m=>m.role==='tool');
        const raw=!pass && !protectedTurn;
        response=await planStream(route,raw?body:value,controller.signal,start,
          {from:raw?protocol:source,stream:raw || pass?stream:true},
          !raw && !pass ? rebuiltBudget(protocol,body,value) : undefined);
        // 收到成功状态后即使实际协议与预判不同，后续解析失败也不能被当作可重试网络异常。
        if (response.statusCode===200) checkedStream=true;
        if (response.statusCode===200 && response.source!==source) {
          source=response.source;
          if(pass) normalized=requestOf(protocol,body,model,claudeTools,session);
          pass=false;
          chatMessages=source==='chat' && protocol==='messages';
        }
      } else if (hosted) {
        response=await planStream(route,value,controller.signal,start,undefined,
          login && route.statusOrigin===true ? rebuiltBudget(protocol,body,value) : undefined);
      } else {
        const target=destination(route,source,model,!pass || stream);
        const headers=headersFor(route,source);
        if (pass && source==='messages' && req.headers['anthropic-beta']) headers['anthropic-beta']=req.headers['anthropic-beta'];
        response=await post(target,headers,value,controller.signal,start);
      }
      stage='reply';
      if (response.statusCode!==200) {
        response.destroy();
        if ([400,401,402,403,404,408,409,413,422,429,500,502,503,504].includes(response.statusCode)) {
          // 不把手机上过期的凭据描述成服务端拒绝。接入其他 API 的普通 HTTP 响应没有这项标记。
          if((hosted || key) && response.localRejection===true)onModelIncomplete?.('localChannel');
          if((login || key) && response.localFormat===true)onModelIncomplete?.('localFormat');
          if((login || key) && response.setting)onModelIncomplete?.(response.setting);
          onModelStatus?.(response.statusCode);
          res.writeHead(response.statusCode,{'content-type':'application/json','x-should-retry':'false'});
          res.end('{"error":{"message":"Channel unavailable"}}');
          return;
        }
        throw Error('upstream');
      }
      onModelStatus?.(200);
      // 已发 200 后宿主断流也会表现为正常 EOF。原生 Responses 必须等到完整终帧再交付工具。
      const sse=String(response.headers['content-type']??'').toLowerCase().includes('text/event-stream');
      // 官方线程标识与本次完整输入均须一致。摘要、工具续答和非流式重放仍只等 CLI 的整条消息。
      const last=array(body.input).at(-1);
      const show=codex?.thread && req.headers['thread-id']===codex.thread &&
        (req.headers['session-id']==null || req.headers['session-id']===codex.thread) &&
        stream && sse && protocol==='responses' && last?.type==='message' &&
        last.role==='user' && array(last.content).length===1 && last.content[0]?.type==='input_text' &&
        last.content[0].text===codex.input ? codex.show : undefined;
      if (route.sshKeyOnly===true) {
        // SSH 渠道只交付文字。即使上游主动返回未声明的操作，也不能交给 CLI 或触发再一次请求。
        checkedStream=true;
        streamingMessages=stream && protocol==='messages';
        keyEvents=stream && protocol==='gemini';
        await sendReply(res,translated(response,source,null,onModelIncomplete),protocol,stream,model,body,
          controller.signal,(_text,calls)=>ensure(!calls.length));
      } else if (pass && protocol==='responses' && (sse || route.provider==='plan')) {
        checkedStream=directResponses=true;
        await relayResponses(response,res,controller.signal,body,text=>{
          if(!codex && partial.length<1024*1024)partial+=text.slice(0,1024*1024-partial.length);
        },show);
      } else if (pass && key && sse && protocol!=='messages') {
        checkedStream=keyEvents=true;
        await relayKeyEvents(response,res,controller.signal,protocol);
      } else if (pass && stream && !sse && protocol==='chat') {
        checkedStream=keyEvents=true;
        await relayMessagesOrJson(response,res,controller.signal,false,protocol,body);
      } else if (pass && (protocol==='messages' || key)) {
        checkedStream=true;
        streamingMessages=sse;
        await relayMessagesOrJson(response,res,controller.signal,streamingMessages,protocol);
      } else if (pass) {
        const mime=String(response.headers['content-type'] ?? '');
        res.writeHead(200,{'content-type':mime.includes('event-stream')?'text/event-stream':'application/json','cache-control':'no-store'});
        response.once('error',()=>res.destroy()).pipe(res);
      } else {
        const allowed=new Map(normalized.tools.map(t=>[t.name,t.parameters]));
        checkedStream ||= source==='messages'||route.provider==='plan'||chatMessages;
        streamingMessages=stream && protocol==='messages';
        await sendReply(res,translated(response,source,saved?.record,onModelIncomplete),protocol,stream,model,body,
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
          },['chat','messages','gemini'].includes(source)?show:undefined);
      }
    } catch (error) {
      controller.abort();
      if (res.destroyed || res.writableEnded) return;
      req.resume();
      if (error===tooLarge && !res.headersSent) {
        // 上下文或工具结果在本机超限，不能把它报告为网络失败或继续重试。
        onModelStatus?.(413,'local');
        res.writeHead(413,{'content-type':'application/json','x-should-retry':'false'});
        res.end('{"error":{"message":"Request too large"}}');
        return;
      }
      if (checkedStream) {
        guardRetry=false;
        onModelIncomplete?.(error?.[messageFailure]??'stream',partial);
        if (directResponses || keyEvents) {
          if(!res.headersSent)res.writeHead(200,{'content-type':'text/event-stream','cache-control':'no-store',
            'x-should-retry':'false'});
          res.end(directResponses?'data: {"type":"error","code":"incomplete_response","message":"Incomplete response"}\n\n':
            'data: {"error":{"code":"incomplete_response","message":"Incomplete response"}}\n\n');
          return;
        }
        if (streamingMessages && (!chatMessages || res.headersSent || error?.[messageFailure])) {
          // 让 CLI 正常读完已发送的文字，并明确结束为流内错误，不补造 message_stop 或 HTTP 错误。
          if(!res.headersSent)res.writeHead(200,{'content-type':'text/event-stream','cache-control':'no-store',
            'x-should-retry':'false'});
          res.end('event: error\ndata: {"type":"error","error":{"type":"api_error","message":"Incomplete response"}}\n\n');
          return;
        }
      } else if (stage!=='input') onModelStatus?.(error?.message==='timeout' ? 504 : 502);
      if (res.headersSent) {res.destroy();return;}
      if(error===unavailable || error===unsupported){
        onReasoningUnavailable?.(error===unavailable?'reasoningContext':'reasoningUnsupported');
        const code=error===unavailable?'deepseek_context_unavailable':'deepseek_effort_unsupported';
        res.writeHead(400,{'content-type':'application/json'}).end(
          JSON.stringify({error:{code,message:'DeepSeek reasoning unavailable'}}));
        return;
      }
      res.writeHead(400,{'content-type':'application/json','x-should-retry':'false'}).end('{"error":{"message":"Channel unavailable"}}');
    }
  }
  return {handle,acceptsEffort,requestOf,outgoing,translated,sourceFor,destination,incoming,sendReply,responseRequest,planStream,responseEvents,
    isTooLarge:error=>error===tooLarge};
})();
if (typeof module !== 'undefined') module.exports=managedGateway;
