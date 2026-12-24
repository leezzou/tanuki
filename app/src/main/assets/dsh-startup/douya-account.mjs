// 账号由官方 DSH 的模型服务调用。仅接收本机宿主签发的一次性请求，不提供账号读写或通用 RPC。
import fs from 'node:fs';
import {createRequire} from 'node:module';
import {planAdapter} from './douya-plan.mjs';
import net from 'node:net';
import http from 'node:http';
import {randomUUID} from 'node:crypto';
import {once} from 'node:events';

export const name = 'douya-account';
export const inject = ['llm'];

function check(ok) { if (!ok) throw Error('invalid'); }

// 仅允许消息、普通工具 schema 和生成参数。请求方不能指定供应商、会话或调用宿主工具。
export function generation(provider, request, signal) {
  const {model, system, messages, tools, maxTokens, temperature, stop} = request;
  check(typeof model === 'string' && model.length <= 180 && Array.isArray(messages) && messages.length <= 4096);
  const opts = {provider, model, signal, messages: messages.map(m => {
    const {role} = m;
    check(['user','assistant','tool'].includes(role) && Array.isArray(m.content));
    const content = m.content.map(b => {
      if (b.type === 'text' && typeof b.text === 'string') return {type:'text',text:b.text};
      check(role === 'assistant' && b.type === 'tool-call' && typeof b.id === 'string' &&
        typeof b.name === 'string' && typeof b.arguments === 'string');
      return {type:b.type,id:b.id,name:b.name,arguments:b.arguments};
    });
    const result = {id:randomUUID(), role, content};
    if (role === 'tool') {
      check(typeof m.toolCallId === 'string');
      return {...result,toolCallId:m.toolCallId,isError:m.isError === true,source:{kind:'tool',callId:m.toolCallId}};
    }
    return {...result,source:role === 'assistant' ? {kind:'model',provider,model} : {kind:'user'}};
  })};
  if (typeof system === 'string') opts.system = system;
  if (Array.isArray(tools) && tools.length) {
    check(tools.length <= 1024);
    opts.tools = tools.map(({name,description,parameters})=>{
      check(typeof name === 'string' && name.length && parameters && typeof parameters === 'object');
      return {name,description:typeof description === 'string'?description:'',parameters};
    });
  }
  if (Number.isInteger(maxTokens) && maxTokens > 0) opts.maxTokens = maxTokens;
  if (Number.isFinite(temperature)) opts.temperature = temperature;
  if (Array.isArray(stop) && stop.every(s=>typeof s === 'string')) opts.stop = stop;
  return opts;
}

// 不导出思维内容、供应商原始响应、请求标识或重放状态。
export async function* replies(stream) {
  const text = new Set(), complete = new Set(), calls = new Map();
  for await (const chunk of stream) {
    switch (chunk.type) {
      case 'text-delta':
        text.add(chunk.index);
        yield {text:chunk.text};
        break;
      case 'tool-call-delta': {
        const call = calls.get(chunk.index) ?? {id:'',name:'',arguments:''};
        if (chunk.id) call.id = chunk.id;
        if (chunk.name) call.name = chunk.name;
        call.arguments += chunk.argumentsDelta ?? '';
        calls.set(chunk.index,call);
        break;
      }
      case 'block-end': {
        const b = chunk.block;
        if (b.type==='text' && !text.has(chunk.index)) yield {text:b.text};
        if (b.type==='tool-call' && !complete.has(chunk.index)) {
          complete.add(chunk.index);
          yield {call:{id:b.id,name:b.name,arguments:b.arguments}};
        }
        break;
      }
      case 'usage':
        yield {usage:{input:chunk.usage.inputTokens,output:chunk.usage.outputTokens}};
        break;
      case 'finish': {
        const reason=chunk.reason?.kind ?? chunk.reason;
        check(!['error','cancelled','aborted'].includes(reason));
        for (const [idx,call] of calls) if (!complete.has(idx)) yield {call};
        yield {finish:['max-tokens','length'].includes(reason)?'length':'stop'};
        return;
      }
    }
  }
  throw Error('incomplete');
}

// 连接中断只能重建登记，不能重放已提交的请求。宿主卸载插件时停止退避计时器。
export function maintainConnection(connect, schedule=(action,ms)=>{
  const timer=setTimeout(action,ms);
  timer.unref();
  return ()=>clearTimeout(timer);
}) {
  let stopped=false, delay=250, cancel, close, generation=0;
  function start() {
    if (stopped) return;
    cancel=undefined;
    const epoch=++generation;
    close=connect(()=>{
      if (stopped || epoch!==generation || cancel) return;
      cancel=schedule(start,delay);
      delay=Math.min(10000,delay*2);
    },()=>{
      if (epoch===generation && !cancel) delay=250;
    });
  }
  start();
  return ()=>{stopped=true;cancel?.();close?.();};
}

function open(ctx, address, lost, connected) {
  const host = 'douya-llm-'+randomUUID();
  const control = new net.Socket();
  const plans=planAdapter(ctx,address,host,createRequire(import.meta.url)('./model-gateway.cjs'));
  const pending = new Map();
  const active = new Set();
  let buffer = '', disposed = false;
  function permission(key, model) {
    return new Promise((resolve,reject)=>{
      if (!/^[a-f0-9-]{36}$/.test(key) || !/^[a-zA-Z0-9_:.+@\/-]{1,180}$/.test(model) ||
          disposed || pending.has(key) || pending.size >= 16) return reject(Error('denied'));
      const timer=setTimeout(()=>pending.get(key)?.(''),4000);
      pending.set(key,(provider)=>{
        clearTimeout(timer);
        pending.delete(key);
        if (!provider || provider==='-') reject(Error('denied'));
        else resolve(provider);
      });
      control.write(key+' '+model+'\n');
    });
  }

  const server = http.createServer({maxHeaderSize:4096}, async (req,res)=>{
    const abort = new AbortController();
    active.add(abort);
    res.on('close',()=>abort.abort());
    try {
      check(req.method === 'POST' && req.url === '/generate' && active.size <= 16);
      const ticket = req.headers.authorization?.match(/^Bearer ([a-f0-9-]{36})$/)?.[1];
      check(ticket);
      const pieces = [];
      let total = 0;
      for await (const piece of req) {
        total += piece.length;
        check(total <= 12*1024*1024);
        pieces.push(piece);
      }
      const body = JSON.parse(Buffer.concat(pieces).toString('utf8'));
      const provider = await permission(ticket,body.model);
      const opts = generation(provider,body,abort.signal);
      res.writeHead(200,{'content-type':'application/x-ndjson'});
      for await (const evt of replies(ctx.llm.stream(opts))) {
        if (!res.write(JSON.stringify(evt)+'\n')) await once(res,'drain',{signal:abort.signal});
      }
      res.end();
    } catch {
      if (!res.headersSent) res.writeHead(403);
      res.end('{"error":true}\n');
    } finally {active.delete(abort);}
  });
  server.requestTimeout=20000;
  server.headersTimeout=5000;
  server.on('clientError',(_,client)=>client.destroy());
  function close() {
    if (disposed) return;
    disposed=true;
    for (const end of pending.values()) end('');
    for (const task of active) task.abort();
    plans.close();
    control.destroy();
    if (server.listening) {server.close();server.closeAllConnections();}
    lost();
  }
  control.setEncoding('utf8');
  control.on('error',close).on('close',close);
  server.on('error',close);
  control.on('data',chunk=>{
    buffer += chunk;
    const lines = buffer.split('\n');
    buffer=lines.pop();
    if (buffer.length>2*1024*1024) return close();
    for (const line of lines) {
      if (line.startsWith('!')) {
        try {
          plans.update(JSON.parse(Buffer.from(line.slice(1),'base64').toString('utf8')));
        } catch { plans.close(); }
        continue;
      }
      const [ticket,provider]=line.split(' ');
      pending.get(ticket)?.(provider);
    }
  });
  // PRoot 加载较慢时，先准备好请求监听，再一次性连接并写出登记信息。
  server.listen('\0'+host,()=>{
    if (disposed) {server.close();return;}
    control.connect({path:'\0'+address});
    control.write(host+'\n',error=>{if (!error && !disposed) connected();});
  });
  return close;
}

export function apply(ctx) {
  let address;
  try {address=fs.readFileSync(new URL('./channel-address',import.meta.url),'utf8');}
  catch {return;}
  if (!/^douya-host-[a-f0-9-]{36}$/.test(address)) return;
  ctx.effect(()=>maintainConnection((lost,connected)=>open(ctx,address,lost,connected)),'douya-account');
}
