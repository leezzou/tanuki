#!/usr/bin/env node
// 不访问网络或真实用户配置。伪 npm 按锁生成包目录，并验证调用参数、入口校验与切换失败时的行为。
import test from 'node:test';
import {bridgeArgument} from './cli-test-argument.mjs';
import {createServer} from 'node:http';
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
const bridge = asset('model-gateway')+'\n'+asset('bridge');
const login = asset('codex-login');

const programs = {
  CODEX: ['codex', '@openai/codex', '0.180.0'],
  CLAUDE: ['claude', '@anthropic-ai/claude-code-', '2.1.358'],
  GEMINI: ['gemini', '@google/gemini-cli', '0.74.1'],
  OPENCODE: ['opencode', 'opencode-', '1.19.6'],
  QWEN: ['qwen','@qwen-code/qwen-code','0.31.1']
};

function fixture(t, workspace = 'work') {
  const base = fs.realpathSync(fs.mkdtempSync(join(tmpdir(),'douya-cli-')));
  t.after(() => fs.rmSync(base, {recursive:true,force:true}));
  const home = join(base,'user home');
  const bin = join(base,'bin');
  const work = join(base,workspace);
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

test('一次核对全部程序，隔离损坏目录，不安装、不执行 CLI', t => {
  const {home,bin,run,agents,mock} = fixture(t);
  mock();
  assert.deepEqual(run(['INSTALL','CODEX']),['START','DOWNLOAD','VERIFY','INSTALLED']);
  fs.writeFileSync(join(bin,'douya-agent'),'#!/bin/sh\nexit 9\n',{mode:0o700});
  fs.symlinkSync(bin,join(agents,'CLAUDE'));
  const files = fs.readdirSync(agents);
  const rows = run(['INVENTORY']);
  assert.equal(rows[0],'START');
  assert.equal(rows.at(-1),'DONE');
  const selected = Object.fromEntries(rows.slice(1,-1).map(row => row.split(' ')));
  assert.equal(rows.length,11);
  assert.deepEqual(Object.keys(selected).sort(),['CODEX','CLAUDE','GEMINI','OPENCODE','ANTIGRAVITY','QWEN','GOOSE','PI','CUSTOM'].sort());
  assert.equal(selected.CODEX,'INSTALLED');
  assert.equal(selected.CLAUDE,'FAILED');
  assert.equal(selected.CUSTOM,'AVAILABLE');
  assert.equal(selected.GEMINI,'MISSING');
  assert.deepEqual(fs.readdirSync(agents),files);
  assert.deepEqual(run(['INVENTORY','CODEX']),['START','UNSUPPORTED']);
  assert.deepEqual(run(['INVENTORY','CUSTOM','extra']),['START','UNSUPPORTED']);
  assert.deepEqual(run(['INVENTORY'],{},true),rows);
  assert.equal(fs.existsSync(join(home,'.local/share/douya-cli/GEMINI')),false);
});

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
    assert.equal(run(['INSTALL','CODEX']).at(-1),mode==='fail' ? 'NPM_FAILED' : 'FAILED');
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

test('\u4e0b\u8f7d\u663e\u793a\u5b9e\u9645\u5b57\u8282\uff0c\u4e34\u65f6\u5931\u8d25\u91cd\u8bd5\u4e24\u6b21\uff0c\u8bc1\u4e66\u3001\u5927\u5c0f\u4e0e\u54c8\u5e0c\u9519\u8bef\u4e0d\u53ef\u91cd\u8bd5', t=>{
  const {bin,home,work} = fixture(t);
  function run(fetch) {
    const pre = 'let tries=0;globalThis.fetch=async url=>{tries++;'+fetch+'};\n';
    const synthetic = source.replace("say('START');",
      "programs.PI.archive[system]=['https://fixture.invalid/archive','0'.repeat(64)];say('START');")
      .replace('1000 * (attempt + 1)','1');
    const result = spawnSync(process.execPath,['-e',pre+synthetic,'--','INSTALL','PI'],{
      cwd:work,env:{HOME:home,PATH:bin},encoding:'utf8',timeout:10000
    });
    assert.equal(result.status,0,result.stderr);
    const lines = result.stdout.trim().split('\n');
    assert.deepEqual(lines.splice(0,2),['START','DOWNLOAD']);
    return lines;
  }
  const payload = "return {ok:true,url,headers:{get:k=>k==='content-length'?'6':null},body:[Buffer.alloc(1),Buffer.alloc(5)]}";
  assert.deepEqual(run("if(tries===1)throw Error('network');"+payload),
    ['RETRY','BYTES 1 6','BYTES 6 6','VERIFY','HASH_MISMATCH']);
  assert.deepEqual(run("throw {cause:{code:'ERR_TLS_CERT_ALTNAME_INVALID'}}"),['TLS_ERROR']);
  assert.deepEqual(run("throw {code:'ENOSPC'}"),['NO_SPACE']);
  assert.deepEqual(run("return {url,status:503,ok:false}"),['RETRY','RETRY','SERVER_ERROR']);
  assert.deepEqual(run("throw {code:'ETIMEDOUT'}"),['RETRY','RETRY','DOWNLOAD_TIMEOUT']);
  assert.deepEqual(run(payload.replace("'6'","'600000000'")),['SERVER_ERROR']);
  assert.deepEqual(run(payload.replace('Buffer.alloc(5)','Buffer.alloc(6)')),['BYTES 1 6','SERVER_ERROR']);
  assert.deepEqual(run(payload.replace('Buffer.alloc(5)','Buffer.alloc(4)')),
    ['BYTES 1 6','BYTES 5 6','RETRY','BYTES 1 6','BYTES 5 6','RETRY','BYTES 1 6','BYTES 5 6','NETWORK_ERROR']);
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
    assert.deepEqual(runWith('0'.repeat(64)),['START','DOWNLOAD','VERIFY','HASH_MISMATCH']);
    assert.ok(!fs.existsSync(join(agents,key,'current')));
    assert.deepEqual(runWith(digest),['START','DOWNLOAD','VERIFY','INSTALLED']);
    fs.accessSync(join(agents,key,'current/node_modules/.bin',command),fs.constants.X_OK);
  });
}

function harness(t,key,command,script,workspace,adapter=bridge) {
  const {home,work,bin} = fixture(t,workspace);
  fs.writeFileSync(join(bin,command),'#!'+process.execPath+'\n'+script,{mode:0o700});
  const child = spawn(process.execPath,['-e',bridgeArgument(adapter),'--',key],{
    cwd:work,env:{HOME:home,PATH:bin,OPENAI_API_KEY:'synthetic-inherited',OTHER_PRIVATE:'synthetic-parent',
      CLAUDE_CODE_OAUTH_TOKEN:'synthetic-inherited',ANTHROPIC_AUTH_TOKEN:'synthetic-inherited',
      GOOGLE_APPLICATION_CREDENTIALS:'synthetic-inherited',GOOGLE_GENAI_USE_VERTEXAI:'true',GOOGLE_GENAI_USE_GCA:'true'}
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
  return {home,work,send,read,turn,child};
}

// 合成 CLI 不读取用户凭据。即使 Linux 用户目录已有登录，也必须先选择明确的模型渠道。
for (const key of ['CLAUDE','GEMINI']) {
  test(key+' 拒绝个人登录与无凭据初始化，合法 API 渠道只使用隔离目录',async t=>{
    for (const frame of [{},{model:'fixture'},{profileRevision:'x',managed:true},
      {baseUrl:'https://example.invalid',model:'fixture'},{apiKey:'   ',baseUrl:'https://example.invalid'}]) {
      const h=harness(t,key,key.toLowerCase(),'process.exit(9)');
      h.send({type:'init',...frame});
      assert.equal((await h.read()).type,'error');
    }
    const h=harness(t,key,key.toLowerCase(),[
      "const fs=require('node:fs');",
      "const env=process.env;",
      "if(!env.HOME.includes('/douya-cli/profiles/')||env.ANTHROPIC_AUTH_TOKEN||env.CLAUDE_CODE_OAUTH_TOKEN)process.exit(1);",
      "if(JSON.stringify([env,process.argv]).includes('synthetic-secret')||env.GOOGLE_APPLICATION_CREDENTIALS)process.exit(2);",
      "const url=new URL(env.ANTHROPIC_BASE_URL||env.GOOGLE_GEMINI_BASE_URL);",
      "if(url.hostname!=='127.0.0.1'||!url.port||!/^[-a-f0-9]{36}$/.test(env.ANTHROPIC_API_KEY||env.GEMINI_API_KEY))process.exit(4);",
      "if(env.ANTHROPIC_API_KEY){",
      " if(!['--bare','--strict-mcp-config','--setting-sources','--disable-slash-commands'].every(k=>process.argv.includes(k)))process.exit(5);",
      " if(env.CLAUDE_CONFIG_DIR!==env.HOME+'/.claude'||env.CLAUDE_CODE_SIMPLE!=='1'||env.CLAUDE_CODE_SUBPROCESS_ENV_SCRUB!==undefined)process.exit(6);",
      "}else{",
      " const cfg=JSON.parse(fs.readFileSync(env.GEMINI_CLI_HOME+'/.gemini/settings.json'));",
      " const a=cfg.security.auth;if(a.selectedType!=='gemini-api-key'||a.selectedType!==a.enforcedType||a.useExternal!==false||!cfg.advanced.ignoreLocalEnv)process.exit(7);",
      " if(env.GOOGLE_GENAI_USE_VERTEXAI==='true'||env.GOOGLE_GENAI_USE_GCA==='true'||env.GEMINI_CLI_SYSTEM_SETTINGS_PATH)process.exit(8);",
      "}",
      "if(fs.existsSync(env.HOME+'/personal-login'))process.exit(3);",
      "fs.readFileSync(0,'utf8');",
      key==='CLAUDE'?
        "console.log(JSON.stringify({type:'result',subtype:'success',result:'ok'}));":
        "console.log(JSON.stringify({type:'message',role:'assistant',content:'ok'}));console.log(JSON.stringify({type:'result',status:'success'}));"
    ].join('\n'));
    fs.writeFileSync(join(h.home,'personal-login'),'unchanged');
    h.send({type:'init',provider:key==='CLAUDE'?'anthropic':'google',model:'fixture',
      apiKey:'synthetic-secret',baseUrl:'https://example.invalid'});
    assert.equal((await h.read()).type,'ready');
    assert.equal((await h.turn('ping')).at(-1).type,'done');
    assert.equal(fs.readFileSync(join(h.home,'personal-login'),'utf8'),'unchanged');
  });
}

test('工作区实际可读且缺少进程目录时仅识别本机 Claude 的完整错误行', {timeout:15000}, async t=>{
  const exact = 'Error: Can\'t access working directory /workspaces: Path "/workspaces" does not exist';
  for (const kind of ['exact','missing','mounted','login','extra','prefix','remote','other']) {
    const supplied = kind === 'login' ? 'Login required' : kind === 'extra' ? exact+'\nsynthetic-private'
      : kind === 'prefix' ? exact+' synthetic-secret' : exact;
    const script = "process.stderr.write("+JSON.stringify(supplied.slice(0,10))+");"+
      "setImmediate(()=>{process.stderr.write("+JSON.stringify(supplied.slice(10)+'\n')+");process.exitCode=1;});";
    // 仅在测试桥进程中模拟没有 PID 命名空间的 Linux 视图，项目来自本轮临时目录。
    const simulator = [
      'const f=require("node:fs"),actual=process.cwd(),open=f.openSync,read=f.readlinkSync,lstat=f.lstatSync;',
      'Object.defineProperty(process,"platform",{value:"linux"});process.cwd=()=>"/workspaces";',
      'const absent=()=>{throw Object.assign(new Error(),{code:"ENOENT"})};',
      'f.openSync=(p,...r)=>p==="/workspaces" ? '+
        (kind==='missing' ? 'absent()' : 'open(actual,...r)')+' : open(p,...r);',
      'f.lstatSync=(p,...r)=>p==="/proc/self" ? '+(kind==='mounted' ? '{}' : 'undefined')+' : lstat(p,...r);',
      'f.readlinkSync=(p,...r)=>String(p).startsWith("/proc/self/fd/") ? '+
        (kind==='mounted' ? 'actual' : 'absent()')+' : read(p,...r);',
    ].join('\n')+'\n';
    const key = kind==='other' ? 'GEMINI' : 'CLAUDE';
    const h = harness(t,key,key.toLowerCase(),script,'workspaces',
      simulator+(kind==='remote' ? asset('bridge') : bridge));
    h.send({type:'init',apiKey:'synthetic-secret',baseUrl:'https://fixture.invalid'});
    assert.equal((await h.read()).type,'ready');
    const [error] = await h.turn('检查');
    assert.equal(error.type,'error');
    assert.equal(error.reason==='workspaceProc',kind==='exact',kind);
    assert.doesNotMatch(JSON.stringify(error),/\/workspaces|Login required|synthetic/);
    h.child.stdin.end();
  }
});

test('Gemini \u4fe1\u4efb\u53ea\u5728\u786e\u8ba4\u539f\u8bf7\u6c42\u540e\u751f\u6548\uff0c\u6bcf\u4e00\u8f6e\u90fd\u6e05\u9664\u4e34\u65f6\u6587\u4ef6', {timeout:15000}, async t=>{
  const {home,send,read,turn} = harness(t,'GEMINI','gemini',[
    "const fs=require('node:fs');",
    "const file=process.env.GEMINI_CLI_TRUSTED_FOLDERS_PATH;",
    "if(!file||!fs.existsSync(file)) process.exit(55);",
    "const rules=JSON.parse(fs.readFileSync(file,'utf8'));",
    "if(rules[process.cwd()]!=='TRUST_FOLDER'||Object.keys(rules).length!==1) process.exit(3);",
    "if((fs.statSync(file).mode&0o077)!==0||process.env.GEMINI_CLI_TRUST_WORKSPACE)process.exit(4);",
    "console.log(JSON.stringify({type:'message',role:'assistant',content:'\u5df2\u54cd\u5e94',delta:true}));"
  ].join('\n'),'workspaces');
  send({type:'init',baseUrl:'http://127.0.0.1:3425/v1beta',noAuth:true,provider:'google'});
  assert.equal((await read()).type,'ready');
  send({type:'prompt',text:'\u7b2c\u4e00\u8f6e',trustWorkspace:true});
  assert.equal((await read()).type,'error');
  assert.deepEqual(await turn('\u7b2c\u4e00\u8f6e'),[{type:'error',reason:'workspaceTrust'}]);
  send({type:'prompt',text:'\u7be1\u6539\u540e\u7684\u63d0\u95ee',trustWorkspace:true});
  assert.equal((await read()).type,'error');
  send({type:'prompt',text:'\u7b2c\u4e00\u8f6e',trustWorkspace:true});
  assert.equal((await read()).type,'error');
  assert.deepEqual(await turn('\u7b2c\u4e8c\u8f6e'),[{type:'error',reason:'workspaceTrust'}]);
  send({type:'prompt',text:'\u7b2c\u4e8c\u8f6e',trustWorkspace:true});
  assert.equal((await read()).text,'\u5df2\u54cd\u5e94');
  assert.equal((await read()).type,'done');
  assert.equal((await turn('\u7b2c\u4e09\u8f6e')).at(-1).type,'done');
  assert.ok(!fs.readdirSync(home,{recursive:true}).some(x=>/trustedFolders|gemini-turn-/.test(x)));
  fs.mkdirSync(join(home,'.gemini'),{recursive:true});
  fs.writeFileSync(join(home,'.gemini','trustedFolders.json'),'{}');
  assert.equal((await turn('\u8bbe\u7f6e\u53d8\u66f4')).at(-1).type,'error');
  assert.equal(fs.readFileSync(join(home,'.gemini','trustedFolders.json'),'utf8'),'{}');
});

test('\u5df2\u6709 Gemini \u76ee\u5f55\u51b3\u7b56\u548c\u975e\u5de5\u4f5c\u76ee\u5f55\u4e0d\u4f1a\u751f\u6210\u65b0\u7684\u6388\u6743', {timeout:10000}, async t=>{
  for(const dir of ['work','workspaces']){
    const {home,work,send,read,turn}=harness(t,'GEMINI','gemini','process.exit(55)',dir);
    if(dir==='workspaces'){
      fs.mkdirSync(join(home,'.gemini'));
      fs.writeFileSync(join(home,'.gemini','trustedFolders.json'),JSON.stringify({[work]:'DO_NOT_TRUST'}));
    }
    send({type:'init',apiKey:'synthetic-secret',baseUrl:'https://fixture.invalid'});
    assert.equal((await read()).type,'ready');
    assert.deepEqual(await turn('\u6587\u4ef6'),[{type:'error',reason:'workspaceDenied'}]);
    send({type:'prompt',text:'\u6587\u4ef6',trustWorkspace:true});
    assert.equal((await read()).type,'error');
  }
});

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
    send({type:'init',...(['CLAUDE','GEMINI'].includes(key) ?
      {apiKey:'synthetic-secret',baseUrl:'https://fixture.invalid'} : {})});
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
      "  const config=JSON.parse(process.env.OPENCODE_CONFIG_CONTENT), gateway=config.provider.douya;",
      "  if(new URL(gateway.options.baseURL).hostname!=='127.0.0.1'||new URL(gateway.options.baseURL).pathname!==new URL(expected).pathname||gateway.models.selected.id!=="+JSON.stringify(provider==='google'?'models/vendor/model':'vendor/model')+")process.exit(1);",
      "  if(!process.argv.includes('douya/selected')) process.exit(1);",
      "  console.log(JSON.stringify({type:'text',part:{text:'ok'}}));",
      "}else if(variable==='ANTHROPIC_BASE_URL'||variable==='GOOGLE_GEMINI_BASE_URL'){",
      " const url=new URL(process.env[variable]);if(url.hostname!=='127.0.0.1'||url.pathname!==new URL(expected).pathname)process.exit(1);",
      "}else if(process.env[variable]!==expected)process.exit(1);",
      "if(variable==='OPENAI_BASE_URL' && (process.env.QWEN_DISABLE_AUTO_TITLE!=='1'||!process.argv.includes('--bare')))process.exit(1);",
      "console.log(JSON.stringify({type:'item.completed',item:{type:'agent_message',text:'ok'}}));",
      "console.log(JSON.stringify({type:'assistant',message:{content:[{type:'text',text:'ok'}]}}));",
      "console.log(JSON.stringify({type:'message',role:'assistant',content:'ok',message:{role:'assistant',content:[{type:'text',text:'ok'}]}}));"
    ].join('\n'));
    send({type:'init',provider,noAuth:true,baseUrl:base+sourceRoot,model:key==='OPENCODE'?'vendor/model':''});
    assert.equal((await read()).type,'ready');
    assert.equal((await turn('synthetic-prompt')).at(-1).type,'done',key+' '+provider);
  }
});

for (const [program,cmd] of [['PI','pi'],['OPENCODE','opencode']]) {
  test(program+' 将渠道和模型原样交给独立客户端，切换后不泄露默认账号或密钥',{timeout:25000},async t=>{
    for (const [provider,baseUrl,expected,piApi,ocApi] of [
      ['openai','/prefix/v1','/prefix/v1','openai-completions','openai-compatible'],
      ['openrouter','/gateway','/gateway','openai-completions','openai-compatible'],
      ['anthropic','/prefix/v1/',program==='PI'?'/prefix':'/prefix/v1','anthropic-messages','anthropic'],
      ['google','/prefix','/prefix/v1beta','google-generative-ai','google'],
      ['google','/prefix/v1beta/','/prefix/v1beta','google-generative-ai','google']
    ]) {
      const url='https://endpoint.example', model=provider+'/vendor/model:fast';
      const {home,send,read,turn}=harness(t,program,cmd,[
        "const fs=require('node:fs'),args=process.argv.slice(2),env=process.env;",
        "const text=fs.readFileSync(0,'utf8');",
        "const [model,base,api,sdk,provider]="+JSON.stringify([model,url+expected,piApi,ocApi,provider])+";",
        "if (Object.keys(env).some(k=>k.endsWith('_API_KEY'))||env.OTHER_PRIVATE||!env.DOUYA_GATEWAY_KEY||JSON.stringify(env).includes('synthetic-secret'))process.exit(1);",
        "if (args.join(' ').includes(env.DOUYA_GATEWAY_KEY)||!env.HOME.includes('/douya-cli/profiles/'))process.exit(2);",
        "if (env.PI_CODING_AGENT_DIR) {",
        " const file=env.PI_CODING_AGENT_DIR+'/models.json', raw=fs.readFileSync(file,'utf8'), d=JSON.parse(raw).providers.douya;",
        " if((fs.statSync(file).mode&0o077)||raw.includes(env.DOUYA_GATEWAY_KEY)||d.apiKey!=='$DOUYA_GATEWAY_KEY')process.exit(3);",
        " if(d.models[0].id!==model||d.api!==api||new URL(d.baseUrl).hostname!=='127.0.0.1'||new URL(d.baseUrl).pathname!==new URL(base).pathname)process.exit(4);",
        " if(!['--no-tools','--offline','--no-approve','--no-extensions','--provider','douya',model].every(e=>args.includes(e)))process.exit(5);",
        " if(!env.PI_CODING_AGENT_SESSION_DIR.startsWith(env.HOME+'/'))process.exit(6);",
        " console.log(JSON.stringify({type:'message_update',assistantMessageEvent:{type:'text_delta',delta:'ok'}}));",
        "} else {",
        " const conf=JSON.parse(env.OPENCODE_CONFIG_CONTENT), d=conf.provider.douya;",
        " if(conf.enabled_providers.join()!=='douya'||conf.model!=='douya/selected'||conf.model!==conf.small_model)process.exit(7);",
        " if(!args.includes(conf.model)||d.models.selected.id!==(provider==='google'?'models/':'')+model||new URL(d.options.baseURL).hostname!=='127.0.0.1'||new URL(d.options.baseURL).pathname!==new URL(base).pathname)process.exit(8);",
        " if (env.OPENCODE_CONFIG_CONTENT.includes(env.DOUYA_GATEWAY_KEY)||d.npm!=='@ai-sdk/'+sdk||d.env.join()!=='DOUYA_GATEWAY_KEY')process.exit(9);",
        " if(!env.OPENCODE_DISABLE_PROJECT_CONFIG||!env.OPENCODE_PURE||args.includes('--auto'))process.exit(10);",
        " console.log(JSON.stringify({type:'text',sessionID:'ses_test',part:{text:'ok'}}));",
        "}",
        "if(text.includes('failure'))process.exit(11);"
      ].join('\n'));
      send({type:'init',provider,baseUrl:url+baseUrl,apiKey:'synthetic-secret',model});
      assert.equal((await read()).type,'ready');
      for (const [message,done] of [['first','done'],['failure','error'],['retry','done']]) {
        assert.equal((await turn(message)).at(-1).type,done,program+' '+provider+' '+message);
        if(program==='PI') assert.deepEqual(fs.readdirSync(home,{recursive:true}).filter(f=>f.includes('models.json')||f.includes('pi-turn-')),[]);
      }
    }
  });
  test(program+' 自定义端点配置不全时拒绝启动，不改用默认服务',async t=>{
    for(const invalid of [{provider:'unknown'},{provider:''},{model:''},{model:'vendor/../other'},{apiKey:''}]) {
      const {send,read}=harness(t,program,cmd,"process.exit(2)");
      send({type:'init',provider:'openai',baseUrl:'https://test.invalid',apiKey:'synthetic-secret',model:'demo',...invalid});
      assert.equal((await read()).type,'error');
    }
  });
}

for(const [program,cmd] of [['PI','pi'],['OPENCODE','opencode']]) {
  test(program+' 单轮网关只转发选中的模型和鉴权头，不跟随跳转；无鉴权不发送密钥',{timeout:30000},async t=>{
    const requests=[];
    const gateway=createServer((req,res)=>{
      requests.push([req.url,req.headers.authorization,req.headers['x-api-key'],req.headers['x-goog-api-key']]);
      req.resume();
      res.writeHead(307,{Location:'http://127.0.0.1:'+gateway.address().port+'/next'}).end();
    });
    gateway.listen(0,'127.0.0.1');
    await once(gateway,'listening');
    t.after(()=>gateway.close());
    const base='http://127.0.0.1:'+gateway.address().port+'/prefix';
    for(const [provider,version,route,header] of [
      ['openai','/v1','/v1/chat/completions','authorization'],
      ['anthropic','/v1','/v1/messages','x-api-key'],
      ['google','/v1beta','/v1beta/models/vendor/test:streamGenerateContent?alt=sse','x-goog-api-key']
    ]) {
      const {send,read,turn}=harness(t,program,cmd,[
        "const env=process.env,p=env.PI_CODING_AGENT_DIR;",
        "const fs=require('node:fs'),text=fs.readFileSync(0,'utf8');",
        "const target=p?JSON.parse(fs.readFileSync(p+'/models.json','utf8')).providers.douya.baseUrl:JSON.parse(env.OPENCODE_CONFIG_CONTENT).provider.douya.options.baseURL;",
        "const [route,key]="+JSON.stringify([route,header])+";",
        "const origin=new URL(target).origin,token=env.DOUYA_GATEWAY_KEY;",
        "async function send(path,auth,model='vendor/test'){",
        " return fetch(origin+path,{method:'POST',redirect:'manual',headers:{'content-type':'application/json',[key]:(key==='authorization'?'Bearer ':'')+auth},body:JSON.stringify({model})})",
        "}",
        "(async()=>{",
        " const path='/prefix'+route;",
        " if ((await send(path,'wrong')).ok||(await send('/unexpected',token)).ok)process.exit(2);",
        " const r=await send(path,token);",
        " if(r.ok||r.headers.get('location')||r.status<400)process.exit(3);",
        " console.log(JSON.stringify(p?{type:'message_update',assistantMessageEvent:{type:'text_delta',delta:'rejected'}}:{type:'text',part:{text:'rejected'}}));",
        "})().catch(()=>process.exit(4));"
      ].join('\n'));
      const noAuth=provider==='openai';
      send({type:'init',provider,model:'vendor/test',baseUrl:base+version,noAuth,apiKey:noAuth?'':'synthetic-secret'});
      assert.equal((await read()).type,'ready');
      assert.equal((await turn('synthetic-prompt')).at(-1).type,'done');
      assert.deepEqual(requests.splice(0),[['/prefix'+route,undefined,provider==='anthropic'?'synthetic-secret':undefined,provider==='google'?'synthetic-secret':undefined]]);
    }
  });
}

test('Pi 取消和断开均清理临时模型文件与回环监听，保留重试能力',{timeout:12000},async t=>{
  const {home,send,read,child}=harness(t,'PI','pi',[
    "const env=process.env,fs=require('node:fs');fs.readFileSync(0);",
    "const url=JSON.parse(fs.readFileSync(env.PI_CODING_AGENT_DIR+'/models.json','utf8')).providers.douya.baseUrl;",
    "console.log(JSON.stringify({type:'message_update',assistantMessageEvent:{type:'text_delta',delta:url+'!'}}));",
    "setInterval(()=>{},1000);"
  ].join('\n'));
  send({type:'init',provider:'openai',model:'vendor/model',baseUrl:'https://test.invalid/v1',apiKey:'synthetic-secret'});
  assert.equal((await read()).type,'ready');
  // 取消可能早于监听完成。
  send({type:'prompt',text:'first'});
  send({type:'cancel'});
  assert.deepEqual(await read(),{type:'done',reason:'cancelled'});
  for (const cancel of [true,false]) {
    send({type:'prompt',text:'retry'});
    // 凭据防回显会暂存与随机令牌开头重叠的片段，用分隔符明确标记地址结束。
    const part=(await read()).text;
    assert.ok(part.endsWith('!'));
    const url=part.slice(0,-1);
    assert.match(url,/^http:\/\/127\.0\.0\.1:\d+\/v1$/);
    if(cancel) {
      send({type:'cancel'});
      assert.deepEqual(await read(),{type:'done',reason:'cancelled'});
    } else {
      const closed=once(child,'close');
      child.stdin.end();
      await closed;
    }
    assert.deepEqual(fs.readdirSync(home,{recursive:true}).filter(f=>f.includes('pi-turn-')),[]);
    await assert.rejects(fetch(url,{signal:AbortSignal.timeout(800)}));
  }
});

test('受管 Gemini 每次取用授权且不重叠 API 版本，暂停后同一进程不能再使用额度',{timeout:18000},async t=>{
  let calls=0;
  const service = createServer((req,res)=>{
    req.resume();
    assert.equal(req.url,'/v1/chat/completions');
    assert.equal(req.headers.authorization,'Bearer synthetic-secret');
    calls++;
    res.writeHead(200,{'content-type':'text/event-stream'});
    res.end('data: {"choices":[{"delta":{"content":"hello"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
  });
  service.listen(0,'127.0.0.1');
  t.after(()=>service.close());
  await once(service,'listening');
  const {send,read}=harness(t,'GEMINI','gemini',[
    "const base=process.env.GOOGLE_GEMINI_BASE_URL;",
    "if(!base || new URL(base).pathname!=='/' || JSON.stringify(process.env).includes('synthetic-secret'))process.exit(2);",
    "const headers={'x-goog-api-key':process.env.GEMINI_API_KEY};",
    "const body=JSON.stringify({contents:[{role:'user',parts:[{text:'ping'}]}]});",
    "fetch(base+'/v1beta/models/vendor/pro:streamGenerateContent?alt=sse',{method:'POST',headers,body}).then(async r=>{",
    " if(!r.ok||!(await r.text()).includes('hello'))process.exit(3);",
    " console.log(JSON.stringify({type:'message',role:'assistant',content:'hello',delta:true}));",
    "});"
  ].join('\n'));
  send({type:'init',managed:true,profileRevision:'revision-v1',model:'vendor/pro'});
  assert.equal((await read()).type,'ready');
  for (const enabled of [true,false]) {
    send({type:'prompt',text:'ping'});
    const next=await read();
    assert.equal(next.type,'channel');
    const route=enabled?{provider:'openai',baseUrl:'http://127.0.0.1:'+service.address().port+'/v1',apiKey:'synthetic-secret'}:null;
    send({type:'access',request:next.request,route});
    if (enabled) {
      assert.equal((await read()).text,'hello');
      assert.equal((await read()).type,'done');
    } else assert.deepEqual(await read(),{type:'error',reason:'channel'});
  }
  assert.equal(calls,1);
});

function previousVersion(agents,key,version) {
  const base=join(agents,key);
  const current=join(base,'current');
  const old=fs.readlinkSync(current);
  const target=join(base,version);
  fs.renameSync(join(base,old),target);
  fs.unlinkSync(current);
  fs.symlinkSync(version,current);
  const meta=join(target,'node_modules',programs[key][1],'package.json');
  const details=JSON.parse(fs.readFileSync(meta));
  details.version=details.version.replace(old,version);
  fs.writeFileSync(meta,JSON.stringify(details));
  return {base,current,old};
}

test('已安装版本可比较；升级仅切换当前链接，拒绝旧确认或回退', t=>{
  const {run,mock,agents}=fixture(t);
  mock();
  assert.equal(run(['INSTALL','QWEN']).at(-1),'INSTALLED');
  const {base,current,old}=previousVersion(agents,'QWEN','0.9.9');
  assert.equal(run(['CHECK','QWEN']).at(-1),'INSTALLED');
  assert.ok(run(['INVENTORY']).includes('QWEN INSTALLED 0.9.9 '+old+' LOCAL'));
  assert.equal(run(['UPDATE','QWEN','0.9.8',old]).at(-1),'CHANGED');
  assert.equal(run(['UPDATE','QWEN','0.9.9','0.9.8']).at(-1),'CHANGED');
  assert.equal(run(['UPDATE','QWEN','0.9.9',old+';false']).at(-1),'UNSUPPORTED');
  assert.equal(fs.readlinkSync(current),'0.9.9');
  mock('fail');
  assert.equal(run(['UPDATE','QWEN','0.9.9',old]).at(-1),'NPM_FAILED');
  assert.equal(fs.readlinkSync(current),'0.9.9');
  mock();
  assert.deepEqual(run(['UPDATE','QWEN','0.9.9',old]),['START','DOWNLOAD','VERIFY','INSTALLED']);
  assert.equal(fs.readlinkSync(current),old);
  assert.ok(fs.existsSync(join(base,'0.9.9/node_modules/.bin/qwen')));
  previousVersion(agents,'QWEN','9.0.0');
  assert.equal(run(['INSTALL','QWEN']).at(-1),'INSTALLED');
  assert.ok(run(['INVENTORY']).includes('QWEN INSTALLED 9.0.0 9.0.0 LOCAL'));
  assert.equal(fs.readlinkSync(current),'9.0.0');
});

test('手动联网检查逐项隔离，官方元数据或签名无效时不激活', t=>{
  const {run,mock,agents,work,home,bin}=fixture(t);
  mock();
  for(const p of ['CODEX','GEMINI']) assert.equal(run(['INSTALL',p]).at(-1),'INSTALLED');
  const latest=programs.GEMINI[2];
  function probe(args,dist) {
    const pre="globalThis.fetch=async(url,options)=>{if(options.redirect!=='error'||!url.startsWith('https://registry.npmjs.org/')) process.exit(9);"+
      "if(!url.includes('gemini-cli'))throw Error('private');"+
      "return new Response(JSON.stringify("+JSON.stringify({name:'@google/gemini-cli',version:'9.8.7',dist})+"));};\n";
    const result=spawnSync(process.execPath,['-e',pre+source,'--',...args],{
      cwd:work,env:{HOME:home,PATH:bin},encoding:'utf8',timeout:10000
    });
    assert.equal(result.status,0,result.stderr);
    return result.stdout.trim().split('\n');
  }
  const dist={tarball:'https://registry.npmjs.org/@google/gemini-cli/-/gemini-cli-9.8.7.tgz',
    integrity:'sha512-'+Buffer.alloc(64).toString('base64'),signatures:[{sig:'not-signed'}]};
  const focused=probe(['UPDATES','GEMINI'],dist);
  assert.ok(focused.includes('CODEX INSTALLED '+programs.CODEX[2]+' '+programs.CODEX[2]+' LOCAL'));
  assert.ok(focused.includes('GEMINI INSTALLED '+latest+' '+latest+' OFFLINE'));
  assert.equal(run(['UPDATES','CUSTOM']).at(-1),'UNSUPPORTED');
  const rows=probe(['UPDATES'],dist);
  assert.ok(rows.includes('GEMINI INSTALLED '+latest+' '+latest+' OFFLINE'));
  assert.ok(rows.includes('CODEX INSTALLED '+programs.CODEX[2]+' '+programs.CODEX[2]+' OFFLINE'));
  assert.ok(rows.includes('QWEN MISSING'));
  for(const data of [dist,{...dist,tarball:'https://bad.invalid/archive'}]) {
    assert.equal(probe(['UPDATE','GEMINI',latest,'9.8.7'],data).at(-1),'HASH_MISMATCH');
  }
  assert.deepEqual(fs.readdirSync(join(agents,'GEMINI')).sort(),[latest,'current']);
});

test('同一已打开的对话在下一轮使用新版，本轮仍由原进程完成', {timeout:12000}, async t=>{
  const {home,send,read,turn}=harness(t,'QWEN','qwen','process.exit(11)');
  const root=join(home,'.local/share/douya-cli/QWEN');
  function install(version) {
    const bin=join(root,version,'node_modules/.bin');
    fs.mkdirSync(bin,{recursive:true});
    const event={type:'assistant',message:{content:[{type:'text',text:version}]}};
    fs.writeFileSync(join(bin,'qwen'),'#!'+process.execPath+'\n'+
      'require("node:fs").writeFileSync('+JSON.stringify(join(root,'started'))+',"1");'+
      'setTimeout(()=>console.log('+JSON.stringify(JSON.stringify(event))+'),130)',{mode:0o700});
    fs.symlinkSync(version,join(root,'next'));
    fs.renameSync(join(root,'next'),join(root,'current'));
  }
  install('1.0.0');
  send({type:'init'});
  assert.equal((await read()).type,'ready');
  const first=turn('first');
  for(let n=0;n<300&&!fs.existsSync(join(root,'started'));n++)await new Promise(r=>setTimeout(r,10));
  assert.ok(fs.existsSync(join(root,'started')));
  install('1.1.0');
  assert.equal((await first)[0].text,'1.0.0');
  assert.equal((await turn('second'))[0].text,'1.1.0');
});

test('受管程序采用经注册表签名校验的新版，二次查询有变化时拒绝旧确认', t=>{
  const {home,work,bin,mock,run,agents}=fixture(t);
  mock();
  assert.equal(run(['INSTALL','QWEN']).at(-1),'INSTALLED');
  const {current}=previousVersion(agents,'QWEN','0.9.8');
  // 官方公开发布记录中的签名样本。全程使用内存清单，安装仍由合成 npm 验证锁文件。
  const release={
    "name": "@qwen-code/qwen-code",
    "version": "0.31.1",
    "dist": {
      "integrity": "sha512-8pJ7lhaeu+T/1uMYBtdOqYoozdyFFnoicKNDKqcmq6X1UWhvuAmO/X0h0ZMVmOL34EHnMlmcbvfkii8IJJ9luw==",
      "tarball": "https://registry.npmjs.org/@qwen-code/qwen-code/-/qwen-code-0.31.1.tgz",
      "signatures": [
        {
          "sig": "MEUCIQDGthhwhgRB0GUmUCY0/wGNCrc1d/36JVuNMgxRnst2mAIgEr/ROeeXPBKWtk/akBQIdPRXCy1Tewp3UsvY4h5ukfw="
        }
      ]
    }
  };
  const older=source.replace("say('START');","pins['@qwen-code/qwen-code'][0]='0.9.8';say('START');");
  function request(args) {
    const pre="globalThis.fetch=async url=>{if(url!=='https://registry.npmjs.org/@qwen-code/qwen-code/latest')throw Error();"+
      "return new Response(JSON.stringify("+JSON.stringify(release)+"));};\n";
    const result=spawnSync(process.execPath,['-e',pre+older,'--',...args],{
      cwd:work,env:{HOME:home,PATH:bin},encoding:'utf8',timeout:10000
    });
    assert.equal(result.status,0,result.stderr);
    return result.stdout.trim().split('\n');
  }
  assert.ok(request(['UPDATES','QWEN']).includes('QWEN INSTALLED 0.9.8 0.31.1 ONLINE'));
  assert.equal(request(['UPDATE','QWEN','0.9.8','0.31.0']).at(-1),'CHANGED');
  assert.equal(fs.readlinkSync(current),'0.9.8');
  assert.equal(request(['UPDATE','QWEN','0.9.8','0.31.1']).at(-1),'INSTALLED');
  assert.equal(fs.readlinkSync(current),'0.31.1');
});

test('受管 CLI 首次取用渠道被拒绝后放弃旧恢复标识，只带已确认的历史', {timeout:20000}, async t=>{
  const service=createServer((req,res)=>{
    req.resume();
    res.writeHead(200,{'content-type':'text/event-stream'});
    res.end('data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
  });
  service.listen(0,'127.0.0.1');
  t.after(()=>service.close());
  await once(service,'listening');
  const {send,read}=harness(t,'QWEN','qwen',[
    "const input=require('node:fs').readFileSync(0,'utf8');",
    "const args=process.argv.slice(2);",
    "if(input.includes('empty')) { if(!args.includes('--resume')) process.exit(2); process.exit(0); }",
    "if(input.includes('blocked')&&!args.includes('--resume'))process.exit(2);",
    "if(input.includes('retry')&&(args.includes('--resume')||input.includes('blocked')||!input.includes('known')||!input.includes('answer')))process.exit(3);",
    "const body=JSON.stringify({model:'fixture',stream:true,messages:[{role:'user',content:'test'}]});",
    "const headers={'content-type':'application/json',authorization:'Bearer '+process.env.OPENAI_API_KEY};",
    "fetch(process.env.OPENAI_BASE_URL+'/chat/completions',{headers,body,method:'POST'}).then(async res=>{",
    " if(!res.ok)process.exit(4);await res.text();",
    " console.log(JSON.stringify({type:'system',session_id:'session-accepted'}));",
    " console.log(JSON.stringify({type:'assistant',message:{content:[{type:'text',text:'answer'}]}}));",
    "});"
  ].join('\n'));
  send({type:'init',managed:true,profileRevision:'revision-v1',model:'fixture',sessionId:'saved',
    history:[{role:'user',text:'known'},{role:'assistant',text:'answer'}]});
  assert.equal((await read()).type,'ready');
  for(const text of ['blocked','retry','empty','retry']){
    send({type:'prompt',text});
    if(text==='empty'){
      assert.equal((await read()).type,'error');
      continue;
    }
    const frame=await read();
    assert.equal(frame.type,'channel');
    send({type:'access',request:frame.request,route:text==='blocked'?null:{
      provider:'openai',baseUrl:'http://127.0.0.1:'+service.address().port+'/v1',noAuth:true
    }});
    if(text==='blocked') assert.deepEqual(await read(),{type:'error',reason:'channel'});
    else {
      assert.deepEqual(await read(),{type:'text',text:'answer'});
      assert.equal((await read()).type,'session');
      assert.equal((await read()).type,'done');
    }
  }
});

test('\u53d7\u7ba1 Codex \u540c\u4e00\u4f1a\u8bdd\u8de8\u4e24\u8f6e\u968f\u7aef\u53e3\u53d8\u5316\uff0c\u4e0d\u5199\u5165\u7f51\u5173\u4ee4\u724c\u548c\u4e34\u65f6\u7aef\u70b9',{timeout:22000},async t=>{
  let calls=0;
  const service=createServer((req,res)=>{
    req.resume();
    assert.equal(req.url,'/v1/chat/completions');
    assert.equal(req.headers.authorization,'Bearer synthetic-secret');
    calls++;
    res.writeHead(200,{'content-type':'text/event-stream'});
    res.end('data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
  });
  service.listen(0,'127.0.0.1');
  t.after(()=>service.close());
  await once(service,'listening');
  const {send,read}=harness(t,'CODEX','codex',[
    "const fs=require('node:fs'),input=fs.readFileSync(0,'utf8');",
    "const env=process.env,args=process.argv.slice(2),tok=env.DOUYA_GATEWAY_KEY;",
    "if(!tok||args.join(' ').includes(tok)||args.join(' ').includes('synthetic-secret')) process.exit(2);",
    "if(!args.includes('read-only')||(input.includes('again')!==args.includes('resume'))) process.exit(3);",
    "if(fs.existsSync(env.HOME+'/.codex/config.toml'))process.exit(4);",
    "const config=args.find(s=>s.startsWith('model_providers.douya='));",
    "const base=config.match(/base_url=\"(http:\\/\\/127\\.0\\.0\\.1:\\d+\\/v1)\"/)[1];",
    "const body=JSON.stringify({model:'fixture',stream:true,input:[{role:'user',content:input}]});",
    "fetch(base+'/responses',{method:'POST',headers:{authorization:'Bearer '+tok,'content-type':'application/json'},body}).then(async r=>{",
    " if(!r.ok||!(await r.text()).includes('ok'))process.exit(5);",
    " console.log(JSON.stringify({type:'thread.started',thread_id:'same-thread'}));",
    " console.log(JSON.stringify({type:'item.completed',item:{type:'agent_message',text:'ok'}}));",
    "});"
  ].join('\n'));
  send({type:'init',managed:true,profileRevision:'revision-v1',model:'fixture'});
  assert.equal((await read()).type,'ready');
  for(const prompt of ['hello','again']){
    send({type:'prompt',text:prompt});
    const access=await read();
    assert.equal(access.type,'channel');
    send({type:'access',request:access.request,route:{
      provider:'openai',baseUrl:'http://127.0.0.1:'+service.address().port+'/v1',apiKey:'synthetic-secret'
    }});
    assert.equal(access.pendingModel,true);
    assert.deepEqual(await read(),{type:'modelStarted'});
    let text='';
    for(;;) {
      const event=await read();
      if(event.type==='done')break;
      if(event.type==='text')text+=event.text;
      else assert.equal(event.id??event.sessionId,'same-thread');
    }
    assert.equal(text,'ok');
  }
  assert.equal(calls,2);
});

// 模拟 exec --json：上游最后一帧前不会交付 agent_message。门闩由手机已收到的正文打开。
test('本机受管 Codex 正文先于终帧，官方结果只确认一次，失败、取消及无关请求不串流',{timeout:18000},async t=>{
  async function codex(){
    const text=require('node:fs').readFileSync(0,'utf8'),name=text.trim();
    const base=process.argv.find(s=>s.startsWith('model_providers.douya=')).split('base_url="')[1].split('"')[0];
    const emit=value=>console.log(JSON.stringify(value));
    emit({type:'thread.started',thread_id:'fixture-thread'});
    emit({type:'turn.started'});
    for(let i=0;i<(name==='twice'?2:1);i++) {
      const input=[{type:'message',role:'user',content:[{type:'input_text',text:name==='unrelated'?'别的问题':text}]}];
      const reply=await fetch(base+'/responses',{method:'POST',headers:{authorization:'Bearer '+process.env.DOUYA_GATEWAY_KEY,
        'thread-id':name==='wrongThread'?'other-thread':'fixture-thread'},
        body:JSON.stringify({model:'fixture',input,stream:true})});
      if(!reply.ok || !(await reply.text()).includes('response.completed'))return emit({type:'turn.failed'});
    }
    if(name!=='missing') emit({type:'item.completed',item:{type:'agent_message',
      text:['unrelated','wrongThread'].includes(name)?'官方消息':name==='conflict'?'冲突':name==='normal'?'首段 synthetic-secret🌱尾段':'首段'}});
    emit({type:'turn.completed'});
  }
  let release,calls=0;
  const server=createServer(async(req,res)=>{
    const chunks=[];
    for await(const b of req)chunks.push(b);
    const input=JSON.parse(Buffer.concat(chunks)).messages.at(-1).content.trim();
    const first=++calls===1;
    res.writeHead(200,{'content-type':'text/event-stream'});
    const write=(delta,finish_reason=null)=>res.write('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason}]})+'\n\n');
    write({role:'assistant',reasoning_content:'synthetic-private'});
    if(first) {
      write({content:'首段 synthetic-'});
      await new Promise(resolve=>{release=resolve;res.once('close',resolve);});
      write({content:'secret\ud83c'});
      write({content:'\udf31尾段'});
    } else if(input==='cancel') {
      write({content:'首段'});
      return;
    } else write({content:input==='别的问题'||input==='wrongThread'||input==='twice'&&calls===3?'synthetic-private':'首段'});
    write({},'stop');res.end('data: [DONE]\n\n');
  });
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  t.after(()=>{server.closeAllConnections();server.close();});
  const {send,read}=harness(t,'CODEX','codex','('+codex.toString()+')().catch(()=>process.exit(2))');
  send({type:'init',managed:true,verifyPlainHistory:true,profileRevision:'synthetic',model:'fixture'});
  assert.equal((await read()).type,'ready');
  const allow=p=>send({type:'access',request:p.request,route:{provider:'openai',apiKey:'synthetic-secret',
    baseUrl:'http://127.0.0.1:'+server.address().port+'/v1'}});
  for(const name of ['normal','twice','unrelated','wrongThread','missing','conflict','cancel']) {
    const other=['unrelated','wrongThread'].includes(name);
    send({type:'prompt',text:name});
    const ticket=await read();
    assert.equal(ticket.type,'channel');
    allow(ticket);
    assert.deepEqual(await read(),{type:'modelStarted'});
    let text='';
    if(name==='normal'||name==='cancel') {
      const first=await read();
      assert.deepEqual(first,{type:'text',text:name==='normal'?'首段 ':'首段'});
      text=first.text;
      if(name==='normal')release();else send({type:'cancel'});
    }
    for(;;) {
      const event=await read();
      if(event.type==='channel' && name==='twice')allow(event);
      else if(event.type==='text') {
        assert.equal(Buffer.from(event.text).toString(),event.text);
        text+=event.text;
      } else if(event.type==='session')assert.equal(name,'normal');
      else {
        if(name==='missing'||name==='conflict')assert.equal(event.type,'error');
        else if(name==='cancel')assert.deepEqual(event,{type:'done',reason:'cancelled'});
        else assert.deepEqual(event,{type:'done',historyKind:other?'text':'unknown'});
        assert.equal(text,name==='normal'?'首段 [已隐藏]🌱尾段':other?'官方消息':'首段');
        break;
      }
    }
  }
  assert.equal(calls,8);
});

test('本机受管 Codex 原生 Responses 断流保留已确认正文一次，不展示其他线程和工具',{timeout:12000},async t=>{
  const {createServer:listen}=await import('node:net');
  const {randomUUID}=await import('node:crypto');
  const address='douya-host-'+randomUUID(),tickets=new Set();
  const frame=data=>'data: '+JSON.stringify(data)+'\n\n';
  const message={type:'message',role:'assistant',id:'msg_1',phase:'final_answer',content:[]};
  const slot={item_id:message.id,output_index:0,content_index:0};
  const wire='200\n'+frame({type:'response.output_item.added',output_index:0,item:message})+
    frame({type:'response.content_part.added',...slot,part:{type:'output_text',text:''}})+
    frame({type:'response.output_text.delta',...slot,delta:'先到'})+
    frame({type:'response.output_text.delta',...slot,delta:'🌱'})+
    frame({type:'response.output_item.added',output_index:1,item:{
      id:'f_1',type:'function_call',name:'inspect',call_id:'call_1',arguments:''}});
  let calls=0;
  const service=listen(socket=>{
    let raw='';
    socket.setEncoding('utf8');
    socket.on('data',part=>{
      raw+=part;
      const end=raw.indexOf('\n');
      if(end<0)return;
      const [prefix,kind,ticket,size]=raw.slice(0,end).split(' ');
      if(Buffer.byteLength(raw.slice(end+1))<Number(size))return;
      assert.equal(prefix+' '+kind,'plan cli2');
      assert.ok(tickets.delete(ticket));
      calls++;
      // 刻意在尚未收到工具参数和终帧时断开。
      socket.end(wire);
    });
  });
  service.listen(0,'127.0.0.1');
  await once(service,'listening');
  t.after(()=>service.close());
  const adapter="const net=require('node:net'),connect=net.createConnection;"+
    "net.createConnection=(o,...args)=>o?.path==='\\0"+address+"'?connect({host:'127.0.0.1',port:"+
    service.address().port+",signal:o.signal}):connect(o,...args);\n"+bridge;
  async function codex(){
    const text=require('node:fs').readFileSync(0,'utf8');
    const emit=value=>console.log(JSON.stringify(value));
    const base=process.argv.find(s=>s.startsWith('model_providers.douya=')).split('base_url="')[1].split('"')[0];
    emit({type:'thread.started',thread_id:'fixture-thread'});
    emit({type:'turn.started'});
    const input=[{role:'user',type:'message',content:[{type:'input_text',text}]}];
    for(let i=0;i<2;i++) {
      try{
        const res=await fetch(base+'/responses',{method:'POST',
          headers:{authorization:'Bearer '+process.env.DOUYA_GATEWAY_KEY,
            'thread-id':text.trim()==='匹配'?'fixture-thread':'other-thread'},
          body:JSON.stringify({model:'fixture',stream:true,input,
            tools:[{type:'function',name:'inspect',parameters:{type:'object'}}]})});
        if((await res.text()).includes('call_1'))emit({type:'item.completed',item:{type:'agent_message',text:'未完成工具'}});
      }catch{}
    }
    emit({type:'turn.failed'});
  }
  const {read,send}=harness(t,'CODEX','codex','('+codex.toString()+')().catch(()=>process.exit(2))','work',adapter);
  send({type:'init',managed:true,verifyPlainHistory:true,profileRevision:'revision',model:'fixture'});
  assert.equal((await read()).type,'ready');
  for(const text of ['匹配','不匹配']) {
    send({type:'prompt',text});
    const access=await read(),ticket=randomUUID();
    assert.equal(access.type,'channel');
    tickets.add(ticket);
    send({type:'access',request:access.request,route:{provider:'plan',address,ticket,statusOrigin:true}});
    assert.deepEqual(await read(),{type:'modelStarted'});
    let value='';
    for(;;) {
      const row=await read();
      if(row.type==='text') value+=row.text;
      else {
        assert.deepEqual(row,{type:'error',reason:'modelIncomplete',cause:'stream'});
        break;
      }
    }
    assert.equal(value,text==='匹配'?'先到🌱':'');
  }
  assert.equal(calls,2);
  assert.equal(tickets.size,0);
});


test('本机受管 Codex 只为完整纯文字回合给出回执，内置操作不向界面传递命令',{timeout:18000},async t=>{
  const service=createServer((req,res)=>{
    req.resume();
    assert.equal(req.url,'/v1/chat/completions');
    res.writeHead(200,{'content-type':'text/event-stream'});
    res.end('data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
  });
  service.listen(0,'127.0.0.1');
  t.after(()=>service.close());
  await once(service,'listening');
  async function codex() {
    const text=require('node:fs').readFileSync(0,'utf8').trim();
    const base=process.argv.find(x=>x.startsWith('model_providers.douya=')).split('base_url="')[1].split('"')[0];
    const emit=value=>console.log(JSON.stringify(value));
    emit({type:'thread.started',thread_id:'same-thread'});
    // 官方 Codex 0.180.0 在不认识外部模型元数据时先发一条 warning，再正常开始回合。
    const warning={type:'item.completed',item:{id:'item_0',type:'error',severity:'warning',
      message:'Model metadata for `fixture` not found. Defaulting to fallback metadata; this can degrade performance and cause issues.'}};
    if(text==='metadata')emit(warning);
    if(text==='wrongModel')emit({...warning,item:{...warning.item,message:warning.item.message.replace('fixture','other')}});
    if(text==='wrongLevel')emit({...warning,item:{...warning.item,severity:'error'}});
    if(text==='otherWarning')emit({...warning,item:{...warning.item,message:'unsupported'}});
    if(text==='withExtra')emit({...warning,item:{...warning.item,action:'synthetic-private'}});
    emit({type:'turn.started'});
    if(text==='late')emit(warning);
    const command={type:'command_execution',id:'item_3',command:'synthetic-private',aggregated_output:'synthetic-secret'};
    if(text==='tool')emit({type:'item.started',item:{...command,status:'in_progress'}});
    for(let i=0;i<(text==='twice'?2:1);i++) {
      const reply=await fetch(base+'/responses',{method:'POST',
        headers:{authorization:'Bearer '+process.env.DOUYA_GATEWAY_KEY},
        body:JSON.stringify({model:'fixture',stream:true,input:[{role:'user',content:text}]})});
      if(!reply.ok || !(await reply.text()).includes('ok'))process.exit(5);
    }
    if(text==='tool') {
      emit({type:'item.started',item:{...command,status:'in_progress'}});
      emit({type:'item.completed',item:{...command,status:'failed',exit_code:1}});
      emit({type:'item.completed',item:{type:'mcp_tool_call',status:'completed',id:'item_4'}});
    }
    if(text==='future')emit({type:'item.completed',item:{type:'future_action',payload:'synthetic-private'}});
    if(text==='noise')console.log('synthetic-private');
    emit({type:'item.completed',item:{type:'agent_message',text:'ok'}});
    if(text!=='cut')emit({type:'turn.completed',usage:{}});
  }
  const {send,read}=harness(t,'CODEX','codex','('+codex.toString()+')().catch(()=>process.exit(2))');
  send({type:'init',managed:true,codexCommandEvents:true,waitForModelStart:true,verifyPlainHistory:true,profileRevision:'revision',model:'fixture'});
  assert.deepEqual(await read(),{type:'ready'});
  for(const [text,historyKind] of Object.entries({first:'text',tool:'tool',future:'unknown',
    noise:'unknown',twice:'unknown',cut:'unknown',metadata:'text',wrongModel:'unknown',wrongLevel:'unknown',
    otherWarning:'unknown',withExtra:'unknown',late:'unknown',again:'text'})) {
    send({type:'prompt',text});
    for(let i=0;i<(text==='twice'?2:1);i++) {
      const frame=await read();
      assert.equal(frame.type,'channel');
      send({type:'access',request:frame.request,route:{provider:'openai',
        baseUrl:'http://127.0.0.1:'+service.address().port+'/v1',apiKey:'synthetic-secret'}});
      if(!i)assert.deepEqual(await read(),{type:'modelStarted'});
    }
    if(text==='tool') {
      assert.deepEqual(await read(),{type:'codexCommand',slot:0,status:'running'});
      assert.deepEqual(await read(),{type:'codexCommand',slot:0,status:'nonzero'});
    }
    assert.deepEqual(await read(),{type:'text',text:'ok'});
    if(text==='first')assert.deepEqual(await read(),{type:'session',id:'same-thread'});
    assert.deepEqual(await read(),{type:'done',historyKind});
  }
});

test('受管 Codex 思考强度只写入单次命令，不改变下次默认值',{timeout:14000},async t=>{
  const {send,read,work}=harness(t,'CODEX','codex',[
    "const args=process.argv.slice(2),flag=args.find(x=>x.startsWith('model_reasoning_effort='));",
    "if(flag&&args[args.indexOf(flag)-1]!=='-c')process.exit(1);",
    "if(require('node:fs').existsSync(process.env.HOME+'/.codex/config.toml'))process.exit(2);",
    "const text=flag?JSON.parse(flag.split('=')[1]):'default';",
    "require('node:fs').writeFileSync('observed-effort',text);",
    // 未请求模型的 CLI 即使输出看似成功的事件，也不能提交输入、答案或线程。
    "console.log(JSON.stringify({type:'thread.started',thread_id:'untrusted'}));",
    "console.log(JSON.stringify({type:'item.completed',item:{type:'agent_message',text}}));"
  ].join('\n'));
  send({type:'init',managed:true,profileRevision:'revision',model:'deepseek-flash'});
  assert.equal((await read()).type,'ready');
  for(const reasoningEffort of ['none','low','high','max',undefined]){
    send({type:'prompt',text:'fixture',reasoningEffort});
    assert.equal((await read()).type,'error');
    assert.equal(fs.readFileSync(join(work,'observed-effort'),'utf8'),reasoningEffort??'default');
    fs.unlinkSync(join(work,'observed-effort'));
  }
  send({type:'prompt',text:'fixture',reasoningEffort:'unknown'});
  assert.equal((await read()).type,'error');
});

for (const model of ['deepseek-flash','deepseek-chat'])
test('受管 Codex 本地拒绝思考后，下一轮只恢复已确认的对话 '+model,{timeout:16000},async t=>{
  const {default:net}=await import('node:net');
  const {randomUUID}=await import('node:crypto');
  const address='douya-host-'+randomUUID(),reasoningRevision=randomUUID(),seen=[];
  const host=net.createServer(socket=>{
    let raw='';
    socket.setEncoding('utf8');
    socket.on('data',part=>{
      raw+=part;
      const line=raw.indexOf('\n');
      if(line<0 || Buffer.byteLength(raw.slice(line+1))<Number(raw.slice(0,line).split(' ').at(-1)))return;
      seen.push(JSON.parse(raw.slice(line+1)).messages);
      const events=[{type:'message_start',message:{role:'assistant',content:[]}},
        {type:'content_block_start',index:0,content_block:{type:'text',text:'accepted-answer'}},
        {type:'content_block_stop',index:0},{type:'message_delta',delta:{stop_reason:'end_turn'}},{type:'message_stop'}];
      socket.end('200\n'+events.map(e=>'data: '+JSON.stringify(e)+'\n\n').join(''));
    });
  });
  host.listen(0,'127.0.0.1');
  await once(host,'listening');
  t.after(()=>host.close());
  // 在桌面 Node 上仅把合成的 Android 抽象套接字映射到本机回环。
  const prefix="const fakeNet=require('node:net'),openFixture=fakeNet.createConnection;"+
    "fakeNet.createConnection=(o,...args)=>o?.path==='\\0"+address+"'?openFixture({host:'127.0.0.1',port:"+
    host.address().port+",signal:o.signal}):openFixture(o,...args);\n";
  const {send,read}=harness(t,'CODEX','codex',[
    "const args=process.argv.slice(2),tok=process.env.DOUYA_GATEWAY_KEY;",
    "const text=require('node:fs').readFileSync(0,'utf8').trim(),resume=args.includes('resume');",
    "const rejected=text.endsWith('rejected-B');",
    "if(rejected!==resume || resume&&!args.includes('first-thread'))process.exit(2);",
    "console.log(JSON.stringify({type:'thread.started',thread_id:text.endsWith('retry-C')?'new-thread':'first-thread'}));",
    "const base=args.find(s=>s.startsWith('model_providers.douya=')).split('base_url=\"')[1].split('\"')[0];",
    "const input=resume?[{role:'user',content:'confirmed-A'},{role:'assistant',content:'accepted-answer'}]:[];",
    "input.push({role:'user',content:text});",
    // 第二种模型没有强度选择器，CLI 仍可主动附带自己的默认值。
    "const body=JSON.stringify({model:"+JSON.stringify(model)+",stream:true,input,reasoning:rejected?{effort:'high'}:undefined,",
    " tools:[{type:'function',name:'weather',parameters:{type:'object'}}]});",
    "fetch(base+'/responses',{method:'POST',headers:{authorization:'Bearer '+tok},body}).then(async r=>{",
    " if(!r.ok){console.log(JSON.stringify({type:'item.completed',item:{type:'agent_message',text:'denied'}}));return;}",
    " if(!(await r.text()).includes('accepted-answer'))process.exit(3);",
    " console.log(JSON.stringify({type:'item.completed',item:{type:'agent_message',text:'accepted-answer'}}));",
    "});"
  ].join('\n'),undefined,prefix+bridge);
  send({type:'init',managed:true,profileRevision:'revision',model});
  assert.equal((await read()).type,'ready');
  for(const text of ['confirmed-A','rejected-B','retry-C']){
    const rejected=text==='rejected-B';
    send({type:'prompt',text,reasoningEffort:rejected&&model==='deepseek-flash'?'high':undefined});
    const frame=await read();
    assert.equal(frame.type,'channel');
    assert.equal(frame.pendingModel,true);
    send({type:'access',request:frame.request,route:{provider:'deepseek-login',address,ticket:randomUUID(),reasoningRevision}});
    if(rejected) {
      assert.deepEqual(await read(),{type:'error',reason:'reasoningContext'});
      continue;
    }
    assert.deepEqual(await read(),{type:'modelStarted'});
    assert.deepEqual(await read(),{type:'text',text:'accepted-answer'});
    assert.equal((await read()).id,text==='confirmed-A'?'first-thread':'new-thread');
    assert.deepEqual(await read(),{type:'done'});
  }
  assert.equal(seen.length,2);
  const retry=JSON.stringify(seen[1]);
  for(const text of ['confirmed-A','accepted-answer','retry-C'])assert.ok(retry.includes(text));
  assert.ok(!retry.includes('rejected-B'));
});

for (const fault of ['thread','cancel'])
test('受管 Codex 换端口只恢复同一条成功线程的 DeepSeek 思考上下文 '+fault,{timeout:18000},async t=>{
  const seen=[];
  const service=createServer(async(req,res)=>{
    const chunks=[];
    for await(const part of req)chunks.push(part);
    assert.equal(req.headers.authorization,'Bearer synthetic-secret');
    seen.push(JSON.parse(Buffer.concat(chunks)));
    if(fault==='cancel' && seen.length===3){
      send({type:'cancel'});
      return;
    }
    const delta={content:'answer'+seen.length,reasoning_content:'synthetic-private'+seen.length};
    res.writeHead(200,{'content-type':'text/event-stream'});
    res.end('data: '+JSON.stringify({choices:[{delta,finish_reason:'stop'}]})+'\n\ndata: [DONE]\n\n');
  });
  service.listen(0,'127.0.0.1');
  t.after(()=>service.close());
  await once(service,'listening');
  const {send,read}=harness(t,'CODEX','codex',[
    "const args=process.argv.slice(2),tok=process.env.DOUYA_GATEWAY_KEY;",
    "const raw=require('node:fs').readFileSync(0,'utf8').trim(),n=Number(raw.split('\\n').at(-1));",
    "const change="+String(fault==='thread')+";",
    "if(![1,2,3,4].includes(n)||(n>1&&!(n===4&&change))!==args.includes('resume')||!tok)process.exit(2);",
    "if(n===4&&change&&(!raw.includes('answer2')||raw.includes('text\\\":\\\"3')))process.exit(3);",
    "console.log(JSON.stringify({type:'thread.started',thread_id:change&&n===3?'other-thread':'original-thread'}));",
    "const base=args.find(s=>s.startsWith('model_providers.douya=')).split('base_url=\"')[1].split('\"')[0];",
    "const input=[{role:'user',content:'one'}];",
    "if(n>1)input.push({role:'assistant',content:'answer1'},{role:'user',content:'two'});",
    "if(n>2)input.push({role:'assistant',content:'answer2'},{role:'user',content:'three'});",
    "const body=JSON.stringify({model:'fixture',stream:true,input,reasoning:{effort:'high'},",
    " tools:[{type:'function',name:'weather',parameters:{type:'object'}}]});",
    "fetch(base+'/responses',{method:'POST',headers:{authorization:'Bearer '+tok},body}).then(async r=>{",
    " const value=await r.text();if(!r.ok||value.includes('synthetic-private'))process.exit(3);",
    " console.log(JSON.stringify({type:'item.completed',item:{type:'agent_message',text:'answer'+n}}));",
    "});"
  ].join('\n'));
  send({type:'init',managed:true,profileRevision:'revision',model:'fixture'});
  assert.equal((await read()).type,'ready');
  for(let n=1;n<=4;n++){
    send({type:'prompt',text:String(n)});
    const access=await read();
    assert.equal(access.type,'channel');
    send({type:'access',request:access.request,route:{provider:'deepseek',
      baseUrl:'http://127.0.0.1:'+service.address().port+'/v1',apiKey:'synthetic-secret'}});
    assert.equal(access.pendingModel,true);
    if(n<=2 || (n===3 && fault==='cancel'))assert.deepEqual(await read(),{type:'modelStarted'});
    if(n===3 && fault==='cancel'){
      assert.deepEqual(await read(),{type:'done',reason:'cancelled'});
    }else if(n>2){
      // 第三次换了线程或被取消，第四次即使回到原线程也不能复用已经丢弃的记录。
      assert.deepEqual(await read(),{type:'error',reason:'reasoningContext'});
    }else{
      let text='',event;
      while((event=await read()).type==='text')text+=event.text;
      assert.equal(text,'answer'+n);
      if(n===1){
        assert.equal(event.id,'original-thread');
        event=await read();
      }
      assert.equal(event.type,'done');
    }
  }
  assert.equal(seen.length,fault==='cancel'?3:2);
  assert.equal(seen[1].messages[1].reasoning_content,'synthetic-private1');
});

function agyFixture(home,version,badLink=false){
  const base=join(home,'.local/share/douya-cli/ANTIGRAVITY');
  const modules=join(base,version,'node_modules');
  fs.mkdirSync(join(modules,'.bin'),{recursive:true});
  fs.copyFileSync(join(home,'../bin/agy'),join(modules,'antigravity'));
  fs.symlinkSync(badLink?'../unexpected':'../antigravity',join(modules,'.bin/agy'));
  if(badLink)fs.copyFileSync(join(home,'../bin/agy'),join(modules,'unexpected'));
  fs.rmSync(join(base,'current'),{force:true});
  fs.symlinkSync(version,join(base,'current'));
}

test('受管 Antigravity 不采用 PATH、旧版、冒名入口或会话中降级的版本',async t=>{
  const frame={type:'init',managed:true,profileRevision:'fixture',model:'fixture'};
  const script="console.log(JSON.stringify({event:'result',result:{response:'unsigned'}}))";
  for(const version of [null,'1.6.3','1.6.4','01.6.9']){
    const {send,read,home}=harness(t,'ANTIGRAVITY','agy',script);
    if(version)agyFixture(home,version,version==='1.6.4');
    send(frame);
    assert.deepEqual(await read(),{type:'error',reason:'agyVersion'});
  }
  const {send,read,home,turn}=harness(t,'ANTIGRAVITY','agy',script);
  agyFixture(home,'1.6.10');
  send(frame);
  assert.equal((await read()).type,'ready');
  assert.deepEqual((await turn('no route')).map(row=>row.type),['error']);
  agyFixture(home,'1.6.9');
  assert.deepEqual(await turn('blocked'),[{type:'error',reason:'agyVersion'}]);
});

test('受管 Antigravity 使用逐轮凭据、显式模型和空工作区，拒绝后不带入下一轮',{timeout:20000},async t=>{
  const upstream=[];
  const service=createServer(async(req,res)=>{
    const parts=[];
    for await(const b of req)parts.push(b);
    const input=JSON.parse(Buffer.concat(parts));
    assert.equal(req.url,'/v1/chat/completions');
    assert.equal(req.headers.authorization,'Bearer synthetic-secret');
    assert.equal(input.model,'vendor/pro');
    assert.equal(input.tools,undefined);
    upstream.push(input.messages[0].content);
    res.writeHead(200,{'content-type':'text/event-stream'});
    res.end('data: {"choices":[{"delta":{"content":"fixture_ok"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
  });
  service.listen(0,'127.0.0.1');
  t.after(()=>service.close());
  await once(service,'listening');
  const {send,read,home}=harness(t,'ANTIGRAVITY','agy',[
    "const fs=require('node:fs'),path=require('node:path'),env=process.env,args=process.argv.slice(2);",
    "const arg=key=>args[args.indexOf(key)+1],settings=JSON.parse(arg('--settings'));",
    "const root=env.GOOGLE_GEMINI_BASE_URL,key=env.GEMINI_API_KEY;",
    "if(!key||!root||new URL(root).hostname!=='127.0.0.1'||args.includes('--conversation'))process.exit(2);",
    "if(settings.modelProvider!=='gemini'||!settings.permissions.deny.includes('command(*)')||settings.permissions.allow.length)process.exit(3);",
    "if(args.some(a=>a.includes(key))||!args.includes('--no-server')||!args.includes('--disable-slash-commands'))process.exit(4);",
    "if(process.cwd()!==path.join(env.HOME,'workspaces')||fs.readdirSync('.').length||env.DOUYA_TOOL_LINK)process.exit(5);",
    "if(arg('--model')!=='gemini-api://localhost/models/vendor/pro'||fs.existsSync(path.join(env.HOME,'.gemini')))process.exit(6);",
    "const text=JSON.parse(fs.readFileSync(0,'utf8')).message.content;",
    "if(!text.includes('confirmed_context')||text.endsWith('third')&&text.includes('blocked'))process.exit(7);",
    "const body=JSON.stringify({contents:[{role:'user',parts:[{text}]}],tools:[{functionDeclarations:[{name:'run_command'}]}]});",
    "const headers={'x-goog-api-key':key};",
    "fetch(root+'/v1beta/models/localhost/models/vendor/pro:streamGenerateContent?alt=sse',{method:'POST',headers,body}).then(async r=>{",
    " if(!r.ok||!(await r.text()).includes('fixture_ok'))process.exit(8);",
    " console.log(JSON.stringify({event:'init',conversation_id:'never-restore'}));",
    " console.log(JSON.stringify({event:'result',result:{response:'fixture_ok'}}));",
    "});"
  ].join('\n'));
  agyFixture(home,'1.6.4');
  send({type:'init',managed:true,profileRevision:'revision-v1',model:'vendor/pro',sessionId:'past-session',
    history:[{role:'user',text:'confirmed_context'}]});
  assert.equal((await read()).type,'ready');
  for(const text of ['first','blocked','third']){
    send({type:'prompt',text});
    const next=await read();
    assert.equal(next.type,'channel');
    const route=text==='blocked'?null:{provider:'openai',baseUrl:'http://127.0.0.1:'+service.address().port+'/v1',apiKey:'synthetic-secret'};
    send({type:'access',request:next.request,route});
    if(route){
      assert.equal((await read()).text,'fixture_ok');
      assert.equal((await read()).type,'done');
    } else assert.deepEqual(await read(),{type:'error',reason:'channel'});
    assert.equal(fs.readdirSync(home,{recursive:true}).filter(p=>p.includes('agy-turn-')).length,0);
  }
  assert.equal(upstream.length,2);
  assert.ok(JSON.stringify(upstream.at(-1)).includes('fixture_ok'));
});

test('Antigravity 拒绝直接注入任意接口和不安全的模型路径',async t=>{
  for(const frame of [
    {apiKey:'synthetic-secret',baseUrl:'https://test.invalid',provider:'google'},
    {managed:true,profileRevision:'fixture',model:'vendor/../other'},
    {managed:true,profileRevision:'fixture',model:'model?key=other'},
  ]){
    const {send,read}=harness(t,'ANTIGRAVITY','agy','process.exit(1)');
    send({type:'init',...frame});
    assert.equal((await read()).type,'error');
  }
});

function localDeviceBridge() {
  const schema=fs.readFileSync(new URL('../app/src/main/assets/tools/douya-mcp.mjs',import.meta.url),'base64');
  return asset('model-gateway')+"\nconst douyaToolSource='"+schema+"';\n"+asset('local-tools')+'\n'+asset('bridge');
}

test('受管 Codex 可以先协商 MCP，但只有模型请求放行后才可操作设备',{timeout:16000},async t=>{
  const server=createServer((req,res)=>{
    req.resume();
    res.writeHead(200,{'content-type':'text/event-stream'});
    res.end('data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
  });
  server.listen(0,'127.0.0.1');
  t.after(()=>server.close());
  await once(server,'listening');
  async function codex() {
    const assert=require('node:assert/strict');
    require('node:fs').readFileSync(0);
    const [port,secret]=process.env.DOUYA_TOOL_LINK.split('/');
    const origin='http://127.0.0.1:'+port;
    const rpc=async(method,params,id=1)=>{
      const reply=await fetch(origin+'/tools',{method:'POST',
        headers:{authorization:'Bearer '+secret,'content-type':'application/json'},
        body:JSON.stringify({jsonrpc:'2.0',...(id?{id}:{}),method,params})});
      assert.equal(reply.status,id?200:204);
      if(id)return (await reply.json()).result;
    };
    await rpc('initialize',{protocolVersion:'2025-06-18'});
    await rpc('notifications/initialized',{},0);
    assert.deepEqual((await rpc('tools/list',{})).tools.map(t=>t.name),['browser_view']);
    const invoke=()=>rpc('tools/call',{name:'browser_view',arguments:{action:'snapshot'}});
    assert.equal((await invoke()).isError,true);
    const r=await fetch(origin+'/v1/responses',{method:'POST',
      headers:{authorization:'Bearer '+process.env.DOUYA_GATEWAY_KEY,'content-type':'application/json'},
      body:JSON.stringify({model:'fixture',input:'hello',stream:true})});
    assert.ok(r.ok && (await r.text()).includes('ok'));
    assert.match((await invoke()).content[0].text,/fixture-page/);
    console.log(JSON.stringify({type:'item.completed',item:{type:'agent_message',text:'ok'}}));
  }
  const {send,read}=harness(t,'CODEX','codex','('+codex.toString()+')().catch(()=>process.exit(2))',
    'work',localDeviceBridge());
  send({type:'init',managed:true,profileRevision:'revision',model:'fixture'});
  assert.equal((await read()).type,'ready');
  send({type:'prompt',text:'fixture',deviceTools:['browser_view']});
  const access=await read();
  assert.equal(access.type,'channel');
  send({type:'access',request:access.request,route:{provider:'openai',
    baseUrl:'http://127.0.0.1:'+server.address().port+'/v1',noAuth:true}});
  assert.deepEqual(await read(),{type:'modelStarted'});
  assert.equal((await read()).status,'running');
  const request=await read();
  assert.equal(request.type,'device');
  assert.equal(request.method,'snapshot');
  const chunk=Buffer.from(JSON.stringify({ok:true,result:{text:'fixture-page'}})).toString('base64');
  send({type:'deviceResult',request:request.request,chunk,last:true});
  assert.equal((await read()).status,'completed');
  assert.deepEqual(await read(),{type:'text',text:'ok'});
  assert.deepEqual(await read(),{type:'done'});
});

// 模拟 Claude 先执行 MCP 导航，收到错误后尝试改用非流式请求，并把错误输出为助手消息。
async function browserClaude() {
  const fs=require('node:fs'), assert=require('node:assert/strict');
  const oversized=fs.readFileSync(0,'utf8').includes('超限工具回执');
  const {ANTHROPIC_BASE_URL:base,ANTHROPIC_API_KEY:key,DOUYA_TOOL_LINK:link}=process.env;
  assert.match(base,/^http:\/\/127\.0\.0\.1:\d+$/);
  const [port,secret]=link.split('/');
  assert.equal(port,new URL(base).port);
  const name='mcp__douya__browser_action';
  const messages=[{role:'user',content:'打开测试页'}];
  const ask=(stream=false)=>fetch(base+'/v1/messages',{
    method:'POST',headers:{'content-type':'application/json','x-api-key':key},
    body:JSON.stringify({model:'deepseek-fixture',stream,messages,
      tools:[{name,input_schema:{type:'object'}}]})
  });
  const first=await ask();
  assert.ok(first.ok);
  const [call]=(await first.json()).content;
  assert.equal(call.name,name);
  const navigate=()=>fetch(base+'/tools',{method:'POST',
    headers:{'content-type':'application/json',authorization:'Bearer '+secret},
    body:JSON.stringify({jsonrpc:'2.0',id:1,method:'tools/call',
      params:{name:'browser_action',arguments:call.input}})});
  const {result}=await (await navigate()).json();
  assert.deepEqual(JSON.parse(result.content[0].text),{accepted:true});
  if(oversized)result.content.push({type:'text',text:'a'.repeat(8*1024*1024)});
  messages.push({role:'assistant',content:[call]},
    {role:'user',content:[{type:'tool_result',tool_use_id:call.id,content:result.content}]});
  const next=await ask(true), data=await next.text();
  const emit=frame=>console.log(JSON.stringify(frame));
  if(next.ok){
    for(const line of data.split('\n').filter(line=>line.startsWith('data: '))){
      emit({type:'stream_event',event:JSON.parse(line.slice(6))});
    }
    if(data.includes('部分答复')){
      assert.ok(!data.includes('private') && !data.includes('"stop_reason":"end_turn"'));
      assert.equal((await ask()).ok,false);
      assert.equal((await navigate()).ok,false);
      fs.writeFileSync('blocked','partial',{flag:'wx'});
    }
    emit({type:'result',subtype:'success'});
    return;
  }
  assert.equal(next.headers.get('x-should-retry'),'false');
  assert.equal((await ask()).ok,false);
  assert.equal((await navigate()).ok,false);
  // 只记录合成测试状态，避免 CLI 提前退出被当作成功拦截。
  fs.writeFileSync('blocked',String(next.status),{flag:'wx'});
  // 个别 CLI 已输出前言，后续调用失败却仍以成功退出。不能拿前言当最终回答。
  if(next.status===503){
    emit({type:'stream_event',event:{type:'content_block_delta',delta:{type:'text_delta',text:'前言'}}});
    emit({type:'result',subtype:'success'});
    return;
  }
  const text='synthetic-private '+next.status;
  emit({type:'assistant',isApiErrorMessage:true,message:{content:[{type:'text',text}]}});
  emit({type:'result',subtype:'error_during_execution',is_error:true,result:text});
  process.exitCode=1;
}

test('Claude 导航后拒绝重复计费和重复操作，保留模型原始状态与下一轮正常的 403 示例',{timeout:30000},async t=>{
  const {createServer:listen}=await import('node:net');
  const {randomUUID}=await import('node:crypto');
  const address='douya-host-'+randomUUID(), tickets=new Set();
  const answer='正常回复中的 HTTP 403 只是一个示例。';
  const url='http://127.0.0.1/fixture';
  let code, upstream;
  const server=listen(socket=>{
    let raw='';
    socket.setEncoding('utf8');
    socket.on('data',part=>{
      raw+=part;
      const end=raw.indexOf('\n');
      if(end<0)return;
      const [prefix,kind,ticket,size]=raw.slice(0,end).split(' ');
      const text=raw.slice(end+1);
      if(Buffer.byteLength(text)<Number(size))return;
      assert.equal(prefix+' '+kind,'plan cli');
      assert.ok(tickets.delete(ticket));
      const body=JSON.parse(text);
      assert.equal(body.model,'deepseek-fixture');
      assert.ok(++upstream<=2,'重复提交模型请求');
      if(upstream===2){
        const [result]=body.messages.at(-1).content;
        assert.equal(result.type,'tool_result');
        assert.equal(result.tool_use_id,'fixture-call');
        assert.deepEqual(JSON.parse(result.content[0].text),{accepted:true});
        if(typeof code==='string'){
          const events=[
            {type:'message_start',message:{content:[],role:'assistant'}},
            {type:'content_block_start',index:0,content_block:{type:'text',text:'部分答复'}},
            {type:'content_block_stop',index:0}
          ];
          if(code==='permission_error')events.push({type:'error',error:{type:code,message:'private'}});
          else {
            events.push({type:'message_delta',delta:{stop_reason:code==='stream'?'end_turn':code}});
            if(code!=='stream') events.push({type:'message_stop'});
          }
          return socket.end('200\n'+events.map(e=>'data: '+JSON.stringify(e)+'\n\n').join(''));
        }
        if(code!==200)return socket.end(code+'\n');
      }
      const block=upstream===1?{type:'tool_use',id:'fixture-call',name:'mcp__douya__browser_action',
        input:{action:'navigate',url}}:{type:'text',text:answer};
      socket.end('200\ndata: '+JSON.stringify({type:'message',content:[block],stop_reason:upstream===1?'tool_use':'end_turn'})+'\n\n');
    });
  });
  server.listen(0,'127.0.0.1');
  t.after(()=>server.close());
  await once(server,'listening');
  // 测试主机没有 Android 抽象套接字。只转接这条临时地址，协议和授权仍由应用桥执行。
  const adapter="const net=require('node:net'),connect=net.createConnection;"+
    "net.createConnection=(o,...args)=>o?.path==='\\0"+address+"'?connect({host:'127.0.0.1',port:"+
    server.address().port+",signal:o.signal}):connect(o,...args);\n"+
    localDeviceBridge();
  const script='('+browserClaude.toString()+')().catch(()=>process.exit(2))';
  const {send,read,work}=harness(t,'CLAUDE','claude',script,'work',adapter);
  send({type:'init',managed:true,waitForModelStart:true,model:'deepseek-fixture',profileRevision:'fixture-version'});
  assert.equal((await read()).type,'ready');
  for(code of [422,403,200,400,401,402,404,408,409,413,'localLimit',429,500,502,503,504,200,'refusal','pause_turn','stream','permission_error','max_tokens',200]){
    upstream=0;
    let grants=0, visits=0, starts=0, text='';
    send({type:'prompt',text:code==='localLimit'?'超限工具回执':'打开测试页',deviceTools:['browser_action']});
    for(;;){
      const event=await read();
      if(event.type==='channel'){
        assert.ok(++grants<=2);
        const ticket=randomUUID();
        tickets.add(ticket);
        send({type:'access',request:event.request,route:{provider:'deepseek-login',address,ticket}});
      }else if(event.type==='modelStarted')assert.equal(++starts,1);
      else if(event.type==='device'){
        assert.equal(++visits,1);
        assert.equal(event.tool,'browser_action');
        assert.equal(event.method,'navigate');
        assert.deepEqual(event.params,{url});
        const chunk=Buffer.from(JSON.stringify({ok:true,result:{accepted:true}})).toString('base64');
        send({type:'deviceResult',request:event.request,chunk,last:true});
      }else if(event.type==='text')text+=event.text;
      else if(event.type==='error'||event.type==='done'){
        assert.deepEqual([grants,visits,starts],[2,1,1]);
        if(code==='localLimit'){
          assert.deepEqual([upstream,tickets.size,text],[1,1,'']);
          assert.deepEqual(event,{type:'error',reason:'modelIncomplete',cause:'localLimit'});
          assert.equal(fs.readFileSync(join(work,'blocked'),'utf8'),'413');
          fs.unlinkSync(join(work,'blocked'));
          tickets.clear();
          break;
        }
        assert.deepEqual([upstream,tickets.size],[2,0]);
        if(typeof code==='string'){
          assert.equal(text,'部分答复');
          assert.deepEqual(event,{type:'error',reason:'modelIncomplete',cause:code});
          assert.equal(fs.readFileSync(join(work,'blocked'),'utf8'),'partial');
          fs.unlinkSync(join(work,'blocked'));
          break;
        }
        if(code===503) assert.ok(!text || text==='前言');
        else assert.equal(text,code===200?answer:'');
        if(code===200)assert.equal(event.type,'done');
        else {
          assert.deepEqual(event,{type:'error',reason:'modelRequest',status:code});
          assert.equal(fs.readFileSync(join(work,'blocked'),'utf8'),String(code));
          fs.unlinkSync(join(work,'blocked'));
        }
        break;
      }
    }
  }
});

test('首个模型请求超限不申请凭据，明确提示本机请求太大',async t=>{
  const script=[
    "const fs=require('node:fs'); fs.readFileSync(0);",
    "fetch(process.env.ANTHROPIC_BASE_URL+'/v1/messages',{method:'POST',",
    "headers:{'x-api-key':process.env.ANTHROPIC_API_KEY,'content-type':'application/json'},",
    "body:JSON.stringify({model:'fixture',messages:[{role:'user',content:'a'.repeat(13*1024*1024)}]})",
    "}).then(async r=>{await r.text();process.exitCode=r.status===413?1:2})"
  ].join('');
  const {send,read,turn}=harness(t,'CLAUDE','claude',script,'work');
  send({type:'init',managed:true,model:'fixture',profileRevision:'fixture-version'});
  assert.equal((await read()).type,'ready');
  assert.deepEqual(await turn('大上下文'),[{type:'error',reason:'requestTooLarge'}]);
});

for(const program of ['CODEX','CLAUDE'])
test(program+' 首次请求在取得账号票据后本机超限，不提交提问或恢复含未发出内容的线程',{timeout:15000},async t=>{
  const {randomUUID}=await import('node:crypto');
  async function oversized(){
    const fs=require('node:fs'),assert=require('node:assert/strict');
    const input=fs.readFileSync(0,'utf8');
    if(input.includes('fixture-next')){
      assert.ok(!process.argv.includes('existing-session'));
      assert.ok(input.includes('fixture-history') && !input.includes('fixture-unsent'));
      fs.writeFileSync('restored','yes',{flag:'wx'});
      process.exitCode=1;
      return;
    }
    assert.ok(process.argv.includes('existing-session') && input.includes('fixture-unsent'));
    const cli=process.env.ANTHROPIC_BASE_URL;
    const url=cli?cli+'/v1/messages':
      process.argv.find(s=>s.startsWith('model_providers.douya=')).split('base_url="')[1].split('"')[0]+'/responses';
    const headers=cli?{'x-api-key':process.env.ANTHROPIC_API_KEY}:{authorization:'Bearer '+process.env.DOUYA_GATEWAY_KEY};
    const body={model:'fixture',[cli?'messages':'input']:[{role:'user',content:'a'.repeat(8*1024*1024)}]};
    for(const stream of [true,false]){
      const reply=await fetch(url,{method:'POST',headers,body:JSON.stringify({...body,stream})});
      assert.equal(reply.status,stream?413:400);
      assert.equal(reply.headers.get('x-should-retry'),'false');
      await reply.text();
    }
    fs.writeFileSync('checked','yes',{flag:'wx'});
  }
  const {send,read,work}=harness(t,program,program.toLowerCase(),
    '('+oversized.toString()+')().catch(()=>process.exit(2))','work',
    "require('node:net').createConnection=()=>process.exit(10);"+bridge);
  send({type:'init',managed:true,waitForModelStart:true,model:'fixture',profileRevision:'v1',
    sessionId:'existing-session',history:[{role:'user',text:'fixture-history'}]});
  assert.equal((await read()).type,'ready');
  send({type:'prompt',text:'fixture-unsent'});
  const grant=await read();
  assert.equal(grant.type,'channel');
  assert.equal(grant.pendingModel,true);
  send({type:'access',request:grant.request,route:{provider:'deepseek-login',
    address:'douya-host-'+randomUUID(),ticket:randomUUID(),statusOrigin:true}});
  assert.deepEqual(await read(),{type:'error',reason:'requestTooLarge'});
  assert.equal(fs.readFileSync(join(work,'checked'),'utf8'),'yes');
  send({type:'prompt',text:'fixture-next'});
  assert.equal((await read()).type,'error');
  assert.equal(fs.readFileSync(join(work,'restored'),'utf8'),'yes');
});

test('CLI 组长已退出时只回收管道，延迟强停也要重新检查归属',async()=>{
  const vm=await import('node:vm');
  const code=asset('bridge');
  const stop=code.slice(code.indexOf('function stop('),code.indexOf('function secrets('));
  for(const when of ['before','between','never']){
    let later, closed=0;
    const signals=[], pipe={destroy(){closed++;}};
    const child={pid:56789,exitCode:when==='before'?0:null,signalCode:null,stdout:pipe,stdin:pipe};
    vm.runInNewContext(stop+'stop(turn);',{turn:{child},process:{kill:(id,sig)=>signals.push([id,sig])},
      setTimeout:callback=>later=callback});
    if(when==='between')child.signalCode='SIGTERM';
    later?.();
    assert.equal(closed,2);
    assert.deepEqual(signals,[[-56789,'SIGTERM'],[-56789,'SIGKILL']].slice(0,{before:0,between:1,never:2}[when]));
  }
});

test('Claude 的旧搜索回执不能恢复本轮未授予的手机工具或触发模型重试',async t=>{
  const server=createServer((req,res)=>{
    req.resume();
    attempts++;
    res.writeHead(403).end();
  });
  let attempts=0;
  server.listen(0,'127.0.0.1');
  t.after(()=>server.close());
  await once(server,'listening');
  async function staleSearch(){
    const fs=require('node:fs'), assert=require('node:assert/strict');
    fs.readFileSync(0);
    const name='mcp__douya__browser_action';
    const messages=[
      {role:'user',content:'合成搜索'},
      {role:'assistant',content:[{type:'tool_use',id:'s',name:'ToolSearch',input:{query:'select:'+name}}]},
      {role:'user',content:[{type:'tool_result',tool_use_id:'s',content:[{type:'tool_reference',tool_name:name}]}]}
    ];
    const tools=[{name:'ToolSearch',input_schema:{}},{name,input_schema:{},defer_loading:true}];
    for(const stream of [true,false]){
      const reply=await fetch(process.env.ANTHROPIC_BASE_URL+'/v1/messages',{method:'POST',
        headers:{'x-api-key':process.env.ANTHROPIC_API_KEY,'content-type':'application/json'},
        body:JSON.stringify({model:'fixture',stream,messages,tools})});
      assert.equal(reply.status,400);
      assert.equal(reply.headers.get('x-should-retry'),'false');
      assert.ok(!(await reply.text()).includes(name));
    }
    fs.writeFileSync('checked','ok',{flag:'wx'});
  }
  const {send,read,work}=harness(t,'CLAUDE','claude','('+staleSearch.toString()+')().catch(()=>process.exit(1))',
    'work',localDeviceBridge());
  send({type:'init',managed:true,model:'fixture',profileRevision:'fixture-version'});
  assert.equal((await read()).type,'ready');
  send({type:'prompt',deviceTools:['browser_view'],text:'查看当前网页'});
  const grant=await read();
  assert.equal(grant.type,'channel');
  send({type:'access',request:grant.request,route:{provider:'openai',
    baseUrl:'http://127.0.0.1:'+server.address().port+'/v1',noAuth:true}});
  assert.deepEqual(await read(),{type:'error',reason:'modelIncomplete',cause:'toolReference'});
  assert.equal(fs.readFileSync(join(work,'checked'),'utf8'),'ok');
  assert.equal(attempts,0);
});

// 首轮还没有执行工具。模拟 Claude 在失败后改成非流式请求，也不得再次取票或覆盖失败来源。
for(const program of ['CLAUDE','CODEX'])
test(program+' 首次请求被拒或计划账号断流时，单次授权保留已收到的文字',{timeout:program==='CODEX'?45000:18000},async t=>{
  const {createServer:listen}=await import('node:net');
  const {randomUUID}=await import('node:crypto');
  const address='douya-host-'+randomUUID(), tickets=new Set();
  let wire,calls;
  const server=listen(socket=>{
    let raw='';
    socket.setEncoding('utf8');
    socket.on('data',part=>{
      raw+=part;
      const end=raw.indexOf('\n');
      if(end<0)return;
      const [prefix,kind,ticket,size]=raw.slice(0,end).split(' ');
      if(Buffer.byteLength(raw.slice(end+1))<Number(size))return;
      assert.equal(prefix+' '+kind,'plan cli2');
      assert.ok(tickets.delete(ticket));
      calls++;
      socket.end(wire);
    });
  });
  server.listen(0,'127.0.0.1');
  t.after(()=>server.close());
  await once(server,'listening');
  const adapter="const net=require('node:net'),connect=net.createConnection;"+
    "net.createConnection=(o,...args)=>o?.path==='\\0"+address+"'?connect({host:'127.0.0.1',port:"+
    server.address().port+",signal:o.signal}):connect(o,...args);\n"+bridge;
  async function fallback(){
    const fs=require('node:fs');
    fs.readFileSync(0);
    const emit=row=>console.log(JSON.stringify(row));
    for(const stream of [true,false]){
      try{
        const reply=await fetch(process.env.ANTHROPIC_BASE_URL+'/v1/messages',{method:'POST',
          headers:{'x-api-key':process.env.ANTHROPIC_API_KEY},
          body:JSON.stringify({model:'fixture',messages:[{role:'user',content:'测试'}],stream})});
        const data=await reply.text();
        if(stream)for(const line of data.split('\n').filter(s=>s.startsWith('data: ')))
          emit({type:'stream_event',event:JSON.parse(line.slice(6))});
        else if(!reply.ok)fs.writeFileSync('blocked','ok',{flag:'wx'});
      }catch{}
    }
    emit({type:'result',subtype:'success',result:'不能覆盖早先的失败'});
  }
  async function codexRetry(){
    const fs=require('node:fs');
    fs.readFileSync(0);
    const emit=row=>console.log(JSON.stringify(row));
    const token=process.env.DOUYA_GATEWAY_KEY;
    const base=process.argv.find(s=>s.startsWith('model_providers.douya=')).split('base_url="')[1].split('"')[0];
    for(const attempt of [1,2]){
      try{
        const reply=await fetch(base+'/responses',{method:'POST',headers:{authorization:'Bearer '+token},
          body:JSON.stringify({model:'fixture',input:[{role:'user',content:'测试'}],stream:true,
            tools:[{type:'custom',name:'edit'},{type:'namespace',name:'local',
              tools:[{type:'function',name:'inspect',parameters:{type:'object'}}]}]})});
        const data=await reply.text();
        const complete=data.includes('response.completed');
        if(data.includes('private-detail')||data.includes('fn-forbidden')||!complete &&
            /fn-ok|function_call_arguments|custom_tool_call_input/.test(data))fs.writeFileSync('leaked','1');
        if(complete && data.includes('fn-ok')){
          fs.writeFileSync('received',data,{flag:'wx'});
          emit({type:'item.completed',item:{type:'agent_message',text:'正确保留'}});
          return;
        }
        if(attempt===2 && !reply.ok)fs.writeFileSync('blocked','ok',{flag:'wx'});
      }catch{}
    }
    emit({type:'turn.failed'});
  }
  const codex=program==='CODEX',script=codex?codexRetry:fallback;
  const {send,read,work}=harness(t,program,program.toLowerCase(),'('+script.toString()+')().catch(()=>process.exit(2))','work',adapter);
  send({type:'init',managed:true,model:'fixture',profileRevision:'fixture-version'});
  assert.equal((await read()).type,'ready');
  const frame=e=>'data: '+JSON.stringify(e)+'\n\n';
  const partial='200\n'+frame({type:'response.output_text.delta',delta:'部分文字'});
  const failed=frame({type:'response.failed',response:{error:{message:'private-detail',status:403}}});
  const cut=frame({type:'response.incomplete',response:{status:'incomplete',incomplete_details:{reason:'max_output_tokens'}}});
  const refusal='200\n'+frame({type:'response.completed',response:{output:[
    {type:'message',content:[{type:'refusal',refusal:'模型拒绝'}]}]}});
  const action={type:'custom_tool_call',call_id:'fn-ok',id:'ctc-ok',name:'edit',input:'synthetic'};
  const added=(item,output_index=0)=>frame({type:'response.output_item.added',output_index,item});
  const done=(item,output_index=0)=>frame({type:'response.output_item.done',output_index,item});
  const finish=output=>frame({type:'response.completed',response:{status:'completed',output}});
  const fn={type:'function_call',call_id:'fn-ok-2',id:'fc-ok',namespace:'local',name:'inspect',arguments:'{"x":1,"y":2}'};
  const start=added({...action,input:''}),begin=added({...fn,arguments:''});
  const input=(value,fields={})=>frame({type:'response.custom_tool_call_input.done',output_index:0,
    item_id:action.id,input:value,...fields});
  const delta=(value,fields={})=>frame({type:'response.custom_tool_call_input.delta',output_index:0,
    item_id:action.id,delta:value,...fields});
  const args=(value,fields={})=>frame({type:'response.function_call_arguments.done',output_index:0,
    item_id:fn.id,name:fn.name,arguments:value,...fields});
  const piece=value=>frame({type:'response.function_call_arguments.delta',output_index:0,item_id:fn.id,delta:value});
  const seal=input(action.input),end=done(action)+finish([action]),fnEnd=done(fn)+finish([fn]);
  // 故意把冲突藏进已授权的同名工具。未完成时，哪怕一个候选参数片段也不能出现在 CLI 端。
  const invalid=[
    start+input('值甲')+end,added({...action,input:'值甲'})+end,start+delta('值甲')+end,
    start+delta('值甲')+finish([action]),start+start+end,start+input('')+end,
    start+delta('值甲')+seal+end,input(action.input)+end,start+seal+seal+end,
    start+seal+delta('')+end,start+done(action)+seal+finish([action]),
    start+input(action.input,{item_id:'other'})+end,start+delta(action.input,{output_index:1})+end,
    start+input(action.input,{call_id:'other'})+end,start+input(action.input,{name:'other'})+end,
    start+args(fn.arguments,{item_id:action.id})+end,start+done(action,1)+finish([action]),
    start+done({type:'message',id:'other',content:[]})+finish([action]),
    done(action)+finish([fn,action]),finish([action,{...fn,id:action.id}]),
    begin+piece('{"x":2}')+fnEnd,begin+args('{}')+fnEnd,added({...fn,arguments:'{}'})+fnEnd,
    begin+args(fn.arguments,{namespace:'other'})+fnEnd,begin+args(fn.arguments)+piece(' ')+fnEnd,
    begin+args(fn.arguments)+args(fn.arguments)+fnEnd,done(fn)+piece(fn.arguments)+finish([fn]),
    start+seal+done(action)+added({...fn,arguments:''},1)+args('{}',{output_index:1})+finish([action,fn])
  ];
  // 允许仅终帧、仅输出项结束帧、多个位置并行、JSON 键序变化和合法的空自定义输入。
  const empty={...action,input:''};
  const valid=[
    end,finish([action]),start+delta('synt')+delta('hetic')+seal+end,
    added(empty)+input('')+done(empty)+finish([empty]),
    begin+piece('{"x":1,')+piece('"y":2}')+args('{"y":2, "x":1}')+fnEnd,
    start+added({...fn,arguments:''},1)+delta(action.input)+args(fn.arguments,{output_index:1})+
      seal+done(fn,1)+done(action)+finish([action,fn])
  ];
  const wrong={...action,call_id:'fn-forbidden'};
  for(const [provider,reply,cause,expected] of [
    ...(codex?[
      ['plan','200\n'+done(wrong)+failed,'stream',''],
      ['plan','200\n'+done(wrong)+finish([action]),'stream',''],
      ['plan','200\n'+done(wrong)+done(wrong)+finish([wrong]),'stream',''],
      ['plan','200\n'+finish([{...wrong,name:'not_granted'}]),'stream',''],
      ['plan','200\n'+finish([{...wrong,status:'incomplete'}]),'stream',''],
      ['plan','200\n'+frame({type:'response.output_item.added',output_index:0,item:wrong})+failed,'stream',''],
      ['plan',partial+added({...action,input:''},1)+input('值甲',{output_index:1})+
        finish([{type:'message',content:[]},action]),'stream','部分文字'],
      ...invalid.map(events=>['plan','200\n'+events,'stream','']),
      ...valid.map(events=>['plan','200\n'+events,'ok','正确保留'])
    ]:[]),
    ['deepseek-login',null,'channel',''],['deepseek-login','403\n','localChannel',''],
    ['deepseek-login','403R\n',403,''],['deepseek-login','503\n',503,''],
    ['deepseek-login','422L\n','localFormat',''],['deepseek-login','422\n',422,''],
    ['deepseek-login','422C\n','outputCap',''],['deepseek-login','409C\n','modelSettings',''],
    ['plan',partial,'stream','部分文字'],['plan',partial+failed,'stream','部分文字'],
    ['plan',partial+cut,'max_tokens','部分文字'],['plan',refusal,'refusal',codex?'':'模型拒绝']
  ]){
    wire=reply; calls=0;
    let grants=0,text='';
    send({type:'prompt',text:'测试'});
    for(;;){
      const event=await read();
      if(event.type==='channel'){
        assert.equal(++grants,1);
        const ticket=randomUUID();
        if(wire)tickets.add(ticket);
        send({type:'access',request:event.request,route:wire?{provider,address,ticket,statusOrigin:true}:null});
      }else if(event.type==='modelStarted')assert.ok(codex);
      else if(event.type==='text')text+=event.text;
      else {
        const error=typeof cause==='number'?{reason:'modelRequest',status:cause}:
          cause==='channel'?{reason:'channel'}:{reason:'modelIncomplete',cause};
        assert.deepEqual(event,cause==='ok'?{type:'done'}:{type:'error',...error});
        assert.equal(fs.existsSync(join(work,'leaked')),false);
        assert.deepEqual([text,grants,calls,tickets.size],[expected,1,wire?1:0,0]);
        if(cause==='ok'){
          assert.equal(fs.readFileSync(join(work,'received'),'utf8'),reply.slice(4));
          fs.unlinkSync(join(work,'received'));
          break;
        }
        assert.equal(fs.existsSync(join(work,'received')),false);
        assert.equal(fs.readFileSync(join(work,'blocked'),'utf8'),'ok');
        fs.unlinkSync(join(work,'blocked'));
        break;
      }
    }
  }
});

test('Claude 经 API Key 导航后流内失败，禁止在本轮再次提交模型或执行导航',{timeout:20000},async t=>{
  let provider,requests;
  const server=createServer(async(req,res)=>{
    const raw=[];for await(const part of req)raw.push(part);
    const body=JSON.parse(Buffer.concat(raw));
    const chat=provider==='deepseek';
    assert.equal(req.url,chat?'/v1/chat/completions':'/v1/messages');
    assert.equal(body.model,'deepseek-fixture');
    assert.ok(++requests<=2,'已失败的调用不允许再次计费');
    const packet=value=>'data: '+JSON.stringify(value)+'\n\n';
    if(requests===1){
      const tool={type:'tool_use',name:'mcp__douya__browser_action',id:'nav',
        input:{action:'navigate',url:'http://127.0.0.1/fixture'}};
      if(!chat)return res.writeHead(200,{'content-type':'application/json'}).end(
        JSON.stringify({type:'message',role:'assistant',content:[tool],stop_reason:'tool_use'}));
      return res.writeHead(200,{'content-type':'text/event-stream'}).end(
        packet({choices:[{delta:{tool_calls:[{index:0,id:tool.id,type:'function',
          function:{name:tool.name,arguments:JSON.stringify(tool.input)}}]},finish_reason:'tool_calls'}]}));
    }
    assert.equal(chat?body.messages.at(-1).tool_call_id:body.messages.at(-1).content[0].tool_use_id,'nav');
    const text='部分答复';
    const frames=chat?[{choices:[{delta:{content:text}}]}]:[
      {type:'message_start',message:{role:'assistant',content:[]}},
      {type:'content_block_start',index:0,content_block:{type:'text',text:''}},
      {type:'content_block_delta',index:0,delta:{type:'text_delta',text}},
      {type:'content_block_stop',index:0}
    ];
    frames.push({type:'error',error:{type:'permission_error',message:'private-403'}});
    res.writeHead(200,{'content-type':'text/event-stream'}).end(frames.map(packet).join(''));
  });
  server.listen(0,'127.0.0.1');
  t.after(()=>{server.closeAllConnections();server.close();});
  await once(server,'listening');
  const baseUrl='http://127.0.0.1:'+server.address().port+'/v1';
  const script='('+browserClaude.toString()+')().catch(()=>process.exit(2))';
  for(provider of ['deepseek','anthropic','magpie']){
    const {send,read,work}=harness(t,'CLAUDE','claude',script,'work',localDeviceBridge());
    send({type:'init',managed:true,waitForModelStart:true,model:'deepseek-fixture',profileRevision:'fixture-version'});
    assert.equal((await read()).type,'ready');
    requests=0;
    let grants=0,visits=0,starts=0,text='';
    send({type:'prompt',text:'打开测试页',deviceTools:['browser_action']});
    for(;;){
      const event=await read();
      if(event.type==='channel'){
        assert.ok(++grants<=2);
        send({type:'access',request:event.request,route:{provider,baseUrl,apiKey:'synthetic-credential'}});
      } else if(event.type==='modelStarted')assert.equal(++starts,1);
      else if(event.type==='device'){
        assert.equal(++visits,1);
        assert.equal(event.method,'navigate');
        const chunk=Buffer.from(JSON.stringify({ok:true,result:{accepted:true}})).toString('base64');
        send({type:'deviceResult',request:event.request,chunk,last:true});
      } else if(event.type==='text')text+=event.text;
      else if(event.type!=='tool'){
        assert.deepEqual(event,{type:'error',reason:'modelIncomplete',cause:'permission_error'},provider);
        assert.deepEqual([requests,grants,visits,starts,text],[2,2,1,1,'部分答复']);
        assert.equal(fs.readFileSync(join(work,'blocked'),'utf8'),'partial');
        break;
      }
    }
  }
});

test('Gemini 即使已信任，也只阻断可能改变账号或渠道的项目配置，不动工作区与历史',async t=>{
  const h=harness(t,'GEMINI','gemini',[
    "const fs=require('node:fs'),p=require('node:path'),env=process.env;",
    "const base=p.join(env.GEMINI_CLI_HOME,'.gemini');",
    "const cfg=JSON.parse(fs.readFileSync(p.join(base,'settings.json')));",
    "if(cfg.security.auth.enforcedType!=='gemini-api-key'||cfg.security.auth.useExternal!==false||!cfg.advanced.ignoreLocalEnv)process.exit(4);",
    "for(const part of ['tmp','history']){const link=p.join(base,part);if(p.isAbsolute(fs.readlinkSync(link))||fs.realpathSync(link)!==p.join(env.HOME,'.gemini',part))process.exit(5);}",
    "const previous=p.join(base,'history','fixture');",
    "const next=fs.existsSync(previous);if(next&&!process.argv.includes('--resume'))process.exit(6);",
    "fs.writeFileSync(previous,'ok');",
    "console.log(JSON.stringify({type:'init',session_id:'only-synthetic'}));",
    "console.log(JSON.stringify({type:'message',role:'assistant',content:next?'two':'one'}));"
  ].join('\n'),'workspaces');
  const settings=join(h.work,'.gemini','settings.json');
  fs.mkdirSync(join(h.work,'.gemini'));
  fs.mkdirSync(join(h.home,'.gemini'));
  const trust=join(h.home,'.gemini','trustedFolders.json');
  const rule=JSON.stringify({[h.work]:'TRUST_FOLDER'});
  fs.writeFileSync(trust,rule);
  fs.writeFileSync(join(h.work,'.env'),'GOOGLE_GENAI_USE_VERTEXAI=true');
  h.send({type:'init',baseUrl:'http://127.0.0.1:3425/v1beta',noAuth:true,provider:'google',model:'gemini-2.5-flash'});
  assert.equal((await h.read()).type,'ready');
  const valid='{\n// 注释中的 security.auth 不生效\n"ui":{"theme":"theme://example"}, "security":{"folderTrust":{"enabled":true}}}';
  fs.writeFileSync(settings,valid);
  const reply=async text=>(await h.turn(text)).map(row=>row.text||'').join('');
  assert.equal(await reply('first'),'one');
  for (const auth of [{selectedType:'oauth-personal'}, {enforcedType:'vertex-ai'}, {useExternal:true},
    {selectedType:'${GEMINI_CLI_AUTH_OVERRIDE}'}, {baseUrl:'https://example.invalid'}]) {
    fs.writeFileSync(settings,JSON.stringify({security:{auth}}));
    assert.deepEqual(await h.turn('do not send'),[{type:'error',reason:'workspaceAuth'}]);
  }
  fs.writeFileSync(settings,valid);
  fs.writeFileSync(join(h.work,'.gemini','.env'),'GOOGLE_GENAI_USE_GCA=true\n');
  assert.deepEqual(await h.turn('do not send'),[{type:'error',reason:'workspaceAuth'}]);
  fs.writeFileSync(join(h.work,'.gemini','.env'),'LOCAL_THEME=light\n');
  assert.equal(await reply('second'),'two');
  assert.equal(fs.readFileSync(settings,'utf8'),valid);
  assert.equal(fs.readFileSync(trust,'utf8'),rule);
  assert.ok(!fs.readdirSync(h.home,{recursive:true}).some(n=>/gemini-turn-|douya-tools-/.test(n)));
});

for (const program of ['CLAUDE','GEMINI']) {
  test(program+' 独立桥显式直连仅让桥注入指定 Key，CLI 只拿到短期回环票据',async t=>{
    const claude=program==='CLAUDE';
    const route=claude?'/v1/messages?beta=true':'/v1beta/models/demo:streamGenerateContent?alt=sse';
    const key=claude?'x-api-key':'x-goog-api-key';
    let calls=0;
    const upstream=createServer((req,res)=>{
      req.resume();
      assert.ok(req.url==='/proxy'+route && req.headers[key]==='synthetic-secret' && !req.headers.authorization);
      calls++;
      res.writeHead(200,{'content-type':'text/event-stream'}).end('data: ok\n\n');
    });
    upstream.listen(0,'127.0.0.1');
    await once(upstream,'listening');
    t.after(()=>upstream.close());
    const h=harness(t,program,program.toLowerCase(),[
      "const e=process.env,url=e.GOOGLE_GEMINI_BASE_URL||e.ANTHROPIC_BASE_URL,key=e.GEMINI_API_KEY||e.ANTHROPIC_API_KEY;",
      "if(!url.startsWith('http://127.0.0.1:')||JSON.stringify(e).includes('synthetic-secret'))process.exit(7);",
      "(async()=>{const ask=k=>fetch(url+"+JSON.stringify(route)+",{method:'POST',headers:{'"+key+"':k},body:'{}'});",
      "if((await ask('wrong')).ok||!(await (await ask(key)).text()).includes('data: ok'))process.exit(8);",
      "console.log(JSON.stringify("+(claude?"{type:'result',subtype:'success',result:'ok'}":"{type:'message',role:'assistant',content:'ok'}")+"));})();"
    ].join('\n'),'workspaces',asset('bridge'));
    h.send({type:'init',baseUrl:'http://127.0.0.1:'+upstream.address().port+'/proxy'+(claude?'/v1':'/v1beta'),
      apiKey:'synthetic-secret',provider:claude?'anthropic':'google',model:'demo'});
    assert.equal((await h.read()).type,'ready');
    assert.equal((await h.turn('request')).at(-1).type,'done');
    assert.equal(calls,1);
  });
}

test('本机 Codex 命令按回合去重，工具声明与正文互不冒充，不暴露输入和输出',async t=>{
  const command=(id,status,exit_code)=>({
    type:status==='in_progress'?'item.started':'item.completed',
    item:{id,type:'command_execution',status,exit_code,
      command:'synthetic-private',aggregated_output:'bwrap: synthetic-secret'}
  });
  const start=command('item_0','in_progress',null),done=command('item_0','completed',0);
  const reply={type:'item.completed',item:{id:'item_9',type:'agent_message',text:'回答保持原样'}};
  const packets=[start,{type:'turn.started'},start,start,done,done,start,
    command('item_1','failed',7),command('item_2','declined',null),
    command('item_3','failed',null),command('item_4','completed',undefined),
    command('item_5','completed','0'),command('item_6','completed',23),
    {type:'item.completed',item:{id:'item_7',type:'mcp_tool_call',status:'completed'}},
    {type:'item.completed',item:{id:'item_8',type:'command_execution',status:'completed',exit_code:0}},
    reply,{type:'turn.completed'},command('item_10','failed',1)];
  const script='require("node:fs").readFileSync(0);for(const p of '+JSON.stringify(packets)+') console.log(JSON.stringify(p));';
  for(const enabled of [true,false]){
    const h=harness(t,'CODEX','codex',script);
    h.send({type:'init',codexCommandEvents:enabled});
    assert.equal((await h.read()).type,'ready');
    for (const prompt of ['一','二']) {
      const frames=await h.turn(prompt);
      const events=frames.filter(f=>f.type==='codexCommand');
      const expected=['running','completed','nonzero','declined','failed','unconfirmed','nonzero'];
      assert.deepEqual(events,enabled?expected.map((status,i)=>({type:'codexCommand',slot:Math.max(0,i-1),status})):[]);
      assert.deepEqual(frames.filter(f=>f.type!=='codexCommand'),[{type:'text',text:'回答保持原样'},{type:'done'}]);
    }
  }
});

test('本机 Codex 命令在停止和进程异常关闭时不伪造成功',async t=>{
  const script=[
    'require("node:fs").readFileSync(0);',
    'console.log(JSON.stringify({type:"turn.started"}));',
    'console.log(JSON.stringify({type:"item.started",item:{id:"item_1",type:"command_execution",command:"synthetic-private",status:"in_progress"}}));'
  ].join('\n');
  for(const cancel of [false,true]){
    const h=harness(t,'CODEX','codex',script+(cancel?'setInterval(()=>{},1000);':'process.exitCode=1;'));
    h.send({type:'init',codexCommandEvents:true});
    assert.equal((await h.read()).type,'ready');
    h.send({type:'prompt',text:'合成输入'});
    assert.deepEqual(await h.read(),{type:'codexCommand',slot:0,status:'running'});
    if(cancel)h.send({type:'cancel'});
    assert.deepEqual(await h.read(),{type:'codexCommand',slot:0,status:'interrupted'});
    const last=await h.read();
    if (cancel)assert.equal(last.reason,'cancelled');
    else assert.equal(last.type,'error');
  }
});
