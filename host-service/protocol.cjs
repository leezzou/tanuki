'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 连接级请求和会话请求使用同一种信封。这里不接收自由命令、登录材料或计费参数。
const {randomUUID, randomBytes, createHash} = require('node:crypto');
const {isIP} = require('node:net');
const statuses = Object.freeze({
  invalid_request:400, forbidden:403, not_found:404, conflict:409, busy:409,
  stale:410, capacity:429, cancelled:409, unavailable:503, unsupported:422, internal:500,
});
const fields = ['v','hostId','agentId','sessionId','taskId','id','seq','method','params'];
const spec = Object.freeze({
  'host.pair':['invite','name'], 'host.info':[], 'host.agents':[], 'host.revoke':[],
  'agents.request':['action'], 'agents.status':['jobId'], 'agents.cancel':['jobId'],
  'terminal.list':['workspaceId'], 'terminal.request':['workspaceId','cols','rows'],
  'terminal.attach':['workspaceId','terminalId','expectedEpoch'],
  'terminal.read':['workspaceId','terminalId','epoch','after','waitMs'],
  'terminal.write':['workspaceId','terminalId','epoch','inputSeq','data'],
  'terminal.resize':['workspaceId','terminalId','epoch','inputSeq','cols','rows'],
  'terminal.close':['workspaceId','terminalId','epoch'],
  'files.list':['workspaceId','path','limit','cursor'],
  'files.read':['workspaceId','path','offset','limit','version'],
  'files.upload.begin':['workspaceId','path','size','sha256'],
  'files.upload.status':['workspaceId','uploadId'],
  'files.upload.chunk':['workspaceId','uploadId','offset','data'],
  'files.upload.finish':['workspaceId','uploadId'],
  'files.upload.cancel':['workspaceId','uploadId'],
  'sessions.page':['archived','after','limit'],
  'session.archive':['expectedSeq'], 'session.restore':['expectedSeq'],
  'sessions.list':['cursor','waitMs'], 'session.create':['workspaceId'], 'session.events':['waitMs','limit'],
  'task.send':['text','expectedSeq'], 'task.cancel':[], 'session.close':[], 'approval.respond':['approvalId','decision'],
});
const knownAgents = Object.freeze(['CODEX','CLAUDE','GEMINI','OPENCODE','ANTIGRAVITY','QWEN','GOOSE','PI']);
const isUuid = value => typeof value === 'string' &&
  /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(value);
const opaque = value => typeof value === 'string' && /^[A-Za-z0-9_-]{43}$/.test(value);
const token = () => randomBytes(32).toString('base64url');
const hash = value => createHash('sha256').update(value).digest('base64url');
const error = code => Object.assign(new Error(code), {code});
function check(ok, code = 'invalid_request') {
  if (!ok) throw error(code);
}
function object(value, allow) {
  return !!value && typeof value === 'object' && !Array.isArray(value) &&
    Object.keys(value).every(key => allow.includes(key));
}
function name(label, max = 64) {
  check(typeof label === 'string' && label.length <= max && label.trim().length &&
    !/[\p{Cc}\p{Cf}\p{Cs}]/u.test(label));
  return label.trim();
}
function validate(r, hostId) {
  check(object(r, fields) && r.v === 1 && isUuid(r.hostId));
  check(r.hostId === hostId, 'forbidden');
  for (const key of ['agentId','sessionId','taskId','id']) {
    check(typeof r[key] === 'string' && /^[\w.-]{0,128}$/.test(r[key]));
  }
  check(r.id && Number.isSafeInteger(r.seq) && r.seq >= 0 && typeof r.method === 'string');
  check(Object.hasOwn(spec, r.method), 'unsupported');
  check(object(r.params, spec[r.method]));
  if (r.method.startsWith('host.') || r.method.startsWith('files.') || r.method.startsWith('terminal.') ||
      r.method === 'sessions.list' || r.method === 'sessions.page') {
    check(!r.agentId && !r.sessionId && !r.taskId && r.seq === 0);
  }
  if (r.method === 'sessions.page') {
    const p=r.params;
    check(typeof p.archived === 'boolean' &&
      (!Object.hasOwn(p,'after') || isUuid(p.after)) &&
      (!Object.hasOwn(p,'limit') || (Number.isSafeInteger(p.limit) && p.limit >= 1 && p.limit <= 64)));
  }
  if (r.method === 'session.archive' || r.method === 'session.restore') {
    check(r.agentId && r.sessionId && !r.taskId && r.seq === 0 &&
      Number.isSafeInteger(r.params.expectedSeq) && r.params.expectedSeq >= 0);
  }
  if (r.method.startsWith('agents.')) {
    check(knownAgents.includes(r.agentId) && !r.sessionId && !r.taskId && r.seq === 0);
    check(r.method === 'agents.request'
      ? ['install','update'].includes(r.params.action) : isUuid(r.params.jobId));
  }
  return r;
}
function envelope(r, result) {
  const {hostId,agentId,sessionId,taskId,id,seq} = r;
  return {v:1, hostId, agentId, sessionId, taskId, id, seq, result};
}
function pairingLink({hostId, address, port, fingerprint, invite}) {
  check(isUuid(hostId) && opaque(fingerprint) && opaque(invite));
  check(isIP(address) && !address.includes('%') && address !== '0.0.0.0' && address !== '::');
  check(Number.isInteger(port) && port > 0 && port <= 65535);
  const target = isIP(address) === 6 ? '[' + address + ']' : address;
  // 一次性邀请只在本地二维码或主动复制的片段中，不能进入服务器 URL。
  return 'douya-host://'+target+':'+port+'/v1/'+hostId+'#'+fingerprint+'.'+invite;
}
module.exports = {statuses, check, name, knownAgents, isUuid, opaque, token, hash, randomUUID, error,
  validate, envelope, pairingLink};
