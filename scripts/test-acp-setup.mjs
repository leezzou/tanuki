#!/usr/bin/env node
// 不访问网络或真实用户配置。伪 npm 按锁生成包目录，并验证调用参数、入口校验与切换失败时的行为。
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import {join, relative} from 'node:path';
import {tmpdir} from 'node:os';
import {spawnSync} from 'node:child_process';
const source = fs.readFileSync(new URL('../app/src/main/assets/acp/setup.cjs', import.meta.url), 'utf8');

const programs = {
  CODEX: ['codex-acp', '@zed-industries/codex-acp', '0.16.0'],
  CLAUDE: ['claude-agent-acp', '@zed-industries/claude-agent-acp', '0.23.1'],
  GEMINI: ['gemini', '@google/gemini-cli', '0.74.1'],
  OPENCODE: ['opencode', 'opencode-ai', '1.19.6']
};

function fixture(t) {
  const base = fs.realpathSync(fs.mkdtempSync(join(tmpdir(),'douya-acp-')));
  t.after(() => fs.rmSync(base, {recursive:true,force:true}));
  const home = join(base,'user home');
  const bin = join(base,'bin');
  const work = join(base,'work');
  const agents = join(home,'.local/share/douya-agents');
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
      assert(process.cwd().includes('/douya-agents/'));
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
        for (const file of ['bin/codex-acp','bin/codex-acp.js','dist/index.js','bundle/gemini.js','bin/opencode','cli.js']) {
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
    mock();
    assert.deepEqual(run(['CHECK',key]),['START','MISSING']);
    assert.deepEqual(run(['INSTALL',key]),['START','DOWNLOAD','VERIFY','INSTALLED']);
    const current = join(agents,key,'current');
    assert.equal(fs.readlinkSync(current),version);
    const modules = join(current,'node_modules');
    const target = relative(fs.realpathSync(modules),fs.realpathSync(join(modules,'.bin',cli)));
    if (key==='OPENCODE') assert.match(target,/^opencode-(linux|darwin)-[^/]+\/bin\/opencode$/);
    else assert.ok(target.startsWith(pkg+'/'));
    fs.accessSync(join(modules,'.bin',cli),fs.constants.X_OK);
    mock('fail');
    assert.deepEqual(run(['CHECK',key]),['START','INSTALLED']);
    assert.equal(run(['INSTALL',key]).at(-1),'INSTALLED');
    assert.deepEqual(fs.readdirSync(join(agents,key)).sort(), [version,'current']);
  });
}

test('识别 PATH 命令，不执行也不覆盖自装程序', t => {
  const {run,home,bin,mock} = fixture(t);
  for (const [name,cli] of [['CUSTOM','tanuki-acp'],['CODEX','codex-acp']]) {
    const command = join(bin,cli);
    fs.writeFileSync(command,'#!/bin/sh\nexit 10\n',{mode:0o700});
    assert.deepEqual(run(['CHECK',name]),['START','AVAILABLE']);
    assert.equal(fs.readFileSync(command,'utf8'),'#!/bin/sh\nexit 10\n');
  }
  assert.deepEqual(run(['INSTALL','CUSTOM']),['START','UNSUPPORTED']);
  assert.ok(!fs.existsSync(join(home,'.local')));
  mock();
  assert.equal(run(['INSTALL','CODEX']).at(-1),'INSTALLED');
  assert.equal(fs.readFileSync(join(bin,'codex-acp'),'utf8'),'#!/bin/sh\nexit 10\n');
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
  fs.mkdirSync(join(base,'0.16.0'));
  assert.equal(run(['INSTALL','CODEX']).at(-1),'FAILED');
  assert.deepEqual(fs.readdirSync(join(base,'0.16.0')),[]);
});
