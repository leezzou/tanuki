// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { randomUUID } = require('node:crypto');
const { DatabaseSync } = require('node:sqlite');

// 日志允许裁剪，操作回执不允许裁剪，否则旧请求可能被再次投递。
// 接近总额时只接收结束操作，最后一段优先留给仍在执行的任务。
const MAX_SESSIONS = 128;
const MAX_RECEIPTS = 32768;
const MAX_EVENTS = 4096;
const HISTORY_BYTES = 2 * 1024 * 1024;
const PAGE_BYTES = 512 * 1024 - 1024;
const SCHEMA = `
  CREATE TABLE host (id TEXT PRIMARY KEY, version INTEGER NOT NULL) STRICT;
  CREATE TABLE sessions (
    sessionId TEXT PRIMARY KEY, deviceId TEXT NOT NULL, scope TEXT NOT NULL,
    workspaceId TEXT NOT NULL, agentId TEXT NOT NULL, title TEXT NOT NULL,
    state TEXT NOT NULL, taskId TEXT NOT NULL, updatedAt INTEGER NOT NULL,
    seq INTEGER NOT NULL DEFAULT 0, floor INTEGER NOT NULL DEFAULT 0,
    bytes INTEGER NOT NULL DEFAULT 0, closed INTEGER NOT NULL DEFAULT 0,
    resumeBlocked INTEGER NOT NULL DEFAULT 0, approval TEXT, nativeId TEXT, UNIQUE (agentId, nativeId)
  ) STRICT;
  CREATE TABLE events (
    sessionId TEXT REFERENCES sessions(sessionId), seq INTEGER NOT NULL,
    body TEXT NOT NULL, bytes INTEGER NOT NULL, PRIMARY KEY(sessionId, seq)
  ) STRICT;
  CREATE TABLE receipts (
    deviceId TEXT NOT NULL, id TEXT NOT NULL, method TEXT NOT NULL,
    sessionId TEXT REFERENCES sessions(sessionId), taskId TEXT NOT NULL,
    approvalId TEXT, digest TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY(deviceId, id)
  ) STRICT;
  CREATE INDEX turns ON receipts(deviceId, method, taskId);
  CREATE INDEX decisions ON receipts(sessionId, taskId, approvalId);
  CREATE TABLE revoked (deviceId TEXT PRIMARY KEY) STRICT;
`;

class SessionFailure extends Error {
  constructor(code) {
    super(code);
    this.code = code;
    this.stack = '';
  }
}

function reject(code) { throw new SessionFailure(code); }

function checkPrivate(file, directory) {
  const info = fs.lstatSync(file, { throwIfNoEntry: false });
  if (!info) return false;
  if (directory ? !info.isDirectory() : !info.isFile() || info.nlink !== 1) reject('unavailable');
  if (process.platform !== 'win32' && ((info.mode & 0o077) || info.uid !== process.getuid())) {
    reject('unavailable');
  }
  return true;
}

function openDatabase(root, hostId) {
  if (typeof root !== 'string' || !path.isAbsolute(root)) reject('invalid_request');
  let db;
  try {
    if (!checkPrivate(root, true)) fs.mkdirSync(root, { recursive: true, mode: 0o700 });
    if (!checkPrivate(root, true)) reject('unavailable');
    const file = path.join(root, 'sessions.sqlite');
    const existing = checkPrivate(file, false);
    for (const ext of ['-wal', '-shm', '-journal']) {
      if (checkPrivate(file + ext, false) && !existing) reject('unavailable');
    }
    if (!existing) fs.closeSync(fs.openSync(file, 'wx', 0o600));
    db = new DatabaseSync(file);
    // 在读取中断任务前先拿独占锁。同一目录另开端口也不能把正在运行的任务标成中断。
    db.exec(`
      PRAGMA busy_timeout = 0;
      PRAGMA locking_mode = EXCLUSIVE;
      PRAGMA trusted_schema = OFF;
      PRAGMA foreign_keys = ON;
      PRAGMA journal_mode = WAL;
      PRAGMA synchronous = FULL;
      PRAGMA wal_autocheckpoint = 256;
      PRAGMA journal_size_limit = 2097152;
      BEGIN EXCLUSIVE;
    `);
    let version = 1;
    if (existing) {
      const host = db.prepare('SELECT id, version FROM host').get();
      if (!host || ![1, 2].includes(host.version)) reject('unavailable');
      if (host.id !== hostId) reject('forbidden');
      version = host.version;
    } else {
      db.exec(SCHEMA);
      db.prepare('INSERT INTO host VALUES (?, 1)').run(hostId);
    }
    // 升级只增加目录标记和索引。旧会话默认全部可见，不改事件和回执。
    if (version === 1) db.exec(`
      ALTER TABLE sessions ADD COLUMN archived INTEGER NOT NULL DEFAULT 0
        CHECK (archived=0 OR (archived=1 AND approval IS NULL AND
          state NOT IN ('running','waiting','cancelling')));
      CREATE INDEX session_directory ON sessions(deviceId,scope,archived,updatedAt DESC,sessionId DESC);
      UPDATE host SET version=2;
    `);
    db.exec('COMMIT');
    return db;
  } catch (error) {
    try { db?.close(); } catch { /* 保留原始错误类型，绝不返回本机路径。 */ }
    if (error instanceof SessionFailure) throw error;
    // SQLite 扩展错误码低八位分别是 BUSY 或 LOCKED。
    if (error.code === 'EEXIST' || [5, 6].includes(error.errcode & 255)) reject('busy');
    reject('unavailable');
  }
}

function createStore(root, hostId, now) {
  const db = openDatabase(root, hostId);
  const statements = new Map();
  // SQL 只使用本模块的固定语句，所有外部值均使用参数绑定。
  function sql(text) {
    if (!statements.has(text)) statements.set(text, db.prepare(text));
    return statements.get(text);
  }

  function write(fn) {
    db.exec('BEGIN IMMEDIATE');
    try {
      const result = fn();
      db.exec('COMMIT');
      return result;
    } catch (error) {
      try { db.exec('ROLLBACK'); } catch { /* 已自动回滚。 */ }
      throw error;
    }
  }

  function get(sessionId) {
    return sql('SELECT * FROM sessions WHERE sessionId=?').get(sessionId);
  }

  function room(deviceId, scope) {
    const { n } = sql('SELECT COUNT(*) AS n FROM sessions WHERE deviceId=? AND scope=? AND archived=0')
      .get(deviceId, scope);
    if (n >= MAX_SESSIONS) reject('capacity');
  }

  function setArchived(row, archived, releasing) {
    if (!archived) room(row.deviceId, row.scope);
    row.archived = Number(archived);
    // 先持久化禁止附着。只有原进程明确退出才解除，避免在回收期间断电后重复附着。
    sql('UPDATE sessions SET archived=?, resumeBlocked=? WHERE sessionId=?')
      .run(row.archived, releasing ? 1 : row.resumeBlocked, row.sessionId);
  }

  function released(sessionId) {
    sql('UPDATE sessions SET resumeBlocked=0 WHERE sessionId=? AND archived=1').run(sessionId);
  }

  // 先限定授权再翻页。使用稳定的次序定位下一页，同毫秒更新也不漏项。
  function rows(auth, archived = false, anchor = null, limit = MAX_SESSIONS) {
    const scope = [auth.deviceId, auth.scope, Number(archived), JSON.stringify([...auth.agents])];
    const query = `SELECT * FROM sessions WHERE deviceId=? AND scope=? AND archived=?
      AND agentId IN (SELECT value FROM json_each(?))`;
    const order = ' ORDER BY updatedAt DESC, sessionId DESC LIMIT ?';
    if (!anchor) return sql(query + order).all(...scope, limit);
    return sql(query + ' AND (updatedAt, sessionId) < (?, ?)' + order)
      .all(...scope, anchor.updatedAt, anchor.sessionId, limit);
  }

  function create(deviceId, scope, workspaceId, agentId) {
    room(deviceId, scope);
    const id = randomUUID();
    const title = agentId + ' · ' + id.slice(0, 8);
    sql(`INSERT INTO sessions
      (sessionId, deviceId, scope, workspaceId, agentId, title, state, taskId, updatedAt)
      VALUES (?, ?, ?, ?, ?, ?, 'idle', '', ?)`)
      .run(id, deviceId, scope, workspaceId, agentId, title, now());
    return get(id);
  }

  function save(row) {
    sql(`UPDATE sessions SET title=?, state=?, taskId=?, updatedAt=?, seq=?, floor=?, bytes=?,
      closed=?, resumeBlocked=?, approval=?, nativeId=? WHERE sessionId=?`)
      .run(row.title, row.state, row.taskId, row.updatedAt, row.seq, row.floor, row.bytes,
        row.closed, row.resumeBlocked, row.approval, row.nativeId, row.sessionId);
  }

  function trim(row) {
    const over = () => row.bytes > HISTORY_BYTES || row.seq - row.floor > MAX_EVENTS;
    if (!over()) return;
    while (over()) {
      const batch = sql('SELECT seq, bytes FROM events WHERE sessionId=? AND seq>? ORDER BY seq LIMIT 128')
        .all(row.sessionId, row.floor);
      if (!batch.length) reject('unavailable');
      for (const entry of batch) {
        row.floor = entry.seq;
        row.bytes -= entry.bytes;
        if (!over()) break;
      }
    }
    sql('DELETE FROM events WHERE sessionId=? AND seq<=?').run(row.sessionId, row.floor);
  }

  function append(row, type, data) {
    if (row.seq >= Number.MAX_SAFE_INTEGER) reject('capacity');
    row.updatedAt = now();
    const event = {
      v: 1, hostId, agentId: row.agentId, sessionId: row.sessionId, taskId: row.taskId,
      id: randomUUID(), seq: ++row.seq, type, at: row.updatedAt, data,
    };
    const body = JSON.stringify(event);
    const bytes = Buffer.byteLength(body);
    if (bytes > PAGE_BYTES) reject('capacity');
    sql('INSERT INTO events VALUES (?, ?, ?, ?)').run(row.sessionId, row.seq, body, bytes);
    row.bytes += bytes;
    trim(row);
    save(row);
  }

  function page(row, cursor, limit) {
    if (cursor < row.floor || cursor > row.seq) reject('stale');
    const events = [];
    let size = 0;
    const entries = sql('SELECT seq, body, bytes FROM events WHERE sessionId=? AND seq>? ORDER BY seq LIMIT ?')
      .iterate(row.sessionId, cursor, limit);
    for (const entry of entries) {
      if (entry.seq !== cursor + events.length + 1) reject('stale');
      size += entry.bytes + 1;
      if (size > PAGE_BYTES) break;
      events.push(JSON.parse(entry.body));
    }
    if (cursor < row.seq && !events.length) reject('stale');
    return { events, more: cursor + events.length < row.seq, latest: row.seq };
  }

  function remember(deviceId, req, digest, result) {
    const ending = req.method === 'task.cancel' || req.method === 'session.close';
    const reserve = ending ? (req.taskId ? 0 : MAX_SESSIONS) : 2 * MAX_SESSIONS;
    const limit = MAX_RECEIPTS - reserve;
    if (sql('SELECT COUNT(*) AS n FROM receipts').get().n >= limit) reject('capacity');
    sql('INSERT INTO receipts VALUES (?, ?, ?, ?, ?, ?, ?, ?)')
      .run(deviceId, req.id, req.method, result.sessionId, req.taskId,
        req.params.approvalId ?? null, digest, JSON.stringify(result));
  }

  return {
    write, create, get, save, append, page, remember,
    close: () => db.close(),
    rows, setArchived, released,
    active: () => sql("SELECT * FROM sessions WHERE state IN ('running','waiting','cancelling')").all(),
    counts: () => sql(`SELECT COUNT(*) AS sessions,
      COUNT(*) FILTER (WHERE state IN ('running','waiting','cancelling')) AS active,
      COUNT(*) FILTER (WHERE state='waiting') AS waiting FROM sessions`).get(),
    previous: (deviceId, id) => sql('SELECT * FROM receipts WHERE deviceId=? AND id=?').get(deviceId, id),
    sent: (deviceId, taskId) => sql("SELECT * FROM receipts WHERE deviceId=? AND method='task.send' AND taskId=? LIMIT 1")
      .get(deviceId, taskId),
    decided: (row, approvalId) => sql('SELECT 1 FROM receipts WHERE sessionId=? AND taskId=? AND approvalId=?')
      .get(row.sessionId, row.taskId, approvalId),
    claimed: (agentId, nativeId) => sql('SELECT sessionId FROM sessions WHERE agentId=? AND nativeId=?')
      .get(agentId, nativeId),
    revoked: deviceId => sql('SELECT 1 FROM revoked WHERE deviceId=?').get(deviceId),
    revoke: deviceId => sql('INSERT OR IGNORE INTO revoked VALUES (?)').run(deviceId),
  };
}

module.exports = { createStore, SessionFailure, reject, PAGE_BYTES };
