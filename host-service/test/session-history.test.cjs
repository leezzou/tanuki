// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { setImmediate: tick } = require('node:timers/promises');
const { DatabaseSync } = require('node:sqlite');
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const { tmpdir } = require('node:os');
const { createSessions } = require('../sessions.cjs');

const hostId = randomUUID();
const first = randomUUID();
const other = randomUUID();
const workspaceId = 'history-test';

function target({ agentId, sessionId }) {
  return { agentId, sessionId };
}

function request(method, params = {}, fields = {}) {
  return { v: 1, hostId, agentId: '', sessionId: '', taskId: '', id: randomUUID(),
    seq: 0, method, params, ...fields };
}

function archive(row) {
  return request('session.archive', { expectedSeq: row.seq }, target(row));
}

function restore(row) {
  return request('session.restore', { expectedSeq: row.seq }, target(row));
}

function send(row) {
  return request('task.send', { text: '继续', expectedSeq: row.seq },
    { ...target(row), taskId: randomUUID() });
}

function fixture(t) {
  const root = fs.mkdtempSync(path.join(tmpdir(), 'douya-history-'));
  const grant = { revision: 'rev', workspaceId, cwd: root, agents: ['CODEX', 'PI'], permissions: ['chat'] };
  const adapters = [];
  const calls = [];
  // 固定时间刻意让所有会话在同一毫秒更新，验证二级排序和分页边界。
  const settings = { root, hostId, now: () => 50000, async launch(options) {
    const adapter = {
      options,
      async send(input) { calls.push(['send', input]); },
      async answer(input) { calls.push(['answer', input]); },
      async cancel(taskId) { calls.push(['cancel', taskId]); },
      async close() { calls.push(['close', options.sessionId]); },
      async event(row, type, data = {}) {
        return options.emit({ taskId: row.taskId, type, data });
      },
    };
    adapters.push(adapter);
    return adapter;
  } };
  let engine = createSessions(settings);
  t.after(async () => {
    await engine.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  async function call(req, device = first, auth = grant) {
    return (await engine.dispatch(device, req, auth)).result;
  }
  return {
    root, grant, adapters, calls, call, settings,
    get engine() { return engine; },
    async restart() { await engine.close(); engine = createSessions(settings); },
    create: (device = first, agentId = 'CODEX', auth = grant) =>
      call(request('session.create', { workspaceId }, { agentId }), device, auth),
    list: (...args) => call(request('sessions.list'), ...args),
    page: (archived, params = {}, ...args) => call(request('sessions.page', { archived, ...params }), ...args),
    events: row => call(request('session.events', {}, target(row))),
    close: row => call(request('session.close', {}, target(row))),
  };
}

test('关闭的空会话须显式归档，恢复不重新开通输入或投递任务', async t => {
  const f = fixture(t);
  const idle = await f.create();
  await assert.rejects(f.call(archive(idle)), { code: 'conflict' });
  const ended = await f.close(idle);
  const archived = await f.call(archive(ended));
  assert.deepEqual(archived, { ...ended, archived: true });
  assert.deepEqual((await f.list()).sessions, []);
  assert.deepEqual(await f.page(true), { sessions: [archived], more: false, next: '' });
  assert.deepEqual(await f.events(archived), { events: [], latest: 0, more: false });
  await assert.rejects(f.call(send(archived)), { code: 'conflict' });
  const restored = await f.call(restore(archived));
  assert.deepEqual(restored, { ...ended, archived: false });
  assert.deepEqual((await f.list()).sessions, [ended]);
  await assert.rejects(f.call(send(restored)), { code: 'conflict' });
  assert.deepEqual(f.calls, []);
});


test('运行、审批和取消时不接受归档或恢复，审批决定和原请求号跨重启保留', async t => {
  const f = fixture(t);
  const task = send(await f.create());
  const started = await f.call(task);
  await tick();
  const adapter = f.adapters[0];
  await assert.rejects(f.call(archive(started)), { code: 'busy' });
  const approval = { approvalId: 'approval-1', title: '确认修改文件？' };
  assert.equal(await adapter.event(task, 'approval', approval), true);
  const [waiting] = (await f.list()).sessions;
  assert.deepEqual(waiting.approval, { type: 'approval', ...approval });
  for (const req of [archive(waiting), restore(waiting)]) {
    await assert.rejects(f.call(req), { code: 'busy' });
  }
  const answer = request('approval.respond', { approvalId: approval.approvalId, decision: 'deny' },
    { ...target(task), taskId: task.taskId });
  const answered = await f.call(answer);
  const cancelling = await f.call(request('task.cancel', {}, { ...target(task), taskId: task.taskId }));
  assert.equal(cancelling.state, 'cancelling');
  await assert.rejects(f.call(archive(cancelling)), { code: 'busy' });
  await adapter.event(task, 'cancelled');
  await tick();
  const [done] = (await f.list()).sessions;
  const history = await f.events(done);
  assert.deepEqual(history.events.map(event => event.type), ['user', 'approval', 'approval.result', 'cancelled']);
  assert.deepEqual(history.events[2].data, answer.params);
  await assert.rejects(f.call(archive(waiting)), { code: 'stale' });
  const move = archive(done);
  const archived = await f.call(move);
  assert.equal(archived.seq, done.seq);
  await assert.rejects(f.call(archive(done)), { code: 'conflict' });
  await assert.rejects(f.call({ ...move, method: 'session.restore' }), { code: 'conflict' });
  await f.restart();
  assert.deepEqual(await f.events(done), history);
  assert.deepEqual(await f.call(answer), answered);
  assert.deepEqual(await f.call(task), started);
  assert.deepEqual(await f.call(move), archived);
  assert.equal((await f.page(true)).sessions[0].requiresNewSession, true);
  const undo = restore(done);
  const restored = await f.call(undo);
  assert.equal(restored.archived, false);
  assert.equal(restored.requiresNewSession, true);
  assert.deepEqual(await f.call(move), archived);
  assert.deepEqual(await f.call(undo), restored);
  assert.deepEqual((await f.list()).sessions, [done]);
  await assert.rejects(f.call(send(done)), { code: 'unavailable' });
  assert.deepEqual(await f.events(done), history);
  assert.deepEqual(f.calls.map(([name]) => name), ['send', 'answer', 'cancel', 'close']);
});

test('原生号已核准的进程在归档后释放，仅在恢复并明确发送后续聊', async t => {
  const f = fixture(t);
  const task = send(await f.create());
  await f.call(task);
  await tick();
  const adapter = f.adapters[0];
  await adapter.event(task, 'native.session', { id: 'native-1' });
  await adapter.event(task, 'native.model', { name: 'example' });
  await adapter.event(task, 'complete');
  const { sessions: [done], cursor } = await f.list();
  assert.equal(done.model, 'example');
  const watching = f.call(request('sessions.list', { cursor, waitMs: 2000 }));
  const waiting = f.call(request('session.events', { waitMs: 2000 }, { ...target(done), seq: done.seq }));
  assert.equal(f.engine.stats().waiters, 2);
  const archived = await f.call(archive(done));
  assert.equal(archived.model, '');
  assert.deepEqual((await watching).sessions, []);
  assert.deepEqual(await waiting, { events: [], latest: done.seq, more: false });
  const quiet = f.call(request('session.events', { waitMs: 2000 }, { ...target(done), seq: done.seq }));
  assert.equal(f.engine.stats().waiters, 0);
  assert.equal((await quiet).latest, done.seq);
  assert.equal(f.engine.stats().adapters, 0);
  assert.equal(await adapter.event(task, 'delta', { text: '迟到的输出' }), false);
  await assert.rejects(f.close(done), { code: 'conflict' });
  await assert.rejects(f.call(send(done)), { code: 'conflict' });
  await f.restart();
  const empty = await f.list();
  const watcher = f.call(request('sessions.list', { cursor: empty.cursor, waitMs: 2000 }));
  const restored = await f.call(restore(done));
  assert.equal(restored.requiresNewSession, false);
  assert.deepEqual((await watcher).sessions, [{ ...done, model: '' }]);
  assert.deepEqual(f.calls.map(([name]) => name), ['send', 'close']);
  assert.equal(f.adapters.length, 1);
  const next = await f.call(send(restored));
  await tick();
  assert.equal(f.adapters.length, 2);
  assert.equal(f.adapters[1].options.resumeId, 'native-1');
  assert.equal(next.seq, done.seq + 1);
});

test('无原生号时不销毁唯一续聊进程，不允许已归档会话继续操作', async t => {
  const f = fixture(t);
  const task = send(await f.create());
  await f.call(task);
  await tick();
  const adapter = f.adapters[0];
  await adapter.event(task, 'complete');
  const [done] = (await f.list()).sessions;
  const archived = await f.call(archive(done));
  assert.equal(f.engine.stats().adapters, 1);
  assert.equal(await adapter.event(task, 'approval', { approvalId: 'a', title: '继续' }), false);
  await assert.rejects(f.call(send(archived)), { code: 'conflict' });
  const restored = await f.call(restore(done));
  assert.equal(restored.requiresNewSession, false);
  const next = await f.call(send(restored));
  await tick();
  assert.equal(f.adapters.length, 1);
  assert.equal(next.state, 'running');
  await adapter.event(next, 'complete');
  await f.call(archive((await f.list()).sessions[0]));
  await f.restart();
  const [old] = (await f.page(true)).sessions;
  assert.equal(old.requiresNewSession, true);
  const unavailable = await f.call(restore(old));
  await assert.rejects(f.call(send(unavailable)), { code: 'unavailable' });
  assert.equal(f.adapters.length, 1);
});

test('收到归档回执后立刻恢复无需等待旧进程，任务不会再次投递', async t => {
  const f = fixture(t);
  const task = send(await f.create());
  await f.call(task);
  await tick();
  const adapter = f.adapters[0];
  await adapter.event(task, 'native.session', { id: 'native-slow-close' });
  await adapter.event(task, 'complete');
  const [done] = (await f.list()).sessions;
  let finish;
  adapter.close = () => new Promise(resolve => { finish = resolve; });
  let reported = false;
  const pending = f.call(archive(done)).then(value => { reported = true; return value; });
  await tick();
  try {
    assert.equal(reported, false);
    assert.equal((await f.page(true)).sessions.length, 1);
    await assert.rejects(f.call(restore(done)), { code: 'busy' });
    await assert.rejects(f.call(send(done)), { code: 'conflict' });
  } finally {
    finish();
  }
  const saved = await pending;
  const restored = await f.call(restore(saved));
  assert.equal(restored.seq, done.seq);
  assert.equal(restored.requiresNewSession, false);
  assert.equal(f.adapters.length, 1);
  assert.deepEqual(f.calls.map(([name]) => name), ['send']);
});

test('归档回收期间撤销设备时不返回结果，其他设备仍可新建会话', async t => {
  const f = fixture(t);
  const task = send(await f.create());
  await f.call(task);
  await tick();
  const adapter = f.adapters[0];
  await adapter.event(task, 'native.session', { id: 'native-revoked' });
  await adapter.event(task, 'complete');
  const [done] = (await f.list()).sessions;
  let finish;
  adapter.close = () => new Promise(resolve => { finish = resolve; });
  const pending = f.call(archive(done));
  const revoked = f.engine.revoke(first);
  try {
    const row = await f.create(other);
    assert.notEqual(row.sessionId, done.sessionId);
    assert.equal((await f.list(other)).sessions.length, 1);
  } finally {
    finish();
  }
  await assert.rejects(pending, { code: 'forbidden' });
  await revoked;
  await assert.rejects(f.call(restore(done)), { code: 'forbidden' });
});

test('回收中拒绝恢复，回收失败不改变已归档终态和历史序号', async t => {
  const f = fixture(t);
  const task = send(await f.create());
  await f.call(task);
  await tick();
  const adapter = f.adapters[0];
  await adapter.event(task, 'native.session', { id: 'native' });
  await adapter.event(task, 'complete');
  const [done] = (await f.list()).sessions;
  const history = await f.events(done);
  let fail;
  adapter.close = () => new Promise((_, reject) => { fail = reject; });
  const pending = f.call(archive(done));
  await assert.rejects(f.call(restore(done)), { code: 'busy' });
  fail(new Error('fixture'));
  await pending;
  const [blocked] = (await f.page(true)).sessions;
  assert.deepEqual(blocked, { ...done, archived: true, requiresNewSession: true });
  await f.restart();
  assert.deepEqual(await f.events(done), history);
  const restored = await f.call(restore(done));
  assert.equal(restored.requiresNewSession, true);
  await assert.rejects(f.call(send(restored)), { code: 'unavailable' });
});


test('目录按更新时间和会话号倒序翻页，过滤授权在截页之前，游标不能跨范围', async t => {
  const f = fixture(t);
  const rows = [];
  for (let i = 0; i < 9; ++i) rows.push(await f.create(first, i % 2 ? 'CODEX' : 'PI'));
  rows.sort((a, b) => a.sessionId < b.sessionId ? 1 : -1);
  const own = { ...f.grant, agents: ['CODEX'] };
  const restricted = { ...f.grant, revision: 'next' };
  const visible = rows.filter(row => row.agentId === 'CODEX');
  const page = await f.page(false, { limit: 2 }, first, own);
  assert.deepEqual(page.sessions, visible.slice(0, 2).map(row => ({ ...row, archived: false })));
  assert.equal(page.more, true);
  assert.equal(page.next, visible[1].sessionId);
  const after = { after: page.next, limit: 2 };
  assert.deepEqual(await f.page(false, after, first, own), {
    sessions: visible.slice(2).map(row => ({ ...row, archived: false })), more: false, next: '',
  });
  assert.deepEqual(await f.page(false, { after: rows.at(-1).sessionId }), { sessions: [], more: false, next: '' });
  await assert.rejects(f.page(true, after), { code: 'stale' });
  await assert.rejects(f.page(false, after, other), { code: 'stale' });
  await assert.rejects(f.page(false, after, first, restricted), { code: 'stale' });
  await assert.rejects(f.page(false, { after: randomUUID() }), { code: 'stale' });
  await assert.rejects(f.page(false, { after: rows.find(row => row.agentId === 'PI').sessionId }, first, own),
    { code: 'stale' });
  const ended = await f.close(visible[1]);
  await assert.rejects(f.call(archive(ended), other), { code: 'not_found' });
  await assert.rejects(f.call(archive(ended), first, restricted), { code: 'forbidden' });
  await f.call(archive(ended));
  await assert.rejects(f.page(false, after), { code: 'stale' });
  await assert.rejects(f.call(restore(ended), other), { code: 'not_found' });
  await assert.rejects(f.call(restore(ended), first, { ...own, permissions: [] }), { code: 'forbidden' });
  assert.deepEqual((await f.page(true, {}, other)).sessions, []);
  assert.deepEqual((await f.page(true, {}, first, restricted)).sessions, []);
  await f.engine.revoke(first);
  await f.restart();
  await assert.rejects(f.page(true), { code: 'forbidden' });
  await assert.rejects(f.call(restore(ended)), { code: 'forbidden' });
  await assert.rejects(f.events(ended), { code: 'forbidden' });
});

test('每台设备每个授权范围有独立的 128 条常用名额，容量不足拒绝恢复，不自动挤出其他历史', async t => {
  const f = fixture(t);
  const rows = [];
  for (let i = 0; i < 128; ++i) rows.push(await f.create());
  const ended = await f.close(rows[0]);
  const overflow = request('session.create', { workspaceId }, { agentId: 'CODEX' });
  await assert.rejects(f.call(overflow), { code: 'capacity' });
  assert.equal((await f.list()).sessions.length, 128);
  assert.equal((await f.page(false)).sessions.length, 32);
  const alt = { ...f.grant, revision: 'rev2' };
  const alternate = await f.create(first, 'PI', alt);
  const peer = await f.create(other);
  assert.deepEqual((await f.list(first, alt)).sessions, [alternate]);
  assert.deepEqual((await f.list(other)).sessions, [peer]);
  const archived = await f.call(archive(ended));
  const created = await f.call(overflow);
  const undo = restore(ended);
  await assert.rejects(f.call(undo), { code: 'capacity' });
  assert.deepEqual((await f.page(true)).sessions, [archived]);
  const active = (await f.list()).sessions;
  assert.equal(active.length, 128);
  assert.equal(active.some(row => row.sessionId === created.sessionId), true);
  const a = await f.page(false, { limit: 64 });
  const b = await f.page(false, { limit: 64, after: a.next });
  assert.equal(a.more, true);
  assert.equal(b.more, false);
  assert.deepEqual([...a.sessions, ...b.sessions], active.map(row => ({ ...row, archived: false })));
  await f.call(archive(await f.close(created)));
  await f.call(undo);
  assert.equal((await f.list()).sessions.length, 128);
  assert.equal(f.engine.stats().sessions, 131);
  assert.deepEqual(f.calls, []);
});

test('拒绝越界参数、不完整目标、非零信封序号以及越权附加字段', async t => {
  const f = fixture(t);
  const done = await f.close(await f.create());
  const addr = target(done);
  for (const params of [{}, { archived: 1 }, { archived: false, limit: 0 }, { archived: false, limit: 65 },
    { archived: true, limit: 1.5 }, { archived: true, after: '' }, { archived: false, after: true },
    { archived: false, after: 'abc' }, { archived: true, deviceId: first }]) {
    await assert.rejects(f.call(request('sessions.page', params)), { code: 'invalid_request' });
  }
  for (const fields of [addr, { seq: 1 }, { taskId: randomUUID() }]) {
    await assert.rejects(f.call(request('sessions.page', { archived: true }, fields)), { code: 'invalid_request' });
  }
  for (const method of ['session.archive', 'session.restore']) {
    for (const params of [{}, { expectedSeq: -1 }, { expectedSeq: 0.4 }, { expectedSeq: '0' },
      { expectedSeq: Number.MAX_SAFE_INTEGER + 1 }, { expectedSeq: 0, decision: 'allow' }]) {
      await assert.rejects(f.call(request(method, params, addr)), { code: 'invalid_request' });
    }
    for (const fields of [{ agentId: '' }, { sessionId: '' }, { seq: 1 }, { taskId: randomUUID() }]) {
      const req = request(method, { expectedSeq: 0 }, { ...addr, ...fields });
      await assert.rejects(f.call(req), { code: 'invalid_request' });
    }
  }
  assert.deepEqual((await f.list()).sessions, [done]);
  assert.equal((await f.page(true)).sessions.length, 0);
});


test('归档已提交、原进程尚未确认回收时服务异常退出，恢复只读历史且不可贸然附着', async t => {
  const f = fixture(t);
  const row = await f.create();
  await f.engine.close();
  // 子进程只操作当前夹具，直接退出以跳过服务的正常回收逻辑。
  const child = spawnSync(process.execPath, ['-e', `
    const { createSessions } = require(process.argv[1]);
    const { root, grant, task, move, device } = JSON.parse(process.argv[2]);
    const hub = createSessions({ root, hostId: task.hostId, launch: async ({ emit }) => ({
      async send({ taskId }) {
        await emit({ taskId, type: 'native.session', data: { id: 'test-native' } });
        await emit({ taskId, type: 'complete', data: {} });
      },
      async cancel() {},
      close() { return new Promise(() => {}); },
    }) });
    (async () => {
      await hub.dispatch(device, task, grant);
      await new Promise(resolve => setImmediate(resolve));
      // 模拟在数据库提交之后、回收和发送归档回执之前崩溃。
      void hub.dispatch(device, move, grant).catch(() => process.exit(1));
      await new Promise(resolve => setImmediate(resolve));
      process.exit(0);
    })().catch(() => process.exit(1));
  `, require.resolve('../sessions.cjs'), JSON.stringify({ root: f.root, grant: f.grant, task: send(row),
    move: archive({ ...row, seq: 2 }), device: first })], { timeout: 5000 });
  assert.equal(child.status, 0);
  await f.restart();
  const [saved] = (await f.page(true)).sessions;
  assert.equal(saved.state, 'completed');
  assert.equal(saved.seq, 2);
  assert.equal(saved.requiresNewSession, true);
  const restored = await f.call(restore(saved));
  assert.deepEqual((await f.events(restored)).events.map(event => event.type), ['user', 'complete']);
  await assert.rejects(f.call(send(restored)), { code: 'unavailable' });
  assert.deepEqual(f.calls, []);
});


test('旧库独占升级先校验电脑身份，保留历史、关闭状态、审批与去重回执', async t => {
  const f = fixture(t);
  const row = await f.create();
  const task = send(row);
  const receipt = await f.call(task);
  await tick();
  const adapter = f.adapters[0];
  await adapter.event(task, 'approval', { approvalId: 'ok', title: '允许操作？' });
  const answer = request('approval.respond', { approvalId: 'ok', decision: 'deny' },
    { ...target(task), taskId: task.taskId });
  const decision = await f.call(answer);
  await adapter.event(task, 'complete');
  const ended = await f.close(row);
  const history = await f.events(row);
  await f.engine.close();
  // 构造与旧版相同的列和版本标记，不触碰任何真实数据库。
  const file = path.join(f.root, 'sessions.sqlite');
  const original = new DatabaseSync(file);
  try {
    original.exec('DROP INDEX session_directory; ALTER TABLE sessions DROP COLUMN archived; UPDATE host SET version=1');
  } finally { original.close(); }
  assert.throws(() => createSessions({ ...f.settings, hostId: randomUUID() }), { code: 'forbidden' });
  const denied = new DatabaseSync(file);
  try {
    assert.equal(denied.prepare('SELECT version FROM host').get().version, 1);
    assert.equal(denied.prepare('PRAGMA table_info(sessions)').all().some(c => c.name === 'archived'), false);
  } finally { denied.close(); }
  await f.restart();
  assert.deepEqual((await f.list()).sessions, [ended]);
  assert.deepEqual((await f.page(true)).sessions, []);
  const archived = await f.call(archive(ended));
  assert.equal(archived.closed, true);
  assert.deepEqual(await f.call(task), receipt);
  assert.deepEqual(await f.call(answer), decision);
  assert.deepEqual(await f.events(row), history);
  await f.restart();
  assert.deepEqual((await f.page(true)).sessions, [archived]);
  assert.equal((await f.call(restore(ended))).closed, true);
  assert.deepEqual(await f.events(row), history);
  assert.deepEqual(f.calls.map(([name]) => name), ['send', 'answer', 'close']);
});


test('全库回执紧张时归档整笔回滚，普通关闭不能耗尽在途任务的取消名额', async t => {
  const f = fixture(t);
  const ended = await f.close(await f.create());
  const idle = await f.create();
  const ready = await f.create();
  await f.engine.close();
  // 单笔事务填到普通受理上限前一条，随后只允许取消和关闭。
  const db = new DatabaseSync(path.join(f.root, 'sessions.sqlite'));
  try {
    db.prepare(`WITH RECURSIVE seed(n) AS (
      SELECT 1 UNION ALL SELECT n+1 FROM seed WHERE n<32507
    ) INSERT INTO receipts(deviceId,id,method,sessionId,taskId,approvalId,digest,body)
      SELECT ?, 'fixture-' || n, 'task.send', ?, 't-' || n, NULL, '', '{}' FROM seed`)
      .run(first, ready.sessionId);
  } finally { db.close(); }
  await f.restart();
  const task = send(ready);
  const active = await f.call(task);
  await tick();
  await assert.rejects(f.call(archive(ended)), { code: 'capacity' });
  assert.equal((await f.list()).sessions.length, 3);
  assert.equal((await f.page(true)).sessions.length, 0);
  await f.call(request('task.cancel', {}, { ...target(active), taskId: active.taskId }));
  assert.deepEqual(f.calls.map(([name]) => name), ['send', 'cancel']);
  await f.adapters[0].event(task, 'cancelled');
  await f.engine.close();
  const reserve = new DatabaseSync(path.join(f.root, 'sessions.sqlite'));
  try {
    reserve.prepare(`WITH RECURSIVE seed(n) AS (
      SELECT 1 UNION ALL SELECT n+1 FROM seed WHERE n<127
    ) INSERT INTO receipts(deviceId,id,method,sessionId,taskId,approvalId,digest,body)
      SELECT ?, 'close-' || n, 'session.close', ?, '', NULL, '', '{}' FROM seed`)
      .run(first, ready.sessionId);
  } finally { reserve.close(); }
  await f.restart();
  await assert.rejects(f.close(idle), { code: 'capacity' });
  assert.equal((await f.list()).sessions.find(row => row.sessionId === idle.sessionId).closed, false);
});
