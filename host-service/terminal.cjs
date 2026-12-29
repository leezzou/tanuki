// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
// 仅供已认证的 Host 分发器调用，不开端口。每个 PTY 都需要电脑操作者对原申请逐项批准。
const fs=require('node:fs');
const path=require('node:path');
const {check,error,hash,isUuid,randomUUID,envelope}=require('./protocol.cjs');
const {standardUser,workspace}=require('./identity.cjs');
const runtime=require('./terminal-runtime.cjs');

const methods=Object.freeze({
  'terminal.list':[], 'terminal.request':['cols','rows'],
  'terminal.attach':['terminalId','expectedEpoch'],
  'terminal.read':['terminalId','epoch','after','waitMs'],
  'terminal.write':['terminalId','epoch','inputSeq','data'],
  'terminal.resize':['terminalId','epoch','inputSeq','cols','rows'],
  'terminal.close':['terminalId','epoch'],
});
const fields=['v','hostId','agentId','sessionId','taskId','id','seq','method','params'];
const number=(n,min=0,max=Number.MAX_SAFE_INTEGER)=>Number.isSafeInteger(n) && n>=min && n<=max;
const key=s=>typeof s==='string' && /^[A-Za-z0-9._-]{1,128}$/.test(s);
const object=(v,keys)=>v && typeof v==='object' && !Array.isArray(v) && Object.keys(v).every(k=>keys.includes(k));
const active=j=>j.state==='pending' || j.state==='running';
const readable=j=>j.state==='running' || j.state==='exited';
const MAX_INPUT=8192, MAX_OUTPUT=65536, MAX_RING=1024*1024, MAX_FRAMES=2048;
const APPROVAL=120000, FIRST_ATTACH=60000, DETACH=45000, IDLE=300000, TAIL=60000;

function validate(r,hostId,grant) {
  check(object(r,fields) && r.v===1 && key(r.id) && r.seq===0 && r.agentId==='' && r.sessionId==='' &&
    r.taskId==='' && typeof r.method==='string');
  check(r.hostId===hostId,'forbidden');
  const {method,params:p}=r;
  check(Object.hasOwn(methods,method),'unsupported');
  check(object(p,['workspaceId',...methods[method]]) && key(p.workspaceId));
  check(p.workspaceId===grant.workspaceId,'forbidden');
  if (method==='terminal.request' || method==='terminal.resize') {
    check(number(p.cols,10,500) && number(p.rows,3,250));
  }
  if(method==='terminal.request' || method==='terminal.list') return;
  check(isUuid(p.terminalId));
  if(method==='terminal.attach') check(number(p.expectedEpoch));
  else check(number(p.epoch));
  if(method==='terminal.read') {
    check(number(p.after) && (!Object.hasOwn(p,'waitMs') || number(p.waitMs,0,20000)));
  }
  if(method==='terminal.write' || method==='terminal.resize') check(number(p.inputSeq,1));
  if(method==='terminal.write') {
    check(typeof p.data==='string' && p.data.length>0);
    check(p.data.length<=4*Math.ceil(MAX_INPUT/3),'capacity');
    const bytes=Buffer.from(p.data,'base64');
    check(bytes.length<=MAX_INPUT,'capacity');
    check(bytes.length && bytes.toString('base64')===p.data);
    try {return new TextDecoder('utf-8',{fatal:true,ignoreBOM:true}).decode(bytes);}
    catch {throw error('invalid_request');}
  }
}

function availability(root,enabled,foreground) {
  if(enabled!==true) return {available:false,reason:'disabled'};
  if(foreground!==true) return {available:false,reason:'foreground'};
  try {
    standardUser();
    check(typeof root==='string' && path.isAbsolute(root),'forbidden');
    const st=fs.lstatSync(root);
    check(st.isDirectory() && !path.relative(root,fs.realpathSync.native(root)) &&
      (process.platform==='win32' || st.uid===process.getuid() && !(st.mode&0o077)),'forbidden');
    return runtime.probe(root);
  } catch(e) {return {available:false,reason:e?.code==='forbidden'?'forbidden':'unavailable'};}
}

// 只记录数量和时间。输出、输入、令牌和工作目录不进入通知或日志。
function charge(bucket,kind,at,count,max,period=1000) {
  let entry=bucket[kind];
  if(!entry || at-entry.start>=period) entry=bucket[kind]={start:at,used:0};
  check(entry.used+count<=max,'capacity');
  entry.used+=count;
}
function summary(job,local=false) {
  const {terminalId,state,code,cols,rows,epoch,ack,floor,latest,createdAt,updatedAt}=job;
  return {terminalId,state,code,cols,rows,epoch,ack,floor,latest,createdAt,updatedAt,
    ...(local?{deviceId:job.deviceId}:{})};
}
function owned(job,owner) {
  return job.deviceId===owner.deviceId && job.revision===owner.revision &&
    job.workspaceId===owner.workspaceId && job.cwd===owner.cwd;
}
function clear(job) {
  for (const frame of job.frames) frame.bytes.fill(0);
  job.frames.length=0;
  job.bytes=0;
  job.floor=job.latest;
  job.receipts.clear();
  job.attached=false;
}
function store(job,text) {
  if(!text) return;
  const bytes=Buffer.from(text,'utf8');
  let i=0;
  while(i<bytes.length) {
    let end=Math.min(i+16384,bytes.length);
    // 每帧单独解码也必须是完整 UTF-8，避免手机拼接或恢复时拆开汉字。
    while(end<bytes.length && (bytes[end]&192)===128) end--;
    const frame=Buffer.from(bytes.subarray(i,end));
    i=end;
    job.frames.push({seq:++job.latest,bytes:frame});
    job.bytes+=frame.length;
    while(job.bytes>MAX_RING || job.frames.length>MAX_FRAMES) {
      const old=job.frames.shift();
      job.floor=old.seq;
      job.bytes-=old.bytes.length;
      old.bytes.fill(0);
    }
  }
  job.wake?.();
}
function readFrames(job,after,at) {
  const lost=after<job.floor, chunks=[];
  let next=Math.max(job.floor,after),size=0;
  for(const frame of job.frames) {
    if(frame.seq<=next) continue;
    if(size+frame.bytes.length>MAX_OUTPUT) break;
    chunks.push(frame.bytes);
    size+=frame.bytes.length;
    next=frame.seq;
  }
  charge(job.quota,'output',at,size,2*MAX_RING);
  return {...summary(job),lost,next,more:next<job.latest,data:Buffer.concat(chunks,size).toString('base64')};
}
function wait(job,ms,signal) {
  check(!job.wake,'busy');
  return new Promise(resolve=>{
    function done() {
      clearTimeout(timer);
      signal?.removeEventListener('abort',done);
      job.wake=null;
      resolve();
    }
    const timer=setTimeout(done,ms);
    job.wake=done;
    signal?.addEventListener('abort',done,{once:true});
    if(signal?.aborted) done();
  });
}

function createTerminal({root,hostId,enabled=false,foreground=false,authorized,change=()=>{},now=Date.now}) {
  check(isUuid(hostId) && typeof change==='function' && typeof now==='function');
  const config=enabled===true && foreground===true && typeof authorized!=='function'
    ? {available:false,reason:'forbidden'} : availability(root,enabled,foreground);
  const jobs=new Map(),limits=new Map(),revoked=new Set(),closing=new Set();
  let stopped=false,ending;
  function allowed({deviceId,revision,workspaceId,cwd}) {
    try {
      if(stopped || revoked.has(deviceId) || !isUuid(deviceId) || !key(revision) || !key(workspaceId) ||
          !path.isAbsolute(cwd) || (process.platform!=='win32' && (process.getuid()===0 ||
          process.geteuid()!==process.getuid()))) return false;
      const current=workspace(root,cwd);
      if(current.cwd!==cwd || current.workspaceId!==workspaceId) return false;
      const result=authorized(deviceId,revision,workspaceId,cwd);
      if(result && typeof result.then==='function') Promise.resolve(result).catch(()=>{});
      return result===true;
    } catch {return false;}
  }
  function notify(job) {
    try {Promise.resolve(change(summary(job,true))).catch(()=>{});}
    catch { /* 终端显示失败不会将手机的请求视为电脑确认。 */ }
  }
  function set(job,state,code='') {
    job.state=state;
    job.code=code;
    job.updatedAt=now();
    job.wake?.();
    notify(job);
  }
  function release(job,state='closed',code='') {
    const io=job.io;
    job.io=null;
    clear(job);
    if(io) {
      const cleanup=Promise.resolve().then(()=>io.close()).catch(()=>{});
      closing.add(cleanup);
      cleanup.finally(()=>closing.delete(cleanup));
      job.cleanup=cleanup;
    }
    if(job.state!==state) set(job,state,code);
    return job.cleanup;
  }
  function erase(job) {
    jobs.delete(job.terminalId);
    return release(job);
  }
  function age(job,at) {
    if(readable(job) || active(job)) {
      if(!allowed(job)) {erase(job);return;}
      if(job.state==='pending' && at-job.createdAt>=APPROVAL) release(job,'expired');
      if(job.state==='running') {
        const idle=at-job.touch;
        if(idle>=(job.epoch===0?FIRST_ATTACH:IDLE)) release(job,'expired');
        else if(job.attached && idle>=DETACH) {
          job.attached=false;
          job.wake?.();
        }
      }
      if(job.state==='exited' && at-job.updatedAt>=TAIL) erase(job);
    } else if(at-job.updatedAt>=IDLE) jobs.delete(job.terminalId);
  }
  function sweep() {
    const at=now();
    for(const job of jobs.values()) age(job,at);
    for(const [id,limit] of limits) if(at-limit.at>=IDLE) limits.delete(id);
  }
  const timer=config.available ? setInterval(sweep,1000).unref():null;
  function get(id,owner) {
    const job=jobs.get(id);
    check(job && (!owner || owned(job,owner)),'not_found');
    age(job,now());
    if(jobs.get(id)!==job) throw error(allowed(job)?'not_found':'forbidden');
    return job;
  }
  function propose(owner,r,limit) {
    const {rows,cols}=r.params;
    sweep();
    let activeCount=0,mine=0;
    for(const job of jobs.values()) {
      const same=owned(job,owner);
      if(same && job.requestId===r.id) {
        check(job.originalCols===cols && job.originalRows===rows,'conflict');
        return summary(job);
      }
      if(active(job)) {
        activeCount++;
        if(same) {
          check(job.state!=='pending','busy');
          mine++;
        }
      }
    }
    check(activeCount+closing.size<4 && mine<2 && jobs.size<128,'capacity');
    charge(limit,'requests',now(),1,6,60000);
    const at=now();
    const job={...owner,terminalId:randomUUID(),requestId:r.id,state:'pending',code:'',
      rows,cols,originalCols:cols,originalRows:rows,createdAt:at,updatedAt:at,epoch:0,
      ack:0,floor:0,latest:0,frames:[],bytes:0,input:0,receipts:new Map(),quota:{}};
    jobs.set(job.terminalId,job);
    notify(job);
    return summary(job);
  }
  function online() {check(config.available && !stopped,'unavailable');}
  async function approve(id) {
    online();
    const job=get(id);
    check(job.state==='pending' && !job.opening,'conflict');
    check(allowed(job),'forbidden');
    job.opening=true;
    const {cwd,workspaceId,cols,rows}=job;
    try {
      const io=runtime.open(root,{cwd,workspaceId,cols,rows},{
        authorized:()=>job.io===io && job.state==='pending' && now()-job.createdAt<APPROVAL && allowed(job),
        data(text) {
          if(job.io===io && active(job)) store(job,text);
        },
        exit(failed) {
          if(job.io!==io || !active(job)) return;
          job.io=null;
          if(failed || job.state==='pending') release(job,'failed','unavailable');
          else {
            set(job,'exited');
            const tails=[...jobs.values()].filter(j=>j.state==='exited').sort((a,b)=>a.updatedAt-b.updatedAt);
            for(const old of tails.slice(0,-4)) release(old,'closed','capacity');
          }
        },
      });
      job.io=io;
      await io.ready;
      if(job.io===io && job.state==='pending') {
        age(job,now());
        if(job.io===io) {
          job.touch=now();
          set(job,'running');
        }
      }
    } catch {
      if(job.state==='pending') release(job,'failed','unavailable');
    } finally {job.opening=false;}
    await job.cleanup;
    return summary(job,true);
  }
  function deny(id) {
    online();
    const job=get(id);
    check(job.state==='pending' && !job.opening,'conflict');
    release(job,'denied');
    return summary(job,true);
  }
  async function stop(id) {
    const job=get(id);
    await release(job);
    return summary(job,true);
  }
  function attach(job,r) {
    const {expectedEpoch}=r.params;
    check(readable(job),'conflict');
    if(r.id===job.attachment) {
      check(job.attached && expectedEpoch+1===job.epoch,'stale');
      return summary(job);
    }
    check(expectedEpoch===job.epoch,'stale');
    check(!job.writing,'busy');
    charge(job.quota,'attach',now(),1,12,10000);
    job.attachment=r.id;
    job.attached=true;
    job.epoch++;
    job.touch=now();
    job.wake?.();
    return summary(job);
  }
  function attached(job,p) {
    check(job.attached && job.epoch===p.epoch,'stale');
    check(readable(job),'conflict');
  }
  async function read(job,p,owner,signal) {
    attached(job,p);
    check(p.after<=job.latest,'conflict');
    charge(job.quota,'reads',now(),1,128);
    job.touch=now();
    if(job.state==='running' && p.after===job.latest && p.waitMs) {
      await wait(job,p.waitMs,signal);
      check(!signal?.aborted,'cancelled');
      check(get(job.terminalId,owner)===job && allowed(job),'forbidden');
      attached(job,p);
    }
    return readFrames(job,p.after,now());
  }
  async function mutate(job,r,text) {
    const {method,params:p}=r;
    attached(job,p);
    check(job.state==='running' && job.io,'conflict');
    const writing=method==='terminal.write';
    const digest=hash(JSON.stringify([method,p.inputSeq,p.epoch,p.data,p.cols,p.rows]));
    if(job.receipts.has(r.id)) {
      check(job.receipts.get(r.id)===digest,'conflict');
      return summary(job);
    }
    check(!job.writing,'busy');
    check(p.inputSeq===job.ack+1,'conflict');
    const size=writing?Buffer.byteLength(text):0;
    // 原生库可能在内核暂时无法写入时排队。对字节、次数及本次终端累计输入同时设限。
    check(job.ack<100000 && job.input+size<=4*MAX_RING,'capacity');
    charge(job.quota,'changes',now(),1,96);
    charge(job.quota,'input',now(),size,65536);
    check(allowed(job),'forbidden');
    job.writing=true;
    try {
      if(writing) await job.io.write(text);
      else await job.io.resize(p.cols,p.rows);
    } catch {
      if(job.state==='running') release(job,'failed','unavailable');
      throw error('unavailable');
    } finally {job.writing=false;}
    check(job.state==='running' && allowed(job),'forbidden');
    if(!writing) {job.cols=p.cols;job.rows=p.rows;}
    job.ack=p.inputSeq;
    job.input+=size;
    job.touch=job.updatedAt=now();
    job.receipts.set(r.id,digest);
    if(job.receipts.size>64) job.receipts.delete(job.receipts.keys().next().value);
    return summary(job);
  }
  async function dispatch(deviceId,r,grant,signal) {
    online();
    check(!signal?.aborted,'cancelled');
    check(Array.isArray(grant?.permissions) && grant.permissions.includes('terminal'),'forbidden');
    const {revision,workspaceId,cwd}=grant;
    const owner={deviceId,revision,workspaceId,cwd};
    check(allowed(owner),'forbidden');
    const text=validate(r,hostId,grant);
    const p=r.params;
    let limit=limits.get(deviceId);
    if(!limit) {
      check(limits.size<128,'capacity');
      limit={};
      limits.set(deviceId,limit);
    }
    limit.at=now();
    charge(limit,'operations',limit.at,1,256);
    let result;
    if(r.method==='terminal.list') {
      sweep();
      result={terminals:[...jobs.values()].filter(j=>owned(j,owner)).map(j=>summary(j))};
    } else if(r.method==='terminal.request') result=propose(owner,r,limit);
    else {
      const job=get(p.terminalId,owner);
      if(r.method==='terminal.attach') result=attach(job,r);
      else if(r.method==='terminal.read') {
        result=await read(job,p,owner,signal);
        // 即使缓存已经就绪，异步返回时也可能换页或停用，不能把旧屏幕交给失效附件。
        attached(job,p);
      }
      else if(r.method==='terminal.close') {
        // 代次 0 只表示撤回待批。电脑先完成批准时，须重新附加并明确选择结束。
        check(job.epoch===p.epoch && (p.epoch===0?job.state==='pending':job.attached),'stale');
        await release(job);
        result=summary(job);
      } else result=await mutate(job,r,text);
    }
    check(!signal?.aborted,'cancelled');
    check(allowed(owner),'forbidden');
    return envelope(r,result);
  }
  async function revoke(deviceId) {
    check(isUuid(deviceId));
    revoked.add(deviceId);
    // 正式授权记录由配对服务持久吊销。这里额外阻止刚撤权设备的迟到回调。
    if(revoked.size>256) revoked.delete(revoked.values().next().value);
    limits.delete(deviceId);
    const tasks=[];
    for(const job of jobs.values()) if(job.deviceId===deviceId) tasks.push(erase(job));
    await Promise.allSettled(tasks);
  }
  function close() {
    if(ending) return ending;
    stopped=true;
    clearInterval(timer);
    for(const job of jobs.values()) erase(job);
    limits.clear();
    revoked.clear();
    return ending=Promise.allSettled([...closing]).then(()=>{});
  }
  return Object.freeze({get available(){return config.available && !stopped;},
    get reason(){return stopped?'disabled':config.reason;},
    list(){sweep();return [...jobs.values()].map(j=>summary(j,true));},
    dispatch,approve,deny,stop,revoke,close});
}

module.exports={createTerminal};
