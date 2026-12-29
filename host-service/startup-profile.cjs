// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// 只保存本机操作者确认过的启动范围。这里不读取或写入任何配对、证书和会话数据库。
const fs = require('node:fs');
const path = require('node:path');
const {isIP} = require('node:net');
const {check,knownAgents,name,opaque,randomUUID} = require('./protocol.cjs');
const {workspace} = require('./identity.cjs');

const keys = ['version','dir','workspaceId','label','agents','permissions','address','port','allowExtensions'];
const allowed = ['chat','files.read','files.write','install'];
const limit = 32768;
const hidden = /[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]/u;
const windows = process.platform === 'win32';

function localAddress(address) {
  if (typeof address !== 'string' || address.includes('%')) return false;
  if (isIP(address) === 6) return address === '::1' || /^f[cd][0-9a-f]{2}:/i.test(address);
  if (isIP(address) !== 4) return false;
  const [a,b] = address.split('.').map(Number);
  return address === '127.0.0.1' || a === 10 || (a === 172 && b >= 16 && b <= 31) ||
    (a === 192 && b === 168) || (a === 100 && b >= 64 && b <= 127);
}

function checkRecord(record) {
  check(record && Object.keys(record).length === keys.length && keys.every(key=>Object.hasOwn(record,key)));
  const {version,dir,workspaceId,label,agents,permissions,address,port,allowExtensions} = record;
  check(version === 1 && typeof dir === 'string' && path.isAbsolute(dir) && !hidden.test(dir) &&
    Buffer.byteLength(dir) <= 4096 && opaque(workspaceId));
  check(name(label) === label && !hidden.test(label) && typeof allowExtensions === 'boolean');
  check(localAddress(address) && Number.isInteger(port) && port > 0 && port <= 65535);
  for (const [items, options] of [[agents,knownAgents],[permissions,allowed]]) {
    check(Array.isArray(items) && items.length > 0 && items.length <= options.length &&
      items.length === new Set(items).size && items.every(x=>options.includes(x)));
    Object.freeze(items);
  }
  check(permissions.includes('chat') && (!permissions.includes('files.write') || permissions.includes('files.read')));
  return Object.freeze(record);
}

function checkProject(root,config) {
  const found = workspace(root,config.dir);
  check(found.cwd === config.dir && found.workspaceId === config.workspaceId,'stale');
}

// 启动前的选择和监听成功后的实际授权必须一致。终端授权只属于本次前台运行。
function checkStarted(config,server) {
  const {grant,address,port} = server;
  const same = (a,b) => a.length === b.length && a.every(x=>b.includes(x));
  check(address === config.address && port === config.port && grant.trust === config.allowExtensions &&
    grant.cwd === config.dir && grant.workspaceId === config.workspaceId &&
    same(grant.agents,config.agents) && same(grant.permissions,config.permissions.filter(x=>x!=='terminal')),'stale');
  checkProject(config.root,config);
}

// 只操作固定文件。私有目录由入口核实，Windows 继承目录的当前用户 ACL。
function inspect(st) {
  if (!st) return '';
  check(st.isFile() && st.nlink === 1n &&
    (windows || (st.uid === BigInt(process.getuid()) && !(st.mode & 0o077n))),'forbidden');
  // Windows 核对私有目录时可能刷新继承的 ACL，不能把权限核对误判成内容变动。
  return [st.dev,st.ino,st.size,st.mtimeNs,windows?st.birthtimeNs:st.ctimeNs].join(':');
}

function directoryId(root) {
  const st=fs.lstatSync(root,{bigint:true});
  check(st.isDirectory() && (windows || (st.uid===BigInt(process.getuid()) && !(st.mode & 0o077n))),'forbidden');
  return [st.dev,st.ino].join(':');
}

function startupProfile(root) {
  const file = path.join(root,'startup-profile.json');
  const current = () => {
    check(directoryId(root)===directory,'stale');
    return inspect(fs.lstatSync(file,{bigint:true,throwIfNoEntry:false}));
  };
  const requireSame = () => check(current() === stamp,'stale');
  let stamp, directory;
  let record;
  try {
    directory=directoryId(root);
    stamp = current();
    if (stamp) {
      const fd=fs.openSync(file,fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0));
      try {
        const st=fs.fstatSync(fd,{bigint:true});
        check(st.size <= BigInt(limit) && inspect(st) === stamp,'stale');
        const data = fs.readFileSync(fd);
        check(data.length <= limit);
        record = checkRecord(JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(data)));
      } finally { fs.closeSync(fd); }
    }
  } catch {
    // 格式错误时不回显原文。非私有文件和链接连覆盖、删除都不可用。
    record = undefined;
  }

  function save(config,server) {
    check(config.root === root && config.foreground && !config.headless,'forbidden');
    checkStarted(config,server);
    const {grant,address,port} = server;
    const next = checkRecord({
      version:1,dir:grant.cwd,workspaceId:grant.workspaceId,label:config.label,
      agents:[...grant.agents],permissions:[...grant.permissions],address,port,allowExtensions:grant.trust,
    });
    // 先写私有临时文件，校验未被另一窗口改动后再一次替换。写入失败保留上一份。
    requireSame();
    const tmp = path.join(root,'.startup-'+randomUUID()+'.tmp');
    const fd = fs.openSync(tmp,'wx',0o600);
    try {
      try {
        fs.writeFileSync(fd,JSON.stringify(next)+'\n');
        fs.fsyncSync(fd);
      } finally { fs.closeSync(fd); }
      requireSame();
      fs.renameSync(tmp,file);
    } finally {
      try { fs.unlinkSync(tmp); } catch { /* 原子替换后临时文件已经不存在。 */ }
    }
    stamp = current();
    record = next;
  }

  function forget() {
    check(stamp,'stale');
    requireSame();
    fs.unlinkSync(file);
    stamp = '';
    record = undefined;
  }

  return {
    get saved() { return record; },
    get present() { return !!stamp; },
    get writable() { return stamp !== undefined; },
    save,forget,requireSame,
  };
}

module.exports = {startupProfile,localAddress,checkProject,checkStarted};
