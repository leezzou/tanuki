// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const path = require('node:path');
const { createHash } = require('node:crypto');
const { createStore, SessionFailure, reject, PAGE_BYTES } = require('./session-store.cjs');

const AGENTS = new Set(['CODEX', 'CLAUDE', 'GEMINI', 'OPENCODE', 'ANTIGRAVITY', 'QWEN', 'GOOSE', 'PI']);
const PERMISSIONS = new Set(['chat', 'files.read', 'files.write', 'terminal', 'install']);
const ACTIVE = new Set(['running', 'waiting', 'cancelling']);
const TERMINAL = new Set(['complete', 'cancelled', 'error']);
const SAFE_CODES = new Set(['invalid_request', 'forbidden', 'not_found', 'conflict', 'capacity',
  'unavailable', 'stale', 'cancelled', 'unsupported', 'busy', 'internal']);
const MAX_ADAPTERS = 16;
const MAX_WAITERS = 128;
const MAX_WAITERS_PER_SESSION = 12;
const CANCEL_MS = 15000;
const CLOSE_MS = 5000;
const TEXT_BYTES = 64 * 1024;
const uuid = value => typeof value === 'string' &&
  /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(value);
const id = value => typeof value === 'string' && /^[A-Za-z0-9._-]{1,128}$/.test(value);
const hash = value => createHash('sha256').update(JSON.stringify(value)).digest('hex');
const integer = (n, max) => Number.isSafeInteger(n) && n >= 0 && n <= max;
const record = value => !!value && typeof value === 'object' &&
  (Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null);

function fields(value, required, optional = []) {
  return record(value) && required.every(k => Object.hasOwn(value, k)) &&
    Object.keys(value).every(k => required.includes(k) || optional.includes(k));
}

function text(value, max, multiline = false) {
  if (typeof value !== 'string' || !value || value.length > max || Buffer.byteLength(value) > max ||
      !value.isWellFormed()) return false;
  return multiline ? !/[\0-\x08\x0b\x0c\x0e-\x1f\x7f-\x84\x86-\x9f]/.test(value) : !/[\0-\x1f\x7f-\x9f]/.test(value);
}

function authorize(deviceId, grant) {
  if (!uuid(deviceId) || !record(grant) || !text(grant.revision, 256) ||
      !text(grant.workspaceId, 128) || !text(grant.cwd, 4096) || !path.isAbsolute(grant.cwd) ||
      !Array.isArray(grant.agents) || grant.agents.length > 32 || !grant.agents.every(id) ||
      !Array.isArray(grant.permissions) || grant.permissions.length > PERMISSIONS.size ||
      !grant.permissions.every(value => PERMISSIONS.has(value)) || !grant.permissions.includes('chat')) {
    reject('forbidden');
  }
  // 授权由入口服务查询。即使误用了相同修订号，也不把旧原生会话绑定到另一个目录或权限集。
  const { revision, workspaceId, cwd, permissions } = grant;
  const scope = hash([revision, workspaceId, cwd, [...permissions].sort()]);
  return { deviceId: deviceId.toLowerCase(), scope, workspaceId, cwd,
    agents: new Set(grant.agents), permissions: [...permissions] };
}

function validate(req, hostId, auth) {
  if (!fields(req, ['v', 'hostId', 'agentId', 'sessionId', 'taskId', 'id', 'seq', 'method', 'params']) ||
      req.v !== 1 || !id(req.id) || !uuid(req.hostId) || !integer(req.seq, Number.MAX_SAFE_INTEGER) ||
      !text(req.method, 64) || ![req.agentId, req.sessionId, req.taskId].every(v => v === '' || id(v))) {
    reject('invalid_request');
  }
  if (req.hostId !== hostId) reject('forbidden');
  const { method, agentId, sessionId, taskId, params } = req;
  let valid;
  switch (method) {
    case 'sessions.list':
      valid = !agentId && !sessionId && !taskId && fields(params, [], ['cursor', 'waitMs']) &&
        (!Object.hasOwn(params, 'cursor') || (typeof params.cursor === 'string' && /^[0-9a-f]{64}$/.test(params.cursor))) &&
        (!Object.hasOwn(params, 'waitMs') || (params.cursor && integer(params.waitMs, 20000)));
      break;
    case 'sessions.page':
      valid = !agentId && !sessionId && !taskId && req.seq === 0 &&
        fields(params, ['archived'], ['after', 'limit']) && typeof params.archived === 'boolean' &&
        (!Object.hasOwn(params, 'after') || (uuid(params.after) && params.after === params.after.toLowerCase())) &&
        (!Object.hasOwn(params, 'limit') || (integer(params.limit, 64) && params.limit > 0));
      break;
    case 'session.archive':
    case 'session.restore':
      valid = agentId && sessionId && !taskId && req.seq === 0 &&
        fields(params, ['expectedSeq']) && integer(params.expectedSeq, Number.MAX_SAFE_INTEGER);
      break;
    case 'session.create':
      valid = agentId && !sessionId && !taskId && fields(params, ['workspaceId']);
      if (valid && params.workspaceId !== auth.workspaceId) reject('forbidden');
      break;
    case 'session.events':
      valid = agentId && sessionId && !taskId && fields(params, [], ['waitMs', 'limit']) &&
        (!Object.hasOwn(params, 'waitMs') || integer(params.waitMs, 20000)) &&
        (!Object.hasOwn(params, 'limit') || (integer(params.limit, 256) && params.limit > 0));
      break;
    case 'task.send':
      valid = agentId && sessionId && taskId && fields(params, ['text'], ['expectedSeq']) &&
        (!Object.hasOwn(params, 'expectedSeq') || integer(params.expectedSeq, Number.MAX_SAFE_INTEGER)) &&
        text(params.text, TEXT_BYTES, true) && params.text.trim();
      break;
    case 'approval.respond':
      valid = agentId && sessionId && taskId && fields(params, ['approvalId', 'decision']) &&
        id(params.approvalId) && ['allow', 'deny'].includes(params.decision);
      break;
    case 'session.close':
    case 'task.cancel':
      valid = agentId && sessionId && (method === 'session.close' || taskId) && fields(params, []);
      break;
    default:
      reject('unsupported');
  }
  if (!valid) reject('invalid_request');
  if (agentId && !AGENTS.has(agentId)) reject('unsupported');
  if (agentId && !auth.agents.has(agentId)) reject('forbidden');
}

// 明确投影，不将原生协议的工具参数、命令行、堆栈等整包写入历史。
function project(type, data) {
  if (!record(data)) return type === 'error' ? { code: 'internal' } : null;
  switch (type) {
    case 'native.model':
      if (typeof data.name === 'string' && /^[A-Za-z0-9][A-Za-z0-9._:/+-]{0,127}$/.test(data.name) &&
          !data.name.includes('://')) return { name: data.name };
      break;
    case 'native.session':
      if (id(data.id) && /^[A-Za-z0-9]/.test(data.id)) return { id: data.id };
      break;
    case 'delta':
      if (text(data.text, TEXT_BYTES, true)) return { text: data.text };
      break;
    case 'tool':
    case 'tool.result': {
      const statuses = type === 'tool' ? ['started'] : ['completed', 'failed', 'declined'];
      if (text(data.name, 128) && statuses.includes(data.status)) return { name: data.name, status: data.status };
      break;
    }
    case 'progress':
      if (text(data.label, 256)) return { label: data.label };
      break;
    case 'file': {
      if (!text(data.path, 1024) || !['add', 'update', 'delete'].includes(data.action)) break;
      const file = data.path.replaceAll('\\', '/');
      if (file.includes(':') || file.split('/').some(part => !part || part === '.' || part === '..')) break;
      return { path: file, action: data.action };
    }
    case 'approval':
    case 'question': {
      if (!id(data.approvalId) || !text(data.title, 256) || !data.title.trim()) break;
      const card = { approvalId: data.approvalId, title: data.title };
      if (data.detail !== undefined) {
        if (!text(data.detail, 2048, true)) break;
        card.detail = data.detail;
      }
      return card;
    }
    case 'complete':
    case 'cancelled':
      return {};
    case 'error':
      return { code: SAFE_CODES.has(data.code) ? data.code : 'internal' };
  }
  return null;
}

function createSessions({ root, hostId, launch, now = Date.now }) {
  if (!uuid(hostId) || typeof launch !== 'function' || typeof now !== 'function') reject('invalid_request');
  const db = createStore(root, hostId, now);
  const slots = new Map();
  const retiring = new Map();
  const abandoned = new Map();
  const observers = new Map();
  let waiters = 0;
  let closing;

  function requiresNewSession(row) {
    return !!row.closed || !!row.resumeBlocked || (!ACTIVE.has(row.state) && row.seq > 0 &&
      !row.nativeId && !slots.get(row.sessionId)?.adapter);
  }

  function summary(row) {
    const { agentId, sessionId, workspaceId, title, state, taskId, seq, updatedAt } = row;
    const model = slots.get(sessionId)?.model ?? '';
    const out = { agentId, sessionId, workspaceId, model, title, state, taskId, seq,
      updatedAt, floor: row.floor, closed: !!row.closed, requiresNewSession: requiresNewSession(row) };
    if (state === 'waiting' && row.approval) out.approval = JSON.parse(row.approval);
    return out;
  }

  function directory(auth) {
    const sessions = db.rows(auth).map(summary);
    // 原目录属于完整快照，绝不截断后伪装成全量。
    if (Buffer.byteLength(JSON.stringify(sessions)) > PAGE_BYTES) reject('capacity');
    return sessions;
  }

  function directoryPage(auth, { archived, after, limit = 32 }) {
    const anchor = after ? db.get(after) : null;
    if (after && (!anchor || anchor.deviceId !== auth.deviceId || anchor.scope !== auth.scope ||
        !auth.agents.has(anchor.agentId) || !!anchor.archived !== archived)) reject('stale');
    const rows = db.rows(auth, archived, anchor, limit + 1);
    const sessions = [];
    let bytes = 0;
    for (const row of rows) {
      if (sessions.length === limit) break;
      const entry = { ...summary(row), archived };
      bytes += Buffer.byteLength(JSON.stringify(entry)) + 1;
      if (bytes > PAGE_BYTES) break;
      sessions.push(entry);
    }
    if (rows.length && !sessions.length) reject('capacity');
    const more = sessions.length < rows.length;
    return { sessions, more, next: more ? sessions.at(-1).sessionId : '' };
  }

  function interrupt(row) {
    row.state = 'interrupted';
    row.approval = null;
    db.append(row, 'error', { code: 'unavailable' });
  }

  // 仅对上个进程未收到可信终态的任务记中断，绝不重发输入或重建审批。
  try {
    db.write(() => { for (const row of db.active()) interrupt(row); });
  } catch {
    db.close();
    reject('unavailable');
  }

  function available(deviceId) {
    if (closing) reject('unavailable');
    if (db.revoked(deviceId)) reject('forbidden');
  }

  function owned(auth, agentId, sessionId) {
    const row = db.get(sessionId);
    if (!row || row.deviceId !== auth.deviceId) reject('not_found');
    if (row.agentId !== agentId || row.scope !== auth.scope || !auth.agents.has(row.agentId)) reject('forbidden');
    return row;
  }

  function wake(sessionId) {
    const group = observers.get(sessionId);
    if (group) for (const finish of group) finish();
    // 仅通知该手机的会话观察者。流式输出不为后台会话单独维持请求。
    if (!closing && observers.size && !sessionId.startsWith('@')) {
      const row = db.get(sessionId);
      if (row) wake('@' + row.deviceId);
    }
  }

  function wait(sessionId, waitMs, signal) {
    const group = observers.get(sessionId) ?? new Set();
    if (group.size >= MAX_WAITERS_PER_SESSION || waiters >= MAX_WAITERS) reject('capacity');
    if (signal?.aborted) reject('cancelled');
    return new Promise(resolve => {
      function finish() {
        if (!group.delete(finish)) return;
        --waiters;
        clearTimeout(timer);
        signal?.removeEventListener('abort', finish);
        if (!group.size) observers.delete(sessionId);
        resolve();
      }
      const timer = setTimeout(finish, waitMs);
      group.add(finish);
      observers.set(sessionId, group);
      ++waiters;
      signal?.addEventListener('abort', finish, { once: true });
    });
  }

  function live(slot, taskId) {
    return !closing && slots.get(slot.sessionId) === slot && slot.taskId === taskId;
  }

  function blockResume(row) {
    // 未确认原进程已释放，同一原生号仍由原会话占用，任何设备都不能重新附着。
    row.resumeBlocked = 1;
    if (row.archived) {
      // 归档后回收失败只影响续聊资格，不能改写已结束的任务或事件号。
      db.save(row);
    } else if (row.state === 'interrupted' || row.state === 'failed') {
      row.state = 'interrupted';
      db.save(row);
    } else {
      interrupt(row);
    }
  }

  function release(sessionId, adapter, archiving = false) {
    let resolve;
    const stopped = new Promise(done => { resolve = done; });
    retiring.set(sessionId, stopped);
    const timer = setTimeout(() => finish(false), CLOSE_MS);
    function finish(ok) {
      if (retiring.get(sessionId) !== stopped) return;
      clearTimeout(timer);
      retiring.delete(sessionId);
      if (!ok || archiving) {
        try {
          db.write(() => ok ? db.released(sessionId) : blockResume(db.get(sessionId)));
          wake(sessionId);
        } catch {
          void close().catch(() => {});
        }
      }
      resolve();
    }
    try {
      Promise.resolve(adapter.close()).then(() => finish(true), () => finish(false));
    } catch {
      finish(false);
    }
    return stopped;
  }

  function retire(slot, archiving = false) {
    if (!slot || slots.get(slot.sessionId) !== slot) return;
    slots.delete(slot.sessionId);
    clearTimeout(slot.timer);
    if (!slot.adapter) {
      abandoned.set(slot.sessionId, slot);
      return;
    }
    // 先撤掉事件接收资格，再关闭适配器。等待其释放时不持有数据库事务。
    return release(slot.sessionId, slot.adapter, archiving);
  }

  function receive(slot, event) {
    if (!record(event) || !id(event.taskId) || !live(slot, event.taskId)) return false;
    const { type, taskId } = event;
    const row = db.get(slot.sessionId);
    if (!row || row.closed || row.taskId !== taskId || !ACTIVE.has(row.state)) return false;
    const data = project(type, event.data);
    const asks = type === 'approval' || type === 'question';
    if (asks) {
      const approvalId = event.data?.approvalId;
      if (row.state !== 'running' || (id(approvalId) && db.decided(row, approvalId))) return false;
      // 无法展示完整申请或原生程序不支持答复时，不截断审批内容或留下永远无法答复的任务。
      if (!data || typeof slot.adapter?.answer !== 'function') {
        const code = data ? 'unsupported' : 'invalid_request';
        receive(slot, { type: 'error', taskId, data: { code } });
        return false;
      }
      row.state = 'waiting';
      row.approval = JSON.stringify({ type, ...data });
    }
    if (!data) return false;
    if (type === 'native.model') {
      // 仅展示当前进程实际报告的名称，不从手机请求或以往的模型选择推断。
      slot.model = data.name;
      if (observers.has('@' + slot.deviceId)) wake('@' + slot.deviceId);
      return true;
    }
    if (type === 'native.session') {
      if (row.nativeId === data.id) return true;
      if (row.nativeId || db.claimed(row.agentId, data.id)) {
        // 原生标识不能在同一会话被替换，也不能绑定到另一会话。
        row.state = 'failed';
        row.resumeBlocked = 1;
        row.approval = null;
        db.write(() => db.append(row, 'error', { code: 'conflict' }));
        retire(slot);
        wake(row.sessionId);
        return false;
      }
      row.nativeId = data.id;
      db.write(() => db.save(row));
      return true;
    }
    const terminal = TERMINAL.has(type);
    if (terminal) {
      row.approval = null;
      row.state = type === 'complete' ? 'completed' : type === 'cancelled' ? 'cancelled' : 'failed';
    }
    db.write(() => db.append(row, type, data));
    if (terminal) {
      clearTimeout(slot.timer);
      slot.taskId = '';
      if (type !== 'complete') retire(slot);
    }
    wake(row.sessionId);
    return true;
  }

  function emit(slot, event) {
    try {
      return receive(slot, event);
    } catch {
      // 无法确认落盘时不继续接受新操作，释放适配器，下一次打开时按中断恢复。
      void close().catch(() => {});
      return false;
    }
  }

  async function deliver(slot, auth, resumeId, text) {
    const { sessionId, agentId, taskId } = slot;
    try {
      if (!slot.adapter) {
        const adapter = await launch({ sessionId, agentId, cwd: auth.cwd, workspaceId: auth.workspaceId,
          ...(agentId === 'GEMINI' ? { deviceId: auth.deviceId } : {}),
          permissions: auth.permissions, resumeId: resumeId ?? undefined,
          emit: async event => !!slot.adapter && emit(slot, event) });
        if (!live(slot, taskId)) {
          if (adapter && !closing) release(sessionId, adapter);
          else await adapter?.close();
          return;
        }
        slot.adapter = adapter;
        if (!['send', 'cancel', 'close'].every(key => typeof adapter?.[key] === 'function')) {
          emit(slot, { taskId, type: 'error', data: { code: 'unsupported' } });
          return;
        }
      }
      await slot.adapter.send({ taskId, text });
    } catch (error) {
      const code = SAFE_CODES.has(error?.code) ? error.code : 'unavailable';
      emit(slot, { taskId, type: 'error', data: { code } });
    } finally {
      if (abandoned.get(sessionId) === slot) abandoned.delete(sessionId);
    }
  }

  async function control(slot, taskId, answer) {
    try {
      if (answer) await slot.adapter.answer({ taskId, ...answer });
      else {
        // 取消请求已送出，不代表原生程序真的已停。没有可信回执时保留中断状态。
        slot.timer = setTimeout(() => {
          if (!live(slot, taskId)) return;
          try {
            const row = db.get(slot.sessionId);
            db.write(() => interrupt(row));
            retire(slot);
            wake(row.sessionId);
          } catch {
            void close().catch(() => {});
          }
        }, CANCEL_MS);
        slot.timer.unref?.();
        await slot.adapter.cancel(taskId);
      }
    } catch {
      emit(slot, { taskId, type: 'error', data: { code: 'unavailable' } });
    }
  }

  // 所有可修改状态的操作都先写回执再调用进程。重试只查原回执，绝不重传。
  function mutate(auth, req) {
    const { agentId, sessionId, taskId, method, params } = req;
    const { deviceId, scope } = auth;
    let row = sessionId ? owned(auth, agentId, sessionId) : null;
    const digest = hash([scope, agentId, sessionId, taskId, method,
      params.workspaceId, params.text, params.approvalId, params.decision, params.expectedSeq]);
    const previous = db.previous(deviceId, req.id);
    const matching = previous ?? (method === 'task.send' && db.sent(deviceId, taskId));
    if (matching) {
      const result = JSON.parse(matching.body);
      owned(auth, result.agentId, result.sessionId);
      if (matching.digest !== digest) reject('conflict');
      if (!previous) db.write(() => db.remember(deviceId, req, digest, result));
      return result;
    }

    const slot = slots.get(sessionId);
    const moving = method === 'session.archive' || method === 'session.restore';
    let after;
    const result = db.write(() => {
      if ((row?.closed || row?.archived) && !moving) reject('conflict');
      switch (method) {
        case 'session.create':
          row = db.create(deviceId, scope, auth.workspaceId, agentId);
          break;
        case 'session.archive':
        case 'session.restore': {
          if (ACTIVE.has(row.state) || row.approval || slot?.taskId ||
              retiring.has(sessionId) || abandoned.has(sessionId)) reject('busy');
          if (params.expectedSeq !== row.seq) reject('stale');
          const archive = method === 'session.archive';
          if (!!row.archived === archive || (!row.closed && row.state === 'idle')) reject('conflict');
          // 有可验证的原生会话号才回收空闲进程。没有原生号时保留唯一的续聊渠道。
          const releasing = archive && !!slot && !!row.nativeId && !row.resumeBlocked;
          db.setArchived(row, archive, releasing);
          if (releasing) after = () => { retire(slot, true); };
          break;
        }
        case 'task.send': {
          if (params.expectedSeq !== undefined && params.expectedSeq !== row.seq) reject('stale');
          if (ACTIVE.has(row.state) || retiring.has(sessionId) || abandoned.has(sessionId)) reject('busy');
          if (requiresNewSession(row)) reject('unavailable');
          if (!slot && slots.size + retiring.size + abandoned.size >= MAX_ADAPTERS) reject('capacity');
          if (row.seq === 0) {
            const first = params.text.replace(/[\p{Cc}\p{Cf}\s]+/gu, ' ').trim();
            if (first) row.title = Array.from(first).slice(0, 66).join('');
          }
          row.taskId = taskId;
          row.state = 'running';
          db.append(row, 'user', { text: params.text });
          after = () => {
            const current = slot ?? { sessionId, agentId, deviceId };
            current.taskId = taskId;
            slots.set(sessionId, current);
            void deliver(current, auth, row.nativeId, params.text);
          };
          break;
        }
        case 'approval.respond': {
          const { approvalId, decision } = params;
          if (row.state !== 'waiting' || row.taskId !== taskId || !slot || !live(slot, taskId) ||
              JSON.parse(row.approval).approvalId !== approvalId) reject('stale');
          row.approval = null;
          row.state = 'running';
          db.append(row, 'approval.result', { approvalId, decision });
          after = () => { void control(slot, taskId, { approvalId, decision }); };
          break;
        }
        case 'task.cancel':
          if (!['running', 'waiting'].includes(row.state) || row.taskId !== taskId ||
              !slot || !live(slot, taskId)) reject('stale');
          row.approval = null;
          if (!slot.adapter) {
            row.state = 'cancelled';
            db.append(row, 'cancelled', {});
            after = () => { retire(slot); };
          } else {
            row.state = 'cancelling';
            row.updatedAt = now();
            db.save(row);
            after = () => { void control(slot, taskId); };
          }
          break;
        case 'session.close':
          if (taskId !== (ACTIVE.has(row.state) ? row.taskId : '')) reject('stale');
          row.closed = 1;
          row.updatedAt = now();
          if (ACTIVE.has(row.state)) interrupt(row);
          else db.save(row);
          after = () => { retire(slot); };
          break;
        default:
          reject('unsupported');
      }
      const receipt = summary(row);
      if (moving) {
        receipt.archived = !!row.archived;
        if (row.archived && row.nativeId) receipt.model = '';
      }
      db.remember(deviceId, req, digest, receipt);
      return receipt;
    });
    after?.();
    wake(row.sessionId);
    return result;
  }

  async function dispatch(device, req, grant, signal) {
    try {
      const auth = authorize(device, grant);
      const { deviceId } = auth;
      available(deviceId);
      validate(req, hostId, auth);
      if (signal?.aborted) reject('cancelled');
      const { agentId, sessionId, taskId, id, seq, method, params } = req;
      const envelope = { v: 1, hostId, agentId, sessionId, taskId, id };
      if (method === 'sessions.page') {
        return { ...envelope, seq: 0, result: directoryPage(auth, params) };
      }
      if (method === 'sessions.list') {
        let sessions = directory(auth);
        if (params.waitMs && hash(sessions) === params.cursor) {
          await wait('@' + deviceId, params.waitMs, signal);
          available(deviceId);
          if (signal?.aborted) reject('cancelled');
          sessions = directory(auth);
        }
        return { ...envelope, seq: 0, result: { sessions, cursor: hash(sessions) } };
      }
      if (method === 'session.events') {
        const { limit = 128, waitMs = 0 } = params;
        let row = owned(auth, agentId, sessionId);
        if (waitMs && row.seq === seq && !row.closed && !row.archived) {
          await wait(sessionId, waitMs, signal);
          available(deviceId);
          if (signal?.aborted) reject('cancelled');
          row = owned(authorize(deviceId, grant), agentId, sessionId);
        }
        const result = db.page(row, seq, limit);
        return { ...envelope, seq: result.latest, result };
      }
      const result = mutate(auth, req);
      // 先提交归档，再等本会话的空闲进程回收完毕。此时不持有数据库事务，
      // 其他会话可以继续。避免手机刚收到成功回执就恢复，却撞上仍在回收的 CLI。
      const retiringHere = method === 'session.archive' && retiring.get(sessionId);
      if (retiringHere) {
        await retiringHere;
        available(deviceId);
        if (signal?.aborted) reject('cancelled');
        owned(authorize(deviceId, grant), agentId, sessionId);
      }
      return { ...envelope, sessionId: result.sessionId, seq: result.seq, result };
    } catch (error) {
      if (error instanceof SessionFailure) throw error;
      reject('unavailable');
    }
  }

  // 仅供电脑端本地切换专用授权。失效任务先落盘并通知原设备，不能影响另一款助手。
  async function resetAgent(agentId) {
    if (closing) return;
    try {
      const targets = [...slots.values()].filter(slot => slot.agentId === agentId);
      db.write(() => {
        for (const slot of targets) {
          const row = db.get(slot.sessionId);
          if (row && ACTIVE.has(row.state)) interrupt(row);
        }
      });
      const stopping = targets.map(slot => {
        const pending = retire(slot);
        wake(slot.sessionId);
        return pending;
      });
      await Promise.all(stopping);
    } catch {
      void close().catch(() => {});
      reject('unavailable');
    }
  }

  async function revoke(device) {
    if (!uuid(device)) reject('invalid_request');
    const deviceId = device.toLowerCase();
    if (closing) reject('unavailable');
    try {
      db.write(() => {
        db.revoke(deviceId);
        for (const row of db.active()) if (row.deviceId === deviceId) interrupt(row);
      });
      const stopping = [];
      for (const slot of slots.values()) {
        if (slot.deviceId === deviceId) stopping.push(retire(slot));
      }
      wake('@' + deviceId);
      for (const sessionId of observers.keys()) {
        if (!sessionId.startsWith('@') && db.get(sessionId).deviceId === deviceId) wake(sessionId);
      }
      await Promise.all(stopping);
    } catch {
      void close().catch(() => {});
      reject('unavailable');
    }
  }

  async function shutdown() {
    try {
      db.write(() => {
        for (const row of db.active()) {
          if (row.nativeId && !slots.get(row.sessionId)?.adapter) row.resumeBlocked = 1;
          interrupt(row);
        }
        // 关闭服务不等待尚未返回的启动函数，旧实例不能与重启后的恢复并发附着。
        for (const sessionId of abandoned.keys()) {
          const row = db.get(sessionId);
          if (row.nativeId && !row.closed) blockResume(row);
        }
      });
    } catch {
      reject('unavailable');
    } finally {
      for (const sessionId of observers.keys()) wake(sessionId);
      for (const slot of slots.values()) retire(slot);
      await Promise.all(retiring.values());
      try { db.close(); } catch { reject('unavailable'); }
    }
  }

  function close() {
    closing ??= Promise.resolve().then(shutdown);
    return closing;
  }

  function stats() {
    if (closing) reject('unavailable');
    try {
      return { ...db.counts(), adapters: slots.size, waiters };
    } catch {
      reject('unavailable');
    }
  }

  return { dispatch, revoke, resetAgent, close, stats };
}

module.exports = { createSessions };
