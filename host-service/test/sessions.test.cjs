// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const { tmpdir } = require('node:os');
const { setImmediate: tick } = require('node:timers/promises');
const { createSessions } = require('../sessions.cjs');

// 只使用本测试创建的临时目录和内存中的假适配器。
const hostId = randomUUID();
const alice = randomUUID();
const bob = randomUUID();
const agentId = 'CODEX';
const workspaceId = 'workspace-a';

function request(method, params = {}, fields = {}) {
  return { v: 1, hostId, agentId: '', sessionId: '', taskId: '', id: randomUUID(),
    seq: 0, method, params, ...fields };
}

function open(agent = agentId) {
  return request('session.create', { workspaceId }, { agentId: agent });
}

function turn(sessionId, text = '请查看项目', taskId = randomUUID()) {
  return request('task.send', { text }, { agentId, sessionId, taskId });
}

function target({ agentId, sessionId, taskId }) {
  return { agentId, sessionId, taskId };
}

function events(sessionId, seq = 0, params = {}) {
  return request('session.events', params, { agentId, sessionId, seq });
}

function reply(turn, approvalId, decision) {
  return request('approval.respond', { approvalId, decision }, target(turn));
}

function pending() {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
}

function fixture(t, overrides = {}) {
  const root = fs.mkdtempSync(path.join(tmpdir(), 'douya-sessions-'));
  const cwd = fs.mkdtempSync(path.join(root, 'workspace-'));
  const grant = { revision: 'r01', workspaceId, cwd, agents: ['CODEX', 'CLAUDE'],
    permissions: ['chat', 'files.read'] };
  const adapters = [];
  const calls = [];
  let time = 50_000;
  function makeAdapter(options) {
    const adapter = {
      options,
      async send(input) { calls.push(['send', input]); },
      async answer(input) { calls.push(['answer', input]); },
      async cancel(task) { calls.push(['cancel', task]); },
      async close() { calls.push(['close', options.sessionId]); },
      async emit(task, type, data = {}) {
        return options.emit({ taskId: task.taskId, type, data });
      },
    };
    adapters.push(adapter);
    return adapter;
  }
  const settings = { root, hostId, now: () => ++time,
    launch: async options => makeAdapter(options), ...overrides };
  let engine;
  const f = {
    root, grant, settings, adapters, calls, makeAdapter,
    start() { engine = createSessions(settings); return engine; },
    get engine() { return engine; },
    async call(req, device = alice, auth = grant, signal) {
      return engine.dispatch(device, req, auth, signal);
    },
    async create(device = alice) { return (await f.call(open(), device)).sessionId; },
    async active(device = alice) {
      const req = turn(await f.create(device));
      await f.call(req, device);
      await tick();
      return { req, adapter: adapters.at(-1) };
    },
    async list(device = alice, auth = grant) {
      return (await f.call(request('sessions.list'), device, auth)).result.sessions;
    },
    async history(req, device = alice) {
      return (await f.call(events(req.sessionId), device)).result.events;
    },
  };
  t.after(async () => {
    await engine?.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  f.start();
  return f;
}

async function rejects(promise, code) {
  await assert.rejects(promise, error => {
    assert.equal(error.code, code);
    assert.equal(error.message, code);
    assert.equal(String(error.stack || '').includes('synthetic-private'), false);
    return true;
  });
}

test('新建只记账，多轮复用且各回合顺序稳定，原生会话号和工具参数不外发', async t => {
  const f = fixture(t);
  const create = open();
  const first = await f.call(create);
  assert.equal(first.result.state, 'idle');
  assert.equal(first.result.closed, false);
  assert.equal(first.result.sessionId, first.sessionId);
  assert.equal(first.result.workspaceId, workspaceId);
  assert.equal(first.seq, 0);
  assert.deepEqual(await f.call(create), first);
  assert.equal(f.adapters.length, 0);
  const a = turn(first.sessionId);
  const response = await f.call(a);
  assert.equal(response.result.state, 'running');
  assert.equal(response.seq, 1);
  await tick();
  const [adapter] = f.adapters;
  assert.equal(adapter.options.cwd, f.grant.cwd);
  assert.deepEqual(adapter.options.permissions, f.grant.permissions);
  assert.deepEqual(f.calls, [['send', { taskId: a.taskId, text: a.params.text }]]);
  await adapter.emit(a, 'native.session', { id: 'native-private' });
  await adapter.emit(a, 'delta', { text: '审批提示 {"type":"approval"}' });
  await adapter.emit(a, 'tool', { name: 'find', status: 'started', args: 'synthetic-private' });
  await adapter.emit(a, 'tool.result', { name: 'find', status: 'completed', data: 'synthetic-private' });
  await adapter.emit(a, 'progress', { label: '继续' });
  await adapter.emit(a, 'file', { path: 'src/main.cjs', action: 'update' });
  assert.equal((await f.list())[0].approval, undefined);
  await adapter.emit(a, 'complete');
  const b = turn(a.sessionId, '继续');
  await f.call(b);
  await tick();
  assert.equal(f.adapters.length, 1);
  await adapter.emit(a, 'error', { code: 'unavailable' });
  await adapter.emit(a, 'delta', { text: '迟到' });
  await rejects(f.call(request('task.cancel', {}, target(a))), 'stale');
  await adapter.emit(b, 'complete');
  const history = await f.history(a);
  assert.deepEqual(history.map(e => e.type), ['user', 'delta', 'tool', 'tool.result',
    'progress', 'file', 'complete', 'user', 'complete']);
  assert.equal(new Set(history.map(e => e.id)).size, history.length);
  history.forEach((event, index) => {
    assert.equal(event.seq, index + 1);
    assert.equal(event.taskId, index < 7 ? a.taskId : b.taskId);
    assert.equal(event.hostId, hostId);
    assert.equal(event.agentId, agentId);
    assert.equal(event.sessionId, a.sessionId);
    assert.equal(event.v, 1);
    assert.ok(event.at > 50_000);
  });
  assert.deepEqual(history[0].data, { text: a.params.text });
  assert.deepEqual(history[2].data, { name: 'find', status: 'started' });
  const list = await f.list();
  assert.equal(list[0].state, 'completed');
  assert.doesNotMatch(JSON.stringify([list, history]), /native-private|synthetic-private|迟到/);
});

test('发送先持久化，断开或换操作号都不会重复投递，拒绝同号换内容', async t => {
  const launch = pending();
  const f = fixture(t, { launch: async options => {
    await launch.promise;
    return f.makeAdapter(options);
  } });
  const sessionId = await f.create();
  const pasted = '第一行\u0085第二行';
  const req = turn(sessionId, pasted);
  const signal = new AbortController();
  const accepted = f.call(req, alice, f.grant, signal.signal);
  signal.abort();
  const duplicate = await f.call(req);
  assert.deepEqual(await accepted, duplicate);
  const alias = { ...req, id: randomUUID(), seq: 1 };
  const second = await f.call(alias);
  assert.equal(second.id, alias.id);
  assert.deepEqual(second.result, duplicate.result);
  await rejects(f.call({ ...req, params: { text: '不同' } }), 'conflict');
  await rejects(f.call({ ...alias, taskId: randomUUID() }), 'conflict');
  await rejects(f.call(turn(sessionId, '不同', req.taskId)), 'conflict');
  await rejects(f.call(turn(sessionId, '还在运行')), 'busy');
  assert.equal((await f.history(req)).length, 1);
  assert.equal((await f.history(req))[0].data.text, pasted);
  assert.equal(f.adapters.length, 0);
  launch.resolve();
  await tick();
  assert.equal(f.calls.length, 1);
  await f.adapters[0].emit(req, 'native.session', { id: 'resume01' });
  await f.adapters[0].emit(req, 'complete');
  await f.engine.close();
  f.start();
  assert.deepEqual(await f.call(req), duplicate);
  assert.deepEqual(await f.call(alias), second);
  assert.equal(f.adapters.length, 1);
  const next = turn(sessionId, '明确发送新消息');
  await f.call(next);
  await tick();
  assert.equal(f.adapters[1].options.resumeId, 'resume01');
  assert.deepEqual(f.calls.filter(([name]) => name === 'send').map(([, input]) => input.taskId),
    [req.taskId, next.taskId]);
});

test('审批和提问仅能由原设备对当前任务答复一次，无授权不能借旧回执恢复', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  const approval = { approvalId: 'approval-1', title: '读取文件', detail: 'src/main.cjs' };
  await adapter.emit(req, 'approval', { ...approval, args: 'synthetic-private' });
  await adapter.emit(req, 'approval', approval);
  assert.deepEqual((await f.list())[0].approval, { ...approval, type: 'approval' });
  assert.equal(f.engine.stats().waiting, 1);
  assert.deepEqual(await f.list(bob), []);
  const allow = reply(req, approval.approvalId, 'allow');
  for (const call of [allow, events(req.sessionId), req, request('session.close', {}, target(req))]) {
    await rejects(f.call(call, bob), 'not_found');
  }
  for (const change of [{ revision: 'r02' }, { cwd: f.root }, { workspaceId: 'other' }]) {
    const grant = { ...f.grant, ...change };
    assert.deepEqual(await f.list(alice, grant), []);
    await rejects(f.call(allow, alice, grant), 'forbidden');
    await rejects(f.call(req, alice, grant), 'forbidden');
  }
  for (const change of [{ permissions: [] }, { agents: ['CLAUDE'] }]) {
    await rejects(f.call(allow, alice, { ...f.grant, ...change }), 'forbidden');
  }
  await rejects(f.call({ ...allow, agentId: 'CLAUDE' }), 'forbidden');
  await rejects(f.call({ ...allow, taskId: randomUUID() }), 'stale');
  await rejects(f.call(reply(req, 'other', 'allow')), 'stale');
  const approved = await f.call(allow);
  assert.deepEqual(await f.call(allow), approved);
  await rejects(f.call(reply(req, approval.approvalId, 'deny')), 'stale');
  assert.equal(approved.result.state, 'running');
  assert.equal(approved.result.approval, undefined);
  await adapter.emit(req, 'approval', approval);
  assert.equal((await f.list())[0].approval, undefined);
  await adapter.emit(req, 'question', { approvalId: 'q-2', title: '继续？' });
  assert.equal((await f.list())[0].approval.type, 'question');
  await f.call(reply(req, 'q-2', 'deny'));
  await adapter.emit(req, 'complete');
  assert.deepEqual(f.calls.filter(([name]) => name === 'answer'), [
    ['answer', { taskId: req.taskId, approvalId: 'approval-1', decision: 'allow' }],
    ['answer', { taskId: req.taskId, approvalId: 'q-2', decision: 'deny' }],
  ]);
  const history = await f.history(req);
  assert.deepEqual(history.map(e => e.type), ['user', 'approval', 'approval.result',
    'question', 'approval.result', 'complete']);
  assert.doesNotMatch(JSON.stringify(history), /synthetic-private/);
});

test('撤销仅取消该设备任务和等待请求，旧票据重启后仍失效', async t => {
  const f = fixture(t);
  const a = await f.active();
  const b = await f.active(bob);
  await a.adapter.emit(a.req, 'approval', { approvalId: 'a1', title: '继续' });
  const wait = rejects(f.call(events(a.req.sessionId, 2, { waitMs: 20000 })), 'forbidden');
  assert.equal(f.engine.stats().waiters, 1);
  await f.engine.revoke(alice);
  await wait;
  await f.engine.revoke(alice);
  assert.equal(f.engine.stats().waiters, 0);
  assert.equal(f.engine.stats().active, 1);
  assert.equal(f.engine.stats().adapters, 1);
  assert.deepEqual(f.calls.filter(([name]) => name === 'close'), [['close', a.req.sessionId]]);
  await a.adapter.emit(a.req, 'delta', { text: '撤销后' });
  await rejects(f.list(), 'forbidden');
  await rejects(f.call(a.req), 'forbidden');
  await rejects(f.call(reply(a.req, 'a1', 'allow')), 'forbidden');
  await b.adapter.emit(b.req, 'complete');
  assert.equal((await f.list(bob))[0].state, 'completed');
  await f.engine.close();
  f.start();
  await rejects(f.list(), 'forbidden');
  assert.equal((await f.list(bob))[0].state, 'completed');
  assert.equal(f.engine.stats().adapters, 0);
});

test('取消只影响确切回合并使旧审批失效，下一轮仅用该会话的原生标识重建', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  await adapter.emit(req, 'native.session', { id: 'native.r1' });
  await adapter.emit(req, 'approval', { approvalId: 'a1', title: '继续' });
  const cancel = request('task.cancel', {}, target(req));
  const receipt = await f.call(cancel);
  assert.equal(receipt.result.state, 'cancelling');
  assert.equal(receipt.result.approval, undefined);
  assert.deepEqual(await f.call(cancel), receipt);
  await rejects(f.call(reply(req, 'a1', 'allow')), 'stale');
  await rejects(f.call(turn(req.sessionId)), 'busy');
  await adapter.emit(req, 'cancelled');
  const second = turn(req.sessionId);
  await f.call(second);
  await tick();
  assert.equal(f.adapters[1].options.resumeId, 'native.r1');
  assert.deepEqual(await f.call(cancel), receipt);
  await rejects(f.call({ ...cancel, id: randomUUID() }), 'stale');
  await adapter.emit(second, 'complete');
  assert.equal((await f.list())[0].state, 'running');
  assert.deepEqual(f.calls.filter(([name]) => name === 'cancel'), [['cancel', req.taskId]]);
  await f.adapters[1].emit(second, 'complete');
  assert.equal((await f.list())[0].state, 'completed');
});

test('在首次投递前取消、关闭或撤销，迟到的适配器只能释放，不能发送', async t => {
  for (const action of ['task.cancel', 'session.close', 'revoke']) {
    const gate = pending();
    const f = fixture(t, { launch: async options => {
      await gate.promise;
      return f.makeAdapter(options);
    } });
    const req = turn(await f.create());
    await f.call(req);
    if (action === 'revoke') await f.engine.revoke(alice);
    else await f.call(request(action, {}, target(req)));
    gate.resolve();
    await tick();
    assert.deepEqual(f.calls, [['close', req.sessionId]]);
    if (action === 'task.cancel') assert.equal((await f.list())[0].state, 'cancelled');
    if (action === 'session.close') assert.equal((await f.list())[0].closed, true);
  }
});

test('永久关闭保留历史，遗漏或过期的活动任务编号不能关闭正在运行的会话', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  const close = request('session.close', {}, target(req));
  await rejects(f.call({ ...close, taskId: '' }), 'stale');
  await rejects(f.call({ ...close, taskId: randomUUID() }), 'stale');
  const receipt = await f.call(close);
  assert.equal(receipt.result.state, 'interrupted');
  assert.equal(receipt.result.closed, true);
  assert.deepEqual(await f.call(close), receipt);
  await adapter.emit(req, 'complete');
  await rejects(f.call(turn(req.sessionId)), 'conflict');
  assert.deepEqual((await f.history(req)).map(e => e.type), ['user', 'error']);
  const empty = await f.create();
  const closed = await f.call(request('session.close', {}, { agentId, sessionId: empty }));
  assert.equal(closed.result.closed, true);
  await f.engine.close();
  f.start();
  assert.ok((await f.list()).every(summary => summary.closed));
  await rejects(f.call(turn(req.sessionId)), 'conflict');
  assert.equal(f.adapters.length, 1);
});

test('长轮询断线只解除等待，已提交的分页事件连续补齐，禁止未来的水位', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  const cursor = events(req.sessionId, 1, { waitMs: 20000 });
  const signal = new AbortController();
  const cancelled = rejects(f.call(cursor, alice, f.grant, signal.signal), 'cancelled');
  const waiting = f.call(cursor);
  assert.equal(f.engine.stats().waiters, 2);
  signal.abort();
  await cancelled;
  assert.equal(f.engine.stats().waiters, 1);
  assert.equal(f.engine.stats().active, 1);
  await adapter.emit(req, 'delta', { text: '开始' });
  assert.equal((await waiting).result.events[0].data.text, '开始');
  assert.equal(f.engine.stats().waiters, 0);
  assert.equal((await f.call(events(req.sessionId, 2, { waitMs: 5 }))).result.events.length, 0);
  await adapter.emit(req, 'delta', { text: '第二页' });
  await adapter.emit(req, 'complete');
  const page1 = await f.call(events(req.sessionId, 0, { limit: 2 }));
  assert.deepEqual(page1.result.events.map(e => e.seq), [1, 2]);
  assert.equal(page1.result.more, true);
  assert.equal(page1.result.latest, 4);
  assert.equal(page1.seq, 4);
  const page2 = await f.call(events(req.sessionId, 2, { limit: 2 }));
  assert.deepEqual(page2.result.events.map(e => e.seq), [3, 4]);
  assert.equal(page2.result.more, false);
  await rejects(f.call(events(req.sessionId, 5)), 'stale');
  assert.equal(f.calls.length, 1);
});

test('同时等待数有上限，服务退出会释放等待者，重复关闭无副作用', async t => {
  const f = fixture(t);
  const { req } = await f.active();
  const pendingReads = [];
  for (let i = 0; i < 20; i++) {
    pendingReads.push(f.call(events(req.sessionId, 1, { waitMs: 20000 })).catch(e => e.code));
  }
  assert.ok(f.engine.stats().waiters > 0 && f.engine.stats().waiters < 20);
  await Promise.all([f.engine.close(), f.engine.close()]);
  const outcomes = await Promise.all(pendingReads);
  assert.ok(outcomes.includes('capacity'));
  assert.ok(outcomes.includes('unavailable'));
  assert.ok(outcomes.every(value => ['capacity', 'unavailable'].includes(value)));
  assert.equal(f.calls.filter(([name]) => name === 'close').length, 1);
  await rejects(f.list(), 'unavailable');
});

test('日志按字节裁剪，旧游标明确过期，最近事件重启后仍可分页读取且不重复执行', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  const chunk = 'x'.repeat(64 * 1024);
  for (let i = 0; i < 40; i++) await adapter.emit(req, 'delta', { text: chunk });
  await adapter.emit(req, 'complete');
  await rejects(f.call(events(req.sessionId)), 'stale');
  const { result } = await f.call(events(req.sessionId, 30));
  assert.equal(result.latest, 42);
  assert.equal(result.more, true);
  assert.equal(result.events[0].seq, 31);
  assert.ok(Buffer.byteLength(JSON.stringify(result)) <= 512 * 1024);
  await f.engine.close();
  f.start();
  await rejects(f.call(events(req.sessionId)), 'stale');
  assert.equal((await f.call(events(req.sessionId, 41))).result.events[0].type, 'complete');
  await f.call(req);
  assert.equal(f.adapters.length, 1);
  await rejects(f.call(turn(req.sessionId)), 'unavailable');
});

test('严格的请求目标和字段限制，手机不能给适配器传账号、路径、命令或环境变量', async t => {
  const f = fixture(t);
  const sessionId = await f.create();
  const valid = turn(sessionId);
  for (const bad of [
    { ...valid, id: 'a'.repeat(129) }, { ...valid, taskId: 'bad/' },
    { ...valid, sessionId: '' }, { ...valid, agentId: '' }, { ...valid, v: 2 },
    { ...valid, seq: Number.MAX_SAFE_INTEGER + 1 }, { ...valid, seq: -1 },
    { ...valid, env: {} }, { ...valid, params: { text: '' } },
    { ...valid, params: { text: '中'.repeat(22000) } },
    { ...valid, params: { text: '含空字符\u0000' } },
    { ...valid, params: { text: 'a', command: 'cmd' } },
    { ...valid, params: { text: 'a', apiKey: 'synthetic-private' } },
    { ...valid, params: [] }, { ...valid, params: null },
    { ...open(), params: { workspaceId, cwd: f.root } },
    { ...open(), params: { workspaceId, resumeId: 'a' } },
    events(sessionId, 0, { waitMs: 20001 }), events(sessionId, 0, { limit: 257 }),
    events(sessionId, 0, { limit: 0 }), { ...events(sessionId), taskId: 'arbitrary' },
    request('sessions.list', {}, { agentId }), reply(valid, 'a', 'always'),
  ]) await rejects(f.call(bad), 'invalid_request');
  await rejects(f.call({ ...valid, hostId: randomUUID() }), 'forbidden');
  await rejects(f.call(open(), alice, null), 'forbidden');
  await rejects(f.call(open(), alice, { ...f.grant, permissions: ['terminal'] }), 'forbidden');
  await rejects(f.call({ ...open(), params: { workspaceId: 'other' } }), 'forbidden');
  await rejects(f.call(open('DSH')), 'unsupported');
  await rejects(f.call(open('CUSTOM')), 'unsupported');
  await rejects(f.call(request('unknown')), 'unsupported');
  assert.equal(f.adapters.length, 0);
});

test('不信任适配器中的路径、参数和原始错误，失败不能自动另开空会话', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  for (const pathname of ['../a', 'C:\\a', 'a/../b', '/tmp/a', 'a\nb']) {
    await adapter.emit(req, 'file', { path: pathname, action: 'update' });
  }
  await adapter.emit(req, 'native.session', { id: '--synthetic-private' });
  await adapter.emit(req, 'delta', { text: 'z'.repeat(65537) });
  await adapter.emit(req, 'user', { text: 'synthetic-private' });
  await adapter.emit(req, 'error', { code: 'synthetic-private', stack: 'synthetic-private' });
  const history = await f.history(req);
  assert.deepEqual(history.map(e => e.type), ['user', 'error']);
  assert.deepEqual(history.at(-1).data, { code: 'internal' });
  assert.equal((await f.list())[0].state, 'failed');
  await rejects(f.call(turn(req.sessionId)), 'unavailable');
  assert.equal(f.adapters.length, 1);
  assert.doesNotMatch(JSON.stringify([history, await f.list()]), /synthetic-private/);
});

test('数据库独占，不能以另一主机身份接管历史，损坏时拒绝重建', async t => {
  const f = fixture(t);
  const { req } = await f.active();
  assert.throws(() => createSessions(f.settings), { code: 'busy' });
  assert.equal((await f.list())[0].state, 'running');
  await f.engine.close();
  assert.throws(() => createSessions({ ...f.settings, hostId: randomUUID() }), { code: 'forbidden' });
  f.start();
  assert.equal((await f.list())[0].state, 'interrupted');
  assert.equal((await f.history(req)).at(-1).type, 'error');
  await f.engine.close();
  const file = path.join(f.root, 'sessions.sqlite');
  if (process.platform !== 'win32') assert.equal(fs.statSync(file).mode & 0o077, 0);
  fs.writeFileSync(file, 'synthetic-private');
  assert.throws(() => createSessions(f.settings), { code: 'unavailable' });
  assert.equal(fs.readFileSync(file, 'utf8'), 'synthetic-private');
});

test('子进程投递后在待审批状态直接退出，重启恢复为中断，不重复发送或保留审批权', async t => {
  const f = fixture(t);
  const req = turn(await f.create());
  await f.engine.close();
  // 独立 Node 进程只操作测试目录，模拟没有任何收尾回调的异常终止。
  const child = spawnSync(process.execPath, ['-e', `
    const { createSessions } = require(process.argv[1]);
    const { root, grant, req, device } = JSON.parse(process.argv[2]);
    const hub = createSessions({ root, hostId: req.hostId, launch: async ({ emit }) => ({
      async send({ taskId }) {
        await emit({ taskId, type: 'native.session', data: { id: 'recover-01' } });
        await emit({ taskId, type: 'approval', data: { approvalId: 'x', title: '继续' } });
        process.exit(73);
      },
      async cancel() {}, async close() {}, async answer() {},
    }) });
    hub.dispatch(device, req, grant).catch(() => process.exit(74));
  `, require.resolve('../sessions.cjs'), JSON.stringify({
    root: f.root, grant: f.grant, req, device: alice,
  })], { cwd: f.root, env: {}, timeout: 10000, stdio: 'ignore' });
  assert.equal(child.status, 73);
  f.start();
  const [summary] = await f.list();
  assert.equal(summary.state, 'interrupted');
  assert.equal(summary.approval, undefined);
  assert.equal(summary.closed, false);
  assert.deepEqual((await f.history(req)).map(e => e.type), ['user', 'approval', 'error']);
  await f.call(req);
  await rejects(f.call(reply(req, 'x', 'allow')), 'stale');
  assert.equal(f.adapters.length, 0);
  await f.call(turn(req.sessionId, '请继续之前的对话'));
  await tick();
  assert.equal(f.adapters[0].options.resumeId, 'recover-01');
  assert.equal(f.calls.length, 1);
});

test('适配器启动、发送、取消、答复和关闭异常不外泄、不重放', async t => {
  for (const phase of ['launch', 'send', 'cancel', 'answer', 'close']) {
    const fail = async () => { throw Error('synthetic-private'); };
    const f = fixture(t, { launch: async options => {
      if (phase === 'launch') return fail();
      const adapter = f.makeAdapter(options);
      adapter[phase] = fail;
      return adapter;
    } });
    const req = turn(await f.create());
    const receipt = await f.call(req);
    await tick();
    if (phase === 'cancel') await f.call(request('task.cancel', {}, target(req)));
    if (phase === 'answer') {
      await f.adapters[0].emit(req, 'approval', { approvalId: 'p1', title: '继续' });
      const answer = reply(req, 'p1', 'allow');
      const accepted = await f.call(answer);
      assert.deepEqual(await f.call(answer), accepted);
    }
    if (phase === 'close') await f.call(request('session.close', {}, target(req)));
    await tick();
    assert.deepEqual(await f.call(req), receipt);
    const list = await f.list();
    assert.ok(['failed', 'interrupted'].includes(list[0].state));
    assert.doesNotMatch(JSON.stringify([list, await f.history(req)]), /synthetic-private/);
    await f.engine.close();
  }
});

test('摘要区分现有进程可继续、重启后需要新建以及有原生标识可恢复三种情况', async t => {
  const f = fixture(t);
  const fresh = await f.call(open());
  assert.equal(fresh.result.requiresNewSession, false);
  const a = await f.active();
  const b = await f.active();
  await b.adapter.emit(b.req, 'native.session', { id: 'native-b' });
  await a.adapter.emit(a.req, 'complete');
  await b.adapter.emit(b.req, 'complete');
  assert.ok((await f.list()).every(row => row.requiresNewSession === false));
  await f.engine.close();
  f.start();
  const rows = new Map((await f.list()).map(row => [row.sessionId, row]));
  assert.equal(rows.get(a.req.sessionId).requiresNewSession, true);
  assert.equal(rows.get(b.req.sessionId).requiresNewSession, false);
  assert.equal(rows.get(fresh.sessionId).requiresNewSession, false);
  await rejects(f.call(turn(a.req.sessionId)), 'unavailable');
  const close = request('session.close', {}, { agentId, sessionId: b.req.sessionId });
  assert.equal((await f.call(close)).result.requiresNewSession, true);
  assert.equal(f.adapters.length, 2);
});

test('撤销按设备 UUID 识别，不能通过大小写变体绕开撤销或重复投递', async t => {
  const f = fixture(t);
  const { req } = await f.active();
  await f.call(req, alice.toUpperCase());
  assert.equal(f.adapters.length, 1);
  await f.engine.revoke(alice.toUpperCase());
  await rejects(f.list(alice), 'forbidden');
  await rejects(f.list(alice.toUpperCase()), 'forbidden');
  assert.equal(f.engine.stats().active, 0);
});

test('不同手机不能声明同一个原生会话，冲突仅停止后来的进程', async t => {
  const f = fixture(t);
  const a = await f.active();
  const b = await f.active(bob);
  await a.adapter.emit(a.req, 'native.session', { id: 'native-shared' });
  await b.adapter.emit(b.req, 'native.session', { id: 'native-shared' });
  assert.equal((await f.list())[0].state, 'running');
  const [blocked] = await f.list(bob);
  assert.equal(blocked.state, 'failed');
  assert.equal(blocked.requiresNewSession, true);
  assert.deepEqual((await f.history(b.req, bob)).at(-1).data, { code: 'conflict' });
  await a.adapter.emit(a.req, 'complete');
  await f.engine.close();
  f.start();
  await rejects(f.call(turn(b.req.sessionId), bob), 'unavailable');
  await f.call(turn(a.req.sessionId));
  await tick();
  assert.equal(f.adapters.at(-1).options.resumeId, 'native-shared');
});

test('取消没有终态则保留中断，不把迟到的成功回执当作完成', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  t.mock.timers.enable({ apis: ['setTimeout'] });
  await f.call(request('task.cancel', {}, target(req)));
  t.mock.timers.tick(14_999);
  assert.equal((await f.list())[0].state, 'cancelling');
  t.mock.timers.tick(1);
  await adapter.emit(req, 'complete');
  const [summary] = await f.list();
  assert.equal(summary.state, 'interrupted');
  assert.equal(summary.requiresNewSession, true);
  assert.deepEqual((await f.history(req)).at(-1).data, { code: 'unavailable' });
  assert.equal(f.engine.stats().adapters, 0);
});

test('已提交的信息中不存适配器附带参数、原始错误、设备授权目录或环境数据', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  await adapter.emit(req, 'tool', { name: 'search', status: 'started', args: 'synthetic-private' });
  await adapter.emit(req, 'approval', { approvalId: 'p1', title: '查找', env: 'synthetic-private' });
  await f.call(reply(req, 'p1', 'deny'));
  await adapter.emit(req, 'error', { code: 'synthetic-private', stack: 'synthetic-private' });
  for (const file of fs.readdirSync(f.root).filter(name => name.startsWith('sessions.sqlite'))) {
    const data = fs.readFileSync(path.join(f.root, file));
    assert.equal(data.includes('synthetic-private'), false);
    assert.equal(data.includes(f.grant.cwd), false);
  }
});

test('恢复中取消须等旧启动退出，迟到的进程不能终止下一回合', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  await adapter.emit(req, 'native.session', { id: 'turn-persisted' });
  await adapter.emit(req, 'complete');
  await f.engine.close();
  const gate = pending();
  f.settings.launch = async options => {
    await gate.promise;
    return f.makeAdapter(options);
  };
  f.start();
  const next = turn(req.sessionId, '新回合');
  await f.call(next);
  await f.call(request('task.cancel', {}, target(next)));
  const third = turn(req.sessionId, '确认重新开始');
  await rejects(f.call(third), 'busy');
  gate.resolve();
  await tick();
  assert.equal(f.calls.filter(([name]) => name === 'send').length, 1);
  await f.call(third);
  await tick();
  assert.equal(f.adapters.length, 3);
  assert.equal(f.calls.filter(([name]) => name === 'send').length, 2);
  await f.adapters[1].emit(third, 'complete');
  assert.equal((await f.list())[0].state, 'running');
  await f.adapters[2].emit(third, 'complete');
  assert.equal((await f.list())[0].state, 'completed');
});

test('进程关闭失败或没有回执，不能再附着到无法确认已释放的原生会话', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  for (const mode of ['throw', 'timeout']) {
    const f = fixture(t);
    const { req, adapter } = await f.active();
    const lingering = pending();
    adapter.close = mode === 'timeout' ? () => lingering.promise : () => { throw Error('synthetic-private'); };
    await adapter.emit(req, 'native.session', { id: 'native-uncertain' });
    await adapter.emit(req, 'error', { code: 'unavailable' });
    t.mock.timers.tick(5000);
    await tick();
    const [row] = await f.list();
    assert.equal(row.requiresNewSession, true);
    assert.equal(row.state, 'interrupted');
    await rejects(f.call(turn(req.sessionId)), 'unavailable');
    await f.engine.close();
    f.start();
    assert.equal((await f.list())[0].requiresNewSession, true);
    lingering.resolve();
    await tick();
    await rejects(f.call(turn(req.sessionId)), 'unavailable');
    assert.equal(f.adapters.length, 1);
  }
});

test('没有取消能力的适配器不投递用户消息，没有答复能力的不产生可点击审批', async t => {
  for (const absent of ['cancel', 'answer']) {
    const f = fixture(t, { launch: async options => {
      const adapter = f.makeAdapter(options);
      delete adapter[absent];
      return adapter;
    } });
    const { req, adapter } = await f.active();
    if (absent === 'answer') {
      await adapter.emit(req, 'approval', { approvalId: 'a', title: '继续' });
      await rejects(f.call(reply(req, 'a', 'allow')), 'stale');
    } else {
      assert.equal(f.calls.some(([name]) => name === 'send'), false);
    }
    const [row] = await f.list();
    assert.equal(row.state, 'failed');
    assert.equal(row.approval, undefined);
    assert.deepEqual((await f.history(req)).at(-1).data, { code: 'unsupported' });
  }
});

test('并发适配器达到上限时不记假消息，不占用可重试的操作号，关闭后可恢复', async t => {
  const f = fixture(t);
  const active = [];
  for (let n = 0; n < 16; n++) active.push(await f.active());
  const overflow = turn(await f.create());
  await rejects(f.call(overflow), 'capacity');
  assert.deepEqual(await f.history(overflow), []);
  assert.equal(f.adapters.length, 16);
  await f.call(request('session.close', {}, target(active[0].req)));
  await tick();
  await f.call(overflow);
  await tick();
  assert.equal(f.adapters.length, 17);
  assert.deepEqual(f.engine.stats(), { sessions: 17, active: 16, waiting: 0, adapters: 16, waiters: 0 });
});

test('主机退出时恢复仍在启动，旧进程回调不能让重启后的会话再次附着', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  await adapter.emit(req, 'native.session', { id: 'recover-start' });
  await adapter.emit(req, 'complete');
  await f.engine.close();
  const gate = pending();
  f.settings.launch = async options => {
    await gate.promise;
    return f.makeAdapter(options);
  };
  f.start();
  const next = turn(req.sessionId, '恢复中');
  await f.call(next);
  await f.engine.close();
  f.start();
  const [row] = await f.list();
  assert.equal(row.state, 'interrupted');
  assert.equal(row.requiresNewSession, true);
  gate.resolve();
  await tick();
  await rejects(f.call(turn(req.sessionId)), 'unavailable');
  assert.equal(f.calls.filter(([name]) => name === 'send').length, 1);
});

test('另一个电脑端进程不能抢占运行中的数据库，服务退出后独占锁释放', async t => {
  const f = fixture(t);
  const { req } = await f.active();
  const probe = () => spawnSync(process.execPath, ['-e', `
    const { createSessions } = require(process.argv[1]);
    try {
      const hub = createSessions({ root: process.argv[2], hostId: process.argv[3],
        launch: () => { throw Error('unexpected-launch'); } });
      hub.close().then(() => process.exit(0), () => process.exit(2));
    } catch (error) {
      process.exit(error.code === 'busy' ? 75 : 1);
    }
  `, require.resolve('../sessions.cjs'), f.root, hostId],
  { cwd: f.root, env: {}, timeout: 10000, stdio: 'ignore' }).status;
  assert.equal(probe(), 75);
  assert.deepEqual((await f.history(req)).map(e => e.type), ['user']);
  await f.engine.close();
  assert.equal(probe(), 0);
  f.start();
  assert.equal((await f.list())[0].state, 'interrupted');
});

test('事件条数先触及上限时，仅裁掉最早事件，最新位置保持连续', async t => {
  const { createStore } = require('../session-store.cjs');
  const f = fixture(t);
  await f.engine.close();
  const store = createStore(f.root, hostId, Date.now);
  try {
    const row = store.write(() => {
      const row = store.create(alice, 'scope', workspaceId, agentId);
      row.taskId = 'count';
      for (let i = 0; i < 4100; i++) store.append(row, 'delta', { text: '.' });
      return row;
    });
    assert.equal(row.floor, 4);
    assert.throws(() => store.page(row, 3, 1), { code: 'stale' });
    const page = store.page(row, 4, 1);
    assert.equal(page.events[0].seq, 5);
    assert.equal(page.latest, 4100);
    assert.equal(page.more, true);
  } finally {
    store.close();
  }
});

test('回执接近上限时整笔回滚，不删旧回执，并保留取消和关闭名额', async t => {
  const { DatabaseSync } = require('node:sqlite');
  const f = fixture(t);
  const first = await f.create();
  const second = await f.create();
  await f.engine.close();
  // 一笔合成事务填到普通写入上限前一条，避免执行数万次同步落盘。
  const db = new DatabaseSync(path.join(f.root, 'sessions.sqlite'));
  try {
    db.prepare(`WITH RECURSIVE seed(n) AS (
      SELECT 1 UNION ALL SELECT n+1 FROM seed WHERE n<32509
    ) INSERT INTO receipts(deviceId, id, method, sessionId, taskId, approvalId, digest, body)
      SELECT ?, 'fixture-' || n, 'task.send', ?, 'task-' || n, NULL, '', '{}' FROM seed`)
      .run(alice, first);
  } finally {
    db.close();
  }
  f.start();
  const accepted = turn(first);
  const receipt = await f.call(accepted);
  await tick();
  await rejects(f.call(turn(second)), 'capacity');
  assert.deepEqual(await f.history({ sessionId: second }), []);
  assert.equal(f.adapters.length, 1);
  assert.deepEqual(await f.call(accepted), receipt);
  await f.call(request('task.cancel', {}, target(accepted)));
  await f.adapters[0].emit(accepted, 'cancelled');
  await f.call(request('session.close', {}, { agentId, sessionId: first }));
  assert.equal((await f.list()).find(row => row.sessionId === first).closed, true);
});

test('恢复时适配器报告另一原生号，拒绝替换并保留原有的标识归属', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  await adapter.emit(req, 'native.session', { id: 'original-id' });
  await adapter.emit(req, 'complete');
  await f.engine.close();
  f.start();
  const next = turn(req.sessionId);
  await f.call(next);
  await tick();
  await f.adapters.at(-1).emit(next, 'native.session', { id: 'other-id' });
  const [row] = await f.list();
  assert.equal(row.state, 'failed');
  assert.equal(row.requiresNewSession, true);
  await rejects(f.call(turn(req.sessionId)), 'unavailable');
  const other = await f.active(bob);
  await other.adapter.emit(other.req, 'native.session', { id: 'original-id' });
  assert.equal((await f.list(bob))[0].state, 'failed');
});

test('旧的新建回执同样受授权修订和权限控制，不能跨授权取回会话号', async t => {
  const f = fixture(t);
  const create = open();
  const accepted = await f.call(create);
  for (const change of [{ revision: 'r02' }, { permissions: ['chat'] }]) {
    const grant = { ...f.grant, ...change };
    await rejects(f.call(create, alice, grant), 'forbidden');
    await rejects(f.call(events(accepted.sessionId), alice, grant), 'forbidden');
    assert.deepEqual(await f.list(alice, grant), []);
  }
  const reordered = { ...f.grant, permissions: [...f.grant.permissions].reverse() };
  assert.deepEqual(await f.call(create, alice, reordered), accepted);
  assert.equal(f.engine.stats().sessions, 1);
});

test('等待期间授权被替换不返回先前范围的新消息，已取消的发送没有副作用', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  const grant = { ...f.grant };
  const wait = rejects(f.call(events(req.sessionId, 1, { waitMs: 20000 }), alice, grant), 'forbidden');
  grant.revision = 'different';
  await adapter.emit(req, 'delta', { text: '已提交' });
  await wait;
  await adapter.emit(req, 'complete');
  const abort = new AbortController();
  abort.abort();
  await rejects(f.call(turn(req.sessionId), alice, f.grant, abort.signal), 'cancelled');
  assert.equal(f.calls.filter(([name]) => name === 'send').length, 1);
  assert.equal(f.engine.stats().waiters, 0);
});

test('审批内容无法完整呈现时明确失败，不能留下无人能答复的待处理任务', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  const accepted = await adapter.emit(req, 'approval', {
    approvalId: 'a1', title: '是否继续', detail: '中'.repeat(684),
  });
  assert.equal(accepted, false);
  const [row] = await f.list();
  assert.equal(row.state, 'failed');
  assert.equal(row.approval, undefined);
  assert.deepEqual((await f.history(req)).at(-1).data, { code: 'invalid_request' });
  await rejects(f.call(reply(req, 'a1', 'allow')), 'stale');
});

test('使用私有绝对目录，拒绝公开可读的目录和数据库且不擅自改变权限', async t => {
  const f = fixture(t);
  const sessionId = await f.create();
  assert.throws(() => createSessions({ ...f.settings, root: 'relative' }), { code: 'invalid_request' });
  await f.engine.close();
  if (process.platform !== 'win32') {
    for (const [file, exposed, privateMode] of [
      [f.root, 0o755, 0o700], [path.join(f.root, 'sessions.sqlite'), 0o644, 0o600],
    ]) {
      fs.chmodSync(file, exposed);
      assert.throws(() => createSessions(f.settings), { code: 'unavailable' });
      assert.equal(fs.statSync(file).mode & 0o777, exposed);
      fs.chmodSync(file, privateMode);
    }
  }
  f.start();
  assert.equal((await f.list())[0].sessionId, sessionId);
});

test('模型只取当前进程的有效报告，不接受手机指定、迟到事件和越界名称', async t => {
  const f = fixture(t);
  const { req, adapter } = await f.active();
  assert.equal((await f.list())[0].model, '');
  await rejects(f.call({ ...turn(req.sessionId), params: { text: '继续', model: 'chosen' } }), 'invalid_request');
  for (const name of ['', 'x'.repeat(129), 'raw\nvalue', 'https://example.invalid', '../file',
    'raw?token=synthetic-private', 123, { name: 'raw' }]) {
    assert.equal(await adapter.emit(req, 'native.model', { name }), false);
  }
  assert.equal((await f.list())[0].model, '');
  const name = 'example/model-3.1';
  assert.equal(await adapter.emit(req, 'native.model', { name, raw: 'synthetic-private' }), true);
  await adapter.emit(req, 'native.session', { id: 'model-slot' });
  assert.equal((await f.list())[0].model, name);
  await adapter.emit(req, 'complete');
  assert.equal((await f.list())[0].model, name);
  assert.deepEqual((await f.history(req)).map(e => e.type), ['user', 'complete']);
  const next = turn(req.sessionId);
  assert.equal((await f.call(next)).result.model, name);
  await adapter.emit(req, 'native.model', { name: 'stale' });
  assert.equal((await f.list())[0].model, name);
  await adapter.emit(next, 'native.model', { name: 'm'.repeat(128) });
  await adapter.emit(next, 'complete');
  assert.equal((await f.list())[0].model, 'm'.repeat(128));
  await f.engine.close();
  f.start();
  assert.equal((await f.list())[0].model, '');
});

test('同设备目录等待有界，设备之间互不唤醒，关闭和撤权可及时释放', async t => {
  const f = fixture(t);
  const first = (await f.call(request('sessions.list'))).result;
  assert.match(first.cursor, /^[0-9a-f]{64}$/);
  const list = () => request('sessions.list', { cursor: first.cursor, waitMs: 12000 });
  const waiting = f.call(list());
  const other = f.call(list(), bob);
  assert.equal(f.engine.stats().waiters, 2);
  const sessionId = await f.create();
  const found = (await waiting).result;
  assert.equal(found.sessions[0].sessionId, sessionId);
  assert.notEqual(found.cursor, first.cursor);
  assert.equal(f.engine.stats().waiters, 1);
  await Promise.all([rejects(other, 'forbidden'), f.engine.revoke(bob)]);
  await rejects(f.call(request('sessions.list', { waitMs: 1 })), 'invalid_request');
  await rejects(f.call(request('sessions.list', { waitMs: 20001, cursor: first.cursor })), 'invalid_request');
  const closing = f.call(request('sessions.list', { waitMs: 20000, cursor: found.cursor }));
  await Promise.all([rejects(closing, 'unavailable'), f.engine.close()]);
});

test('回执丢失只补历史，旧界面不能在下一轮结束后再补发一次', async t => {
  const f = fixture(t);
  const sessionId = await f.create();
  const req = turn(sessionId, '第一轮 讨论');
  req.params.expectedSeq = 0;
  const first = await f.call(req);
  assert.equal(first.result.title, '第一轮 讨论');
  await tick();
  assert.equal(await f.adapters[0].emit(req, 'complete'), true);
  const replay = await f.call(req);
  assert.deepEqual(replay, first);
  const next = turn(sessionId);
  next.params.expectedSeq = 0;
  await rejects(f.call(next), 'stale');
  const listing = await f.list();
  assert.equal(listing[0].title, '第一轮 讨论');
  assert.equal(listing[0].floor, 0);
  assert.equal(listing[0].state, 'completed');
  assert.equal(listing[0].seq, 2);
  next.params.expectedSeq = 2;
  await f.call(next);
  await tick();
  assert.equal((await f.history(req)).filter(row => row.type === 'user').length, 2);
});

test('电脑停用单款助手时只中断它的任务，其他会话继续接收结果', async t => {
  const f = fixture(t);
  const codex = await f.active();
  const sessionId = (await f.call(open('CLAUDE'))).sessionId;
  const task = { ...turn(sessionId), agentId: 'CLAUDE' };
  await f.call(task);
  await tick();
  const claude = f.adapters.at(-1);
  await f.engine.resetAgent('CLAUDE');
  assert.deepEqual(f.calls.filter(([name]) => name === 'close'), [['close', sessionId]]);
  assert.equal(await claude.emit(task, 'complete'), false);
  assert.equal(await codex.adapter.emit(codex.req, 'complete'), true);
  const status = Object.fromEntries((await f.list()).map(s => [s.agentId, s.state]));
  assert.deepEqual(status, { CODEX: 'completed', CLAUDE: 'interrupted' });
});
