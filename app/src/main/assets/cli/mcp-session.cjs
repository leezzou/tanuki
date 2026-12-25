'use strict';

// 一次只接收一个宿主请求。服务器的标准输出仅解释为 MCP，不可直接转发为手机控制消息。
const {spawn}=require('node:child_process');
const {once}=require('node:events');
const {randomUUID}=require('node:crypto');
const supported=['2025-11-25','2025-06-18','2025-03-26','2024-11-05'];
const limit=1024*1024;
const ok=test=>{if(!test)throw Error('mcp');};
const isObject=value=>value && typeof value==='object' && !Array.isArray(value);
const size=s=>Buffer.byteLength(s,'utf8');
const string=(v,n)=>typeof v==='string' && size(v)<=n;
const name=n=>string(n,128)&&/^[A-Za-z0-9_.-]{1,128}$/.test(n);
let cfg,child,session,version,closing=false,waiting,controller;
let tools=new Set();
function reply(v){
  const json=JSON.stringify(v);
  process.stdout.write((size(json)<limit?json:'{"ok":false,"error":"result_too_large"}')+'\n');
}
function close(){
  if(closing)return;
  closing=true;
  controller?.abort();
  process.stdin.destroy();
  if (child) {
    child.stdin.end();
    child.kill('SIGTERM');
    setTimeout(()=>{if(child.exitCode===null)child.kill('SIGKILL');},500).unref();
  }
  if(session) {
    void fetch(cfg.url,{method:'DELETE',headers:headers(),redirect:'error',signal:AbortSignal.timeout(1500)})
      .then(r=>r.body?.cancel()).catch(()=>{});
  }
  setTimeout(()=>process.exit(0),2000).unref();
}
function fail(){if(!closing)reply({ok:false,error:'mcp_unavailable'});close();}
function eachLine(stream,reader){
  let input='';
  stream.setEncoding('utf8');
  stream.on('data',chunk=>{
    try{
      input+=chunk;
      let pos;
      while((pos=input.indexOf('\n'))>=0){
        const line=input.slice(0,pos).trim();
        input=input.slice(pos+1);
        ok(size(line)<limit);
        if(line && !closing)reader(JSON.parse(line));
      }
      ok(size(input)<limit);
    }catch{fail();}
  });
  stream.on('error',close);
}
function startCommand(){
  ok(string(cfg.command,2048) && cfg.command.length && Array.isArray(cfg.args) && cfg.args.length<=64);
  ok(cfg.args.every(v=>string(v,4096)&&!v.includes('\0')));
  const env={LANG:'C.UTF-8',NO_COLOR:'1'};
  for(const k of ['HOME','PATH','USER','LOGNAME','SHELL','TMPDIR','SSL_CERT_FILE','SSL_CERT_DIR','TZ']){
    if(process.env[k])env[k]=process.env[k];
  }
  child=spawn(cfg.command,cfg.args,{env,shell:false,stdio:['pipe','pipe','ignore']});
  child.on('error',fail);
  child.on('exit',close);
  child.stdin.on('error',close);
  eachLine(child.stdout,value=>{
    ok(isObject(value) && value.jsonrpc==='2.0');
    // 不向工具服务器提供采样、权限升级、用户数据或工作区发现。仅支持标准心跳。
    if(value.method){
      if(value.id!=null){
        const answer=value.method==='ping'?{result:{}}:{error:{code:-32601,message:'Unsupported method'}};
        child.stdin.write(JSON.stringify({jsonrpc:'2.0',id:value.id,...answer})+'\n');
      }
      return;
    }
    ok(waiting && value.id===waiting.id);
    const done=waiting.resolve;
    waiting=null;
    done(value);
  });
}
function headers(){
  const h={accept:'application/json, text/event-stream','content-type':'application/json'};
  if(session)h['MCP-Session-Id']=session;
  if(version)h['MCP-Protocol-Version']=version;
  return h;
}
async function http(value){
  const response=await fetch(cfg.url,{method:'POST',headers:headers(),body:JSON.stringify(value),
    signal:controller.signal,redirect:'error',credentials:'omit'});
  ok(response.ok);
  if(value.method==='initialize'){
    const sid=response.headers.get('mcp-session-id');
    if(sid!=null){ok(/^[!-~]{1,512}$/.test(sid));session=sid;}
  }
  if(value.id==null){await response.body?.cancel();return;}
  const mime=(response.headers.get('content-type')||'').split(';')[0].trim().toLowerCase();
  ok(mime==='application/json'||mime==='text/event-stream');
  let buffer='',total=0;
  const decoder=new TextDecoder('utf-8',{fatal:true});
  for await(const chunk of response.body){
    total+=chunk.byteLength;ok(total<limit);
    buffer+=decoder.decode(chunk,{stream:true});
    if(mime==='text/event-stream'){
      buffer=buffer.replace(/\r\n/g,'\n');
      let end;
      while((end=buffer.indexOf('\n\n'))>=0){
        const event=buffer.slice(0,end);
        buffer=buffer.slice(end+2);
        const text=event.split('\n').filter(l=>l.startsWith('data:')).map(l=>l.slice(5).trimStart()).join('\n');
        if(!text)continue;
        const item=JSON.parse(text);
        if(item.id===value.id && !item.method)return item;
      }
    }
  }
  ok(mime==='application/json');
  return JSON.parse(buffer+decoder.decode());
}
async function send(method,params,notify=false){
  const id=notify?undefined:randomUUID();
  const msg={jsonrpc:'2.0',id,method,params};
  let answer;
  if(cfg.transport==='stdio'){
    ok(!waiting && child && !child.stdin.destroyed);
    const data=JSON.stringify(msg)+'\n';
    ok(size(data)<limit);
    const done=notify?null:new Promise(resolve=>{waiting={resolve,id};});
    if(!child.stdin.write(data))await once(child.stdin,'drain');
    if(done)answer=await done;
  }else answer=await http(msg);
  if(notify)return;
  ok(answer?.jsonrpc==='2.0' && answer.id===id && isObject(answer.result) && !answer.error);
  return answer.result;
}
async function initialize(config){
  ok(isObject(config)&&!cfg);
  cfg=config;
  if(cfg.transport==='stdio')startCommand();
  else {
    ok(cfg.transport==='streamable-http'&&string(cfg.url,2048));
    const url=new URL(cfg.url);
    ok(!url.username&&!url.password&&!url.search&&!url.hash);
    ok(url.protocol==='https:'||url.protocol==='http:'&&['127.0.0.1','localhost','[::1]'].includes(url.hostname));
  }
  const response=await send('initialize',{protocolVersion:supported[0],capabilities:{},clientInfo:{name:'douya',version:'1.0'}});
  ok(supported.includes(response.protocolVersion) && isObject(response.capabilities?.tools));
  version=response.protocolVersion;
  await send('notifications/initialized',undefined,true);
}
async function list(){
  const found=new Map();
  let cursor;
  for(let page=0;page<8;page++){
    const result=await send('tools/list',cursor?{cursor}:{});
    ok(Array.isArray(result.tools));
    for(const tool of result.tools){
      ok(name(tool.name) && !found.has(tool.name) && isObject(tool.inputSchema) && found.size<128);
      const description=String(tool.description||'').slice(0,1024);
      found.set(tool.name,{name:tool.name,description,inputSchema:tool.inputSchema});
    }
    cursor=result.nextCursor;
    if(cursor==null||cursor==='')break;
    ok(page<7 && string(cursor,2048));
  }
  const entries=[...found.values()];
  ok(size(JSON.stringify(entries))<524288);
  tools=new Set(found.keys());
  return {tools:entries};
}
async function request(message){
  ok(isObject(message));
  if(message.type==='open'){await initialize(message.server);return list();}
  ok(cfg);
  if(message.type==='list')return list();
  ok(message.type==='call' && tools.has(message.name) && isObject(message.args));
  const result=await send('tools/call',{name:message.name,arguments:message.args});
  // 仅交付有界的文本与结构化结果。资源 URI、回调、服务器日志和指令不在客户端自动执行。
  const content=Array.isArray(result.content)?result.content.filter(b=>b?.type==='text'&&typeof b.text==='string')
    .map(b=>({type:'text',text:b.text})).slice(0,64):[];
  if(!content.length && isObject(result.structuredContent))content.push({type:'text',text:JSON.stringify(result.structuredContent)});
  if(!content.length)content.push({type:'text',text:'没有可显示的文本结果'});
  return {isError:result.isError===true,content};
}
function serve(){
  let busy=false;
  process.once('SIGTERM',close);
  process.once('SIGINT',close);
  process.stdout.on('error',close);
  process.stdin.on('end',close);
  eachLine(process.stdin,message=>{
    ok(!busy);
    busy=true;
    controller=new AbortController();
    const watchdog=setTimeout(fail,45000);
    request(message).then(result=>{
      if(!closing)reply({ok:true,result});
    }).catch(fail).finally(()=>{clearTimeout(watchdog);busy=false;});
  });
  reply({ready:true});
}
serve();
