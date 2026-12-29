// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// 只在本机回环启动两个独立的服务。新建 HOME、项目、账号库，不访问电脑原有的会话。
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const http = require('node:http');
const net = require('node:net');
const {once} = require('node:events');
const {setTimeout:delay} = require('node:timers/promises');
const {configureCodex,responseStream} = require('./synthetic.cjs');
const {startHost} = require('../service.cjs');

function verify(condition) { if (!condition) throw new Error('invalid fixture state'); }

async function run(real) {
  const root = fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(),'douya-device-')));
  const home = path.join(root,'home');
  const temp = path.join(root,'tmp');
  fs.mkdirSync(path.join(home,'.codex'),{recursive:true,mode:0o700});
  fs.mkdirSync(temp,{mode:0o700});
  const env = process.env;
  process.env = {HOME:home, USERPROFILE:home, CODEX_HOME:path.join(home,'.codex'),
    TMPDIR:temp,TMP:temp,TEMP:temp,LANG:'en_US.UTF-8',APPDATA:home,LOCALAPPDATA:home,PATH:env.PATH,
    ...(process.platform==='win32'?{SystemRoot:env.SystemRoot,WINDIR:env.WINDIR}:{})};
  let a, b, api, control, issued=false, released=false, answered=false, finishedA=false, fault=false;
  const count={A:0,B:0};
  const gate = Promise.withResolvers();
  const stop = Promise.withResolvers();
  const sockets = new Set();
  const mock = side=>({
    async discover() { return [{id:'CODEX', name:'Codex',version:'0.0.1',available:true}]; },
    async launch({emit}) {
      let active;
      return {
        async send({taskId,text}) {
          active=taskId;
          count[side]++;
          const n=count[side];
          verify(text===(side==='A'?'alpha':'bravo')+'-'+n);
          await emit({taskId,type:'native.session',data:{id:'fixture-'+side}});
          await emit({taskId,type:'native.model',data:{name:'loopback'}});
          if(side==='A') {
            await emit({taskId,type:'tool',data:{name:'fixture-read',status:'started'}});
            await emit({taskId,type:'approval',data:{approvalId:'a-'+n,title:'确认一次操作',detail:'合成任务'}});
          } else {
            await gate.promise;
            await emit({taskId,type:'delta',data:{text:'bravo-reply-'+n}});
            await emit({taskId,type:'complete',data:{}});
          }
        },
        async answer({taskId,approvalId,decision}) {
          verify(active===taskId&&approvalId==='a-1'&&decision==='allow'&&!answered);
          answered=true;
          await gate.promise;
          await emit({taskId,type:'tool.result',data:{name:'fixture-read',status:'completed'}});
          await emit({taskId,type:'delta',data:{text:'alpha-'}});
          await emit({taskId,type:'delta',data:{text:'reply-1'}});
          await emit({taskId,type:'complete',data:{}});
          finishedA=true;
        },
        async cancel(taskId) {
          verify(active===taskId);
          await emit({taskId,type:'cancelled',data:{}});
        },
        async close(){active=null;},
      };
    }
  });
  function folder(side){
    const cwd=path.join(root,'project-'+side);
    fs.mkdirSync(path.join(cwd,'.git'),{recursive:true,mode:0o700});
    fs.writeFileSync(path.join(cwd,side+'.txt'),'file-'+side,{mode:0o600});
    return {root:path.join(root,'private-'+side),dir:cwd,label:'Lab '+side,port:0,address:'127.0.0.1'};
  }
  try {
    if(real){
      api=http.createServer(async(req,res)=>{
        try {
          verify(req.method==='POST' && req.url==='/v1/responses');
          const chunks=[];
          for await(const data of req) chunks.push(data);
          let bytes=Buffer.concat(chunks);
          if(req.headers['content-encoding']==='zstd') bytes=require('node:zlib').zstdDecompressSync(bytes);
          const prompt=JSON.parse(bytes.toString('utf8'));
          const text=JSON.stringify(prompt.input);
          const n=++count.B;
          verify(text.includes('bravo-'+n) && !text.includes('alpha-1') && (n===1||text.includes('bravo-reply-1')));
          await gate.promise;
          res.writeHead(200,{'content-type':'text/event-stream','cache-control':'no-cache'});
          responseStream(res,n,'bravo-reply-'+n);
        } catch { fault=true; res.destroy(); }
      });
      api.listen(0,'127.0.0.1');
      await once(api,'listening');
      configureCodex({home},'http://127.0.0.1:'+api.address().port+'/v1');
    }
    a=await startHost({...folder('A'),adapters:mock('A'),permissions:['chat','files.read','files.write']});
    b=await startHost({...folder('B'),...(real?{allowExtensions:true}:{adapters:mock('B')})});
    async function command(operation){
      if(operation==='begin'&&!issued) {
        issued=true;
        return [a.pair().link,b.pair().link];
      }
      if(operation==='release'&&issued&&!released){
        for (let n=0;n<1800&&(!answered||!count.B)&&!fault;n++) await delay(20);
        verify(!fault && answered && count.B===1 && a.stats().active===1 && b.stats().active===1);
        released=true;
        gate.resolve();
        for(let n=0;n<1500&&(!finishedA||b.stats().active)&&!fault;n++) await delay(20);
        verify(!fault && finishedA && !b.stats().active);
        return 'released';
      }
      if(operation==='stop-a'&&finishedA){
        await a.close();
        return 'stopped';
      }
      if(operation==='check') {
        verify(released && !fault && count.A===1 && count.B===2 && b.devices().length===0);
        return 'checked';
      }
      throw new Error('unexpected');
    }
    // 合成命令只接收固定的四个动作，测试数据不进入 instrumentation 命令行或诊断输出。
    control=net.createServer(socket=>{
      sockets.add(socket);
      socket.on('close',()=>sockets.delete(socket));
      socket.on('error',()=>{});
      socket.setTimeout(72000,()=>socket.destroy());
      let input='',done=false;
      socket.on('data',chunk=>{
        if(done||chunk.length>40||input.length>40)return socket.destroy();
        input+=chunk.toString('ascii');
        if(!input.includes('\n'))return;
        done=true;
        command(input.trim()).then(data=>socket.end(JSON.stringify({data})+'\n'),
          ()=>socket.end('{"error":true}\n'));
      });
    });
    control.listen(0,'127.0.0.1');
    await once(control,'listening');
    process.stdout.write(JSON.stringify({ports:[control.address().port,a.port,b.port]})+'\n');
    process.stdin.once('end',stop.resolve);
    process.stdin.once('data',stop.resolve);
    process.once('SIGTERM',stop.resolve);
    process.stdin.resume();
    const expiry=setTimeout(stop.resolve,300000);
    await stop.promise;
    clearTimeout(expiry);
    process.stdin.pause();
  } finally {
    gate.resolve();
    for(const item of sockets) item.destroy();
    control?.close();
    await Promise.allSettled([a?.close(),b?.close()]);
    api?.closeAllConnections();
    api?.close();
    process.env=env;
    fs.rmSync(root,{recursive:true,force:true});
  }
}

if (require.main===module) run(process.argv[2]==='--codex').catch(()=>{process.exitCode=1;});
