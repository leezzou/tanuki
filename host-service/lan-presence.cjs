// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// 仅向用户选定的局域网单向发送短期 DNS-SD 公告。不浏览邻居，不加入组播组，也不应答查询。
const {networkInterfaces} = require('node:os');
const {isIPv4} = require('node:net');
const {createSocket} = require('node:dgram');
const {randomBytes,randomInt} = require('node:crypto');

const group='224.0.0.251', mdnsPort=5353, lifetime=60000;
const timer={now:()=>performance.now(),wall:Date.now,set:setTimeout,clear:clearTimeout};
const failure='未能发送附近公告。可按 n 查看地址，或按 p 让手机扫码。';
const lost='附近找回需要有线或 Wi-Fi 的局域网 IPv4 地址。按 n 查看地址。';
const unpaired='当前项目和权限没有有效配对。首次连接请按 p 扫码。';

// 与首次启动的地址建议共用保守的有线和无线接口范围。名称只用于本机比对，不进入报文。
function lanInterface(name) {
  return /^(?:en\d+|eth\d+|(?:en|wl)[posx][0-9a-f][a-z0-9]*|wlan\d+|(?:Wi-?Fi|Ethernet|以太网|无线局域网|WLAN)(?: \d+)?)$/i.test(name);
}

function selectedLink(address,interfaces) {
  if (!isIPv4(address)) return;
  const [a,b]=address.split('.').map(Number);
  const minimum=a===10 ? 8 : a===172 && b>=16 && b<=31 ? 12 : a===192 && b===168 ? 16 : 0;
  if (!minimum) return;
  let link;
  for (const [name,rows] of Object.entries(interfaces())) for (const row of rows || []) {
    if (row.address!==address) continue;
    if (link || !lanInterface(name) || row.internal!==false ||
        !['IPv4',4].includes(row.family) || !isIPv4(row.netmask)) return;
    const mask=Buffer.from(row.netmask.split('.').map(Number)).readUInt32BE();
    const prefix=Math.clz32(~mask);
    if (prefix<minimum || prefix>30 || mask!==((0xffffffff << (32-prefix))>>>0)) return;
    if (row.cidr!==undefined && row.cidr!==address+'/'+prefix) return;
    const bits=Buffer.from(address.split('.').map(Number)).readUInt32BE() & ~mask;
    if (bits===0 || bits===~mask) return;
    link=name+'/'+prefix;
  }
  return link;
}

function labels(...values) {
  return Buffer.concat(values.flatMap(value=>[Buffer.of(value.length),Buffer.from(value,'ascii')]));
}

function announcement({code,target,address,port},seconds) {
  const service=labels('_douya-host','_tcp','local','');
  const instance=Buffer.concat([labels('Douya-'+code),service]);
  const host=labels(target,'local','');
  const header=Buffer.alloc(12);
  header.writeUInt16BE(0x8400,2);
  header.writeUInt16BE(1,6);
  header.writeUInt16BE(3,10);
  const srv=Buffer.alloc(6);
  srv.writeUInt16BE(port,4);
  function record(owner,type,data) {
    const rr=Buffer.alloc(10);
    rr.writeUInt16BE(type);
    // 共享的 PTR 不清除同一服务下其他电脑的缓存。
    rr.writeUInt16BE(type===12 ? 1 : 0x8001,2);
    rr.writeUInt32BE(seconds,4);
    rr.writeUInt16BE(data.length,8);
    return Buffer.concat([owner,rr,data]);
  }
  return Buffer.concat([header,
    record(service,12,instance),
    record(instance,33,Buffer.concat([srv,host])),
    record(instance,16,labels('v=1')),
    record(host,1,Buffer.from(address.split('.').map(Number)))]);
}

function createPresence({address,port,paired},{interfaces=networkInterfaces,socket=createSocket,clock=timer}={}) {
  let active,previousCode,closing=Promise.resolve();
  const selected=()=>{
    try { return selectedLink(address,interfaces); } catch { return undefined; }
  };
  const eligible=()=>{
    try { return paired()===true; } catch { return false; }
  };
  function remaining(s) {
    return lifetime-Math.max(clock.now()-s.started,clock.wall()-s.wall,0);
  }
  function transmit(s,seconds,callback) {
    const udp=s.udp;
    const bound=udp.address();
    if (bound.address!==address || bound.port!==mdnsPort || selected()!==s.link) throw Error();
    udp.setMulticastInterface(address);
    udp.setMulticastTTL(255);
    const packet=announcement(s,seconds);
    // send 的完成回调可能晚于用户关闭。交给系统后就需要尝试撤销这个编号。
    if (seconds>0) s.submitted=true;
    udp.send(packet,mdnsPort,group,(err,n)=>callback(!err && n===packet.length));
  }
  function release(s) {
    try { s.udp?.close(); } catch { /* 绑定失败或已被系统回收。 */ }
  }
  function stop(message='',withdraw=true) {
    const s=active;
    if (!s) return closing;
    active=undefined;
    for (const id of [s.watch,s.retry,s.timeout]) clock.clear(id);
    // 地址丢失、异常、休眠太久时不再向可能变化的网络发送，旧公告按剩余 TTL 自行失效。
    closing=new Promise(resolve=>{
      let closed=false,abort;
      const done=()=>{
        if (closed) return;
        closed=true;
        clock.clear(abort);
        release(s);
        resolve();
      };
      if (!withdraw || !s.submitted || remaining(s)<-1000) return done();
      abort=clock.set(done,250);
      try { transmit(s,0,done); } catch { done(); }
    });
    if (message) s.print('\n'+message);
    return closing;
  }
  function recheck() {
    const s=active;
    if (!s) return false;
    if (remaining(s)<=0) stop('60 秒已到，附近找回已关闭。');
    else if (selected()!==s.link) stop('网络已变化，附近找回已关闭。',false);
    else if (!eligible()) stop('配对已失效，附近找回已关闭。');
    else return true;
    return false;
  }
  function watch(s) {
    if (active===s && recheck()) s.watch=clock.set(()=>watch(s),Math.min(1000,remaining(s)));
  }
  function fail(s) {
    if (active===s) stop(failure,false);
  }
  function publish(s,delay=1000) {
    if (active!==s || !recheck()) return;
    clock.clear(s.timeout);
    s.timeout=clock.set(()=>fail(s),2000);
    try {
      transmit(s,Math.max(1,Math.floor(remaining(s)/1000)),ok=>{
        if (active!==s) return;
        if (!ok) return fail(s);
        clock.clear(s.timeout);
        if (!recheck()) return;
        if (delay===1000) s.print('\n附近找回编号 '+s.code+'。请在手机核对，按 l 提前关闭。');
        // RFC 6762 §8.3 的无请求公告按指数退避。窗口内最多六次，不做周期心跳。
        if (delay<remaining(s)) s.retry=clock.set(()=>publish(s,delay*2),delay);
      });
    } catch { fail(s); }
  }
  async function toggle({ask,print,stopped},confirm) {
    if (active) return stop('附近找回已关闭。如需重试，先在手机开始查找，再次输入 l，按 y 获取新编号。');
    await closing;
    if (stopped() || active) return;
    if (!eligible()) return print(unpaired);
    const link=selected();
    if (!link || !Number.isInteger(port) || port<1 || port>65535) return print(lost);
    print('将向同一网络公开临时编号、地址和端口 '+address+':'+port+'，60 秒后关闭。');
    if (!confirm(await ask('请先在手机打开附近找回。确认开启？[y/N] ')) || stopped() || active) return;
    if (!eligible()) return print(unpaired);
    if (selected()!==link) return print(lost);
    const s=active={address,port,link,print,started:clock.now(),wall:clock.wall()};
    try {
      const number=randomInt(1000000);
      s.code=String(number===previousCode?(number+1)%1000000:number).padStart(6,'0');
      previousCode=Number(s.code);
      s.target='dy-'+randomBytes(10).toString('hex');
      const udp=s.udp=socket({type:'udp4',reuseAddr:true});
      udp.on('error',()=>fail(s));
      udp.once('close',()=>fail(s));
      s.timeout=clock.set(()=>fail(s),2000);
      watch(s);
      if (active!==s) return;
      // 同时固定源端口、源地址和出接口。任何一步失败都不能换网卡或退回通配监听。
      udp.bind({address,port:mdnsPort,exclusive:true},()=>{
        if (active!==s) return release(s);
        publish(s);
      });
    } catch { fail(s); }
  }
  return {toggle,recheck,stop,get active(){return !!active;}};
}
module.exports={createPresence,lanInterface,selectedLink};
