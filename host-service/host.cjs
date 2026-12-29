#!/usr/bin/env node
// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
// 先校验系统 Node.js，旧版本下也能直接看懂启动失败的原因。
const [major,minor] = process.versions.node.split('.').map(Number);
if (major < 22 || major === 22 && minor < 13) {
  console.error('请先安装 Node.js 22.13 或更高版本。可从 https://nodejs.org 下载长期支持版。');
  process.exit(2);
}
const {networkInterfaces} = require('node:os');
const {resolve,isAbsolute} = require('node:path');
const {createInterface} = require('node:readline/promises');
const {stdin:input,stdout:output} = require('node:process');
const {knownAgents,check} = require('./protocol.cjs');
const {standardUser,storageRoot,privateDir,workspace} = require('./identity.cjs');
const {startHost} = require('./service.cjs');
const {discover,claudeConfigured} = require('./adapters.cjs');
const {createMaintenance,maintainedAgents,managedStatus} = require('./maintenance.cjs');
const maintenanceUI = require('./maintenance-ui.cjs');

const help = '豆芽电脑端\n\n直接运行 node host.cjs 选择项目、助手和连接方式。\n' +
  '本机单独安装或更新    node host.cjs --install CODEX    node host.cjs --update PI\n' +
  '支持 CODEX、CLAUDE 和 PI。在电脑上确认后，只安装服务专用副本。\n' +
  '--allow-install 允许新配对手机申请安装或更新，每次仍需在电脑输入 m 逐项批准。\n' +
  '默认不允许申请。无界面运行只能沿用原授权查看版本，不能批准或发起安装。\n' +
  '无界面运行需要已有配对。请用相同项目、监听地址、授权与助手启动。\n' +
  'node host.cjs --headless --workspace <目录> --listen <本机地址> --agents CODEX --trust-cli\n' +
  '可选参数有 --port 48428、--name <设备名>、--files read 或 --files write。\n' +
  '--trust-cli 允许使用电脑上已配置的官方 CLI、扩展和计费。只在信任该配置时使用。\n' +
  'Claude Code 仅使用电脑端独立设置的 DOUYA_ANTHROPIC_API_KEY，不使用订阅。地址可用 DOUYA_ANTHROPIC_BASE_URL 设置。\n' +
  '服务仅在本进程运行期间可用。按 Ctrl+C 安全停止。不自动更改防火墙或开机项。';
function addresses(interfaces=networkInterfaces()) {
  const rows = new Set();
  for (const infos of Object.values(interfaces)) for (const {internal,family,address} of infos || []) {
    if (internal || family !== 'IPv4') continue;
    const [a,b] = address.split('.').map(Number);
    if (a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168) ||
        (a === 100 && b >= 64 && b <= 127)) rows.add(address);
  }
  return [...rows,'127.0.0.1'];
}
function parse(args) {
  const flags = {};
  for (let i=0;i<args.length;i++) {
    const key = args[i].slice(2);
    check(args[i].startsWith('--') && !Object.hasOwn(flags,key));
    if (['headless','trust-cli','help','allow-install'].includes(key)) flags[key] = true;
    else {
      check(['workspace','listen','port','agents','name','files','install','update'].includes(key));
      const value = args[++i];
      check(value && !value.startsWith('--'));
      flags[key] = value;
    }
  }
  if (flags.help) return {help:true};
  if (flags.install || flags.update) {
    const action=flags.install?'install':'update';
    const id=flags[action].toUpperCase();
    check(Object.keys(flags).length===1 && maintainedAgents.includes(id));
    return {[action]:id};
  }
  check(!flags.port || /^\d{1,5}$/.test(flags.port) && +flags.port > 0 && +flags.port < 65536);
  check(!flags.files || ['read','write','none'].includes(flags.files));
  const agents = flags.agents?.toUpperCase().split(',');
  check(!agents || agents.every(id => knownAgents.includes(id)));
  check(!flags.headless || (flags.workspace && isAbsolute(flags.workspace) && agents));
  return {...flags, agents, port:Number(flags.port||48428)};
}
const parseIds = (choice,rows) => {
  const values = choice.trim().split(/[，, ]+/);
  const indices = [...new Set(values.map(v => Number(v)-1))];
  check(values.every(v=>/^[1-9]\d*$/.test(v)) && indices.every(n=>n >= 0 && n < rows.length));
  return indices.map(n=>rows[n]);
};
function confirmation(text) {
  return ['y','yes','是','允许'].includes(text.trim().toLowerCase());
}
const hint = {
  forbidden:'授权不足。请使用普通用户，选择自己的项目目录，并确认电脑 CLI 的使用范围。',
  interactive_only:'安装或更新需要在电脑终端逐项确认，请直接在终端运行这条命令。',
  invalid_request:'请检查输入。输入 node host.cjs --help 查看选项。',
  EADDRINUSE:'这个端口已被使用。请先检查是否已有豆芽电脑端在运行。',
  EADDRNOTAVAIL:'这台电脑已不再使用这个地址。请重新选择连接方式。',
  ENOENT:'找不到项目目录。请确认路径存在。',
  busy:'这个主机已在运行。请在原窗口操作。',
  capacity:'已达到配对数量上限，请先撤销不用的设备。',
  unavailable:'没有可以启动的助手。请在电脑上安装受支持的 CLI 或运行 node host.cjs --install CODEX。',
  stale:'主机身份已过期或项目目录发生了变化，需在电脑上重新确认。',
  unsupported:'系统缺少所需组件。请检查 Node.js 版本及系统 OpenSSL 或 Windows .NET。',
};
function explain(e) {
  return Object.hasOwn(hint,e?.code) ? hint[e.code] : '电脑端未能完成操作。请确认目录权限、网络地址和系统版本。';
}
const line = s => output.write(s+'\n');

async function configure(flags,ask,install) {
  const interactive = !flags.headless;
  const folder = flags.workspace || (await ask('项目文件夹（可以把文件夹拖进来） ')).trim()
    .replace(/^(?:"([^"]+)"|'([^']+)')$/,(_,a,b)=>a||b)
    .replace(/\\ /g,' ');
  check(folder && !/[\p{Cc}\p{Cf}]/u.test(folder));
  const root=privateDir(storageRoot());
  const dir=workspace(root,resolve(folder)).cwd;
  let ids = flags.agents;
  let allowInstall = !!flags['allow-install'];
  let allowExtensions = !!flags['trust-cli'];
  let address = flags.listen;
  let files = flags.files;
  if (interactive) {
    const allowed=ids||knownAgents;
    const supported=allowed.some(id=>maintainedAgents.includes(id));
    if (supported && !allowInstall) {
      allowInstall=confirmation(await ask('允许新配对手机申请安装和更新助手？每次仍需在电脑确认 [y/N] '));
    }
    while (true) {
      line('正在查找电脑上已有的助手…');
      const inventory=await discover({agents:allowed,cwd:dir},root);
      const rows=inventory.map(item=>({...item,...managedStatus(root,item.id)}))
        .filter(item=>item.available || (allowInstall && item.maintainable))
        .sort((a,b)=>Number(b.available)-Number(a.available));
      check(rows.length || supported,'unavailable');
      if (!rows.length) line('还没有可用助手。按 m 在本机安装，直接回车退出。');
      rows.forEach((p,i)=>line((i+1)+'. '+p.name+' · '+(p.available?
        (p.managedVersion?'专用副本 ':'系统安装 ')+p.version:
        (p.managedVersion?'专用副本不可用，可申请更新':'未安装，可申请安装'))));
      const defaultId=rows[0]?.available?'1':'';
      const text=(await ask(rows.length?'选择授权给手机的助手编号，多个用逗号隔开'+
        (supported?'，m 本机安装或更新':'')+(defaultId?' [1] ':' '):'输入选项 ')).trim().toLowerCase();
      if (text==='m' && supported) { await install(allowed); continue; }
      if (!text && !defaultId) return null;
      ids=parseIds(text||defaultId,rows).map(x=>x.id);
      break;
    }
    if (!address) {
      const offers = addresses();
      offers.forEach((a,i)=>line((i+1)+'. '+(a==='127.0.0.1'?'仅本机或已配置的隧道':a)));
      address = parseIds((await ask('手机和电脑在同一网络时，选电脑的局域网地址 [1] ')) || '1',offers)[0];
    }
    if (!files) {
      const {sameVolume} = require('./files.cjs').fileLimits(storageRoot(),dir);
      if (!sameVolume) line('项目与服务目录位于不同卷，本次只能下载，不能上传。');
      const idx = (await ask('手机文件管理    1. 关闭    2. 浏览和下载'+(sameVolume?'    3. 另可上传新文件':'')+' [1] ')) || '1';
      files = parseIds(idx,sameVolume?['none','read','write']:['none','read'])[0];
    }
    line('\n'+ids.join('、')+' · '+dir+'\n监听 '+address+':'+flags.port);
    if (allowInstall) line('仅新配对手机可申请安装或更新所选助手，需逐项确认。旧配对不会自动增加权限。');
    if (ids.includes('CLAUDE')) line('Claude Code 只使用本次电脑端指定的 API Key 计费，不能续接个人订阅会话。');
    if (ids.some(id=>id!=='CLAUDE')) line('其他助手可能使用电脑已有的登录、插件、MCP 和计费。只授权你信任的配置、手机和项目。');
    line('文件设置控制手机传输和 Codex 可向手机申请的文件权限。电脑已有 CLI 和扩展仍可能使用当前用户的其他权限。');
    allowExtensions = confirmation(await ask('允许按此范围连接？[y/N] '));
    check(allowExtensions,'forbidden');
  }
  const permissions = ['chat'];
  if (files === 'read' || files === 'write') permissions.push('files.read');
  if (files === 'write') permissions.push('files.write');
  if (allowInstall) permissions.push('install');
  return {root,label:flags.name,dir,agents:ids,address:address||'127.0.0.1',headless:!interactive,
    port:flags.port,permissions,allowExtensions};
}

async function displayInvite(server,signal) {
  const {terminalCode} = await import('../scripts/douya-ssh.mjs');
  if (signal.aborted) return;
  const {link} = server.pair();
  const qr = terminalCode(link);
  line('\n在手机打开「连接电脑」，选「扫码连接电脑」或「粘贴连接信息」。邀请 3 分钟内有效。');
  line('请勿分享二维码和链接。配对成功后自动失效。');
  if (output.columns >= qr[0].length && (!output.rows || output.rows >= qr.length+5)) {
    for (const row of qr) line('\x1b[30;107m' + row + '\x1b[0m');
  } else line('窗口较小。请复制下方链接，或放大到约 80 列、40 行后按 p 重新生成。旧码会失效。');
  line(link);
  line('核对主机指纹  '+server.fingerprint);
}
async function main(argv) {
  const flags = parse(argv);
  if (flags.help) { line(help); return; }
  // 在检查系统权限、生成身份和运行任何子进程之前收起电脑端的私有配置。
  const ready = claudeConfigured();
  standardUser();
  check(flags.headless || (input.isTTY && output.isTTY),flags.install||flags.update?'interactive_only':'invalid_request');
  line('豆芽电脑端');
  if (!ready && (!flags.agents || flags.agents.includes('CLAUDE'))) {
    line('Claude Code 暂不可用。请在电脑设置独立的 DOUYA_ANTHROPIC_API_KEY，检查服务地址后重启。不使用订阅登录。');
  }
  let server,stopped=false;
  const dialog = flags.headless ? null : createInterface({input,output});
  const quit = new AbortController();
  const ask = question => dialog.question(question,{signal:quit.signal});
  let finish;
  const done = new Promise(resolve => {finish=resolve;});
  const stop = () => {
    if (stopped) return;
    stopped = true;
    // 先停止接受新请求，打断输入等待。退出前仍会等原服务清理完毕。
    if (server) void server.close().catch(()=>{});
    quit.abort();
    dialog?.close();
    finish();
  };
  process.once('SIGTERM',stop);
  process.once('SIGINT',stop);
  process.once('SIGHUP',stop);
  dialog?.once('SIGINT',stop);
  dialog?.once('close',stop);
  async function install(agents,options={}) {
    const root=privateDir(storageRoot());
    const manager=createMaintenance({root,change:job=>maintenanceUI.progress(job,line)});
    const interrupt=()=>{void manager.close();};
    quit.signal.addEventListener('abort',interrupt,{once:true});
    try {
      if (stopped) return;
      line('按 Ctrl+C 取消并退出。');
      return await maintenanceUI.local(manager,root,agents,ask,line,{...options,wait:true});
    } catch(e) {
      if (e.name==='AbortError') throw e;
      line(maintenanceUI.describe(e.code));
    } finally {
      quit.signal.removeEventListener('abort',interrupt);
      await manager.close();
    }
  }
  try {
    if (flags.install || flags.update) {
      const agentId=flags.install||flags.update;
      const job=await install([agentId],{agentId,action:flags.install?'install':'update'});
      if (job?.state!=='ready') process.exitCode=1;
      return;
    }
    const config = await configure(flags,ask,install);
    if (stopped || !config) return;
    server = await startHost({...config, change:(event,job) => {
      if (event === 'paired') line('\n手机已配对。请在手机上选择助手。');
      if (event === 'revoked') line('\n已撤销设备授权。');
      if (event === 'maintenance') maintenanceUI.progress(job,line);
    }});
    if (stopped) return;
    line('已启动 · '+server.address+':'+server.port);
    if (flags.headless && flags['allow-install']) line('无界面运行无法批准安装，已关闭申请。');
    if (flags.headless) return await done;
    if (!server.devices().length) await displayInvite(server,quit.signal);
    while (!stopped) {
      const key = (await ask('\np 配对新手机    d 管理设备    m 助手安装与审批    q 停止服务    ')).trim().toLowerCase();
      if (key === 'p') { await displayInvite(server,quit.signal); continue; }
      if (key === 'm') { await maintenanceUI.menu(server,config.root,ask,line); continue; }
      if (key === 'q') {
        if ((server.stats().active || server.maintenance.list().some(maintenanceUI.active)) &&
            !confirmation(await ask('有任务或申请未完成。停止服务会将它们中断，仍要停止？[y/N] '))) continue;
        break;
      }
      if (key !== 'd') continue;
      const devices = server.devices();
      if (!devices.length) { line('尚未配对手机。'); continue; }
      devices.forEach(({id,name,created},i)=>line((i+1)+'. '+name+' · '+id.slice(0,8)+' · '+new Date(created).toLocaleString()));
      const text = await ask('输入编号撤销设备授权，直接回车返回 ');
      if (!/^[1-9]\d*$/.test(text)) continue;
      const device = devices[Number(text)-1];
      if (device && confirmation(await ask('撤销「'+device.name+'」并停止该设备的任务？[y/N] '))) {
        await server.revoke(device.id);
      }
    }
  } catch (e) {
    if (!stopped || e.name!=='AbortError') throw e;
  } finally {
    stop();
    await server?.close();
    process.off('SIGTERM',stop);
    process.off('SIGINT',stop);
    process.off('SIGHUP',stop);
  }
}

if (require.main === module) {
  main(process.argv.slice(2)).catch(e => {console.error(explain(e));process.exitCode=1;});
}
module.exports = {parse,addresses,parseIds,confirmation,explain};
