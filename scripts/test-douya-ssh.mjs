#!/usr/bin/env node
// 全部使用合成的网卡、登录名和交互输入，不读取开发机账号、连接信息或密钥。
import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {connectionLink, terminalCode, run} from './douya-ssh.mjs';

const addr=(address,extra={})=>({address,family:'IPv4',internal:false,...extra});
const fixture=(extra={})=>({
  readInterfaces:()=>({en0:[addr('192.168.25.8')]}),
  readUser:()=>'guest',
  choose:()=>assert.fail('不应询问网卡'),
  ...extra
});
const direct='ssh://guest@192.168.25.8:22';

test('Mac 和 Linux 当前短用户名、Windows 本地账户及指定端口',async()=>{
  for (const [name,user,ip,port] of [
    ['en0','guest','192.168.25.8','22'],
    ['wlp3s0','alex-dev','172.16.1.4','2222'],
    ['eth0','user.name','172.31.0.2','1'],
    ['Wi-Fi','_Alex','10.0.0.12','65535']
  ]) {
    const link=await connectionLink(['--port',port],fixture({
      readInterfaces:()=>({[name]:[addr(ip,{family:4}),addr(ip)]}),readUser:()=>user
    }));
    assert.equal(link,'ssh://'+user+'@'+ip+':'+port);
  }
  assert.equal(await connectionLink([],fixture()),direct);
});

test('默认跳过虚拟网卡、回环、外网和链路本地，仅选择可用的局域网地址',async()=>{
  const interfaces={
    lo:[addr('127.0.0.1')],tun0:[addr('10.1.1.1')],utun3:[addr('10.1.1.2')],
    docker0:[addr('172.17.0.1')],br0:[addr('10.3.1.1')],vEthernet:[addr('172.20.0.1')],
    wlan0:[addr('192.168.25.8'),addr('169.254.12.5'),addr('10.0.0.1',{internal:true}),
      addr('203.0.113.7'),addr('172.15.0.10'),addr('172.32.0.10'),addr('10.0.0.0'),addr('10.0.0.255'),
      addr('10.0.0.256'),addr('10.0.1.01'),addr('::1',{family:'IPv6'})]
  };
  assert.equal(await connectionLink([],fixture({readInterfaces:()=>interfaces})),direct);
  await assert.rejects(connectionLink([],fixture({readInterfaces:()=>({})})));
  await assert.rejects(connectionLink([],fixture({readInterfaces:()=>({docker0:interfaces.docker0})})));
  await assert.rejects(connectionLink(['--host','192.168.1.20'],fixture()));
});

test('多个地址必须明确选择，只接收本机已有的有效地址',async()=>{
  const readInterfaces=()=>({en0:[addr('192.168.25.8')],en1:[addr('10.1.2.3')]});
  let count=0;
  assert.equal(await connectionLink([],fixture({readInterfaces,choose:async choices=>{
    count++;
    assert.deepEqual(choices,['192.168.25.8','10.1.2.3']);
    return 2;
  }})),'ssh://guest@10.1.2.3:22');
  assert.equal(count,1);
  assert.equal(await connectionLink(['--host','192.168.25.8'],fixture({readInterfaces})),direct);
  for (const choice of [0,-1,3,1.5,undefined]) {
    await assert.rejects(connectionLink([],fixture({readInterfaces,choose:async()=>choice})));
  }
});

test('覆盖用户时不读默认账号，拒绝夹带密码、路径、命令、端口歧义或控制字符',async()=>{
  const noUser=()=>assert.fail('不应读取默认账号');
  assert.equal(await connectionLink(['--user','guest'],fixture({readUser:noUser})),direct);
  const bad='synthetic-value';
  for (const args of [
    ['--user'],['--user','-o'],['--user','u:'+bad],['--user','fixture@address.invalid'],
    ['--user','user name'],['--user','a'.repeat(65)],['--user','x\n'],['--user','u#x'],
    ['--host','192.168.25.8#'+bad],['--host','192.168.25.8;command'],['--host','computer.local'],
    ['--port','0'],['--port','65536'],['--port','022'],['--port','22','--port','23'],
    ['--password',bad],['--token',bad],['--key',bad],['--help',bad]
  ]) await assert.rejects(connectionLink(args,fixture()),e=>!e.message.includes(bad));
  await assert.rejects(connectionLink([],fixture({readUser:()=>bad+'@domain'})),e=>!e.message.includes(bad));
});

test('帮助不采集账号或网卡，异常和取消不显示原始输入',async()=>{
  const untouched=()=>assert.fail('帮助不应访问设备');
  const out=[];
  const opts=fixture({readInterfaces:untouched,readUser:untouched,write:text=>out.push(text)});
  assert.equal(await run(['--help'],opts),0);
  assert.match(out[0],/node douya-ssh\.mjs/);
  const leak=()=>{throw Error('synthetic-sensitive');};
  for (const source of [{readUser:leak},{readInterfaces:leak}]) {
    out.length=0;
    assert.notEqual(await run([],fixture({...source,write:text=>out.push(text)})),0);
    assert.doesNotMatch(out.join(''),/synthetic-sensitive|ssh:\/\//);
  }
});

test('窄终端不给出折行的坏二维码，Windows 明确提示账号密码',async()=>{
  const out=[];
  const options=fixture({platform:'win32',columns:12,write:text=>out.push(text)});
  assert.equal(await run([],options),0);
  const text=out.join('');
  assert.ok(text.includes(direct));
  assert.match(text,/PIN/);
  assert.doesNotMatch(text,/[█▀▄]/);
  assert.match(text,/加宽/);
});

test('渲染的二维码与已用 ZXing 解码核验的合成样例一致',async()=>{
  const out=[];
  assert.equal(await run([],fixture({platform:'darwin',columns:80,write:text=>out.push(text)})),0);
  assert.ok(out.join('').includes(direct));
  const rows=terminalCode(direct);
  for (const row of rows) assert.ok(out.join('').includes(row));
  const grid=rows.join('\n');
  assert.match(grid,/^[ ▀▄█\n]+$/u);
  assert.equal(createHash('sha256').update(grid).digest('hex'),'ea3801874bd3e4f50383c885fd0917ab02d1923a26c0ca9d201b7a5d7fa507b5');
});
