'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
const https = require('node:https');
const net = require('node:net');
const os = require('node:os');
const {TextDecoder} = require('node:util');
const {once} = require('node:events');
const protocol = require('./protocol.cjs');
const apiKeys = require('./key-store.cjs');
const {statuses, check, name, knownAgents, validate, envelope, error} = protocol;
const {standardUser,storageRoot,privateDir,identity,workspace} = require('./identity.cjs');
const {createAccess} = require('./access.cjs');
const {createMaintenance,managedStatus} = require('./maintenance.cjs');
const {createTerminal} = require('./terminal.cjs');
const {createPresence} = require('./lan-presence.cjs');

const allowed = ['chat','files.read','files.write','install','terminal'];
const forAgent = p => p !== 'install' && p !== 'terminal';
function policy({root,dir,agents,permissions}) {
  check(Array.isArray(agents) && agents.length && agents.every(a => knownAgents.includes(a)));
  check(Array.isArray(permissions) && permissions.every(p => allowed.includes(p)) && permissions.includes('chat'));
  return Object.freeze({...workspace(root,dir),
    agents:Object.freeze([...new Set(agents)]), permissions:Object.freeze([...new Set(permissions)])});
}
async function payload(req) {
  const h = req.headers;
  check(req.method === 'POST' && req.url === '/v1' && h.origin === undefined &&
    h['transfer-encoding'] === undefined && h['content-encoding'] === undefined &&
    /^application\/json(; *charset=utf-8)?$/i.test(h['content-type']) &&
    /^\d+$/.test(h['content-length']) &&
    (req.headersDistinct.authorization?.length ?? 0) <= 1);
  const n = Number(h['content-length']);
  check(n > 0 && n <= 400*1024,'capacity');
  const pieces = [];
  let count = 0;
  for await (const chunk of req) {
    count += chunk.length;
    check(count <= n);
    pieces.push(chunk);
  }
  check(count === n);
  try {
    return JSON.parse(new TextDecoder('utf8',{fatal:true}).decode(Buffer.concat(pieces)));
  } catch {
    throw error('invalid_request');
  }
}
function send(res,status,obj) {
  if (res.destroyed || res.writableEnded) return;
  const body = Buffer.from(JSON.stringify(obj));
  if (body.length > 2*1024*1024) throw error('capacity');
  res.writeHead(status,{'Content-Type':'application/json; charset=utf-8', 'Cache-Control':'no-store',
    'X-Content-Type-Options':'nosniff', 'Content-Length':body.length});
  res.end(body);
}
function safeAgents(list,grant,allowExtensions) {
  check(Array.isArray(list),'unavailable');
  return grant.agents.map(id => {
    const item = list.find(row => row.id === id);
    const inheritsExtensions = item?.inheritsExtensions === true;
    const available = item?.available === true && (!inheritsExtensions || allowExtensions);
    const version = available && typeof item.version === 'string' && /^[\w .+-]{1,64}$/.test(item.version)
      ? item.version : '';
    return {id, name:name(item?.name || id), version, available, inheritsExtensions};
  });
}
function info(label,grant,hostId,headless,initial) {
  return {hostId, name:label, platform:process.platform, arch:process.arch, workspaceId:grant.workspaceId,
    cwd:grant.cwd, agents:grant.agents, permissions:grant.permissions, version:1,
    terminal:!headless && grant.permissions.includes('terminal'),
    capabilities:['chat','resume','cancel','approval',...grant.permissions.filter(p =>
      p !== 'chat' && !(headless && !forAgent(p)))],
    // 信任工作区仅允许沿用原有设置。实际是否需要扩展由本次授权的各适配器声明。
    inheritsExtensions:grant.trust && initial.some(row => row.inheritsExtensions && grant.agents.includes(row.id)),
    uptimeSeconds:Math.floor(process.uptime()), memoryBytes:process.memoryUsage().rss};
}
// 系统主机名可能含很长的域后缀。显示名缩短不影响设备 ID 和证书校验。
function defaultLabel() {
  try {
    const host = os.hostname();
    return name(host.length > 64 ? host.split('.')[0] : host);
  } catch {
    return '我的电脑';
  }
}
async function startHost({
  root=storageRoot(), address='127.0.0.1', port=48428, dir, agents=['CODEX'], permissions=['chat'],
  label=defaultLabel(), allowExtensions=false, now=Date.now,
  adapters=require('./adapters.cjs'), newSessions=require('./sessions.cjs').createSessions,
  newFiles, newMaintenance=createMaintenance, newTerminal=createTerminal,
  headless=false, foreground=false, beforeListen, change=()=>{},
}) {
  standardUser();
  check(net.isIP(address) && !address.includes('%') && address !== '0.0.0.0' && address !== '::');
  check(Number.isInteger(port) && port >= 0 && port <= 65535);
  check(typeof dir === 'string' && typeof allowExtensions === 'boolean' &&
    typeof headless === 'boolean' && typeof foreground === 'boolean');
  label = name(label);
  root = privateDir(root);
  const {hostId,fingerprint,options} = identity(root);
  const selected = policy({root,dir,agents,permissions});
  // 配对邀请逐台选择终端权限，不能随普通设备的静态项目权限一起签发。
  const grant = Object.freeze({...selected, trust:allowExtensions,
    permissions:Object.freeze(selected.permissions.filter(p=>p!=='terminal'))});
  const fileLimits = grant.permissions.includes('files.read') ? require('./files.cjs').fileLimits(root,grant.cwd) : null;
  check(!grant.permissions.includes('files.write') || fileLimits?.sameVolume,'unsupported');
  const fresh = () => {
    const w = workspace(root, grant.cwd);
    check(w.cwd === grant.cwd && w.workspaceId === grant.workspaceId,'stale');
  };
  let inventory, generation=0;
  const probes = new Map();
  function invalidate() {
    generation++;
    inventory = null;
    probes.clear();
  }
  // 同一电脑和同一次授权内，清单与新会话共享正在查询的助手。已结束的结果不缓存。
  function probeAgent(id) {
    if (probes.has(id)) return probes.get(id);
    const scope = {...grant,agents:[id]};
    const probe = Promise.resolve().then(() => adapters.discover(scope,root))
      .then(list => safeAgents(list,scope,allowExtensions)[0]).finally(() => {
        if (probes.get(id) === probe) probes.delete(id);
      });
    probes.set(id,probe);
    return probe;
  }
  async function discover(only) {
    fresh();
    const current=generation;
    // 发消息只等目标助手。完整清单同时被多台手机读取时，也不重复查询已先返回的助手。
    if (!only && !inventory) {
      const list = Promise.all(grant.agents.map(probeAgent)).finally(() => {
        if (inventory === list) inventory = null;
      });
      inventory = list;
    }
    const rows = only ? [await probeAgent(only)] : await inventory;
    // 新版本已发布或专用渠道变更时，旧请求不能覆盖新的检测结果。
    return generation === current ? rows : discover(only);
  }
  const initial = await discover();
  // 工作区和信任范围在电脑上选择，手机不能通过别的请求放宽。
  check(initial.every(item => !item.inheritsExtensions || allowExtensions),'forbidden');
  check(initial.some(item => item.available) || (!headless && grant.permissions.includes('install') &&
    initial.some(item=>managedStatus(root,item.id).maintainable)),'unavailable');
  const launch = async args => {
    check(args.cwd === grant.cwd && args.workspaceId === grant.workspaceId &&
      grant.agents.includes(args.agentId) && args.permissions.every(p => forAgent(p) && grant.permissions.includes(p)), 'forbidden');
    const wallet = apiKeys.supported(args.agentId) ? apiKeys.store(process.env,args.agentId) : null;
    const permit = wallet?.current();
    check((await discover(args.agentId))[0].available,'unsupported');
    check(wallet?.current() === permit, 'unavailable');
    fresh();
    return adapters.launch(args,root);
  };
  const sessions = newSessions({root,hostId,launch,now});
  const unwatch = apiKeys.observe(process.env,id => {
    if (!grant.agents.includes(id)) return;
    invalidate();
    return sessions.resetAgent(id);
  });
  const inflight = new Map();
  let access,files,maintenance,terminal,terminalStopping,server,presence,ending=false;
  const interactive = foreground && !headless;
  const terminalEnabled = () => interactive && !ending && terminal?.available===true;
  function makeTerminal(enabled) {
    let instance;
    instance = newTerminal({root,hostId,enabled,foreground:interactive,now,
      authorized:(deviceId,revision,workspaceId,cwd)=>instance===terminal && terminalEnabled() &&
        access.canTerminal(deviceId,revision,workspaceId,cwd),
      change:job=>{ if (instance===terminal && !ending) return change('terminal',job); }});
    return instance;
  }
  function enableTerminal() {
    check(interactive && !ending,'unavailable');
    check(!terminalStopping,'busy');
    if (!terminalEnabled()) terminal=makeTerminal(true);
    return terminal;
  }
  function disableTerminal() {
    check(!ending,'unavailable');
    access.cancelTerminalInvite();
    return terminalStopping ??= terminal.close().finally(()=>{terminalStopping=null;});
  }
  async function agentsFor(deviceId,permit,issuedPermissions) {
    const rows=await discover();
    if (!issuedPermissions.includes('install')) return rows;
    const enabled=permit.permissions.includes('install') && !headless;
    return rows.map(row=>{
      const {maintainable,managedVersion}=managedStatus(root,row.id);
      return {...row,maintainable:enabled && maintainable,managedVersion,
        maintenance:enabled ? maintenance.latest(deviceId,row.id,permit) : null};
    });
  }
  async function revoke(id) {
    check(!ending,'unavailable');
    const removed = access.revoke(id);
    if (removed) {
      presence?.recheck();
      for (const [abort,owner] of inflight) if (owner === id) abort.abort();
      await Promise.all([sessions.revoke(id),files?.revoke(id),maintenance?.revoke(id),terminal?.revoke(id)]);
      change('revoked');
    }
    return removed;
  }
  async function command(request,header,interrupt) {
    if (request.method === 'host.pair') {
      check(header === undefined);
      const device = access.pair(request.params);
      change('paired');
      return envelope(request,{...info(label,{...grant,permissions:device.permissions},hostId,headless,initial),...device});
    }
    const {deviceId,grant:permit,issuedPermissions} = access.authorize(header);
    if (request.method === 'host.revoke') {
      return envelope(request,{revoked:await revoke(deviceId)});
    }
    check([...inflight.values()].filter(d => d === deviceId).length < 16,'capacity');
    inflight.set(interrupt,deviceId);
    let answer;
    if (request.method === 'host.info') {
      answer = envelope(request,{...info(label,permit,hostId,headless,initial),permissions:issuedPermissions,
        ...(permit.permissions.includes('terminal') && !issuedPermissions.includes('terminal')
          ? {terminalDeviceId:deviceId} : {}),
        revision:permit.revision,fileLimits,sessionArchive:permit.permissions.includes('chat')});
    } else if (request.method === 'host.agents') {
      answer = envelope(request,{agents:await agentsFor(deviceId,permit,issuedPermissions)});
    } else if (request.method.startsWith('agents.')) {
      check(permit.permissions.includes('install') && permit.agents.includes(request.agentId),'forbidden');
      check(maintenance && !headless,'unavailable');
      answer = await maintenance.dispatch(deviceId,request,permit,interrupt.signal);
    } else if (request.method.startsWith('terminal.')) {
      check(permit.permissions.includes('terminal'),'forbidden');
      check(terminalEnabled(),'unavailable');
      const instance=terminal;
      answer = await instance.dispatch(deviceId,request,permit,interrupt.signal);
      check(instance===terminal && terminalEnabled(),'cancelled');
    } else if (request.method.startsWith('files.')) {
      const writing = request.method.startsWith('files.upload.');
      check(files && permit.permissions.includes(writing ? 'files.write' : 'files.read'),'forbidden');
      answer = await files.dispatch(deviceId,request,permit,interrupt.signal);
    } else {
      // 终端与维护只授予配对设备，切换开关不改变对话绑定范围。
      const chatGrant={...permit,permissions:permit.permissions.filter(forAgent)};
      answer = await sessions.dispatch(deviceId,request,chatGrant,interrupt.signal);
    }
    // 离线不取消已接收的回合。撤权后不能读取正在返回的响应。
    check(!ending && !interrupt.signal.aborted,'cancelled');
    const current=access.authorize(header).grant;
    check(current.revision === permit.revision,'forbidden');
    if (request.method.startsWith('terminal.')) check(current.permissions.includes('terminal'),'forbidden');
    return answer;
  }
  const tasks = new Set();
  async function handle(req,res) {
    const interrupt = new AbortController();
    const stop = () => { if (!res.writableEnded) interrupt.abort(); };
    res.once('close',stop);
    let r;
    try {
      check(!ending && tasks.size < 64,'capacity');
      r = validate(await payload(req),hostId);
      check(!ending && !interrupt.signal.aborted,'cancelled');
      send(res,200,await command(r,req.headers.authorization,interrupt));
    } catch (e) {
      const code = typeof e?.code === 'string' && Object.hasOwn(statuses,e.code) ? e.code : 'internal';
      // 不能回显原始错误、HTTP 报头、口令或无法校验的输入。
      const target = r || {hostId,agentId:'',sessionId:'',taskId:'',id:'invalid',seq:0};
      send(res,statuses[code],{...envelope(target),error:{code}});
    } finally {
      inflight.delete(interrupt);
      res.off('close',stop);
    }
  }
  let closing;
  async function finish() {
    ending = true;
    const withdrawn = presence?.stop();
    unwatch();
    const stopped = server?.listening ? new Promise(resolve => server.close(resolve)) : undefined;
    server?.closeAllConnections();
    for (const ac of inflight.keys()) ac.abort();
    const maintenanceStopped = maintenance?.close();
    const terminalStopped = terminal?.close();
    await Promise.allSettled([...tasks]);
    try { await Promise.all([sessions.close(),files?.close(),maintenanceStopped,terminalStopped,stopped,withdrawn]); }
    finally { access?.close(); }
  }
  function close() { return closing ??= finish(); }
  try {
    access = createAccess({root,hostId,fingerprint,grant,now,terminalEnabled});
    terminal = makeTerminal(interactive && selected.permissions.includes('terminal'));
    if (!headless) {
      maintenance = newMaintenance({root,hostId,now,
        authorized:(deviceId,revision,agentId)=>!ending && access.canMaintain(deviceId,revision,agentId),
        change:job=>{
          if (job.state==='ready') invalidate();
          return change('maintenance',job);
        }});
    }
    if (grant.permissions.some(s => s.startsWith('files.'))) {
      files = (newFiles || require('./files.cjs').createFiles)({root,hostId,now});
    }
    server = https.createServer({...options, requestTimeout:15000, headersTimeout:10000,
      maxHeaderSize:8192, keepAliveTimeout:5000, handshakeTimeout:10000},(req,res) => {
      const pending = handle(req,res).catch(() => res.destroy());
      tasks.add(pending);
      pending.finally(() => tasks.delete(pending));
    });
    server.maxConnections = 80;
    server.setTimeout(45000,s => s.destroy());
    server.on('clientError',(_,s) => s.destroy());
    // 仅本机入口传入同步核对函数。先完成最后一次检查，再绑定这一个地址。
    beforeListen?.(initial);
    server.listen({host:address,port,exclusive:true});
    await once(server,'listening');
    port = server.address().port;
    // 前台菜单专用，不向 RPC 注册，也不改变 HTTPS 监听或配对范围。
    if (interactive) presence=createPresence({address,port,paired:()=>{
      const live=server.address();
      return !ending && server.listening && live?.address===address && live.port===port && access.hasCurrentPairing();
    }});
    return {hostId, address, port, fingerprint, grant, initial, close, revoke, maintenance, presence,
      get terminal(){return terminal;},enableTerminal,disableTerminal,
      allowTerminal:id=>{
        check(terminalEnabled() && !terminalStopping && server.listening,'unavailable');
        access.allowTerminal(id);
      },
      stats:() => sessions.stats(),
      devices:() => access.list(),
      pair:({terminal=false}={}) => {
        check(!headless && !ending && server.listening,'unavailable');
        return access.issue(address,port,{terminal});
      }};
  } catch (e) {
    await close();
    throw e;
  }
}

module.exports = {startHost,defaultLabel};
