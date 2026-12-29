'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
const https = require('node:https');
const net = require('node:net');
const os = require('node:os');
const {TextDecoder} = require('node:util');
const {once} = require('node:events');
const protocol = require('./protocol.cjs');
const {statuses, check, name, knownAgents, validate, envelope, error} = protocol;
const {standardUser,storageRoot,privateDir,identity,workspace} = require('./identity.cjs');
const {createAccess} = require('./access.cjs');

const allowed = ['chat','files.read','files.write'];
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
function info(label,grant,hostId) {
  return {hostId, name:label, platform:process.platform, arch:process.arch, workspaceId:grant.workspaceId,
    cwd:grant.cwd, agents:grant.agents, permissions:grant.permissions, version:1,
    capabilities:['chat','resume','cancel','approval',...grant.permissions.filter(p => p !== 'chat')],
    inheritsExtensions:grant.trust && grant.agents.some(id => id !== 'CLAUDE'), uptimeSeconds:Math.floor(process.uptime()), memoryBytes:process.memoryUsage().rss};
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
  newFiles, change=()=>{},
}) {
  standardUser();
  check(net.isIP(address) && !address.includes('%') && address !== '0.0.0.0' && address !== '::');
  check(Number.isInteger(port) && port >= 0 && port <= 65535);
  check(typeof dir === 'string' && typeof allowExtensions === 'boolean');
  label = name(label);
  root = privateDir(root);
  const {hostId,fingerprint,options} = identity(root);
  const grant = Object.freeze({...policy({root, dir, agents, permissions}), trust:allowExtensions});
  const fileLimits = grant.permissions.includes('files.read') ? require('./files.cjs').fileLimits(root,grant.cwd) : null;
  check(!grant.permissions.includes('files.write') || fileLimits?.sameVolume,'unsupported');
  const fresh = () => {
    const w = workspace(root, grant.cwd);
    check(w.cwd === grant.cwd && w.workspaceId === grant.workspaceId,'stale');
  };
  let inventory;
  async function discover() {
    fresh();
    if (!inventory) {
      inventory = Promise.resolve().then(() => adapters.discover(grant))
        .then(list => safeAgents(list,grant,allowExtensions)).finally(() => { inventory = null; });
    }
    return inventory;
  }
  const initial = await discover();
  // 工作区和信任范围在电脑上选择，手机不能通过别的请求放宽。
  check(initial.every(item => !item.inheritsExtensions || allowExtensions),'forbidden');
  check(initial.some(item => item.available),'unavailable');
  const launch = async args => {
    check(args.cwd === grant.cwd && args.workspaceId === grant.workspaceId &&
      grant.agents.includes(args.agentId) && args.permissions.every(p => grant.permissions.includes(p)), 'forbidden');
    check((await discover()).some(a => a.id === args.agentId && a.available),'unsupported');
    fresh();
    return adapters.launch(args);
  };
  const sessions = newSessions({root,hostId,launch,now});
  const inflight = new Map();
  let access,files,server,ending=false;
  async function revoke(id) {
    check(!ending,'unavailable');
    const removed = access.revoke(id);
    if (removed) {
      for (const [abort,owner] of inflight) if (owner === id) abort.abort();
      await Promise.all([sessions.revoke(id),files?.revoke(id)]);
      change('revoked');
    }
    return removed;
  }
  async function command(request,header,interrupt) {
    if (request.method === 'host.pair') {
      check(header === undefined);
      const device = access.pair(request.params);
      change('paired');
      return envelope(request,{...info(label,grant,hostId),...device});
    }
    const {deviceId,grant:permit} = access.authorize(header);
    if (request.method === 'host.revoke') {
      return envelope(request,{revoked:await revoke(deviceId)});
    }
    check([...inflight.values()].filter(d => d === deviceId).length < 16,'capacity');
    inflight.set(interrupt,deviceId);
    let answer;
    if (request.method === 'host.info') answer = envelope(request,{...info(label,permit,hostId),revision:permit.revision,fileLimits});
    else if (request.method === 'host.agents') answer = envelope(request,{agents:await discover()});
    else if (request.method.startsWith('files.')) {
      const writing = request.method.startsWith('files.upload.');
      check(files && permit.permissions.includes(writing ? 'files.write' : 'files.read'),'forbidden');
      answer = await files.dispatch(deviceId,request,permit,interrupt.signal);
    } else answer = await sessions.dispatch(deviceId,request,permit,interrupt.signal);
    // 离线不取消已接收的回合。撤权后不能读取正在返回的响应。
    check(!ending && !interrupt.signal.aborted,'cancelled');
    check(access.authorize(header).grant.revision === permit.revision,'forbidden');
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
    const stopped = server?.listening ? new Promise(resolve => server.close(resolve)) : undefined;
    server?.closeAllConnections();
    for (const ac of inflight.keys()) ac.abort();
    await Promise.allSettled([...tasks]);
    try { await Promise.all([sessions.close(),files?.close(),stopped]); }
    finally { access?.close(); }
  }
  function close() { return closing ??= finish(); }
  try {
    access = createAccess({root,hostId,fingerprint,grant,now});
    if (permissions.some(s => s.startsWith('files.'))) {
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
    server.listen({host:address,port,exclusive:true});
    await once(server,'listening');
    port = server.address().port;
    return {hostId, address, port, fingerprint, grant, initial, close, revoke,
      stats:() => sessions.stats(),
      devices:() => access.list(),
      pair:() => {
        check(!ending && server.listening,'unavailable');
        return access.issue(address,port);
      }};
  } catch (e) {
    await close();
    throw e;
  }
}

module.exports = {startHost};
