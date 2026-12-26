'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 手机只能使用电脑授权的项目和本次许可。未完成的内容只在服务私有目录，项目里始终只新建。
const fs = require('node:fs');
const path = require('node:path');
const {createHash} = require('node:crypto');
const {spawnSync} = require('node:child_process');
const {DatabaseSync} = require('node:sqlite');
const flush = require('node:util').promisify(fs.fsync);
const {setImmediate: tick} = require('node:timers/promises');
const {check, envelope, error, hash, isUuid, opaque, randomUUID, statuses, validate} = require('./protocol.cjs');
const {workspace} = require('./identity.cjs');

const MiB = 1024 * 1024, maxFile = 64 * MiB, maxChunk = 65536, maxPage = 200;
const day = 86400000, maxScan = 8192, maxParts = 4096;
const windows = process.platform === 'win32';
const flags = fs.constants;
const safeOpen = (flags.O_NOFOLLOW || 0) | (flags.O_NONBLOCK || 0) | (flags.O_NOCTTY || 0);
const stat = p => fs.lstatSync(p,{bigint:true});
const probe = p => fs.lstatSync(p,{bigint:true,throwIfNoEntry:false});
const opened = fd => fs.fstatSync(fd,{bigint:true});
const identity = s => [s.dev,s.ino,s.birthtimeNs].join('.');
const stamp = s => [identity(s),s.size,s.mtimeNs,s.ctimeNs].join(':');
const tag = values => hash(JSON.stringify(values));
const hex = bytes => createHash('sha256').update(bytes).digest('hex');
const real = windows ? fs.realpathSync.native : fs.realpathSync;
const canonical = file => real(file).normalize('NFC') === file.normalize('NFC');
const own = s => windows || (s.uid === BigInt(process.getuid()) && !(s.mode & 0o002n));
const ordinary = s => s.isFile() && s.nlink === 1n && own(s);
const missing = e => ['ENOENT','ENOTDIR'].includes(e.code);

function fileLimits(root,cwd) {
  try { return {maxFile,maxChunk,maxPage,sameVolume:stat(root).dev === stat(cwd).dev}; }
  catch(e) { throw safeFailure(e); }
}

function safeFailure(e) {
  if (Object.hasOwn(statuses,e?.code)) return error(e.code);
  if (missing(e)) return error('not_found');
  if (['EACCES','EPERM','ELOOP','EMLINK'].includes(e.code)) return error('forbidden');
  if (['EXDEV','ENOTSUP','EOPNOTSUPP','ENOSYS'].includes(e.code)) return error('unsupported');
  if (['ENOSPC','EDQUOT','EFBIG'].includes(e.code)) return error('capacity');
  if (e.code === 'EEXIST') return error('conflict');
  if (e.code === 'EBUSY' || [5,6].includes(e.errcode & 255)) return error('busy');
  return error('unavailable');
}

function bound(n, max, min = 0) {
  check(Number.isSafeInteger(n) && n >= min);
  check(n <= max,'capacity');
  return n;
}

// 与手机 WorkspaceProjectName 的敏感名称规则保持一致，另拒绝 Windows 设备、数据流和短文件名。
const reserved = /^(?:con|prn|aux|nul|com[0-9]|lpt[0-9])(?: *\.|$)/i;
const sensitive = /(?:^|[ ._@+-])(?:accounts?|creds?|credentials?|cookies?|id_(?:rsa|dsa|ed\d+|ecdsa)|private|(?:api|access|secret|signing|private)[ ._-]?keys?|secrets?|tokens?|passwords?|passwds?|keystores?|keychains?|(?:access|refresh|id)tokens?|vaults?|oauth\w*|auth|ssh|gpg|gnupg|aws|gcloud|service[ ._-]?accounts?|google-services|googleservice-info|adminsdk\w*)(?:$|[ ._@+-])/i;
const privateFile = /\.(?:pem|pfx|p12|key|keystore|jks|asc|kdbx?|gpg|db|db3|sqlite\d?|env|p8|der|ovpn|ppk|p7b|cer|crt|keychain-db|lnk|url|scf)(?:$|[._-])/i;
const known = new Set(['gradle.properties','local.properties','netrc','npmrc','pypirc','gitconfig',
  'authorized_keys','authorized_keys2','known_hosts','sshd_config','kubeconfig','login data','web data',
  'appdata','system32','programdata','windows','library','keychains','autorun.inf','desktop.ini']);
function visible(name) {
  const n = name.normalize('NFC');
  return !!n && Buffer.byteLength(name) <= 150 && n === n.trim() && n === n.normalize('NFKC') &&
    !n.startsWith('.') && !n.endsWith('.') && /^[\p{L}\p{M}\p{N} ._+@,()\[\]-]+$/u.test(n) &&
    !reserved.test(n) && !known.has(n.toLowerCase()) && !sensitive.test(n) && !privateFile.test(n);
}
function parts(name, directory = false) {
  check(typeof name === 'string' && Buffer.byteLength(name) <= 1024);
  if (directory && !name) return [];
  const list = name.split('/');
  check(list.length <= 24 && list.every(visible),'forbidden');
  return list;
}
function allowedRoot(cwd) {
  const base = path.parse(cwd).root;
  if (!base || cwd === base || path.resolve(cwd) !== cwd) return false;
  const segments = cwd.slice(base.length).toLowerCase().split(path.sep);
  if (segments.at(-1).startsWith('.') || segments.some((n,i) =>
      /^\.(?:git|svn|hg|ssh|gnupg|aws|kube|azure|codex|claude|gemini|config|douya-host|android|docker|npm|env|mozilla|pki|gradle|vscode|password-store)$/.test(n) ||
      known.has(n) || (sensitive.test(n) && !(!windows && i===0 && n==='private')))) return false;
  if (windows) return /^[a-z]:\\$/i.test(base) && !['windows','program files','program files (x86)','programdata','recovery','system volume information'].includes(segments[0]);
  const where = '/'+segments.join('/');
  return !/^\/(?:dev|etc|bin|sbin|proc|sys|boot|root|run|lib\d*|usr|system|applications|library|opt\/homebrew)(?:\/|$)/.test(where) &&
    !/^\/(?:private\/)?var(?:$|\/(?!tmp\/|folders\/))/.test(where) &&
    !/^\/private(?:$|\/(?!tmp\/|var\/folders\/|var\/tmp\/))/.test(where);
}

// 这是附加的格式检查，普通项目文件也可能含有未识别的秘密。只应授权可分享的项目。
function safeBytes(bytes) {
  const s = bytes.toString('latin1');
  check(!/-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----/.test(s) &&
    !/(?:^|[\r\n{,])[ \t]*(?:export[ \t]+)?["']?(?:[\w.-]{0,80}_)?(?:api[_-]?key|secret[_-]?key|private[_-]?key|access[_-]?token|refresh[_-]?token|aws_secret_access_key|password)["']?[ \t]*[:=][ \t]*["']?[a-zA-Z0-9_+./~=-]{8,}/i.test(s),
    'forbidden');
}

// 每一层都检查目录类型、文件系统和真实身份。版本与目录链绑定，不能把新文件的后半截拼到旧版本。
function pin(ctx, segments, expected) {
  ctx.live();
  let file = ctx.cwd;
  const ids = [];
  for (const part of ['',...segments]) {
    if (part) file = path.join(file,part);
    const s = stat(file);
    check(s.isDirectory() && own(s) && s.dev === ctx.dev && s.ino !== 0n,'forbidden');
    ids.push(identity(s));
  }
  check(canonical(file),'forbidden');
  const key = tag(ids);
  if (expected !== undefined) check(key === expected,'stale');
  return {file,key,dirId:ids.at(-1)};
}

async function listing(ctx,p) {
  const names = parts(p.path,true), parent = pin(ctx,names);
  const limit = bound(p.limit === undefined ? 100 : p.limit,maxPage,1);
  const cursor = p.cursor === undefined ? '' : p.cursor;
  check(typeof cursor === 'string' && cursor.length <= 50);
  const before = stamp(stat(parent.file));
  const dir = fs.opendirSync(parent.file);
  const entries = [];
  try {
    pin(ctx,names,parent.key);
    let count = 0;
    for (;;) {
      const item = dir.readSync();
      if (!item) break;
      check(++count <= maxScan,'capacity');
      if (count % 64 === 0) {
        await tick();
        pin(ctx,names,parent.key);
      }
      if (!visible(item.name)) continue;
      const file = path.join(parent.file,item.name);
      const s = probe(file);
      if (!s || s.dev !== ctx.dev || !own(s) || !(s.isDirectory() || ordinary(s)) ||
          s.size > BigInt(Number.MAX_SAFE_INTEGER)) continue;
      entries.push({name:item.name,directory:s.isDirectory(),size:s.isDirectory()?0:Number(s.size),
        modifiedAt:Number(s.mtimeMs)});
    }
  } finally { dir.closeSync(); }
  pin(ctx,names,parent.key);
  check(stamp(stat(parent.file)) === before,'stale');
  entries.sort((a,b)=>a.name < b.name ? -1 : a.name > b.name ? 1 : 0);
  const revision = tag([ctx.scope,p.path,parent.key,before,entries]);
  const marker = index => index+'.'+tag([revision,index]);
  const offset = cursor ? Number(cursor.split('.',1)[0]) : 0;
  check(!cursor || (Number.isInteger(offset) && offset>0 && offset < entries.length &&
    cursor===marker(offset)),'stale');
  const next = offset+limit;
  return {path:p.path,entries:entries.slice(offset,next),nextCursor:next<entries.length ? marker(next) : ''};
}

function readAt(fd, position, size) {
  const buffer = Buffer.alloc(size);
  for (let n = 0; n < size;) {
    const count = fs.readSync(fd,buffer,n,size-n,position+n);
    check(count > 0,'stale');
    n += count;
  }
  return buffer;
}
async function reading(ctx,p) {
  const names = parts(p.path), leaf = names.pop(), parent = pin(ctx,names);
  const file = path.join(parent.file,leaf), before = stat(file);
  check(ordinary(before) && before.dev === ctx.dev && canonical(file),'forbidden');
  const size = bound(Number(before.size),maxFile);
  const offset = bound(p.offset === undefined ? 0 : p.offset,maxFile);
  const limit = bound(p.limit === undefined ? maxChunk : p.limit,maxChunk,1);
  const version = tag([ctx.scope,p.path,parent.key,stamp(before)]);
  if (p.version !== undefined || offset) check(opaque(p.version) && p.version === version,'stale');
  check(offset <= size,'conflict');
  const nextOffset = Math.min(offset+limit,size);
  const handle = await fs.promises.open(file,flags.O_RDONLY | safeOpen);
  try {
    const fresh = () => {
      pin(ctx,names,parent.key);
      for (const s of [opened(handle.fd),stat(file)]) check(ordinary(s) && stamp(s) === stamp(before),'stale');
    };
    fresh();
    // 分块边界两侧也检查常见密钥格式，回传范围始终严格等于请求范围。
    const start = Math.max(0,offset-512);
    if (start) safeBytes(readAt(handle.fd,0,Math.min(4096,size)));
    const bytes = readAt(handle.fd,start,Math.min(size,nextOffset+512)-start);
    safeBytes(bytes);
    fresh();
    return {path:p.path,size,version,offset,nextOffset,eof:nextOffset===size,
      data:bytes.subarray(offset-start,nextOffset-start).toString('base64')};
  } finally { await handle.close(); }
}

function privateNode(file, directory = false) {
  const s = stat(file);
  check((directory ? s.isDirectory() : ordinary(s)) && canonical(file) &&
    (windows || (own(s) && !(s.mode & 0o077n))),'unavailable');
  return s;
}

// 记录和字节分开。数据库只保存相对文件名、操作摘要、位置和归属，不存文件内容或连接材料。
function openStore(root,hostId) {
  const file = path.join(root,'files.sqlite');
  const existing = !!probe(file);
  if (existing) privateNode(file);
  for (const suffix of ['-wal','-shm','-journal']) {
    if (!probe(file+suffix)) continue;
    check(existing,'unavailable');
    privateNode(file+suffix);
  }
  if (!existing) fs.closeSync(fs.openSync(file,'wx',0o600));
  let db;
  try {
    db = new DatabaseSync(file);
    db.exec('PRAGMA busy_timeout=0; PRAGMA locking_mode=EXCLUSIVE; PRAGMA trusted_schema=OFF; '+
      'PRAGMA synchronous=FULL; PRAGMA foreign_keys=ON; PRAGMA secure_delete=ON; BEGIN EXCLUSIVE;');
    if (existing) {
      const record = db.prepare('SELECT id,version FROM host').get();
      check(record?.version===1,'unavailable');
      check(record.id===hostId,'forbidden');
    } else {
      db.exec([
        'CREATE TABLE host (id TEXT PRIMARY KEY, version INTEGER NOT NULL) STRICT',
        'CREATE TABLE revoked (device TEXT PRIMARY KEY) STRICT',
        'CREATE TABLE transfers (id TEXT PRIMARY KEY, device TEXT NOT NULL, rev TEXT NOT NULL,'+
        'space TEXT NOT NULL, name TEXT NOT NULL, alias TEXT NOT NULL, parent TEXT NOT NULL, stage TEXT NOT NULL,'+
        'size INTEGER NOT NULL, pos INTEGER NOT NULL, expected TEXT NOT NULL, actual TEXT NOT NULL,'+
        'created INTEGER NOT NULL, changed INTEGER NOT NULL, phase TEXT NOT NULL) STRICT',
        "CREATE UNIQUE INDEX targets ON transfers(space,alias) WHERE phase IN ('active','publishing')",
        'CREATE TABLE receipts (device TEXT NOT NULL, operation TEXT NOT NULL, '+
        'upload TEXT NOT NULL REFERENCES transfers(id) ON DELETE CASCADE, signature TEXT NOT NULL, '+
        'pos INTEGER, size INTEGER, digest TEXT, PRIMARY KEY(device,operation), UNIQUE(upload,pos)) STRICT'
      ].join(';'));
      db.prepare('INSERT INTO host VALUES (?,1)').run(hostId);
    }
    db.exec('COMMIT');
    return db;
  } catch(e) {
    try { db?.close(); } catch {}
    throw e;
  }
}

// Node 没有跨平台的 linkat。仅在发布时用独立进程固定目标目录，不更改服务工作目录。
// 子进程只做身份复核和一次排他硬链接，不读取项目脚本，不经过 shell，参数通过私有管道传入。
function linkHere() {
  const fs = require('node:fs');
  const {source,leaf,parent,dirId,signature} = JSON.parse(fs.readFileSync(0,'utf8'));
  const stat = f => fs.lstatSync(f,{bigint:true});
  const id = s => [s.dev,s.ino,s.birthtimeNs].join('.');
  let linked = false;
  try {
    const s = stat(source);
    if (!s.isFile() || s.nlink!==1n || [id(s),s.size,s.mtimeNs,s.ctimeNs].join(':')!==signature ||
        fs.realpathSync.native('.').normalize('NFC')!==parent.normalize('NFC') ||
        id(stat('.'))!==dirId || id(stat(parent))!==dirId) process.exit(10);
    fs.linkSync(source,leaf);
    linked = true;
    if (id(stat(leaf))!==id(s) || id(stat(parent))!==dirId) process.exit(15);
    if (process.platform!=='win32') {
      const fd = fs.openSync('.',fs.constants.O_RDONLY|fs.constants.O_DIRECTORY);
      try { fs.fsyncSync(fd); } catch(e) { if (e.code!=='EINVAL') throw e; }
      finally { fs.closeSync(fd); }
    }
  } catch(e) {
    if (linked) process.exit(15);
    if (e.code==='EEXIST') process.exit(11);
    if (['ENOSYS','ENOTSUP','EOPNOTSUPP','EXDEV','EPERM'].includes(e.code)) process.exit(12);
    if (e.code==='ENOSPC'||e.code==='EDQUOT') process.exit(13);
    process.exit(14);
  }
}
const linkProgram = '('+linkHere.toString()+')()';
function publish(parent,leaf,source,signature) {
  const result = spawnSync(process.execPath,['-e',linkProgram],{
    cwd:parent.file, shell:false, windowsHide:true, timeout:15000,
    env:windows?{SystemRoot:process.env.SystemRoot||'C:\\Windows'}:{},
    input:JSON.stringify({parent:parent.file,dirId:parent.dirId,leaf,source,signature}),
    stdio:['pipe','ignore','ignore']
  });
  if (!result.error && !result.signal && result.status===0) return '';
  // 仅能在明确尚未发布时回到可重试状态。进程被杀或连接状态不明时不再发布。
  return ({10:'stale',11:'conflict',12:'unsupported',13:'capacity',14:'unavailable'})[result.status] || 'uncertain';
}

function createFiles({root,hostId,now = Date.now}) {
  let db, dir, baseId, dirId;
  try {
    check(typeof root==='string' && path.isAbsolute(root) && isUuid(hostId) && typeof now==='function');
    check(stat(root).isDirectory(),'unavailable');
    root = fs.realpathSync(root);
    baseId = identity(privateNode(root,true));
    dir = path.join(root,'file-parts');
    if (!probe(dir)) fs.mkdirSync(dir,{mode:0o700});
    const temp = privateNode(dir,true);
    check(temp.dev===stat(root).dev,'unavailable');
    dirId = identity(temp);
    db = openStore(root,hostId);
  } catch(e) { throw safeFailure(e); }
  const statements = new Map(), pending = new Set(), revoked = new Set();
  let tail = Promise.resolve(), closing, lastSweep;
  const sql = query => {
    if(!statements.has(query)) statements.set(query,db.prepare(query));
    return statements.get(query);
  };
  function change(action) {
    db.exec('BEGIN IMMEDIATE');
    try {
      const value = action();
      db.exec('COMMIT');
      return value;
    } catch(e) {
      try { db.exec('ROLLBACK'); } catch {}
      throw e;
    }
  }
  function storage() {
    check(identity(privateNode(root,true))===baseId && identity(privateNode(dir,true))===dirId,'unavailable');
  }
  function part(id) {
    check(isUuid(id),'unavailable');
    storage();
    return path.join(dir,id);
  }
  function removePart(row) {
    const source = part(row.id);
    const s = probe(source);
    if (s) {
      check(s.isFile() && identity(s)===row.stage && (windows || s.uid===BigInt(process.getuid())),'stale');
      // 只移除自己记录的临时别名，任何情形都不删除项目文件。
      fs.unlinkSync(source);
    }
  }
  function discard(row,phase) {
    try { removePart(row); }
    catch(e) {
      // 身份不符的本机文件不删除。撤权和过期仍使原上传失效，不阻塞其他设备的清理。
      if (phase!=='expired' || e.code!=='stale') throw e;
    }
    sql('UPDATE transfers SET phase=?,changed=? WHERE id=?').run(phase,now(),row.id);
  }
  function abandon(device) {
    for (const row of sql("SELECT * FROM transfers WHERE device=? AND phase IN ('active','publishing')").all(device)) {
      discard(row,'expired');
    }
  }
  function sweep(at,force = false) {
    if (!force && lastSweep !== undefined && at >= lastSweep && at-lastSweep < 60000) return;
    storage();
    for (const row of sql("SELECT * FROM transfers WHERE phase IN ('active','publishing') AND "+
      '(changed<=? OR created<=? OR device IN (SELECT device FROM revoked))').all(at-day,at-7*day)) discard(row,'expired');
    sql("DELETE FROM transfers WHERE phase IN ('done','cancelled','expired') AND changed<=?").run(at-7*day);
    lastSweep = at;
  }
  try {
    // 完成回执落盘后若在删除临时别名前退出，重启只清理仍属于自己的那条私有记录。
    for (const row of sql("SELECT id,stage FROM transfers WHERE phase='done'").all()) removePart(row);
    sweep(now());
  } catch(e) { db.close(); throw safeFailure(e); }

  function context(device,request,grant,signal) {
    check(isUuid(device),'forbidden');
    const r = validate(request,hostId);
    const write = r.method.startsWith('files.upload.');
    check(write || r.method==='files.read' || r.method==='files.list','unsupported');
    const permission = write?'files.write':'files.read';
    const {cwd,workspaceId:space,revision:rev} = grant || {};
    check(typeof rev==='string' && rev.length>0 && rev.length<=128 && !/[\p{Cc}\p{Cs}]/u.test(rev) &&
      typeof cwd==='string' && allowedRoot(cwd) && opaque(space) && r.params.workspaceId===space,'forbidden');
    const live = () => {
      check(!closing && !signal?.aborted,'cancelled');
      check(!revoked.has(device) && !sql('SELECT 1 FROM revoked WHERE device=?').get(device) &&
        grant.revision===rev && grant.cwd===cwd && grant.workspaceId===space &&
        Array.isArray(grant.permissions) && grant.permissions.includes(permission),'forbidden');
      storage();
      const current = workspace(root,cwd);
      check(current.cwd===cwd && current.workspaceId===space,'stale');
    };
    live();
    const s = stat(cwd);
    check(own(s) && s.isDirectory() && s.ino!==0n && canonical(cwd),'forbidden');
    return {device,cwd,space,rev,live,write,scope:tag([hostId,device,space,rev]),dev:s.dev,
      request:{...r,params:{...r.params}}};
  }

  function owned(ctx,id) {
    check(isUuid(id));
    const row = sql('SELECT * FROM transfers WHERE device=? AND id=?').get(ctx.device,id);
    check(row,'not_found');
    check(row.rev===ctx.rev && row.space===ctx.space,'forbidden');
    check(row.phase!=='expired','stale');
    if (row.phase==='active' || row.phase==='publishing') {
      check(now()-row.changed < day && now()-row.created < 7*day,'stale');
    }
    return row;
  }
  const status = row => ({uploadId:row.id,path:row.name,size:row.size,offset:row.pos,
    done:row.phase==='done',sha256:row.actual || row.expected});
  function target(ctx,name,key) {
    const segments = parts(name), leaf = segments.pop();
    const parent = pin(ctx,segments,key);
    return {parent,leaf,dest:path.join(parent.file,leaf)};
  }
  function available(ctx,name,key) {
    const area = target(ctx,name,key);
    check(!probe(area.dest),'conflict');
    return area;
  }
  // 已回执的操作号不能换参数或改投另一个上传。不同操作号的重复分块另按原始字节核对。
  function operation(ctx,...values) {
    const id = ctx.request.id;
    const sig = tag([ctx.request.method,...values]);
    const previous = sql('SELECT * FROM receipts WHERE device=? AND operation=?').get(ctx.device,id);
    check(!previous || previous.signature===sig,'conflict');
    return {previous:previous?.upload,save(upload,pos=null,size=null,digest=null) {
      if (!previous) sql('INSERT INTO receipts VALUES(?,?,?,?,?,?,?)').run(ctx.device,id,upload,sig,pos,size,digest);
    }};
  }
  function begin(ctx,p) {
    parts(p.path);
    bound(p.size,maxFile);
    check(p.sha256===undefined || typeof p.sha256==='string' && /^[a-f0-9]{64}$/.test(p.sha256));
    const expected = p.sha256 || '';
    const op = operation(ctx,p.path,p.size,expected);
    if (op.previous) return report(ctx,owned(ctx,op.previous));
    const alias = p.path.normalize('NFC').toLowerCase();
    const {parent} = available(ctx,p.path);
    check(ctx.dev === stat(dir).dev,'unsupported');
    check(!sql("SELECT 1 FROM transfers WHERE space=? AND alias=? AND phase IN ('active','publishing')")
      .get(ctx.space,alias),'conflict');
    const usage = sql("SELECT count(*) AS n,coalesce(sum(size),0) AS bytes,"+
      "coalesce(sum(device=?),0) AS mine,coalesce(sum(iif(device=?,size,0)),0) AS local "+
      "FROM transfers WHERE phase IN ('active','publishing')").get(ctx.device,ctx.device);
    check(usage.n < 32 && usage.mine < 4 && usage.bytes+p.size <= 256*MiB && usage.local+p.size <= 128*MiB &&
      sql('SELECT count(*) AS n FROM transfers').get().n < 2048 &&
      sql('SELECT count(*) AS n FROM transfers WHERE device=?').get(ctx.device).n < 256,'capacity');
    const id = randomUUID(), file = part(id);
    const fd = fs.openSync(file,'wx',0o600);
    let stage;
    try {
      fs.fsyncSync(fd);
      stage = identity(opened(fd));
    } finally { fs.closeSync(fd); }
    const at = now();
    try {
      change(()=>{
        sql("INSERT INTO transfers VALUES (?,?,?,?,?,?,?,?,?,0,?,'',?,?,'active')")
          .run(id,ctx.device,ctx.rev,ctx.space,p.path,alias,parent.key,stage,p.size,expected,at,at);
        op.save(id);
      });
    } catch(e) { removePart({id,stage}); throw e; }
    return status(owned(ctx,id));
  }
  function draft(row, flags) {
    const file = part(row.id);
    const s = privateNode(file);
    // 进程可能在字节落盘、回执提交前中断。只以已提交偏移为准，允许后一块从该位置重写。
    check(identity(s)===row.stage && s.size>=BigInt(row.pos) &&
      s.size<=BigInt(Math.min(row.size,row.pos+maxChunk)),'stale');
    const fd = fs.openSync(file,flags|safeOpen);
    const live = opened(fd);
    if (!ordinary(live) || stamp(live)!==stamp(s)) {
      fs.closeSync(fd);
      throw error('stale');
    }
    return fd;
  }
  async function chunk(ctx,row,p) {
    bound(p.offset,maxFile);
    check(typeof p.data==='string' && p.data.length>0);
    check(p.data.length<=4*Math.ceil(maxChunk/3),'capacity');
    const data = Buffer.from(p.data,'base64');
    check(data.toString('base64')===p.data);
    bound(data.length,maxChunk,1);
    const digest = hex(data);
    const op = operation(ctx,row.id,p.offset,digest);
    check(row.phase==='active' || row.phase==='done','stale');
    if (p.offset < row.pos) {
      const prev = sql('SELECT size,digest FROM receipts WHERE upload=? AND pos=?').get(row.id,p.offset);
      check(prev && prev.size===data.length && prev.digest===digest,'conflict');
      return report(ctx,row);
    }
    check(row.phase==='active' && !op.previous && p.offset===row.pos && row.pos+data.length<=row.size,'conflict');
    check(sql('SELECT count(*) AS n FROM receipts WHERE upload=? AND pos IS NOT NULL').get(row.id).n<maxParts &&
      sql('SELECT count(*) AS n FROM receipts').get().n<65536,'capacity');
    available(ctx,row.name,row.parent);
    const next = row.pos+data.length;
    const fd = draft(row,flags.O_RDWR);
    try {
      const tail = Math.min(512,row.pos);
      safeBytes(Buffer.concat([readAt(fd,row.pos-tail,tail),data]));
      for(let n=0;n<data.length;) {
        const wrote = fs.writeSync(fd,data,n,data.length-n,row.pos+n);
        check(wrote>0,'unavailable');
        n+=wrote;
      }
      fs.ftruncateSync(fd,next);
      // 刷盘等待不占用聊天和其他设备的事件循环。撤权或断开时不推进已确认偏移。
      await flush(fd);
      ctx.live();
      const current = opened(fd);
      check(ordinary(current) && current.size===BigInt(next) && stamp(current)===stamp(privateNode(part(row.id))),'stale');
    } finally { fs.closeSync(fd); }
    change(()=>{
      sql('UPDATE transfers SET pos=?,changed=? WHERE id=?').run(next,now(),row.id);
      op.save(row.id,row.pos,data.length,digest);
    });
    return status({...row,pos:next});
  }

  async function seal(ctx,row) {
    check(row.pos===row.size,'conflict');
    const fd = draft(row,flags.O_RDONLY);
    try {
      const signature = stamp(opened(fd));
      const digest = createHash('sha256');
      let pos=0, count=0;
      const chunks = sql('SELECT pos,size,digest FROM receipts WHERE upload=? AND pos IS NOT NULL ORDER BY pos')
        .all(row.id);
      for (const piece of chunks) {
        check(piece.pos===pos && piece.size>0 && piece.size<=maxChunk,'stale');
        const bytes = readAt(fd,pos,piece.size);
        check(hex(bytes)===piece.digest,'stale');
        digest.update(bytes);
        pos+=piece.size;
        if (++count%8===0) { await tick();ctx.live(); }
      }
      await tick();
      ctx.live();
      check(pos===row.size && stamp(opened(fd))===signature &&
        stamp(privateNode(part(row.id)))===signature,'stale');
      const actual = digest.digest('hex');
      check(!row.expected || actual===row.expected,'conflict');
      return {actual,signature};
    } finally { fs.closeSync(fd); }
  }
  // 崩溃窗口内目标可能已被电脑上的用户编辑。仅重新核对私有别名的摘要，不回传修改后的内容。
  async function confirm(ctx,row,signature) {
    const {dest} = target(ctx,row.name,row.parent);
    const source = part(row.id);
    const both = () => {
      const a = probe(source), b = probe(dest);
      check(a && b && a.isFile() && b.isFile() && own(a) && a.nlink===2n && b.nlink===2n &&
        identity(a)===row.stage && identity(b)===row.stage && a.size===BigInt(row.size),'stale');
      return a;
    };
    const linked = both();
    if (signature) {
      // 创建硬链接会改变 ctime，字节数和最后写入时间不应变化。
      check(signature.startsWith([identity(linked),linked.size,linked.mtimeNs,''].join(':')),'stale');
      return;
    }
    const fd = fs.openSync(source,flags.O_RDONLY|safeOpen);
    const actual = createHash('sha256');
    try {
      check(stamp(opened(fd))===stamp(linked),'stale');
      for (let pos=0;pos<row.size;pos+=maxChunk) {
        if (pos%(8*maxChunk)===0) { await tick();ctx.live(); }
        actual.update(readAt(fd,pos,Math.min(maxChunk,row.size-pos)));
      }
      target(ctx,row.name,row.parent);
      check(stamp(opened(fd))===stamp(linked) && stamp(both())===stamp(linked),'stale');
    } finally { fs.closeSync(fd); }
    check(actual.digest('hex')===row.actual,'stale');
  }
  async function report(ctx,row,signature) {
    check(row.phase!=='cancelled','stale');
    if (row.phase==='publishing') {
      // 主机若在创建链接之后、完成回执之前退出，只认双方仍共同指向同一份原文件的证据。
      // 目的项不在或已被替换时不能重放创建，也不能删除项目中任何名称。
      try { await confirm(ctx,row,signature); }
      catch(e) {
        // 目标已改变时不把电脑刚编辑的内容长期留在私有暂存区。
        if(e.code==='stale') discard(row,'expired');
        throw e;
      }
      sql("UPDATE transfers SET phase='done',changed=? WHERE id=?").run(now(),row.id);
      row.phase='done';
    }
    if(row.phase==='done') removePart(row);
    else {
      available(ctx,row.name,row.parent);
      fs.closeSync(draft(row,flags.O_RDONLY));
    }
    return status(row);
  }
  async function finish(ctx,row) {
    const op = operation(ctx,row.id);
    if (row.phase!=='active') return report(ctx,row);
    available(ctx,row.name,row.parent);
    const {actual,signature} = await seal(ctx,row);
    check(owned(ctx,row.id).phase==='active','stale');
    const {parent,leaf} = available(ctx,row.name,row.parent);
    const source = part(row.id);
    ctx.live();
    // 发布前先写入意向，最后复核到提交期间不让异步任务插入。
    change(()=>{
      sql("UPDATE transfers SET phase='publishing',actual=?,changed=? WHERE id=?").run(actual,now(),row.id);
      op.save(row.id);
    });
    const failure = publish(parent,leaf,source,signature);
    if (failure==='uncertain') throw error('stale');
    if (failure) {
      sql("UPDATE transfers SET phase='active',actual='' WHERE id=?").run(row.id);
      throw error(failure);
    }
    return report(ctx,owned(ctx,row.id),signature);
  }
  function upload(ctx) {
    const {method,params:p} = ctx.request;
    sweep(now(),method==='files.upload.begin');
    if (method==='files.upload.begin') return begin(ctx,p);
    const row = owned(ctx,p.uploadId);
    switch(method) {
      case 'files.upload.chunk': return chunk(ctx,row,p);
      case 'files.upload.status': return report(ctx,row);
      case 'files.upload.finish': return finish(ctx,row);
      case 'files.upload.cancel': {
        const op = operation(ctx,row.id);
        check(row.phase!=='done','conflict');
        if (row.phase!=='cancelled') {
          if(row.phase==='publishing') {
            // 已经发布的别名不可通过取消操作假装撤回。
            const source = probe(part(row.id));
            check(source && identity(source)===row.stage && source.nlink===1n,'conflict');
          }
          discard(row,'cancelled');
          op.save(row.id);
        }
        return {cancelled:true};
      }
      default: throw error('unsupported');
    }
  }

  // 串行化写入与回执。读操作独立进行，长目录和完整性核对定期让出线程并复核授权。
  function ordered(work) {
    const job = tail.then(work);
    tail = job.catch(()=>{});
    return job;
  }
  async function dispatch(device,request,grant,signal) {
    let job;
    try {
      check(!closing,'unavailable');
      check(pending.size<64,'capacity');
      const ctx = context(device,request,grant,signal);
      const r = ctx.request;
      const work = async () => {
        await tick();
        ctx.live();
        const result = await (ctx.write ? upload(ctx) :
          r.method==='files.list' ? listing(ctx,r.params) : reading(ctx,r.params));
        ctx.live();
        return envelope(r,result);
      };
      job = ctx.write ? ordered(work) : work();
      pending.add(job);
      return await job;
    } catch(e) { throw safeFailure(e); }
    finally { if(job) pending.delete(job); }
  }
  async function revoke(device) {
    try {
      check(!closing,'unavailable');
      check(isUuid(device));
      revoked.add(device);
      sql('INSERT OR IGNORE INTO revoked VALUES (?)').run(device);
      await ordered(()=>abandon(device));
    } catch(e) { throw safeFailure(e); }
  }
  function close() {
    return closing ??= Promise.allSettled([tail,...pending]).then(()=>db.close());
  }
  return {dispatch,revoke,close};
}

module.exports = {createFiles,fileLimits};
