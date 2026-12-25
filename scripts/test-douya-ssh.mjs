#!/usr/bin/env node
// 全部使用合成的网卡、登录名和交互输入，不读取开发机账号、连接信息或密钥。
import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash, generateKeyPairSync} from 'node:crypto';
import {lstat, mkdir, mkdtemp, open, rm, symlink, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {spawnSync} from 'node:child_process';
import {hostPublicFingerprints} from './douya-ssh.mjs';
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

// 只在临时目录生成测试公钥。私钥不落盘，外部工具仅接收公钥文本。
function syntheticKey() {
  const {publicKey}=generateKeyPairSync('ed25519');
  const raw=Buffer.from(publicKey.export({format:'jwk'}).x,'base64url');
  const blob=Buffer.concat([Buffer.from([0,0,0,11]),Buffer.from('ssh-ed25519'),Buffer.from([0,0,0,32]),raw]);
  const line='ssh-ed25519 '+blob.toString('base64')+' 不公开测试注释\n';
  const digest='SHA256:'+createHash('sha256').update(blob).digest('base64url').replaceAll('-','+').replaceAll('_','/');
  const check=spawnSync('ssh-keygen',['-l','-E','sha256','-f','-'],{input:line,encoding:'utf8'});
  if (!check.error || check.error.code!=='ENOENT') {
    assert.equal(check.status,0);
    assert.equal(check.stdout.split(/\s+/)[1],digest);
  }
  return {line,digest};
}
test('默认端口的交互式终端附带指纹，不改变地址卡、不回显公钥或系统目录',async()=>{
  const {line,digest}=syntheticKey();
  const accessed=[];
  const system=fixture({platform:'linux',columns:88,interactive:true,write:()=>{},
    files:{
      lstat:async path=>{accessed.push(path);return {isFile:()=>true,size:Buffer.byteLength(line),ino:1,dev:2};},
      open:async path=>{
        assert.equal(path,'/etc/ssh/ssh_host_ed25519_key.pub');
        return {stat:async()=>({isFile:()=>true,size:Buffer.byteLength(line),ino:1,dev:2}),
          read:async buf=>({bytesRead:Buffer.from(line).copy(buf)}),close:async()=>{}};
      }
    }});
  const out=[];
  assert.equal(await run([],{...system,write:s=>out.push(s)}),0);
  const text=out.join('');
  assert.ok(text.includes(direct+'\n'));
  assert.ok(text.includes('ED25519  '+digest));
  assert.doesNotMatch(text,/不公开测试注释|ssh-ed25519|\/etc\/ssh/);
  assert.deepEqual(accessed.map(x=>x.split('/').at(-1)).sort(),
    ['ssh_host_ecdsa_key.pub','ssh_host_ed25519_key.pub','ssh_host_rsa_key.pub']);
  for (const [args,interactive] of [[['--help'],true],[['--address-only'],true],[['--port','2222'],true],[[],false]]) {
    accessed.length=0;
    assert.equal(await run(args,{...system,interactive}),0);
    assert.deepEqual(accessed,[]);
  }
});
test('只接受系统公开主机文件，忽略软链接、超限文件、类型错位、多行和不完整公钥',async t=>{
  const {line,digest}=syntheticKey();
  const sandbox=await mkdtemp(join(tmpdir(),'douya-fingerprint-'));
  t.after(()=>rm(sandbox,{recursive:true,force:true}));
  await mkdir(join(sandbox,'keys'));
  const pathOf=path=>join(sandbox,'keys',path.split('/').at(-1));
  const files={lstat:path=>lstat(pathOf(path)),open:(path,flags)=>open(pathOf(path),flags)};
  const read=()=>hostPublicFingerprints('linux',files);
  const target=pathOf('ssh_host_ed25519_key.pub');
  await writeFile(pathOf('ssh_host_rsa_key.pub'),line);
  await symlink(pathOf('ssh_host_rsa_key.pub'),target);
  assert.deepEqual(await read(),[]);
  await rm(target);
  for (const bad of [line+line,line.replace('ssh-ed25519','ssh-rsa'),line+'x'.repeat(8200),
    line.split(' ')[0]+' '+line.split(' ')[1].slice(0,-4),'synthetic-private-data']) {
    await writeFile(target,bad);
    assert.deepEqual(await read(),[]);
  }
  await writeFile(target,line);
  assert.deepEqual(await read(),['ED25519  '+digest]);
});
test('Windows 只请求本地标准公开路径，异常时可继续核对，绝不尝试共享路径',async()=>{
  const paths=[];
  const files={lstat:async path=>{paths.push(path);throw Error('不可公开内容');}};
  assert.deepEqual(await hostPublicFingerprints('win32',files,'C:\\ProgramData'),[]);
  assert.equal(paths.length,3);
  assert.ok(paths.every(path=>/^C:\\ProgramData\\ssh\\ssh_host_(ecdsa|ed25519|rsa)_key\.pub$/.test(path)));
  for (const path of ['\\\\server\\ProgramData','D:\\other','C:\\ProgramData\\..\\other','']) {
    paths.length=0;
    assert.deepEqual(await hostPublicFingerprints('win32',files,path),[]);
    assert.deepEqual(paths,[]);
  }
});

// 只把临时生成的公钥送到 OpenSSH，覆盖常见的 RSA 和三种曲线。
function syntheticEcOrRsa(curve) {
  const {publicKey}=curve ? generateKeyPairSync('ec',{namedCurve:curve}) :
    generateKeyPairSync('rsa',{modulusLength:2048});
  const jwk=publicKey.export({format:'jwk'});
  const binary=x=>Buffer.from(x,'base64url');
  const integer=x=>{
    const value=binary(x);
    return value[0]&128 ? Buffer.concat([Buffer.from([0]),value]) : value;
  };
  const name=curve ? 'nistp'+jwk.crv.slice(2) : '';
  const algorithm=curve ? 'ecdsa-sha2-'+name : 'ssh-rsa';
  const fields=curve ? [Buffer.from(name),Buffer.concat([Buffer.from([4]),binary(jwk.x),binary(jwk.y)])] :
    [integer(jwk.e),integer(jwk.n)];
  const payload=Buffer.concat([Buffer.from(algorithm),...fields].flatMap(field=>{
    const len=Buffer.alloc(4);
    len.writeUInt32BE(field.length);
    return [len,field];
  }));
  return algorithm+' '+payload.toString('base64')+' fixture\r\n';
}
for (const curve of ['prime256v1','secp384r1','secp521r1',null]) {
  test('标准公钥文件与 OpenSSH 显示一致 '+(curve||'RSA'),async t=>{
    const kind=curve?'ecdsa':'rsa';
    const line=syntheticEcOrRsa(curve);
    const check=spawnSync('ssh-keygen',['-l','-E','sha256','-f','-'],{input:line,encoding:'utf8'});
    if (check.error?.code==='ENOENT') return t.skip('未安装 OpenSSH');
    assert.equal(check.status,0);
    const expected=check.stdout.split(/\s+/)[1];
    const sandbox=await mkdtemp(join(tmpdir(),'douya-host-pub-'));
    t.after(()=>rm(sandbox,{recursive:true,force:true}));
    const local=path=>join(sandbox,path.split('/').at(-1));
    await writeFile(join(sandbox,'ssh_host_'+kind+'_key.pub'),line);
    const result=await hostPublicFingerprints('darwin',{
      lstat:path=>lstat(local(path)),open:(path,flags)=>open(local(path),flags)
    });
    assert.deepEqual(result,[kind.toUpperCase()+'  '+expected]);
  });
}
