// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const test=require('node:test');
const assert=require('node:assert/strict');
const {EventEmitter}=require('node:events');
const {folderPicker,networkPlan,waitForQr}=require('../first-connect.cjs');

test('只有显式选择才打开系统目录框，目录和授权变量都不进入命令行',async()=>{
  const base={PATH:'/private',HOME:'/synthetic',DOUYA_ANTHROPIC_API_KEY:'private',
    HTTP_PROXY:'private',NODE_OPTIONS:'private',DISPLAY:':7',SystemRoot:'C:\\Windows'};
  for(const [platform,picker,want,output] of [
    ['darwin','','/usr/bin/osascript',"/tmp/研发 O'Neil & (test)/"],
    ['win32','','C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe','D:\\测试 甲&乙 (2)'],
    ['linux','zenity','/usr/bin/zenity','/tmp/alpha $()'],
    ['linux','kdialog','/usr/bin/kdialog','/tmp/new dir']
  ]) {
    let calls=0;
    const signal=new AbortController().signal;
    const choose=folderPicker({platform,env:base,executable:path=>path.endsWith('/'+picker),run:async(file,args,options)=>{
      calls++;
      assert.equal(file,want);
      assert.equal(options.signal,signal);
      assert.equal(options.shell,false);
      assert.equal(options.env.DOUYA_ANTHROPIC_API_KEY,undefined);
      assert.equal(options.env.NODE_OPTIONS,undefined);
      assert(!JSON.stringify(options.env).includes('private'));
      assert(!args.join(' ').includes(output));
      if(platform==='win32')assert.ok(['-NoProfile','-NonInteractive','-STA'].every(v=>args.includes(v)));
      return {stdout:Buffer.from(output+(platform==='win32'?'\r\n':'\n'))};
    }});
    assert.equal(calls,0);
    assert.equal(await choose(signal),output);
    assert.equal(calls,1);
  }
});

test('无图形桌面、有问题的输出、用户取消或停止均不会选中其他目录',async()=>{
  const run=async()=>{throw Error('不得执行系统程序');};
  assert.equal(folderPicker({platform:'linux',env:{},run}),undefined);
  assert.equal(folderPicker({platform:'linux',env:{WAYLAND_DISPLAY:'synthetic'},executable:()=>false,run}),undefined);
  for(const [platform,stdout] of [
    ['darwin','/tmp/a\n/tmp/b\n'],['darwin','./relative\n'],['darwin','/tmp/hidden\u202e\n'],
    ['darwin',Buffer.from([0x2f,0xff,0x0a])],['darwin','/\n'],['win32','D:\\\r\n'],
    ['win32','\\\\server\\share\\test\r\n'],['win32','C:current\r\n']
  ]) {
    const pick=folderPicker({platform,env:{},run:async()=>({stdout:Buffer.from(stdout)})});
    await assert.rejects(pick());
  }
  for(const run of [async()=>({stdout:Buffer.from('\n')}),async()=>{throw Object.assign(Error(),{code:1});}]) {
    const pick=folderPicker({platform:'linux',env:{DISPLAY:':0'},executable:()=>true,run});
    assert.equal(await pick(),null);
  }
  const cancelled=folderPicker({platform:'darwin',env:{},run});
  assert.equal(await cancelled(AbortSignal.abort()),null);
});

test('建议只来自地址唯一的物理局域网；不猜测同级多网卡，不把 VPN、重复地址或无效子网当成建议',()=>{
  const card=address=>[{internal:false,address,family:'IPv4',netmask:'255.255.255.0'}];
  const wifi=card('192.168.2.5'),wire=card('192.168.3.4'),tun=card('10.1.2.8');
  for(const name of ['Wi-Fi','wlan0','无线局域网','wlp2s0','WLAN 2']) {
    const plan=networkPlan({[name]:wifi,eth0:wire,utun9:tun,VPN:card('100.80.3.4')});
    assert.equal(plan.preferred.address,wifi[0].address);
    assert.ok(plan.preferred.label.includes(name));
  }
  const only=networkPlan({en0:wifi,utun9:tun,'VPN\nname':wire});
  assert.equal(only.preferred.address,wifi[0].address);
  assert(!JSON.stringify([...only.choices]).includes('VPN'));
  for(const links of [{en0:wifi,en1:wire},{en0:wifi,utun1:wifi},{wlan0:wifi,wlan1:wire},
    {eth0:card('100.70.8.9')},{wifi:card('192.168.2.255')},{eth0:card('192.168.2.0')},
    {wifi:[{...wifi[0],netmask:'255.0.0.0'}]},{wlan0:[{...wifi[0],internal:true}]},{utun9:tun},{}])
    assert.equal(networkPlan(links).preferred,undefined);
});

test('窗口放大只画一次当前邀请，过期、失联、主动取消或下一操作以后不重放',()=>{
  for(const reason of ['show','cancel','moved','timeout','closed']) {
    const screen=Object.assign(new EventEmitter(),{rows:20,columns:60});
    const signal=new AbortController();
    let draws=0;
    const cancel=waitForQr({screen,expires:Date.now()+(reason==='timeout'?-1:90000),signal:signal.signal,
      fits:()=>screen.rows>=34,live:()=>reason!=='moved',draw:()=>draws++});
    if(reason==='cancel')cancel?.();
    if(reason==='closed')signal.abort();
    screen.emit('resize');
    assert.equal(draws,0);
    screen.rows=50;
    screen.emit('resize');screen.emit('resize');
    assert.equal(draws,reason==='show'?1:0);
    assert.equal(screen.listenerCount('resize'),0);
  }
});
