#!/usr/bin/env node
// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
// 先校验系统 Node.js，旧版本下也能直接看懂启动失败的原因。
const [major,minor] = process.versions.node.split('.').map(Number);
if (major < 22 || major === 22 && minor < 13) {
  console.error('当前 Node.js '+process.versions.node+' 版本过低。请到 https://nodejs.org/ 安装 22.13 或更高的长期支持版，再重新打开豆芽电脑端。');
  process.exit(2);
}
const {networkInterfaces} = require('node:os');
const {isIP} = require('node:net');
const {resolve,isAbsolute} = require('node:path');
const keys = require('./key-menu.cjs');
const {stdin:input,stdout:output} = require('node:process');
const {knownAgents,check,name} = require('./protocol.cjs');
const {standardUser,storageRoot,privateDir,workspace} = require('./identity.cjs');
const {startHost,defaultLabel} = require('./service.cjs');
const {startupProfile,localAddress,checkProject,checkStarted} = require('./startup-profile.cjs');
const {discover,claudeConfigured,geminiConfigured} = require('./adapters.cjs');
const {createMaintenance,maintainedAgents,managedStatus} = require('./maintenance.cjs');
const maintenanceUI = require('./maintenance-ui.cjs');
const terminalUI = require('./terminal-ui.cjs');
const {lanInterface} = require('./lan-presence.cjs');

const help = '豆芽电脑端\n\n直接运行 node host.cjs 选择项目、助手和连接方式。\n' +
  '核对范围后输入 p 启动并显示二维码，y 仅启动，回车退出。文件管理、安装申请和终端默认关闭。\n' +
  '输入 s 启动并记住本次设置。下次直接打开，核对后输入 y 启动。\n' +
  '服务运行时，n 查看地址，p 配对新手机，l 让已配对手机找回电脑，f 忘记设置，q 停止。\n' +
  '本机单独安装或更新    node host.cjs --install CODEX    node host.cjs --update PI\n' +
  '服务专用副本仅支持 CODEX、CLAUDE 和 PI，须在电脑确认。\n' +
  '也可接入电脑已有的 QWEN 0.32.0 和 OPENCODE 2.6.7。仅限可信项目，详见 NATIVE-ASSISTANTS.md。\n' +
  '--allow-install 允许新配对手机申请安装或更新，每次仍需在电脑输入 m 逐项批准。\n' +
  '--allow-terminal 在电脑前台启用交互式终端。也可启动后输入 t，默认关闭。\n' +
  '输入 t 可在电脑上安装缺少的终端组件。每张配对邀请单独授权，每个终端需在电脑批准。\n' +
  '默认不允许申请。无界面运行只能沿用原授权查看版本，不能批准或发起安装。\n' +
  '无界面运行需要已有配对，不读取记忆。请明确指定原项目、授权与助手。\n' +
  'node host.cjs --headless --workspace <目录> --listen <本机地址> --agents CODEX --trust-cli\n' +
  '可选参数有 --port 48428、--name <设备名>、--files read 或 --files write。\n' +
  '--trust-cli 允许使用电脑上已配置的官方 CLI、扩展和计费。只在信任该配置时使用。\n' +
  '交互模式按 k 管理 Claude Code 和 Gemini CLI 的电脑专用 API Key、模型，只保留到退出，不使用订阅。\n' +
  '无界面 Claude Code 可设 DOUYA_ANTHROPIC_API_KEY，可选 DOUYA_ANTHROPIC_MODEL 和 DOUYA_ANTHROPIC_BASE_URL。\n' +
  'Gemini CLI 0.74.1 仅对话。设置 DOUYA_GEMINI_API_KEY 和 DOUYA_GEMINI_MODEL，可选 DOUYA_GEMINI_BASE_URL。\n' +
  '服务仅在本进程运行期间可用。按 Ctrl+C 安全停止。不自动更改防火墙或开机项。';
function addresses(interfaces) {
  // 换网瞬间可能无法枚举网卡。不要因此停止服务或选用新的局域网地址。
  if (!interfaces) {
    try { interfaces=networkInterfaces(); } catch { return ['127.0.0.1']; }
  }
  const v4 = new Set(), v6 = new Set();
  for (const infos of Object.values(interfaces)) for (const {internal,address} of infos || []) {
    if (internal || !localAddress(address) || loopback(address)) continue;
    (isIP(address)===4 ? v4 : v6).add(address);
  }
  return [...v4,...v6,'127.0.0.1'];
}
// 只提示唯一、常见的内网 IPv4。隧道、虚拟接口、多地址和不明确的网卡交给用户手选。
function suggestAddress(interfaces) {
  if (!interfaces) {
    try { interfaces=networkInterfaces(); } catch { return ''; }
  }
  const candidates=addresses(interfaces).filter(address=>!loopback(address));
  if (candidates.length!==1) return '';
  const address=candidates[0];
  if (isIP(address)!==4 || address.startsWith('100.') || /\.(0|255)$/.test(address)) return '';
  const matches=Object.entries(interfaces).filter(([,rows])=>rows?.some(row=>!row.internal && row.address===address));
  return matches.length===1 && lanInterface(matches[0][0]) ? address : '';
}

function parse(args) {
  const flags = {};
  for (let i=0;i<args.length;i++) {
    const key = args[i].slice(2);
    check(args[i].startsWith('--') && !Object.hasOwn(flags,key));
    if (['headless','trust-cli','help','allow-install','allow-terminal'].includes(key)) flags[key] = true;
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
  if (flags.listen) {
    const ip=flags.listen;
    const family=isIP(ip);
    check(family && !ip.includes('%'));
    // 统一 IPv6 缩写和映射地址，始终绑定操作者选择的单个地址。
    const host=family===6 ? new URL('http://['+ip+']/').hostname : ip;
    check(!['0.0.0.0','[::]','[::ffff:0:0]'].includes(host));
  }
  check(!flags.port || /^\d{1,5}$/.test(flags.port) && +flags.port > 0 && +flags.port < 65536);
  check(!flags.files || ['read','write','none'].includes(flags.files));
  const agents = flags.agents?.toUpperCase().split(',');
  check(!agents || agents.every(id => knownAgents.includes(id)));
  check(!flags.headless || (flags.workspace && isAbsolute(flags.workspace) && agents && !flags['allow-terminal']));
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
  EADDRNOTAVAIL:'这台电脑的地址已变化。重开后选择当前网络地址。',
  ENOENT:'找不到项目目录。请确认路径存在。',
  busy:'这个主机已在运行。请在原窗口操作。',
  capacity:'已达到配对数量上限，请先撤销不用的设备。',
  unavailable:'已选助手不可用。重开时若有上次设置，先按 c。可在助手列表按 m 安装或更新。',
  stale:'电脑身份、项目或启动设置已变化，请重新核对。',
  unsupported:'系统缺少所需组件。请检查 Node.js 版本及系统 OpenSSL 或 Windows .NET。',
};
function explain(e) {
  return Object.hasOwn(hint,e?.code) ? hint[e.code] : '电脑端未能完成操作。请确认目录权限、网络地址和系统版本。';
}
const line = s => output.write(s+'\n');

const hidden = /[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]/u;
const loopback = address => address === '::1' || address.startsWith('127.');
const command = text => text.trim().toLowerCase();
const joinAddress = (address,port) => (isIP(address) === 6 ? '['+address+']' : address)+':'+port;

// 拖放只解析外层引号和常用路径转义，绝不交给 shell 执行。Windows 的反斜线是目录分隔符。
function folderText(text,platform=process.platform) {
  const raw=text.trim();
  if (raw.length >= 2 && (raw[0] === '"' || raw[0] === "'") && raw.endsWith(raw[0])) return raw.slice(1,-1);
  return platform === 'win32' ? raw : raw.replace(/\\([ ()'"&])/g,'$1');
}

function project(root,dir) {
  check(dir && !hidden.test(dir));
  const found=workspace(root,resolve(dir));
  check(!hidden.test(found.cwd));
  return {dir:found.cwd,workspaceId:found.workspaceId};
}

async function chooseProject(flags,ui) {
  if (flags.workspace) return project(ui.root,flags.workspace);
  while (!ui.stopped()) {
    const text=folderText(await ui.ask('项目文件夹（可拖入） '));
    if (!text) return null;
    try { return project(ui.root,text); }
    catch { ui.print('请选择可访问的项目文件夹，回车退出。'); }
  }
}

async function chooseAgents(flags,dir,ui,quick=false,firstInventory) {
  const allowed=flags.agents ? [...new Set(flags.agents)] : knownAgents;
  const canManage=keys.enabled(allowed,ui);
  const supported=allowed.some(id=>maintainedAgents.includes(id));
  let install=!!flags['allow-install'];
  if (supported && !install && !quick) {
    ui.print('允许新手机申请安装或更新助手？');
    install=confirmation(await ui.ask('每次须电脑批准 [y/N] '));
  }
  while (!ui.stopped()) {
    if (!firstInventory) ui.print('正在查找助手…');
    const inventory=firstInventory || await ui.discover({agents:allowed,cwd:dir},ui.root);
    firstInventory=null;
    const rows=inventory.map(item=>({...item,...managedStatus(ui.root,item.id)}))
      .filter(item=>item.available || (install && item.maintainable))
      .sort((a,b)=>Number(b.available)-Number(a.available));
    if (quick && rows.length===1 && rows[0].available) {
      return {agents:[rows[0].id],install:false,quick:true,suggested:rows[0]};
    }
    if (!rows.length && allowed.some(id=>id==='QWEN' || id==='OPENCODE')) {
      ui.print('已有 Qwen Code 或 OpenCode？请核对版本和本机配置，详见 NATIVE-ASSISTANTS.md。');
    }
    if (!rows.length && allowed.includes('GEMINI')) {
      ui.print('Gemini CLI 需要 0.74.1、电脑专用 API Key 和模型，详见 NATIVE-ASSISTANTS.md。');
    }
    check(rows.length || supported || canManage,'unavailable');
    if (!rows.length) ui.print('还没有可用助手，回车退出。');
    rows.forEach((p,i)=>ui.print((i+1)+'. '+p.name+' · '+(p.available?
      (p.managedVersion?'专用副本 ':'系统安装 ')+p.version:
      p.id==='CLAUDE' && p.name.includes('API Key')?'请配置 API Key':
      (p.managedVersion?'专用副本不可用，可申请更新':'未安装，可申请安装'))));
    if (supported) ui.print('m 在电脑安装或更新');
    if (canManage) ui.print('k 专用 API Key 和模型 · '+allowed.filter(id=>id==='CLAUDE'||id==='GEMINI').join(' / '));
    if (quick) ui.print('c 详细设置（文件管理、安装申请）');
    while (!ui.stopped()) {
      const choice=command(await ui.ask(rows.length?'助手编号（逗号多选，回车退出） ':'输入选项 '));
      if (!choice) return null;
      if (quick && choice==='c') return chooseAgents(flags,dir,ui,false,inventory);
      if (choice==='k' && canManage) { await keys.menu(allowed,ui); break; }
      if (choice==='m' && supported) { await ui.install(allowed); break; }
      try {
        const selected=parseIds(choice,rows);
        // 只选已安装的外部助手时，不给手机发放与其无关的安装权限。
        return {quick,agents:selected.map(row=>row.id),install:install && selected.some(row=>row.maintainable)};
      } catch { ui.print('请输入列表中的编号。'); }
    }
  }
}

async function chooseAddress(ui,reusing=false) {
  while (!ui.stopped()) {
    const offers=ui.offers();
    ui.print(offers.length>1?'选择手机能访问的电脑地址':'未找到局域网地址，请检查网络。');
    offers.forEach((address,i)=>ui.print((i+1)+'. '+address+(loopback(address)?'  仅本机或隧道':'')));
    if (reusing) ui.print('c 重新设置    f 忘记');
    const value=command(await ui.ask('地址编号（回车退出） '));
    if (!value) return null;
    if (reusing && ['c','f'].includes(value)) return value;
    if (/^[1-9]\d*$/.test(value) && offers[+value-1]) return offers[+value-1];
    ui.print('请输入一个地址编号。');
  }
}

async function fresh(flags,ui,quick,selectedFolder) {
  const folder=selectedFolder || await chooseProject(flags,ui);
  if (!folder) return null;
  const interactive=!flags.headless;
  const selection=interactive ? await chooseAgents(flags,folder.dir,ui,quick) :
    {agents:[...new Set(flags.agents)],install:!!flags['allow-install']};
  if (!selection) return null;
  const suggested=selection.quick && ui.suggestAddress?.();
  const address=flags.listen || suggested || (interactive ? await chooseAddress(ui) : '127.0.0.1');
  if (!address) return null;
  let files=selection.quick ? 'none' : flags.files;
  if (interactive && !files) {
    const {sameVolume}=require('./files.cjs').fileLimits(ui.root,folder.dir);
    ui.print('手机文件管理');
    ui.print('1 关闭    2 浏览和下载');
    ui.print(sameVolume?'3 另可上传新文件':'项目在其他卷，暂不能上传。');
    while (!files && !ui.stopped()) {
      const choice=command(await ui.ask('文件权限 [1] ')) || '1';
      if ((sameVolume ? /^[123]$/ : /^[12]$/).test(choice)) files=['none','read','write'][+choice-1];
      else ui.print('请输入列表中的编号。');
    }
  }
  const permissions=['chat'];
  if (files==='read' || files==='write') permissions.push('files.read');
  if (files==='write') permissions.push('files.write');
  if (selection.install) permissions.push('install');
  if (interactive && flags['allow-terminal']) permissions.push('terminal');
  const label=name(flags.name || ui.label || defaultLabel());
  check(!hidden.test(label));
  const config={root:ui.root,label,...folder,agents:selection.agents,address,port:flags.port,permissions,
    allowExtensions:interactive || !!flags['trust-cli'],headless:!interactive,foreground:interactive};
  return {config,folder,proposal:selection.quick ? {address:suggested,agent:selection.suggested} : null};
}

function summary(config,print,proposal) {
  const {label,dir,agents,address,port,permissions}=config;
  const files=permissions.includes('files.write') ? '浏览、下载及上传新文件' :
    permissions.includes('files.read') ? '浏览和下载' : '关闭';
  print('电脑  '+label);
  print('项目  '+dir);
  print('助手  '+(proposal?.agent ? proposal.agent.name+' '+proposal.agent.version+'（唯一可用，建议）' : agents.join('、')));
  print('文件  '+files);
  if (!permissions.includes('terminal')) print('终端  关闭');
  if (agents.some(id=>id==='QWEN' || id==='OPENCODE')) {
    const scope=permissions.includes('files.write')?'读写文件需逐次确认':
      permissions.includes('files.read')?'读取文件需逐次确认':'仅对话';
    print('Qwen Code / OpenCode  '+scope+'，仅限可信项目。');
  }
  print('安装申请  '+(permissions.includes('install')?'允许，须逐次批准':'关闭'));
  print('地址  '+joinAddress(address,port)+(proposal?.address ? '（建议，请确认与手机同网）' : ''));
  if (loopback(address)) print('仅本机或已配置的隧道能访问。');
}

async function forget(memory,ui) {
  if (!confirmation(await ui.ask('忘记已保存的启动设置？手机配对不变 [y/N] '))) return false;
  try {
    memory.forget();
    ui.print('已忘记启动设置。');
    return true;
  } catch { ui.print('未能删除，请重新打开电脑端后核对。'); return false; }
}

function remember({config,server,memory},ui) {
  if (missingAddress(server.address,ui)) {
    ui.print('地址已不可用，本次设置未保存。');
    return;
  }
  try {
    memory.save(config,server);
    ui.print('已记住启动设置。下次打开后仍需确认。');
  } catch (e) {
    ui.print('服务正在运行，本次设置未保存。');
    ui.print(e.code==='stale'?hint.stale:'请检查电脑端私有目录。');
  }
}

// 记住范围与允许启动是独立选择。地址失效时必须重新选，不按网卡顺序替换。
async function review(config,memory,ui,reusing,verifyAddress=true,proposal=null) {
  const missing=()=>verifyAddress && !loopback(config.address) &&
    (!ui.offers().includes(config.address) || (proposal?.address && ui.suggestAddress()!==config.address));
  let changed=!reusing, select=false;
  while (!ui.stopped()) {
    if (select || missing()) {
      if (!select) ui.print('原地址已不可用。请选择本次地址。');
      const address=await chooseAddress(ui,reusing);
      if (!address) return null;
      if (address==='c') return 'fresh';
      if (address==='f') {
        if (await forget(memory,ui)) return null;
        continue;
      }
      config={...config,address};
      if (proposal) proposal.address='';
      changed=true;
      select=false;
    }
    ui.print(reusing && !changed?'\n上次启动设置':'\n核对启动设置');
    summary(config,ui.print,proposal);
    if (config.permissions.includes('terminal')) {
      ui.print('本次启用终端，须逐次批准。');
      ui.print(terminalUI.warning);
    }
    if (config.agents.includes('CLAUDE')) ui.print('Claude Code 只用独立 API Key，不接入订阅。');
    if (config.agents.includes('GEMINI')) ui.print('Gemini CLI 仅对话，只用电脑专用 API Key 和指定模型。');
    const existing=config.agents.filter(id=>id!=='CLAUDE' && id!=='GEMINI');
    if (existing.length) ui.print(existing.join('、')+' 可能沿用电脑登录、插件和 MCP。');
    ui.print('配对后手机可向上述助手发送任务，可能产生费用。');
    ui.print('CLI 可访问项目外文件，仅限可信网络。');
    const canSave=changed && memory.writable && localAddress(config.address);
    if (proposal) ui.print('a 换地址    c 更换助手、配置 Key 或调整权限');
    if (canSave) ui.print((memory.present ? 's 启动并更新记忆' : 's 启动并记住')+'    sp 同时显示二维码（不记住终端）');
    const canManage=keys.enabled(config.agents,ui);
    const needsKey=canManage && keys.review(config,ui);
    if (canManage) ui.print('k 专用 API Key 和模型');
    if (reusing) ui.print('a 换地址    c 重新设置    f 忘记');
    ui.print('p 启动并显示二维码（3 分钟，一次有效）    y 仅启动');
    const choice=command(await ui.ask('选择操作（回车退出） '));
    if (!choice || choice==='n' || choice==='q') return null;
    if (choice==='k' && canManage) { await keys.menu(config.agents,ui); continue; }
    if (proposal && choice==='c') return 'detail';
    if (reusing && choice==='c') return 'fresh';
    if (reusing && choice==='f') {
      if (await forget(memory,ui)) return null;
      continue;
    }
    if ((reusing || proposal) && choice==='a') { select=true; continue; }
    const save=canSave && (choice==='s' || choice==='sp');
    const invite=choice==='p' || (save && choice==='sp');
    if (confirmation(choice) || save || invite) {
      if (missing()) continue;
      if (needsKey) { await keys.menu(config.agents,ui); continue; }
      return {config,save,reusing,invite};
    }
    ui.print('未启动，请按提示选择。');
  }
  return null;
}

async function reuse(memory,ui) {
  const profile=memory.saved;
  if (profile) {
    let valid=true;
    try { checkProject(ui.root,profile); } catch { valid=false; }
    if (valid) {
      const {version,...saved}=profile;
      return review({...saved,root:ui.root,foreground:true,headless:false},memory,ui,true);
    }
    ui.print('原项目不可用或已替换。未启动。');
  } else ui.print('启动设置不可用。未启动。');
  const action=command(await ui.ask('c 重新设置    f 忘记    回车退出 '));
  if (action==='f') await forget(memory,ui);
  return action==='c'?'fresh':null;
}

async function openHost(flags,ui) {
  // 有明确命令行参数时从不合并旧范围。无界面模式不读取、不改动启动记忆。
  const memory=flags.headless ? null : startupProfile(ui.root);
  if (memory && !memory.writable) ui.print('无法安全读取启动设置。本次不会沿用或写入。');
  let choice=ui.defaultLaunch && memory?.present ? await reuse(memory,ui) : 'fresh';
  let selectedFolder;
  while (choice==='fresh') {
    // 仅无参数首次交互提供快捷方案，明确参数、无界面模式和已保存的授权仍走原流程。
    const quick=!flags.headless && ui.defaultLaunch && !memory?.present && !selectedFolder;
    const setup=await fresh(flags,ui,quick,selectedFolder);
    if (!setup || ui.stopped()) return null;
    const {config,folder,proposal}=setup;
    choice=flags.headless ? {config,save:false} : await review(config,memory,ui,false,!flags.listen,proposal);
    if (choice==='detail') { selectedFolder=folder; choice='fresh'; }
  }
  if (!choice || ui.stopped()) return null;
  const {config,save,reusing}=choice;
  if (reusing) memory.requireSame();
  checkProject(ui.root,config);
  if (!flags.headless) ui.print('正在核对助手并启动…');
  const server=await ui.start(config);
  try {
    if (ui.stopped()) { await server.close(); return null; }
    if (reusing) memory.requireSame();
    checkStarted(config,server);
    const session={server,config,memory,invite:choice.invite===true};
    if (save) remember(session,ui);
    return session;
  } catch(e) {
    await server.close();
    throw e;
  }
}

function missingAddress(address,ui) {
  return localAddress(address) && !loopback(address) && !ui.offers().includes(address);
}

function showAddress(server,ui,details=false,inviting=false) {
  const {address,port}=server;
  ui.print('监听地址');
  ui.print(joinAddress(address,port));
  if (loopback(address)) {
    ui.print('仅本机或已配置的隧道能访问。');
  } else if (missingAddress(address,ui)) {
    ui.print('此地址已不可用。待任务结束后，');
    ui.print('输入 q 停止，重开并选择新地址。');
  } else if (inviting) return;
  else if (details || server.devices().length) {
    ui.print('已配对手机换地址，无需重新配对。');
    ui.print('连接电脑 → 豆芽电脑端 → 更改地址');
    ui.print('粘贴上方地址，或在电脑按 p 后扫新码。');
  } else ui.print('在电脑输入 p，让手机扫码。');
}

async function displayInvite(server,ui) {
  if (missingAddress(server.address,ui)) return showAddress(server,ui,true);
  const {terminalCode}=await import('../scripts/douya-ssh.mjs');
  const {ask,print}=ui;
  if (ui.stopped()) return;
  const options=await terminalUI.invitation(server,ask);
  if (ui.stopped()) return;
  if (missingAddress(server.address,ui)) return showAddress(server,ui,true);
  const {link}=server.pair(options);
  const qr=terminalCode(link);
  print('\n手机打开「连接电脑」，选「扫码连接电脑」或「粘贴连接信息」。');
  if (server.devices().length) print('已配对手机选「更改地址」，保留原授权。');
  print('扫码或粘贴一次性链接，3 分钟内有效。');
  print('请勿分享二维码和链接。');
  if (options.terminal) print('允许申请终端。每次仍需电脑批准。');
  else if (!server.terminal.available) print('需要终端时，先按 t 启用，再按 p 配对。');
  // 把二维码放在链接之后，只为主机指纹和操作提示各留一行。
  const {columns,rows}=ui.size || output;
  const fits=columns > qr[0].length && (!rows || rows >= qr.length+2);
  if (!fits) print('窗口较小。请复制链接，或放大后按 p 重新生成。');
  print(link);
  if (fits) for (const row of qr) print('\x1b[30;107m'+row+'\x1b[0m');
  print('核对主机指纹  '+server.fingerprint);
}

async function requestInvite(server,ui) {
  try { await displayInvite(server,ui); }
  catch (error) {
    if (error.name==='AbortError') throw error;
    // 邀请失败不影响已配对的手机或正在执行的任务，也不自动再签发。
    ui.print(error.code==='capacity' ? hint.capacity : '未能显示二维码。请核对地址，按 p 重新邀请。');
  }
}

async function menu(session,ui) {
  const {server,config,memory}=session;
  const {ask,print}=ui;
  const canSave=memory.writable && localAddress(server.address);
  const canManage=keys.enabled(config.agents,ui);
  function commands() {
    print('p 邀请    n 地址    d 设备');
    print('m 助手    t 终端    q 停止');
    if (server.presence) print(server.presence.active ? 'l 关闭附近找回' : 'l 让已配对手机找回电脑');
    if (canManage) print('k 专用 API Key 和模型');
    const options=[];
    if (canSave) options.push('s 记住本次');
    if (memory.present) options.push('f 忘记设置');
    if (options.length) print(options.join('    '));
  }
  // 选择只消费一次，不存入启动设置。在主机实际授权和监听范围核验后才生成邀请。
  const requested=session.invite===true;
  session.invite=false;
  showAddress(server,ui,false,requested);
  commands();
  if (requested && !ui.stopped()) await requestInvite(server,ui);
  while (!ui.stopped()) {
    const key=command(await ask('操作（? 帮助） '));
    if (key==='k' && canManage) { await keys.menu(config.agents,ui,true); commands(); continue; }
    if (key==='n') { showAddress(server,ui,true); continue; }
    if (key==='l' && server.presence) { await server.presence.toggle(ui,confirmation); continue; }
    if (key==='p') { await requestInvite(server,ui); continue; }
    if (key==='s' && canSave) {
      summary(config,print);
      if (confirmation(await ask('记住以上启动设置？不含终端 [y/N] '))) remember(session,ui);
      commands();
      continue;
    }
    if (key==='f' && memory.present) { await forget(memory,ui); commands(); continue; }
    if (key==='m') { await maintenanceUI.menu(server,config.root,ask,print); continue; }
    if (key==='t') {
      // 安装入口只挂在本机交互菜单，不能由手机请求、配对回调或服务启动触发。
      await terminalUI.menu(server,ask,print,()=>require('./terminal-install.cjs').offer({ask,line:print,signal:ui.signal}));
      continue;
    }
    if (key==='q') {
      if ((server.stats().active || server.maintenance.list().some(maintenanceUI.active) ||
          server.terminal.list().some(terminalUI.active)) &&
          !confirmation(await ask('仍有任务、终端或申请。确定中断并停止？[y/N] '))) continue;
      break;
    }
    if (key!=='d') { commands(); continue; }
    const devices=server.devices();
    if (!devices.length) { print('尚未配对手机。输入 p 配对。'); continue; }
    devices.forEach(({id,name,created},i)=>print((i+1)+'. '+name+' · '+id.slice(0,8)+' · '+new Date(created).toLocaleString()));
    const text=await ask('输入编号撤销设备授权，回车返回 ');
    if (!/^[1-9]\d*$/.test(text)) continue;
    const device=devices[Number(text)-1];
    if (device && confirmation(await ask('撤销「'+device.name+'」并停止其任务？[y/N] '))) {
      await server.revoke(device.id);
    }
  }
}

async function main(argv) {
  const flags = parse(argv);
  if (flags.help) { line(help); return; }
  // 在检查系统权限、生成身份和运行任何子进程之前收起电脑端的私有配置。
  const ready = claudeConfigured();
  const geminiReady = geminiConfigured();
  standardUser();
  check(flags.headless || (input.isTTY && output.isTTY),flags.install||flags.update?'interactive_only':'invalid_request');
  line('豆芽电脑端');
  if (flags.headless && !ready && (!flags.agents || flags.agents.includes('CLAUDE'))) {
    line('Claude Code 暂不可用。请在电脑设置独立的 DOUYA_ANTHROPIC_API_KEY，检查服务地址后重启。不使用订阅登录。');
  }
  if (flags.headless && !geminiReady && flags.agents?.includes('GEMINI')) {
    line('Gemini CLI 暂不可用。请在电脑设置 DOUYA_GEMINI_API_KEY 和 DOUYA_GEMINI_MODEL 后重启。');
  }
  let server,stopped=false;
  const quit = new AbortController();
  const {dialog,ask,secret} = flags.headless ? {} : keys.terminal(input,output,quit.signal);
  let finish;
  const done = new Promise(resolve => {finish=resolve;});
  const stop = () => {
    if (stopped) return;
    stopped = true;
    // 如果电脑在批准或启动期间离开前台，先让服务拒绝新请求，随后在 finally 等待回收。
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
    const ui={
      root:privateDir(storageRoot()),defaultLaunch:argv.length===0,
      ask,secret,print:line,install,discover,offers:addresses,suggestAddress,stopped:()=>stopped,signal:quit.signal,
      start:config=>startHost({...config, change:(event,job) => {
        if (event==='paired') line('\n手机已配对。请在手机上选择助手。');
        if (event==='revoked') line('\n已撤销设备授权。');
        if (event==='maintenance') maintenanceUI.progress(job,line);
        if (event==='terminal') terminalUI.progress(job,line);
      }}),
    };
    const session=await openHost(flags,ui);
    if (!session) return;
    server=session.server;
    if (stopped) return;
    if (flags.headless) {
      line('已启动 · '+joinAddress(server.address,server.port));
      if (flags['allow-install']) line('无界面运行无法批准安装，已关闭申请。');
      return await done;
    }
    line('已启动');
    if (flags['allow-terminal'] && !server.terminal.available) line(terminalUI.describe(server.terminal.reason));
    await menu(session,ui);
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
module.exports = {parse,addresses,suggestAddress,parseIds,confirmation,explain,folderText,openHost,menu};
