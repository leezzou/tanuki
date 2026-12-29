'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
const {DatabaseSync} = require('node:sqlite');
const path = require('node:path');
const {check, name, token, hash, randomUUID, opaque, isUuid, pairingLink} = require('./protocol.cjs');
const {workspace} = require('./identity.cjs');

function createAccess({root, hostId, fingerprint, grant, now = Date.now}) {
  const db = new DatabaseSync(path.join(root,'devices.db'));
  db.exec('PRAGMA trusted_schema=OFF; PRAGMA synchronous=FULL; CREATE TABLE IF NOT EXISTS device ('+
    'id TEXT PRIMARY KEY, name TEXT NOT NULL, digest TEXT UNIQUE NOT NULL, revision TEXT NOT NULL,'+
    'scope TEXT NOT NULL, created INTEGER NOT NULL, revoked INTEGER)');
  const scopeFor = permissions => hash(JSON.stringify([hostId, fingerprint, grant.workspaceId, grant.trust,
    [...grant.agents].sort(), [...permissions].sort()]));
  const scope = scopeFor(grant.permissions);
  // 只允许维护开关变化。电脑目录、助手、扩展信任和文件授权变更仍需重新配对。
  const alternate = Object.freeze(grant.permissions.includes('install') ?
    grant.permissions.filter(p=>p!=='install') : [...grant.permissions,'install']);
  const alternateScope = scopeFor(alternate);
  let invitation = null;
  const ensureScope = () => {
    const live = workspace(root,grant.cwd);
    check(live.cwd === grant.cwd && live.workspaceId === grant.workspaceId,'stale');
  };
  function issue(address, port) {
    ensureScope();
    const invite = token();
    const link = pairingLink({hostId,fingerprint,invite,address,port});
    invitation = {digest:hash(invite), expires:now()+180000};
    return {link, expires:invitation.expires};
  }
  function pair({invite, name:label}) {
    const at = now();
    const display = name(label);
    check(opaque(invite) && invitation && hash(invite) === invitation.digest && invitation.expires > at,'forbidden');
    invitation = null;
    ensureScope();
    check(db.prepare('SELECT count(*) AS n FROM device WHERE revoked IS NULL').get().n < 32,'capacity');
    const secret = token();
    const deviceId = randomUUID();
    const revision = randomUUID();
    db.prepare('INSERT INTO device(id,name,digest,revision,scope,created) VALUES(?,?,?,?,?,?)')
      .run(deviceId,display,hash(secret),revision,scope,at);
    return {deviceId, secret, revision};
  }
  function authorize(header) {
    const m = typeof header === 'string' && /^Bearer ([a-f0-9-]{36})\.([\w-]{43})$/.exec(header);
    check(m && isUuid(m[1]),'forbidden');
    const rec = db.prepare('SELECT revision,scope FROM device WHERE id=? AND digest=? AND revoked IS NULL')
      .get(m[1],hash(m[2]));
    check(rec,'forbidden');
    const issuedPermissions = rec.scope === scope ? grant.permissions : rec.scope === alternateScope ? alternate : null;
    check(issuedPermissions,'stale');
    ensureScope();
    // 原配对范围只供手机核对。实际授权取交集，两侧任一没有 install 都不能发起申请。
    const permissions = Object.freeze(grant.permissions.filter(p=>issuedPermissions.includes(p)));
    return {deviceId:m[1], issuedPermissions, grant:{...grant,permissions,revision:rec.revision}};
  }
  // 审批与后台发布时重新查授权记录，不保存 HTTP 头或设备口令。
  function canMaintain(deviceId,revision,agentId) {
    if (!grant.permissions.includes('install') || !grant.agents.includes(agentId)) return false;
    ensureScope();
    return !!db.prepare('SELECT 1 FROM device WHERE id=? AND revision=? AND scope=? AND revoked IS NULL')
      .get(deviceId,revision,scope);
  }
  function revoke(id) {
    check(isUuid(id));
    return db.prepare('UPDATE device SET revoked=?,digest=id WHERE id=? AND revoked IS NULL').run(now(),id).changes === 1;
  }
  function list() {
    return db.prepare('SELECT id,name,created FROM device WHERE revoked IS NULL ORDER BY created,id').all();
  }
  return {issue,pair,authorize,canMaintain,revoke,list,close(){ invitation = null; db.close(); }};
}
module.exports = {createAccess};
