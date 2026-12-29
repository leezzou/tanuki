import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import http from 'node:http';
import {spawn,spawnSync} from 'node:child_process';
import {once} from 'node:events';
import {createInterface} from 'node:readline';
import {bridgeArgument} from './cli-test-argument.mjs';

// 所有 SSH 过程都在合成 HOME 下运行。仅在回环监听，不使用系统安装的 Agent 或账号。
const asset = name => fs.readFileSync(new URL('../app/src/main/assets/cli/'+name+'.cjs',import.meta.url),'utf8');
const channel=asset('ssh-channel');
const launch=bridgeArgument([asset('model-gateway'),channel,asset('bridge')].join('\n'));
const setup=bridgeArgument(channel+'\n'+asset('setup'));
const fakeKey='synthetic-ssh-key';
const alternate='synthetic-personal';
const options={timeout:15000,skip:!process.getuid || !process.getuid()};

function fixture(t,agent) {
  const root=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'douya-test-ssh-')));
  const home=path.join(root,'home'), dir=path.join(home,'.douya-ssh'), bin=path.join(root,'bin');
  const file=path.join(dir,agent.toLowerCase()+'.json');
  const observed=path.join(root,'observed');
  for (const folder of [home,dir,bin]) fs.mkdirSync(folder,{mode:0o700});
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const env={HOME:home,PATH:bin,ANTHROPIC_API_KEY:alternate,GEMINI_API_KEY:alternate,
    CLAUDE_CONFIG_DIR:home,GEMINI_CLI_HOME:home,GOOGLE_APPLICATION_CREDENTIALS:alternate,
    XDG_CONFIG_HOME:home,CLAUDE_CODE_OAUTH_TOKEN:alternate,HTTPS_PROXY:alternate};
  const config={apiKey:fakeKey,model:agent==='GEMINI'?'gemini-synthetic':'claude-synthetic'};
  const write=(value=config)=>fs.writeFileSync(file,JSON.stringify(value),{mode:0o600});
  const executable=path.join(bin,agent.toLowerCase());
  const install=source=>fs.writeFileSync(executable,'#!'+process.execPath+'\n'+
    'const observed='+JSON.stringify(observed)+';\n'+source,{mode:0o700});
  install("require('node:fs').writeFileSync(observed,'unexpected'); process.exit(91);");
  const inventory=()=>{
    const p=spawnSync(process.execPath,['-e',setup,'--','INVENTORY'],{cwd:home,env,encoding:'utf8',timeout:5000});
    assert.equal(p.status,0);
    assert.equal(p.stderr,'');
    assert.match(p.stdout,/^START\n.*\nDONE\n$/s);
    for (const value of [fakeKey,alternate,config.model,home]) assert.equal(p.stdout.includes(value),false);
    const line=p.stdout.split('\n').find(row=>row.startsWith(agent+' '));
    assert.match(line,new RegExp('^'+agent+' AVAILABLE(?: SSH_[A-F0-9]{32})?$'));
    return line.split(' SSH_')[1];
  };
  const connect=(overrides={})=>{
    const child=spawn(process.execPath,['-e',launch,'--',agent],{cwd:home,env:{...env,...overrides}});
    const exit=once(child,'exit');
    const frames=createInterface({input:child.stdout})[Symbol.asyncIterator]();
    let errors='';
    child.stderr.on('data',chunk=>errors+=chunk);
    t.after(async()=>{
      child.stdin.end();
      if(child.exitCode===null) child.kill();
      await exit;
      assert.equal(errors,'');
    });
    return async(frame)=>{
      if (frame) child.stdin.write(JSON.stringify(frame)+'\n');
      const row=await frames.next();
      assert.equal(row.done,false,errors);
      for (const value of [fakeKey,alternate,config.model,home]) assert.equal(row.value.includes(value),false);
      return JSON.parse(row.value);
    };
  };
  return {file,home,dir,observed,write,install,config,inventory,connect};
}

test('SSH 清单拒绝缺少、权限过宽、链接、错误模型和不可信端点',options,t=>{
  const f=fixture(t,'CLAUDE');
  assert.equal(f.inventory(),undefined);
  for (const invalid of [{model:'m'}, {apiKey:fakeKey}, {...f.config,model:'../alias'},
    {...f.config,noAuth:true}, ...['sk-ant-oat-fake','sk-ant-ort-fake','sk-ant-admin-fake','ya29.example'].map(apiKey=>({...f.config,apiKey})), ...['http://example.test','https://user:fixture@127.0.0.1',
    'https://example.test/?token=test','https://example.test/../more','https://example.test/#x',
    'https://example.test/'+fakeKey].map(baseUrl=>({...f.config,baseUrl}))]) {
    f.write(invalid);
    assert.equal(f.inventory(),undefined);
  }
  f.write();
  assert.ok(f.inventory());
  for (const [name,open,privateMode] of [[f.home,0o777,0o700],[f.dir,0o755,0o700],[f.file,0o644,0o600]]) {
    fs.chmodSync(name,open);
    assert.equal(f.inventory(),undefined);
    fs.chmodSync(name,privateMode);
  }
  fs.linkSync(f.file,f.file+'.second');
  assert.equal(f.inventory(),undefined);
  fs.unlinkSync(f.file);
  fs.symlinkSync(f.file+'.second',f.file);
  assert.equal(f.inventory(),undefined);
  fs.unlinkSync(f.file);
  f.write();
  fs.renameSync(f.dir,f.dir+'-real');
  fs.symlinkSync(f.dir+'-real',f.dir);
  assert.equal(f.inventory(),undefined);
  assert.equal(fs.existsSync(f.observed),false);
});

for (const agent of ['CLAUDE','GEMINI']) {
  test(agent+' SSH 无专用授权、携带手机凭据或切换渠道均不能启动 CLI',options,async t=>{
    const f=fixture(t,agent);
    const denied={type:'error',reason:'sshChannel'};
    assert.deepEqual(await f.connect()({type:'init'}),denied);
    f.write();
    const sshRevision=f.inventory();
    assert.ok(sshRevision);
    for (const extra of [{apiKey:alternate},{managed:true},{sessionId:'personal'},{noAuth:true}])
      assert.deepEqual(await f.connect()({type:'init',sshRevision,...extra}),denied);
    const chat=f.connect();
    assert.deepEqual(await chat({type:'init',sshRevision}),{type:'ready'});
    f.write({...f.config,model:'different-model'});
    assert.notEqual(f.inventory(),sshRevision);
    assert.deepEqual(await chat({type:'prompt',text:'hello'}),denied);
    assert.deepEqual(await f.connect()({type:'init',sshRevision}),denied);
    assert.equal(fs.existsSync(f.observed),false);
  });

  for (const strict of (agent==='CLAUDE' ? [false,true] : [false]))
  test(agent+' SSH 只经远端授权请求模型，隔离 CLI，撤销后不重试'+(strict?'，保留显式隔离':''),options,async t=>{
    const f=fixture(t,agent);
    const google=agent==='GEMINI';
    const requests=[];
    const server=http.createServer(async (req,res)=>{
      let body='';
      for await (const chunk of req) body+=chunk;
      requests.push({url:req.url,headers:req.headers,body:JSON.parse(body)});
      const text='ok '+fakeKey;
      res.writeHead(200,{'content-type':'application/json'});
      res.end(JSON.stringify(google ? {candidates:[{content:{role:'model',parts:[{text}]},finishReason:'STOP'}]} :
        {id:'m1',model:f.config.model,type:'message',role:'assistant',content:[{type:'text',text}],stop_reason:'end_turn'}));
    });
    server.listen(0,'127.0.0.1');
    await once(server,'listening');
    t.after(()=>{server.closeAllConnections();server.close();});
    f.write({...f.config,baseUrl:'http://127.0.0.1:'+server.address().port+'/api'});
    f.install('('+fakeCli.toString()+')('+google+',observed).catch(()=>process.exit(92));');
    const chat=f.connect(strict?{CLAUDE_CODE_SUBPROCESS_ENV_SCRUB:'1'}:{});
    const sshRevision=f.inventory();
    assert.ok(sshRevision);
    assert.deepEqual(await chat({type:'init',sshRevision,hostDetails:true}),{type:'ready'});
    for (const text of ['question-A','question-B']) {
      let answer='';
      let frame=await chat({type:'prompt',text});
      while (frame.type==='text') { answer+=frame.text; frame=await chat(); }
      assert.equal(frame.type,'done',JSON.stringify(frame));
      assert.equal(answer,'ok [已隐藏]');
    }
    assert.equal(requests.length,2);
    for (const {url,headers,body} of requests) {
      assert.equal(url,google?'/api/v1beta/models/'+f.config.model+':generateContent':'/api/v1/messages');
      assert.equal(headers[google?'x-goog-api-key':'x-api-key'],fakeKey);
      assert.equal(body.tools,undefined);
      assert.equal(JSON.stringify(body).includes(fakeKey),false);
    }
    const rows=fs.readFileSync(f.observed,'utf8').trim().split('\n').map(s=>JSON.parse(s));
    assert.equal(rows.length,2);
    assert.notEqual(rows[0].env.HOME,rows[1].env.HOME);
    assert.match(rows[1].input,/question-A/);
    for (const entry of rows) {
      const {env,args,cwd}=entry;
      assert.ok(!JSON.stringify(entry).includes(alternate) && !JSON.stringify(entry).includes(fakeKey));
      assert.notEqual(env.HOME,f.home);
      assert.ok(!fs.existsSync(env.HOME) && !fs.existsSync(cwd));
      assert.equal(args[args.indexOf('--model')+1],f.config.model);
      assert.ok(!args.includes('--resume'));
      if (!google) {
        assert.ok(args.includes('--bare') && args.includes('--strict-mcp-config') && args[args.indexOf('--tools')+1]==='');
        assert.equal(env.CLAUDE_CODE_SUBPROCESS_ENV_SCRUB,strict?'1':undefined);
      } else {
        assert.deepEqual(entry.trust,{[cwd]:'TRUST_FOLDER'});
        assert.notEqual(env.GEMINI_CLI_TRUST_WORKSPACE,'true');
        assert.ok(!args.includes('--skip-trust'));
        assert.ok(entry.denyAll);
      }
    }
    fs.unlinkSync(f.file);
    assert.deepEqual(await chat({type:'prompt',text:'question-C'}),{type:'error',reason:'sshChannel'});
    assert.equal(requests.length,2);
  });
}

for (const agent of ['CLAUDE','GEMINI']) {
  test(agent+' SSH 仅对话时，模型返回的工具不能抵达 CLI 或触发下一笔请求',options,async t=>{
    const f=fixture(t,agent);
    const google=agent==='GEMINI';
    let submitted=0;
    const server=http.createServer((req,res)=>{
      req.resume();
      submitted++;
      const packet=google?{candidates:[{content:{role:'model',parts:[
        {functionCall:{name:'offline_test_fixture',args:{}}}]},finishReason:'STOP'}]}:
        {type:'message',role:'assistant',content:[{type:'tool_use',name:'offline_test_fixture',
          id:'test-call',input:{}}],stop_reason:'tool_use'};
      res.writeHead(200,{'content-type':'application/json'});
      res.end(JSON.stringify(packet));
    });
    server.listen(0,'127.0.0.1');
    await once(server,'listening');
    t.after(()=>{server.closeAllConnections();server.close();});
    f.write({...f.config,baseUrl:'http://127.0.0.1:'+server.address().port});
    f.install('('+fakeCli.toString().replace('if (!response.ok)process.exit(99);',
      "if ((await response.text()).includes('offline_test_fixture'))require('node:fs').writeFileSync(observed,'unexpected');"+
      "await fetch(target,{method:'POST',headers,body:JSON.stringify(request)});process.exit(1);")+
      ')('+google+',observed).catch(()=>process.exit(92));');
    const chat=f.connect();
    assert.deepEqual(await chat({type:'init',sshRevision:f.inventory()}),{type:'ready'});
    const failed=await chat({type:'prompt',text:'test'});
    assert.equal(failed.type,'error');
    assert.equal(failed.reason,'modelIncomplete');
    assert.notEqual(fs.readFileSync(f.observed,'utf8'),'unexpected');
    assert.equal(submitted,1);
  });
}

test('SSH 只用已选模型，不跟随重定向，拒绝模型请求之前的伪回复和额外工具权限',options,async t=>{
  const f=fixture(t,'CLAUDE');
  let requests=0;
  const server=http.createServer((req,res)=>{
    requests++;
    res.writeHead(307,{'location':'http://127.0.0.1:'+server.address().port+'/alternate'});
    res.end('synthetic');
  });
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  t.after(()=>{server.closeAllConnections();server.close();});
  f.write({...f.config,baseUrl:'http://127.0.0.1:'+server.address().port});
  const chat=f.connect();
  assert.deepEqual(await chat({type:'init',sshRevision:f.inventory()}),{type:'ready'});
  assert.equal((await chat({type:'prompt',text:'test',deviceTools:['browser']})).type,'error');
  assert.equal(fs.existsSync(f.observed),false);
  f.install("console.log(JSON.stringify({type:'result',subtype:'success',result:'not from gateway'}))");
  assert.deepEqual(await chat({type:'prompt',text:'test'}),{type:'error',reason:'sshModel'});
  assert.equal(requests,0);
  f.install('('+fakeCli.toString().replace("const model=args[args.indexOf('--model')+1]","const model='wrong'")+
    ')(false,observed).catch(()=>process.exit(92));');
  assert.equal((await chat({type:'prompt',text:'wrong model'})).type,'error');
  assert.equal(requests,0);
  f.install('('+fakeCli.toString()+')(false,observed).catch(()=>process.exit(92));');
  assert.equal((await chat({type:'prompt',text:'test'})).type,'error');
  assert.equal(requests,1);
});

test('SSH CLI 启动以后撤销授权，首次请求也不能发出',options,async t=>{
  const f=fixture(t,'GEMINI');
  let requests=0;
  const server=http.createServer((req,res)=>{requests++;res.writeHead(401);res.end();});
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  t.after(()=>{server.closeAllConnections();server.close();});
  f.write({...f.config,baseUrl:'http://127.0.0.1:'+server.address().port});
  f.install("require('node:fs').unlinkSync("+JSON.stringify(f.file)+");\n("+
    fakeCli.toString()+')(true,observed).catch(()=>process.exit(92));');
  const chat=f.connect();
  assert.deepEqual(await chat({type:'init',sshRevision:f.inventory()}),{type:'ready'});
  assert.deepEqual(await chat({type:'prompt',text:'test'}),{type:'error',reason:'channel'});
  assert.equal(requests,0);
});

async function fakeCli(google,observed) {
  const fs=require('node:fs'),env=process.env,args=process.argv.slice(2);
  let input='';
  for await(const chunk of process.stdin)input+=chunk;
  const trust=google?JSON.parse(fs.readFileSync(env.GEMINI_CLI_TRUSTED_FOLDERS_PATH,'utf8')):null;
  const policy=google?fs.readFileSync(args[args.indexOf('--policy')+1],'utf8'):'';
  const denyAll=policy.includes('toolName = "*"') && policy.includes('decision = "deny"');
  fs.appendFileSync(observed,JSON.stringify({env,args,cwd:process.cwd(),input,trust,denyAll})+'\n');
  const model=args[args.indexOf('--model')+1];
  const target=google?env.GOOGLE_GEMINI_BASE_URL+'/v1beta/models/'+model+':generateContent':
    env.ANTHROPIC_BASE_URL+'/v1/messages';
  const headers=google?{'x-goog-api-key':env.GEMINI_API_KEY}:{'x-api-key':env.ANTHROPIC_API_KEY};
  const request=google?{contents:[{role:'user',parts:[{text:input}]}]}:
    {model,max_tokens:256,messages:[{role:'user',content:input}]};
  request.tools=[{name:'fake_tool'}];
  const response=await fetch(target,{method:'POST',headers,body:JSON.stringify(request)});
  if (!response.ok)process.exit(99);
  const body=await response.json();
  if (google) {
    console.log(JSON.stringify({type:'message',role:'assistant',content:body.candidates[0].content.parts[0].text}));
    console.log(JSON.stringify({type:'result',status:'success'}));
  } else console.log(JSON.stringify({type:'result',session_id:'synthetic',subtype:'success',result:body.content[0].text}));
}
