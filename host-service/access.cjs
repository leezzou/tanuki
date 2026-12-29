'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
const {DatabaseSync} = require('node:sqlite');
const path = require('node:path');
const {check, name, token, hash, randomUUID, opaque, isUuid, pairingLink} = require('./protocol.cjs');
const {workspace} = require('./identity.cjs');

function createAccess({root, hostId, fingerprint, grant, now = Date.now,
  terminalEnabled = () => grant.permissions.includes('terminal')}) {
  const db = new DatabaseSync(path.join(root,'devices.db'));
  db.exec('PRAGMA trusted_schema=OFF; PRAGMA synchronous=FULL; CREATE TABLE IF NOT EXISTS device ('+
    'id TEXT PRIMARY KEY, name TEXT NOT NULL, digest TEXT UNIQUE NOT NULL, revision TEXT NOT NULL,'+
    'scope TEXT NOT NULL, created INTEGER NOT NULL, revoked INTEGER)');
  const scopeFor = permissions => hash(JSON.stringify([hostId, fingerprint, grant.workspaceId, grant.trust,
    [...grant.agents].sort(), [...permissions].sort()]));
  // 保持原签发摘要算法。两个开关独立变化时不提升旧授权，其余任何范围变化仍需重新配对。
  const baseline = grant.permissions.filter(p=>p!=='install' && p!=='terminal');
  const scopes = new Map();
  for (const extra of [[],['install'],['terminal'],['install','terminal']]) {
    const permissions = Object.freeze([...baseline,...extra]);
    scopes.set(scopeFor(permissions),permissions);
  }
  // 电脑前台对已有手机的单独许可只保存在内存里。每次仍核对原配对、项目和签发修订。
  const temporary = new Map();
  function livePermissions(issued,deviceId,revision) {
    const live=issued.filter(p=>p!=='terminal' && grant.permissions.includes(p));
    if (terminalEnabled()===true && (issued.includes('terminal') || temporary.get(deviceId)===revision)) {
      live.push('terminal');
    }
    return Object.freeze(live);
  }
  let invitation = null;
  const ensureScope = () => {
    const live = workspace(root,grant.cwd);
    check(live.cwd === grant.cwd && live.workspaceId === grant.workspaceId,'stale');
  };
  function issue(address, port, {terminal=false}={}) {
    ensureScope();
    check(typeof terminal==='boolean');
    check(!terminal || terminalEnabled()===true,'unavailable');
    const invite = token();
    const link = pairingLink({hostId,fingerprint,invite,address,port});
    // 邀请固定签发范围。开启终端不会改变尚未使用的普通二维码。
    const permissions=Object.freeze([...grant.permissions.filter(p=>p!=='terminal'),...(terminal?['terminal']:[])]);
    invitation = {digest:hash(invite), expires:now()+180000,permissions};
    return {link, expires:invitation.expires};
  }
  function pair({invite, name:label}) {
    const at = now();
    const display = name(label);
    check(opaque(invite) && invitation && hash(invite) === invitation.digest && invitation.expires > at,'forbidden');
    const {permissions}=invitation;
    invitation = null;
    check(!permissions.includes('terminal') || terminalEnabled()===true,'forbidden');
    ensureScope();
    check(db.prepare('SELECT count(*) AS n FROM device WHERE revoked IS NULL').get().n < 32,'capacity');
    const secret = token();
    const deviceId = randomUUID();
    const revision = randomUUID();
    db.prepare('INSERT INTO device(id,name,digest,revision,scope,created) VALUES(?,?,?,?,?,?)')
      .run(deviceId,display,hash(secret),revision,scopeFor(permissions),at);
    return {deviceId, secret, revision, permissions};
  }
  function authorize(header) {
    const m = typeof header === 'string' && /^Bearer ([a-f0-9-]{36})\.([\w-]{43})$/.exec(header);
    check(m && isUuid(m[1]),'forbidden');
    const rec = db.prepare('SELECT revision,scope FROM device WHERE id=? AND digest=? AND revoked IS NULL')
      .get(m[1],hash(m[2]));
    check(rec,'forbidden');
    const issuedPermissions = scopes.get(rec.scope);
    check(issuedPermissions,'stale');
    ensureScope();
    // 临时许可只用于本次服务中的终端操作，手机核对的原始授权和修订号不变。
    const permissions = livePermissions(issuedPermissions,m[1],rec.revision);
    return {deviceId:m[1], issuedPermissions, grant:{...grant,permissions,revision:rec.revision}};
  }
  // 审批与后台发布时重新查授权记录，不保存 HTTP 头或设备口令。
  function can(deviceId,revision,permission) {
    ensureScope();
    const row=db.prepare('SELECT scope FROM device WHERE id=? AND revision=? AND revoked IS NULL')
      .get(deviceId,revision);
    const issued=scopes.get(row?.scope);
    return !!issued && livePermissions(issued,deviceId,revision).includes(permission);
  }
  function canMaintain(deviceId,revision,agentId) {
    return grant.agents.includes(agentId) && can(deviceId,revision,'install');
  }
  function canTerminal(deviceId,revision,workspaceId,cwd) {
    return grant.workspaceId===workspaceId && grant.cwd===cwd && can(deviceId,revision,'terminal');
  }
  // 仅供电脑本地前台确认流程使用，未注册为网络方法。
  function allowTerminal(deviceId) {
    check(terminalEnabled()===true,'unavailable');
    check(isUuid(deviceId));
    ensureScope();
    const row=db.prepare('SELECT scope,revision FROM device WHERE id=? AND revoked IS NULL').get(deviceId);
    check(row,'not_found');
    const issued=scopes.get(row.scope);
    check(issued,'stale');
    if (!issued.includes('terminal')) temporary.set(deviceId,row.revision);
  }
  function cancelTerminalInvite() {
    temporary.clear();
    if (invitation?.permissions.includes('terminal')) invitation=null;
  }
  function revoke(id) {
    check(isUuid(id));
    temporary.delete(id);
    return db.prepare('UPDATE device SET revoked=?,digest=id WHERE id=? AND revoked IS NULL').run(now(),id).changes === 1;
  }
  // 附近找回只需要判断当前工作区是否还有可用授权，不读取设备名、设备标识或口令。
  function hasCurrentPairing() {
    ensureScope();
    return db.prepare('SELECT 1 FROM device WHERE revoked IS NULL AND scope IN (?,?,?,?) LIMIT 1')
      .get(...scopes.keys())!==undefined;
  }
  function list() {
    return db.prepare('SELECT id,name,created FROM device WHERE revoked IS NULL ORDER BY created,id').all();
  }
  return {issue,pair,authorize,canMaintain,canTerminal,allowTerminal,cancelTerminalInvite,revoke,list,hasCurrentPairing,
    close(){ invitation = null; temporary.clear(); db.close(); }};
}
module.exports = {createAccess};
