#!/usr/bin/env node
// 不访问网络或真实用户配置。伪 npm 按锁生成包目录，并验证调用参数、入口校验与切换失败时的行为。
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import {join, relative} from 'node:path';
import {tmpdir} from 'node:os';
import {spawn, spawnSync} from 'node:child_process';
import {createInterface} from 'node:readline';
import {once} from 'node:events';
import {createHash} from 'node:crypto';
const asset = name => fs.readFileSync(new URL('../app/src/main/assets/cli/'+name+'.cjs',import.meta.url),'utf8');
const source = asset('setup');
const bridge = asset('bridge');
const login = asset('codex-login');

const programs = {
  CODEX: ['codex', '@openai/codex', '0.180.0'],
  CLAUDE: ['claude', '@anthropic-ai/claude-code-', '2.1.357'],
  GEMINI: ['gemini', '@google/gemini-cli', '0.74.1'],
  OPENCODE: ['opencode', 'opencode-', '1.19.6'],
  QWEN: ['qwen','@qwen-code/qwen-code','0.31.0']
};

function fixture(t) {
  const base = fs.realpathSync(fs.mkdtempSync(join(tmpdir(),'douya-cli-')));
  t.after(() => fs.rmSync(base, {recursive:true,force:true}));
  const home = join(base,'user home');
  const bin = join(base,'bin');
  const work = join(base,'work');
  const agents = join(home,'.local/share/douya-cli');
  for (const dir of [home, bin, work]) fs.mkdirSync(dir);
  fs.writeFileSync(join(home,'.npmrc'),'registry=http://bad.invalid\n');
  fs.writeFileSync(join(work,'.npmrc'),'ignore-scripts=false\n');
  function run(args, env = {}, stdin = false) {
    const invoke = stdin ? ['-',...args] : ['-e',source,'--', ...args];
    const result = spawnSync(process.execPath, invoke, {
      encoding:'utf8', cwd:work, timeout:10000, input:stdin ? source : undefined,
      env:{HOME:home, PATH:bin, CANARY:'synthetic', npm_config_registry:'http://bad.invalid', ...env}
    });
    assert.ifError(result.error);
    assert.equal(result.status,0,result.stderr);
    assert.equal(result.stderr,'');
    return result.stdout.trim().split('\n');
  }
  function mock(mode = 'ok') {
    fs.writeFileSync(join(bin,'npm'), `#!${process.execPath}
      const fs = require('node:fs'), path = require('node:path'), assert = require('node:assert/strict');
      if(process.argv.includes('--version')) {console.log('11.1.0');process.exit(0)}
      const mode = ${JSON.stringify(mode)};
      for(const opt of ['ci','--ignore-scripts','--no-bin-links','--omit=optional','--registry=https://registry.npmjs.org'])
        assert(process.argv.includes(opt));
      assert(!process.env.CANARY && !process.env.npm_config_registry);
      assert(process.cwd().includes('/douya-cli/'));
      assert.notEqual(process.env.HOME,${JSON.stringify(home)});
      console.log('不允许透传'); console.error('不允许透传');
      if(mode==='fail') process.exit(1);
      const lock = JSON.parse(fs.readFileSync('package-lock.json'));
      for(const [pkg,d] of Object.entries(lock.packages)) {
        if(!pkg) continue;
        const name=pkg.slice('node_modules/'.length);
        assert(d.resolved.startsWith('https://registry.npmjs.org/' + name + '/-/'));
        assert.equal(Buffer.from(d.integrity.slice('sha512-'.length),'base64').length,64);
        assert.equal(lock.packages[''].dependencies[name],d.version);
        fs.mkdirSync(pkg,{recursive:true});
        fs.writeFileSync(pkg+'/package.json',JSON.stringify({name,version:mode==='wrong'?'0.0.1':d.version}));
        for (const file of ['vendor/aarch64-unknown-linux-musl/bin/codex','vendor/aarch64-apple-darwin/bin/codex',
          'vendor/x86_64-unknown-linux-musl/bin/codex','vendor/x86_64-apple-darwin/bin/codex',
          'claude','bundle/gemini.js','bin/opencode','cli-entry.js']) {
          fs.mkdirSync(path.dirname(pkg+'/'+file),{recursive:true});
          if (mode==='escape') fs.symlinkSync(${JSON.stringify(join(work,'.npmrc'))},pkg+'/'+file);
          else if(mode!=='missing') fs.writeFileSync(pkg+'/'+file,'#!/bin/sh\\nexit 7\\n');
        }
      }
    `,{mode:0o700});
  }
  return {base,home,bin,work,agents,run,mock};
}

for (const [key,[cli,pkg,version]] of Object.entries(programs)) {
  test(key + ' 独立安装与重复检测', t => {
    const {run,agents,mock} = fixture(t);
    if (key === 'QWEN' && Number(process.versions.node.split('.')[0]) < 22) {
      assert.deepEqual(run(['INSTALL',key]),['START','OLD_NODE']);
      return;
    }
    mock();
    assert.deepEqual(run(['CHECK',key]),['START','MISSING']);
    assert.deepEqual(run(['INSTALL',key]),['START','DOWNLOAD','VERIFY','INSTALLED']);
    const current = join(agents,key,'current');
    assert.equal(fs.readlinkSync(current),version);
    const modules = join(current,'node_modules');
    const target = relative(fs.realpathSync(modules),fs.realpathSync(join(modules,'.bin',cli)));
    if (key==='OPENCODE') assert.match(target,/^opencode-(linux|darwin)-[^/]+\/bin\/opencode$/);
    else assert.ok(target.startsWith(pkg));
    fs.accessSync(join(modules,'.bin',cli),fs.constants.X_OK);
    mock('fail');
    assert.deepEqual(run(['CHECK',key]),['START','INSTALLED']);
    assert.equal(run(['INSTALL',key]).at(-1),'INSTALLED');
    assert.deepEqual(fs.readdirSync(join(agents,key)).sort(), [version,'current']);
  });
}

test('识别 PATH 命令，不执行也不覆盖自装程序', t => {
  const {run,home,bin,mock} = fixture(t);
  for (const [name,cli] of [['CUSTOM','douya-agent'],['CODEX','codex']]) {
    const command = join(bin,cli);
    fs.writeFileSync(command,'#!/bin/sh\nexit 10\n',{mode:0o700});
    assert.deepEqual(run(['CHECK',name]),['START','AVAILABLE']);
    assert.equal(fs.readFileSync(command,'utf8'),'#!/bin/sh\nexit 10\n');
  }
  assert.deepEqual(run(['INSTALL','CUSTOM']),['START','UNSUPPORTED']);
  assert.ok(!fs.existsSync(join(home,'.local')));
  mock();
  assert.equal(run(['INSTALL','CODEX']).at(-1),'INSTALLED');
  assert.equal(fs.readFileSync(join(bin,'codex'),'utf8'),'#!/bin/sh\nexit 10\n');
});

test('通过 SSH 标准输入提供脚本时保持相同协议', t => {
  const {run,mock} = fixture(t);
  mock();
  assert.deepEqual(run(['CHECK','CLAUDE'],{},true),['START','MISSING']);
  assert.deepEqual(run(['--','INSTALL','CLAUDE'],{},true),['START','DOWNLOAD','VERIFY','INSTALLED']);
  assert.deepEqual(run(['CHECK','CLAUDE']),['START','INSTALLED']);
});

test('没有 npm、非法程序、额外参数均不会创建安装目录', t => {
  const {run,home} = fixture(t);
  assert.deepEqual(run(['INSTALL','GEMINI']),['START','NO_NPM']);
  for(const args of [['INSTALL','../bad'],['INSTALL','toString'],['CHECK','CUSTOM','x'],['RUN','CODEX']])
    assert.deepEqual(run(args),['START','UNSUPPORTED']);
  assert.ok(!fs.existsSync(join(home,'.local')));
});

test('Node 版本过低时区别于缺少可执行文件，安装前即停止', t => {
  const {home,work,bin,mock} = fixture(t);
  mock();
  const old = "Object.defineProperty(process.versions,'node',{value:'18.20.8'});\n";
  for (const action of ['INSTALL','CHECK']) {
    const result = spawnSync(process.execPath,['-e',old + source,'--',action,'CODEX'],{
      cwd:work,env:{HOME:home,PATH:bin},encoding:'utf8',timeout:10000
    });
    assert.equal(result.status,0,result.stderr);
    assert.equal(result.stdout,'START\nOLD_NODE\n');
    assert.ok(!fs.existsSync(join(home,'.local')));
  }
});

test('下载、包名版本、缺失入口、入口越界失败均保留已安装版本', t => {
  const {run,agents,mock,work} = fixture(t);
  const base = join(agents,'CODEX');
  fs.mkdirSync(join(base,'0.15.0'),{recursive:true});
  fs.symlinkSync('0.15.0',join(base,'current'));
  fs.writeFileSync(join(base,'0.15.0/previous'),'old');
  for (const mode of ['fail','wrong','missing','escape']) {
    mock(mode);
    assert.equal(run(['INSTALL','CODEX']).at(-1),'FAILED');
    assert.equal(fs.readlinkSync(join(base,'current')),'0.15.0');
    assert.equal(fs.readFileSync(join(base,'0.15.0/previous'),'utf8'),'old');
    assert.deepEqual(fs.readdirSync(base).sort(),['0.15.0','current']);
    assert.equal(fs.statSync(join(work,'.npmrc')).mode & 0o111,0);
  }
});

test('拒绝通过用户目录链接、current 链接或同名目录改写其他文件', t => {
  const {run,mock,agents,home,work} = fixture(t);
  mock();
  fs.symlinkSync(work,join(home,'.local'));
  assert.equal(run(['INSTALL','CODEX']).at(-1),'FAILED');
  assert.deepEqual(fs.readdirSync(work),['.npmrc']);
  fs.unlinkSync(join(home,'.local'));
  const base = join(agents,'CODEX');
  fs.mkdirSync(base,{recursive:true});
  fs.symlinkSync(work,join(base,'current'));
  assert.equal(run(['INSTALL','CODEX']).at(-1),'FAILED');
  assert.equal(fs.readlinkSync(join(base,'current')),work);
  fs.unlinkSync(join(base,'current'));
  fs.mkdirSync(join(base,'0.180.0'));
  assert.equal(run(['INSTALL','CODEX']).at(-1),'FAILED');
  assert.deepEqual(fs.readdirSync(join(base,'0.180.0')),[]);
});

test('仅受管 Codex 登录可提供官方设备码，忽略其他输出', t => {
  const {run,agents,mock,home,work,bin} = fixture(t);
  mock();
  assert.equal(run(['INSTALL','CODEX']).at(-1),'INSTALLED');
  const cli = fs.realpathSync(join(agents,'CODEX/current/node_modules/.bin/codex'));
  function invoke(site) {
    fs.writeFileSync(cli,'#!/bin/sh\n[ "$1 $2" = "login --device-auth" ] || exit 2\n'+
      "echo 'synthetic-private' >&2\necho 'synthetic-private'\n"+
      "printf '\\033[34m"+site+"\\033[0m\\n\\033[34mAB12-CD34\\033[0m\\n'\n");
    const result = spawnSync(process.execPath,['-e',source+'\n'+login,'--','CHECK','CODEX'],{
      cwd:work,env:{HOME:home,PATH:bin},encoding:'utf8',timeout:10000
    });
    assert.ifError(result.error);
    assert.equal(result.stderr,'');
    return result.stdout.trim().split('\n');
  }
  const site = 'https://auth.openai.com/codex/device';
  assert.deepEqual(invoke(site),['START','INSTALLED','DEVICE '+site+' AB12-CD34','SUCCESS']);
  assert.deepEqual(invoke(site+'?x=1'),['START','INSTALLED','FAILED']);
  assert.deepEqual(invoke('https://bad.invalid/codex/device'),['START','INSTALLED','FAILED']);
  assert.deepEqual(run(['CHECK','CODEX']),['START','INSTALLED']);
});

for (const [key,command,entry] of [['PI','pi','pi/pi'],['GOOSE','goose','goose'],['ANTIGRAVITY','agy','antigravity']]) {
  test(key+' 只解压固定摘要匹配的归档', t => {
    const {bin,work,home,agents} = fixture(t);
    fs.mkdirSync(join(work,'pi'));
    fs.writeFileSync(join(work,entry),'#!/bin/sh\nexit 0\n');
    const tar = spawnSync('tar',['-czf','-',entry],{cwd:work});
    assert.equal(tar.status,0);
    const digest = createHash('sha256').update(tar.stdout).digest('hex');
    function runWith(hash) {
      const pre = "globalThis.fetch=async url=>({ok:true,url,body:[Buffer.from('"+tar.stdout.toString('base64')+"','base64')]});\n";
      const synthetic = source.replace('say(\'START\');',
        "programs."+key+".archive[system]=['https://fixture.invalid/archive','"+hash+"'];say('START');");
      const result = spawnSync(process.execPath,['-e',pre+synthetic,'--','INSTALL',key],{
        cwd:work,env:{HOME:home,PATH:bin},encoding:'utf8',timeout:15000
      });
      assert.equal(result.status,0,result.stderr);
      return result.stdout.trim().split('\n');
    }
    assert.deepEqual(runWith('0'.repeat(64)),['START','DOWNLOAD','VERIFY','FAILED']);
    assert.ok(!fs.existsSync(join(agents,key,'current')));
    assert.deepEqual(runWith(digest),['START','DOWNLOAD','VERIFY','INSTALLED']);
    fs.accessSync(join(agents,key,'current/node_modules/.bin',command),fs.constants.X_OK);
  });
}

function harness(t,key,command,script) {
  const {home,work,bin} = fixture(t);
  fs.writeFileSync(join(bin,command),'#!'+process.execPath+'\n'+script,{mode:0o700});
  const child = spawn(process.execPath,['-e',bridge,'--',key],{
    cwd:work,env:{HOME:home,PATH:bin,OPENAI_API_KEY:'synthetic-inherited',OTHER_PRIVATE:'synthetic-parent'}
  });
  t.after(()=>child.kill());
  const lines = createInterface({input:child.stdout})[Symbol.asyncIterator]();
  const send = frame=>child.stdin.write(JSON.stringify(frame)+'\n');
  async function read() {
    const {value,done} = await lines.next();
    assert.ok(!done,'桥提前退出');
    assert.doesNotMatch(value,/synthetic-secret|synthetic-private|synthetic-parent|synthetic-inherited/);
    return JSON.parse(value);
  }
  async function turn(text) {
    const events = [];
    send({type:'prompt',text});
    for (;;) {
      const event = await read();
      events.push(event);
      if (['done','error'].includes(event.type)) return events;
    }
  }
  return {home,send,read,turn,child};
}

const exampleId = 'aa123456-a07f-4afb-9b79-0f4034baf4bb';
for (const [key,command,flags,events] of [
  ['CODEX','codex',['exec','--json','read-only','-'],[
    {type:'thread.started',thread_id:exampleId},{type:'error',message:'Reconnecting...'},
    {type:'item.completed',item:{type:'agent_message',text:'你好'}}]],
  ['CLAUDE','claude',['--print','--verbose','stream-json'],[
    {type:'system',session_id:exampleId},
    {type:'stream_event',event:{type:'content_block_delta',delta:{type:'text_delta',text:'你好'}}},
    {type:'assistant',message:{content:[{type:'text',text:'你好'}]}},{type:'result',result:'你好'}]],
  ['GEMINI','gemini',['--prompt','stream-json'],[
    {type:'init',session_id:exampleId},{type:'message',role:'user',content:'synthetic-private'},
    {type:'message',role:'assistant',content:'你好',delta:true}]],
  ['QWEN','qwen',['--output-format','stream-json'],[
    {type:'system',session_id:exampleId},{type:'assistant',message:{content:[{type:'text',text:'你好'}]}}]],
  ['OPENCODE','opencode',['run','--format','json'],[
    {type:'text',sessionID:exampleId,part:{text:'你好'}}]],
  ['ANTIGRAVITY','agy',['--input-format','stream-json'],[
    {event:'init',conversation_id:exampleId},{event:'step_update',step_update:{step_type:'agent_response',text_delta:'你好'}}]],
  ['GOOSE','goose',['run','--name','--instructions','-','stream-json'],[
    {type:'message',message:{role:'assistant',content:[{type:'text',text:'你好'}]}}]],
  ['PI','pi',['--print','--mode','json','--no-tools','--session-id'],[
    {type:'message_update',assistantMessageEvent:{type:'text_delta',delta:'你好'}}]]
]) {
  test(key+' 使用固定命令、标准输入、助手文本和独立恢复标识',{timeout:20000},async t => {
    const {send,read,turn} = harness(t,key,command,[
      "const fs=require('node:fs'),args=process.argv.slice(2);",
      "const input=fs.readFileSync(0,'utf8');",
      "if (!"+JSON.stringify(flags)+".every(x=>args.includes(x))) process.exit(2);",
      "if (args.join(' ').includes('synthetic')||process.env.OTHER_PRIVATE||process.env.OPENAI_API_KEY)process.exit(3);",
      "if (!input.includes('synthetic-prompt'))process.exit(4);",
      "if (input.includes('second')&&!args.some(x=>/^douya-|^[0-9a-f-]{36}$/.test(x))) process.exit(5);",
      "console.error('synthetic-private');",
      "for (const item of "+JSON.stringify(events)+")console.log(JSON.stringify(item));"
    ].join('\n'));
    send({type:'init'});
    assert.equal((await read()).type,'ready');
    for (const suffix of ['first','second']) {
      const events = await turn('synthetic-prompt '+suffix);
      assert.equal(events.at(-1).type,'done');
      assert.equal(events.filter(e=>e.type==='text').map(e=>e.text).join(''),'你好');
      if (suffix === 'first') assert.ok(events.some(e=>e.type==='session' && e.id));
    }
  });
}

test('自定义命令回填历史，不泄露分片密钥、环境或错误内容',{timeout:15000},async t=>{
  const {send,read,turn} = harness(t,'CUSTOM','douya-agent',[
    "const input=require('fs').readFileSync(0,'utf8');",
    "if(!input.includes('earlier')||!input.includes('synthetic-prompt')||process.argv.length!==2)process.exit(1);",
    "if (process.env.OPENAI_API_KEY||process.env.DOUYA_API_KEY!=='synthetic-secret')process.exit(1);",
    "if (input.endsWith('fail\\n')){console.error('synthetic-private');process.exit(9)}",
    "process.stdout.write('text:synthetic-');setTimeout(()=>process.stdout.write('secret'),40);"
  ].join('\n'));
  send({type:'init',apiKey:'synthetic-secret',history:[{role:'user',text:'earlier'}]});
  assert.equal((await read()).type,'ready');
  const events = await turn('synthetic-prompt');
  assert.equal(events.map(e=>e.text).join(''),'text:[已隐藏]');
  assert.equal((await turn('synthetic-prompt fail')).at(-1).type,'error');
});

test('取消只发一个结束事件并能再次提问',{timeout:15000},async t=>{
  const {send,read,turn} = harness(t,'CUSTOM','douya-agent',
    "const text=require('fs').readFileSync(0,'utf8');process.stdout.write('started');if(text.startsWith('wait'))setInterval(()=>{},2000);");
  send({type:'init'});
  assert.equal((await read()).type,'ready');
  send({type:'prompt',text:'wait'});
  assert.equal((await read()).text,'started');
  send({type:'cancel'});
  assert.deepEqual(await read(),{type:'done',reason:'cancelled'});
  assert.equal((await turn('again')).at(-1).type,'done');
});

test('无鉴权网关不复用默认账号，禁止错误组合',{timeout:15000},async t=>{
  const {home,send,read,turn} = harness(t,'CODEX','codex',[
    "const fs=require('fs');fs.readFileSync(0);",
    "if(process.env.CODEX_API_KEY||process.env.OPENAI_API_KEY||process.env.DOUYA_GATEWAY_KEY!=='douya-local')process.exit(1);",
    "if(fs.existsSync(process.env.HOME+'/private-fixture'))process.exit(1);",
    "console.log(JSON.stringify({type:'item.completed',item:{type:'agent_message',text:'ok'}}));"
  ].join('\n'));
  fs.writeFileSync(join(home,'private-fixture'),'synthetic-private');
  send({type:'init',noAuth:true,baseUrl:'http://10.0.2.2:8811/v1'});
  assert.equal((await read()).type,'ready');
  assert.equal((await turn('hi')).at(-1).type,'done');
  for (const options of [{noAuth:true},{baseUrl:'https://example.org'},{noAuth:true,apiKey:'synthetic-secret',baseUrl:'https://example.org'},
      {sessionId:'../../x'},{sessionId:'latest'},{baseUrl:'http://example.org',apiKey:'synthetic-secret'}]) {
    const rejected = harness(t,'CODEX','codex','process.exit(9)');
    rejected.send({type:'init',...options});
    assert.equal((await rejected.read()).type,'error');
  }
});

test('Linux ARM64 平台清单与受管入口保持一致，登录不会发给其他程序', t=>{
  const {home,work,bin,agents,mock} = fixture(t);
  mock();
  const linux = [
    "Object.defineProperty(process,'platform',{value:'linux'});",
    "Object.defineProperty(process,'arch',{value:'arm64'});",
    source,login
  ].join('\n');
  const expected = {
    CODEX:'@openai/codex/vendor/aarch64-unknown-linux-musl/bin/codex',
    CLAUDE:'@anthropic-ai/claude-code-linux-arm64/claude',
    GEMINI:'@google/gemini-cli/bundle/gemini.js',
    OPENCODE:'opencode-linux-arm64/bin/opencode',
    QWEN:'@qwen-code/qwen-code/cli-entry.js'
  };
  for (const [key,entry] of Object.entries(expected)) {
    if (key === 'QWEN' && Number(process.versions.node.split('.')[0]) < 22) continue;
    const result = spawnSync(process.execPath,['-e',linux,'--','INSTALL',key],{
      cwd:work,env:{HOME:home,PATH:bin},encoding:'utf8',timeout:15000
    });
    assert.equal(result.status,0,result.stderr);
    assert.equal(result.stdout,'START\nDOWNLOAD\nVERIFY\nINSTALLED\n');
    const modules = fs.realpathSync(join(agents,key,'current/node_modules'));
    assert.equal(fs.realpathSync(join(modules,'.bin',programs[key][0])),join(modules,entry));
  }
});

test('关闭标准输入回收进行中的 CLI，不把后台消息送回其他会话',{timeout:15000},async t=>{
  const {send,read,child} = harness(t,'CUSTOM','douya-agent',
    "require('fs').readFileSync(0);process.stdout.write('started');setInterval(()=>{},2000);");
  send({type:'init'});
  assert.equal((await read()).type,'ready');
  send({type:'prompt',text:'wait'});
  assert.equal((await read()).text,'started');
  const closed = once(child,'close');
  child.stdin.end();
  assert.deepEqual(await closed,[0,null]);
});

test('自定义网关按 CLI 适配版本路径，保留代理前缀与 OpenAI 兼容路径',{timeout:30000},async t=>{
  for (const [key,cmd,provider,sourceRoot,expected,variable] of [
    ['CLAUDE','claude','anthropic','/proxy/v1/','/proxy','ANTHROPIC_BASE_URL'],
    ['CLAUDE','claude','anthropic','/proxy','/proxy','ANTHROPIC_BASE_URL'],
    ['GEMINI','gemini','google','/proxy/v1beta','/proxy','GOOGLE_GEMINI_BASE_URL'],
    ['GEMINI','gemini','google','/proxy','/proxy','GOOGLE_GEMINI_BASE_URL'],
    ['GOOSE','goose','openai','/proxy/v1','/proxy','OPENAI_HOST'],
    ['GOOSE','goose','anthropic','/proxy/v1','/proxy','ANTHROPIC_HOST'],
    ['OPENCODE','opencode','anthropic','/proxy','/proxy/v1','openCode'],
    ['OPENCODE','opencode','google','/proxy','/proxy/v1beta','openCode'],
    ['OPENCODE','opencode','google','/proxy/v1beta/','/proxy/v1beta','openCode'],
    ['OPENCODE','opencode','openai','/proxy','/proxy','openCode'],
    ['OPENCODE','opencode','openrouter','/proxy/v1','/proxy/v1','openCode'],
    ['QWEN','qwen','openai','/proxy/v1','/proxy/v1','OPENAI_BASE_URL'],
    ['CODEX','codex','openai','/proxy/v1','/proxy/v1','config']
  ]) {
    const base = 'https://gateway.example';
    const {send,read,turn} = harness(t,key,cmd,[
      "const fs=require('fs');fs.readFileSync(0);",
      "const variable="+JSON.stringify(variable)+",expected="+JSON.stringify(base+expected)+";",
      "if(variable==='config'){",
      "  if(!fs.readFileSync(process.env.HOME+'/.codex/config.toml','utf8').includes('base_url = '+JSON.stringify(expected))) process.exit(1);",
      "}else if(variable==='openCode'){",
      "  const provider="+JSON.stringify(provider)+";",
      "  if(JSON.parse(process.env.OPENCODE_CONFIG_CONTENT).provider[provider].options.baseURL!==expected)process.exit(1);",
      "  if(!process.argv.includes(provider+'/vendor/model')) process.exit(1);",
      "  console.log(JSON.stringify({type:'text',part:{text:'ok'}}));",
      "}else if(process.env[variable]!==expected)process.exit(1);",
      "console.log(JSON.stringify({type:'item.completed',item:{type:'agent_message',text:'ok'}}));",
      "console.log(JSON.stringify({type:'assistant',message:{content:[{type:'text',text:'ok'}]}}));",
      "console.log(JSON.stringify({type:'message',role:'assistant',content:'ok',message:{role:'assistant',content:[{type:'text',text:'ok'}]}}));"
    ].join('\n'));
    send({type:'init',provider,noAuth:true,baseUrl:base+sourceRoot,model:key==='OPENCODE'?'vendor/model':''});
    assert.equal((await read()).type,'ready');
    assert.equal((await turn('synthetic-prompt')).at(-1).type,'done',key+' '+provider);
  }
});
