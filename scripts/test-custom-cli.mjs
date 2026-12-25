#!/usr/bin/env node
// 真实桥和固定解释器。仅使用独立临时 HOME、合成程序和回环模型，不访问用户配置。
import test from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createHash, randomUUID} from 'node:crypto';
import {once} from 'node:events';
import fs from 'node:fs';
import {createServer} from 'node:http';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {createInterface} from 'node:readline';
import {bridgeArgument} from './cli-test-argument.mjs';

const asset = name => fs.readFileSync(new URL('../app/src/main/assets/cli/'+name+'.cjs', import.meta.url),'utf8');
const bridge = asset('bridge');
const bundled = asset('model-gateway')+'\n\n'+bridge;
const compiled = bridgeArgument(bundled);

function fixture(t, {local=true, program='CUSTOM'}={}) {
  const root=fs.mkdtempSync(join(tmpdir(),'douya-script-'));
  const home=join(root,'home'), cwd=join(root,'workspaces'), bin=join(root,'bin');
  for (const dir of [home,cwd,bin]) fs.mkdirSync(dir);
  for (const command of ['douya-agent','codex']) fs.writeFileSync(join(bin,command),
    '#!/bin/sh\necho PATH >> unexpected\necho legacy\n',{mode:0o700});
  const child=spawn(process.execPath,['-e',local?compiled:bridge,'--',program],{
    cwd,env:{HOME:home,PATH:bin,OPENAI_API_KEY:'synthetic',HTTP_PROXY:'synthetic',XDG_CONFIG_HOME:'synthetic'},
    stdio:['pipe','pipe','pipe']
  });
  const end=once(child,'close');
  let errors='';
  child.stderr.on('data',buf=>errors+=buf);
  const stream=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  t.after(async()=>{
    if (child.exitCode==null) child.stdin.end();
    const timer=setTimeout(()=>child.kill('SIGKILL'),3000);
    await end;
    clearTimeout(timer);
    const fellBack=fs.existsSync(join(cwd,'unexpected'));
    fs.rmSync(root,{recursive:true,force:true});
    assert.equal(errors,'');
    assert.equal(fellBack,false);
  });
  const send=row=>child.stdin.write(JSON.stringify(row)+'\n');
  const read=async()=>{
    const event=await stream.next();
    assert.equal(event.done,false);
    return JSON.parse(event.value);
  };
  async function request(text, permit) {
    send({type:'prompt',text});
    let reply='';
    for (;;) {
      const frame=await read();
      if (frame.type==='channel') {
        assert.ok(permit);
        send({type:'access',request:frame.request,route:permit()});
      } else if (frame.type==='text') reply+=frame.text;
      else return {reply,...frame};
    }
  }
  return {send,read,request,cwd,home};
}
function script(kind, body) {
  return {kind, identity:randomUUID(), source:Buffer.from(body).toString('base64'),
    sha256:createHash('sha256').update(body).digest('hex')};
}

test('本地桥只在明确发送后运行 CJS，原样承接 stdin、历史与 stdout，代码不在参数中', {timeout:15000},async t=>{
  assert.ok(Buffer.byteLength(compiled)<125000);
  const {send,read,request,cwd,home}=fixture(t);
  const source=[
    '#!/bin/false',
    'const fs=require("node:fs");',
    'const input=fs.readFileSync(0,"utf8");',
    'const e=process.env;',
    'if (e.OPENAI_API_KEY || e.HTTP_PROXY || e.XDG_CONFIG_HOME || e.DOUYA_API_KEY) process.exit(2);',
    'if (!e.HOME.endsWith("."+e.DOUYA_MODEL) && !e.HOME.includes("douya-cli/profiles/")) process.exit(3);',
    'if (process.argv.some(a=>a.includes("user-prog")) || process.execArgv.some(a=>a.includes("user-prog"))) process.exit(4);',
    'fs.appendFileSync("calls","!");',
    'process.stdout.write(JSON.stringify(["user-prog",e.DOUYA_MODEL,input]));'
  ].join('\n');
  const body=source+'\n//'+'x'.repeat(65536-Buffer.byteLength(source)-3);
  send({type:'init',model:'offline',customScript:script('cjs',body)});
  assert.deepEqual(await read(),{type:'ready'});
  assert.deepEqual(fs.readdirSync(cwd),[]);
  const first=await request('你好\nsecond');
  assert.equal(first.type,'done');
  assert.deepEqual(JSON.parse(first.reply),['user-prog','offline','你好\nsecond\n']);
  const second=await request('next');
  assert.match(second.reply,/你好/);
  assert.match(second.reply,/next/);
  assert.equal(fs.readFileSync(join(cwd,'calls'),'utf8'),'!!');
  assert.deepEqual(fs.readdirSync(cwd),['calls']);
  assert.deepEqual(fs.readdirSync(home),['.local']);
});

for(const [kind,body] of [
  ['python','#!/bin/false\nimport sys\nprint("python:" + sys.stdin.read().strip())\n'],
  ['sh','#!/bin/false\nIFS= read -r value; printf "sh:%s" "$value"\n'],
  ['bash','#!/bin/false\nIFS= read -r value; printf "bash:%s" "$value"\n'],
  ['mjs','#!/bin/false\nimport fs from "node:fs"; console.log("mjs:"+fs.readFileSync(0,"utf8").trim());\n']
]) test('固定解释器 '+kind+' 不解释用户输入和文件首行',{timeout:10000},async t=>{
  const {send,read,request,cwd}=fixture(t);
  send({type:'init',customScript:script(kind,body)});
  assert.equal((await read()).type,'ready');
  const text='$(touch executed) hello; echo';
  const result=await request(text);
  assert.equal(result.type,'done');
  assert.equal(result.reply.trim(),kind+':'+text);
  assert.deepEqual(fs.readdirSync(cwd),[]);
});

test('远端、官方程序、载荷损坏、额外密钥和危险内容全部拒绝，不回退到 PATH',{timeout:20000},async t=>{
  const valid=script('cjs','console.log(1)');
  for (const [target,copy,options] of [
    [{local:false},valid], [{program:'CODEX'},valid], [{},valid,{apiKey:'synthetic'}],
    [{},{...valid,kind:'cmd'}], [{},{...valid,sha256:'0'.repeat(64)}], [{},{...valid,path:'../file'}],
    [{},script('cjs','a'.repeat(65537))], [{},script('sh','echo \u202ehidden')], [{},script('python','x\u0000')],
    [{},script('sh',Buffer.from([0xc1]))], [{},null]
  ]) {
    const {send,read}=fixture(t,target);
    send({type:'init',customScript:copy,...options});
    assert.equal((await read()).type,'error');
  }
});

test('授权每次复核，网关临时凭据不会进入下一轮，拒绝时不再访问模型',{timeout:15000},async t=>{
  const seen=[];
  const server=createServer(async(req,res)=>{
    let data='';
    for await (const chunk of req) data+=chunk;
    seen.push([req.url,req.headers.authorization,JSON.parse(data).model]);
    res.writeHead(200,{'content-type':'application/json'});
    res.end(JSON.stringify({choices:[{message:{role:'assistant',content:'allowed'},finish_reason:'stop'}]}));
  });
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  t.after(()=>server.close());
  const {send,read,request}=fixture(t);
  const source=[
    'const e=process.env;',
    'if (e.DOUYA_PROVIDER!=="openai" || e.DOUYA_API_KEY==="synthetic-upstream" || !e.DOUYA_BASE_URL.startsWith("http://127.0.0.1:")) process.exit(9);',
    'const b={model:e.DOUYA_MODEL,messages:[{role:"user",content:"hello"}]};',
    'const auth="Bearer "+e.DOUYA_API_KEY;',
    'fetch(e.DOUYA_BASE_URL+"/chat/completions",{method:"POST",headers:{authorization:auth,"content-type":"application/json"},body:JSON.stringify(b)})',
    '.then(async r=>{ if (!r.ok) process.exit(7); console.log((await r.json()).choices[0].message.content+" "+e.DOUYA_API_KEY) })'
  ].join('\n');
  send({type:'init',customScript:script('cjs',source),managed:true,profileRevision:'synthetic',model:'fixture'});
  assert.equal((await read()).type,'ready');
  const ok=await request('go',()=>({provider:'openai',apiKey:'synthetic-upstream',baseUrl:'http://127.0.0.1:'+server.address().port+'/v1'}));
  assert.equal(ok.type,'done');
  assert.equal(ok.reply.trim(),'allowed [已隐藏]');
  const denied=await request('again',()=>null);
  assert.equal(denied.type,'error');
  assert.equal(denied.reason,'channel');
  assert.deepEqual(seen,[['/v1/chat/completions','Bearer synthetic-upstream','fixture']]);
});

test('运行中的副本可取消，同一桥仍可继续发新消息',{timeout:12000},async t=>{
  const {send,read,request}=fixture(t);
  const body='const input=require("node:fs").readFileSync(0,"utf8"); if(input.includes("hold")){ console.log("wait"); setInterval(()=>{},1000); } else console.log("again");';
  send({type:'init',customScript:script('cjs',body)});
  assert.equal((await read()).type,'ready');
  send({type:'prompt',text:'hold'});
  assert.equal((await read()).type,'text');
  send({type:'cancel'});
  assert.deepEqual(await read(),{type:'done',reason:'cancelled'});
  assert.equal((await request('next')).reply.trim(),'again');
});
