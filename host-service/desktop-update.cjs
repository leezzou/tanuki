// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
// 只从本机交互菜单进入。没有后台检查、项目配置、身份凭据、自动解压或安装步骤。
const fs=require('node:fs');
const path=require('node:path');
const os=require('node:os');
const https=require('node:https');
const {rootCertificates}=require('node:tls');
const {createHash}=require('node:crypto');
const {inflateRawSync,crc32}=require('node:zlib');

const page='https://github.com/leezzou/tanuki/releases';
const api='https://api.github.com/repos/leezzou/tanuki/releases';
const sums='RELEASE-SHA256SUMS';
const systems={win32:['windows','Windows','start.cmd'],darwin:['macos','macOS','start.command'],linux:['linux','Linux','start.sh']};
const MiB=1024*1024;
const versionPattern=/^(?:0|[1-9]\d{0,7})\.(?:0|[1-9]\d{0,7})\.(?:0|[1-9]\d{0,7})$/;
const validVersion=value=>typeof value==='string' && versionPattern.test(value);
const verify=(ok,code='identity')=>{if(!ok) throw Error(code);};
const hash=data=>createHash('sha256').update(data).digest('hex');
const size=n=>(n/MiB).toFixed(2)+' MiB';
const elapsed=start=>((performance.now()-start)/1000).toFixed(1)+' 秒';
const number=n=>Number.isSafeInteger(n) && n>0;
const json=data=>JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(data));
function stamp(data) {
  verify(data.length>0 && data.length<=512);
  const row=json(data);
  verify(row?.schemaVersion===1 && Object.keys(row).length===3 && validVersion(row.version) &&
    ['workspacecheck','production'].includes(row.channel));
  return row;
}

function current(dir=__dirname,platform=process.platform,arch=process.arch) {
  const system=Object.hasOwn(systems,platform) && ['x64','arm64'].includes(arch) && systems[platform];
  const local=system?{platform,arch,label:system[1]+' '+arch,target:system[0]+'-'+arch,
    launcher:system[2],asset:'douya-host-'+system[0]+'-'+arch+'.zip'}:{label:'暂无适用系统包'};
  try {
    const file=path.join(dir,'release.json');
    const info=fs.lstatSync(file);
    verify(info.isFile() && info.nlink===1 && info.size<=512);
    const fd=fs.openSync(file,fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW||0));
    try {
      const held=fs.fstatSync(fd);
      verify(held.isFile() && held.dev===info.dev && held.ino===info.ino && held.size===info.size);
      const data=Buffer.alloc(513);
      verify(fs.readSync(fd,data)===held.size);
      return {...local,...stamp(data.subarray(0,held.size))};
    } finally { fs.closeSync(fd); }
  } catch { return local; }
}

function label(local) {
  const text=local.version ? local.version+' · '+(local.channel==='production'?'正式渠道':'预发布渠道') : '未标记版本';
  return '豆芽电脑端 '+text+' · '+local.label;
}

function compare(a,b) {
  const left=a.split('.').map(Number),right=b.split('.').map(Number);
  return left[0]-right[0] || left[1]-right[1] || left[2]-right[2];
}

// 只发固定的匿名请求。下载接口可返回 GitHub 自有的临时附件地址，不转发凭据或打印地址参数。
async function receive(url,signal,{limit,asset,write},redirect=false) {
  signal.throwIfAborted();
  const res=await new Promise((resolve,reject)=>{
    const req=https.get(url,{agent:false,ca:rootCertificates,rejectUnauthorized:true,minVersion:'TLSv1.2',signal,
      headers:{'user-agent':'Douya-Host','accept-encoding':'identity',
        accept:asset?'application/octet-stream':'application/vnd.github+json'}},resolve);
    req.setTimeout(20_000,()=>req.destroy(Error('timeout')));
    req.on('error',reject);
  });
  try {
    if (asset && !redirect && res.statusCode===302) {
      const next=new URL(res.headers.location);
      verify(next.protocol==='https:' && !next.username && !next.password && !next.port && !next.hash &&
        ['release-assets.githubusercontent.com','objects.githubusercontent.com'].includes(next.hostname) &&
        /^\/github-production-release-asset(?:-[a-f0-9]+)?\/\d+\/[a-f0-9-]+$/.test(next.pathname));
      return receive(next.href,signal,{limit,asset,write},true);
    }
    verify(![403,429].includes(res.statusCode),'limited');
    verify(res.statusCode===200,'network');
    const declared=res.headers['content-length'];
    verify(!res.headers['content-encoding'] || res.headers['content-encoding']==='identity');
    verify(declared===undefined || (/^\d+$/.test(declared) && +declared<=limit && (!asset || +declared===limit)));
    let bytes=0;
    const parts=[];
    for await (const chunk of res) {
      signal.throwIfAborted();
      bytes+=chunk.length;
      verify(bytes<=limit);
      if (write) await write(chunk,bytes); else parts.push(chunk);
    }
    verify(res.complete!==false && bytes>0 && (!asset || bytes===limit) && (declared===undefined || +declared===bytes));
    if (!write) return Buffer.concat(parts,bytes);
  } finally { res.destroy(); }
}

function asset(release,name,maximum) {
  const matches=release.assets.filter(a=>a?.name===name);
  const row=matches[0];
  verify(matches.length===1,'assets');
  verify(number(row.id) && row.url===api+'/assets/'+row.id && row.state==='uploaded' &&
    row.browser_download_url===page+'/download/'+release.tag_name+'/'+name && number(row.size) &&
    row.size<=maximum && typeof row.digest==='string' && /^sha256:[0-9a-f]{64}$/.test(row.digest));
  return {url:api+'/assets/'+row.id,bytes:row.size,sha:row.digest.slice(7)};
}

// 纯手机补丁可能只在正文链接以前的电脑包。只按公开附件识别电脑版本，不访问正文链接。
// 一旦发现较新的电脑端发布，缺包或校验失败就停止，不能退回到下一个旧版本。
async function latest(local,signal) {
  const seen=new Set();
  for (let pageNumber=1;pageNumber<=5;pageNumber++) {
    const feed=json(await receive(api+'?per_page=20&page='+pageNumber,signal,{limit:2*MiB}));
    verify(Array.isArray(feed) && feed.length<=20);
    const candidates=feed.filter(r=>r?.draft===false && r.prerelease===(local.channel==='workspacecheck') &&
      typeof r.tag_name==='string' && r.tag_name.startsWith('v') && validVersion(r.tag_name.slice(1)));
    candidates.sort((a,b)=>compare(b.tag_name.slice(1),a.tag_name.slice(1)));
    for (const item of candidates) {
      const tag=item.tag_name;
      verify(!seen.has(tag) && number(item.id) && item.url===api+'/'+item.id &&
        item.html_url===page+'/tag/'+tag && Array.isArray(item.assets));
      seen.add(tag);
      if (compare(tag.slice(1),local.version)<=0) return null;
      if (item.assets.some(r=>/^douya-host(?:\.zip|-)/i.test(r?.name))) {
        verify(candidates.filter(r=>r.tag_name===tag).length===1);
        return item;
      }
    }
    if (feed.length<20) return null;
  }
  throw Error('history');
}

async function lookup(local,signal) {
  const top=await latest(local,signal);
  if (!top) return null;
  const version=top.tag_name.slice(1);
  const manifest=asset(top,sums,64*1024);
  const packages=new Map();
  for (const [system] of Object.values(systems)) for (const cpu of ['arm64','x64']) {
    const name='douya-host-'+system+'-'+cpu+'.zip';
    packages.set(name,asset(top,name,192*MiB));
  }
  verify(new Set([manifest,...packages.values()].map(a=>a.url)).size===7);
  const data=await receive(manifest.url,signal,{limit:manifest.bytes,asset:true});
  verify(hash(data)===manifest.sha,'integrity');
  const rows=new Map();
  for (const line of data.toString('utf8').trimEnd().split(/\r?\n/)) {
    const item=/^([0-9a-f]{64})  ([a-zA-Z0-9][a-zA-Z0-9._-]{0,160})$/.exec(line);
    verify(item && !rows.has(item[2]));
    rows.set(item[2],item[1]);
  }
  for (const [name,zip] of packages) verify(rows.get(name)===zip.sha,'integrity');
  verify(rows.has('Tanuki-'+version+'-source.zip'));
  return {...packages.get(local.asset),version};
}

async function readAt(file,position,bytes) {
  const data=Buffer.alloc(bytes);
  verify((await file.read(data,0,bytes,position)).bytesRead===bytes);
  return data;
}

// 仅识别本项目的单卷便携包格式。只在内存中读取两份小型元数据，不执行或解压任何程序。
async function inspect(file,zip,local) {
  verify(zip.bytes>22);
  const end=await readAt(file,zip.bytes-22,22);
  const count=end.readUInt16LE(10),length=end.readUInt32LE(12),start=end.readUInt32LE(16);
  verify(end.readUInt32LE()===0x06054b50 && !end.readUInt32LE(4) && !end.readUInt16LE(20) &&
    count===end.readUInt16LE(8) && count<=8192 && length<=4*MiB && start+length===zip.bytes-22);
  const index=await readAt(file,start,length),root='Douya-Host-'+local.target+'/';
  const names=new Set(),records=new Map();
  let position=0,total=0;
  for (let i=0;i<count;i++) {
    const entry=index.subarray(position);
    verify(entry.length>=46 && entry.readUInt32LE()===0x02014b50 && !(entry.readUInt16LE(8)&~0x800));
    const n=entry.readUInt16LE(28),mode=entry.readUInt32LE(38)>>>28;
    const key=entry.subarray(46,46+n).toString('utf8');
    const name=key.slice(root.length),dir=name==='runtime/include/node/' && local.platform==='linux';
    const clean=name.replace(/\/$/,'');
    verify(key.startsWith(root) && mode===(dir?4:8) && (dir || !name.endsWith('/')) &&
      !/[\x00-\x1f\x7f:<>?|"*\\\uFFFD]/.test(name) &&
      clean.split('/').every(part=>part && !/[. ]$/.test(part)) && !names.has(clean.toLowerCase()));
    names.add(clean.toLowerCase());
    records.set(name,entry);
    total+=entry.readUInt32LE(24);
    position+=46+n+entry.readUInt16LE(30)+entry.readUInt16LE(32);
  }
  verify(position===length && total<=512*MiB && [local.launcher,'host-service/host.cjs','host-service/portable.cjs',
    'host-service/desktop-update.cjs','SHA256SUMS',local.platform==='win32'?'runtime/node.exe':'runtime/bin/node']
    .every(name=>records.has(name)));
  async function metadata(name) {
    const row=records.get(name);
    verify(row && row.readUInt16LE(10)===8 && row.readUInt32LE(24)<=4096);
    const offset=row.readUInt32LE(42),packed=row.readUInt32LE(20),bytes=Buffer.from(root+name);
    verify(packed<=8192 && offset+30+bytes.length+packed<=start);
    const localHeader=await readAt(file,offset,30+bytes.length+packed);
    verify(localHeader.readUInt32LE()===0x04034b50 && localHeader.subarray(4,30).equals(row.subarray(6,32)) &&
      localHeader.readUInt16LE(28)===0 && localHeader.subarray(30,30+bytes.length).equals(bytes));
    const data=inflateRawSync(localHeader.subarray(30+bytes.length),{maxOutputLength:4096});
    verify(data.length===row.readUInt32LE(24) && crc32(data)===row.readUInt32LE(16));
    return data;
  }
  const release=stamp(await metadata('host-service/release.json'));
  const runtime=json(await metadata('runtime/origin.json'));
  verify(release.version===zip.version && release.channel===local.channel &&
    runtime.arch===local.arch && runtime.platform===local.platform,'mismatch');
}

// 每次只创建自己的新目录。校验前只有临时文件，硬链接发布不覆盖任何同名文件。
async function download(zip,local,print,signal) {
  const base=os.homedir();
  verify(path.isAbsolute(base) && (process.platform!=='win32' || /^[A-Za-z]:[\\/]/.test(base)),'storage');
  const home=await fs.promises.realpath(base);
  const stats=await fs.promises.lstat(home);
  verify(stats.isDirectory() && (process.platform==='win32' ? /^[A-Za-z]:[\\/]/.test(home) :
    stats.uid===process.getuid() && !(stats.mode & 0o022)),'storage');
  signal.throwIfAborted();
  const folder=await fs.promises.mkdtemp(path.join(home,'Douya-Update-v'+zip.version+'-'));
  const part=path.join(folder,'.download.part'),dest=path.join(folder,local.asset);
  let file,held,complete=false;
  const owned=st=>held && st?.isFile() && st.ino===held.ino && st.dev===held.dev;
  try {
    file=await fs.promises.open(part,'wx+',0o600);
    held=await file.stat({bigint:true});
    const begin=performance.now();
    let last=begin;
    print('正在下载 '+size(zip.bytes)+'…');
    await receive(zip.url,signal,{limit:zip.bytes,asset:true,write:async (chunk,bytes)=>{
      let offset=0;
      while (offset<chunk.length) {
        const {bytesWritten}=await file.write(chunk,offset,chunk.length-offset);
        verify(bytesWritten>0,'storage');
        offset+=bytesWritten;
      }
      const now=performance.now();
      if (bytes===zip.bytes || now-last>=700) {
        print('下载 '+Math.floor(100*bytes/zip.bytes)+'% · '+size(bytes)+' / '+size(zip.bytes)+' · '+elapsed(begin));
        last=now;
      }
    }});
    print('正在核验 SHA-256、版本和系统架构…');
    await file.sync();
    const digest=createHash('sha256');
    for await (const chunk of file.createReadStream({start:0,autoClose:false})) {
      signal.throwIfAborted();
      digest.update(chunk);
    }
    verify(digest.digest('hex')===zip.sha,'integrity');
    await inspect(file,zip,local);
    const onDisk=await fs.promises.lstat(part,{bigint:true});
    verify(owned(onDisk) && onDisk.nlink===1n && onDisk.size===BigInt(zip.bytes),'storage');
    signal.throwIfAborted();
    await fs.promises.link(part,dest);
    verify(owned(await fs.promises.lstat(dest,{bigint:true})),'storage');
    complete=true;
    return path.basename(folder)+path.sep+local.asset;
  } finally {
    await file?.close().catch(()=>{});
    if (held && owned(await fs.promises.lstat(part,{bigint:true}).catch(()=>null))) {
      await fs.promises.unlink(part).catch(()=>{});
    }
    if (!complete) await fs.promises.rmdir(folder).catch(()=>{});
  }
}

function failure(error) {
  if (error.message==='assets') return '新版电脑端附件不完整或有重复，请等待发布完成后再试。';
  if (error.message==='integrity') return 'SHA-256 摘要不一致，已停止。请勿使用这份更新包。';
  if (error.message==='mismatch') return '包内版本、渠道或系统架构不匹配，已停止。';
  if (error.message==='history') return '最近 100 条发布里没有找到本渠道的电脑端版本，请查看官方发布页。';
  if (error.message==='limited') return 'GitHub 暂时限制了请求，请稍后重试。';
  if (error.message==='timeout' || error.name==='TimeoutError') return '连接超时，请稍后重试。';
  if (error.code==='ENOSPC') return '个人文件夹空间不足。';
  if (error.message==='storage' || ['EPERM','EACCES','EROFS','ENOTSUP','EEXIST','EXDEV'].includes(error.code))
    return '无法在个人文件夹安全保存，请从官方发布页下载。';
  if (error.message==='network' || /^(?:EAI_|ENOTFOUND|ECONN|ETIMEDOUT)/.test(error.code))
    return '无法连接 GitHub，请检查网络后重试。';
  return '无法核实发布来源、系统包或完整性，请查看官方发布页。';
}

async function check(local,{print,ask,signal,cancel}) {
  print(label(local));
  if (!local.asset || !local.version) {
    print('无法确定当前版本或平台，仅提供官方发布页。');
    print(page);
    return;
  }
  const begin=performance.now();
  let pageUrl=page,phase='检查';
  // 每一阶段独占一行输入。回车只中止当前请求，完成后先撤掉监听再询问下载或返回菜单。
  async function run(ms,action) {
    const stop=new AbortController(),done=new AbortController();
    const request=AbortSignal.any([AbortSignal.timeout(ms),stop.signal,...(signal?[signal]:[])]);
    const interrupt=()=>{if (!done.signal.aborted) stop.abort();};
    const pending=cancel?.(done.signal,phase).then(interrupt,interrupt);
    try {
      return await action(request);
    } catch (error) {
      // 响应体中途关闭时 Node 可能只报告流错误，以实际的取消或超时原因优先。
      request.throwIfAborted();
      throw error;
    } finally {
      done.abort();
      await pending;
    }
  }
  try {
    print('正在检查官方发布…');
    const zip=await run(12_000,async request=>{
      const result=await lookup(local,request);
      request.throwIfAborted();
      return result;
    });
    if (!zip) return print('当前渠道没有更高版本 · '+elapsed(begin));
    pageUrl+='/tag/v'+zip.version;
    print('可用版本 '+zip.version+' · '+local.asset+' · '+size(zip.bytes)+' · '+elapsed(begin));
    print(pageUrl);
    print('核对 GitHub 附件和发布清单的 SHA-256，只下载，不安装。');
    if (!/^y$/i.test((await ask('下载到个人文件夹？[y/N] ')).trim())) return;
    phase='下载';
    const started=performance.now();
    const file=await run(300_000,request=>download(zip,local,print,request));
    print('核验通过 · '+elapsed(started)+' · SHA-256 '+zip.sha);
    const windows=local.platform==='win32';
    print('已保存到个人文件夹 '+(windows?'%USERPROFILE%\\':'~/')+file);
    print('等任务和终端结束，在旧服务窗口输入 q 停止。备份 '+(windows?'%LOCALAPPDATA%\\DouyaHost':'~/.douya-host')+'。');
    print('解压到新文件夹，使用同一系统账号打开 '+local.launcher+'，选择原项目。请保留旧程序和备份。');
  } catch (e) {
    if (signal?.aborted) return;
    const reason=e.cause?.name==='TimeoutError'?e.cause:e;
    if (reason.name==='AbortError') return print('已取消'+phase+' · '+elapsed(begin));
    print(failure(reason)+' · '+elapsed(begin));
    print(pageUrl);
  }
}

module.exports={current,label,check};
