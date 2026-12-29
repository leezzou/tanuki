// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// OpenCode 2 的 run 会直接拒绝交互。每轮用官方 serve --stdio 创建同一原生会话的
// 私有实例，只调用下面列出的固定接口。没有手机透传的 URL、端口、请求头或命令。
const http = require('node:http');
const { createHash, randomBytes, randomUUID } = require('node:crypto');
const { isDeepStrictEqual } = require('node:util');
const { setTimeout: delay } = require('node:timers/promises');
const { check, record, tag, countInput, target, sameTarget, title } = require('./native-assistants.cjs');

const local = '127.0.0.1';
const MAX_FRAME = 2 * 1024 * 1024;
const restrictions = ['shell', 'external_directory'].map(action => ({ action, resource: '*', effect: 'deny' }));
const config = JSON.stringify({
  automations: false, snapshots: false, share: 'disabled', update: 'disable',
  formatter: false, lsp: false, permissions: restrictions,
  policies: ['experimental.tool.auto', 'experimental.permission.save', 'experimental.server.pair',
    'mcp.use', 'plugin.use', 'skill.use', 'websearch.use'].map(action => ({ action, resource: '*', effect: 'deny' })),
});
const kinds = [
  'session.inbox.enqueued', 'session.inbox.delivered', 'session.execution.started',
  'session.execution.succeeded', 'session.execution.interrupted', 'session.execution.failed',
  'session.step.started', 'session.step.ended', 'session.step.failed', 'session.text.delta', 'session.text.ended',
  'session.tool.input.started', 'session.tool.called', 'session.tool.success', 'session.tool.failed',
  'permission.asked', 'permission.replied', 'form.created', 'session.retry.scheduled',
];
const feed = '/event?' + kinds.map(name => 'types=' + name).join('&');
const nativeSession = value => tag(value) && /^ses_[a-zA-Z0-9_-]+$/.test(value) && value.length <= 128;
const available = turn => !turn.cancelling && !turn.finishing && !turn.link.controller.signal.aborted;

// 不复用宿主代理、全局连接池或重定向。认证头只发送到子进程报告的固定 IPv4 回环地址。
function request(link, route, settings = {}) {
  const { body, signal = link.controller.signal, anonymous = false, stream = false } = settings;
  check(link.port && !signal.aborted && !link.exited, 'unavailable');
  const headers = { Connection: 'close', Accept: stream ? 'text/event-stream' : 'application/json' };
  if (!anonymous) headers.Authorization = link.auth;
  const content = body === undefined ? undefined : Buffer.from(JSON.stringify(body));
  if (content) {
    headers['Content-Type'] = 'application/json';
    headers['Content-Length'] = content.length;
  }
  return new Promise((resolve, reject) => {
    const req = http.request({ agent: false, host: local, port: link.port, path: '/api' + route,
      family: 4, method: content ? 'POST' : 'GET', headers, signal }, resolve);
    req.once('error', reject);
    req.end(content);
  });
}
async function json(link, route, body, { timeout = 12_000, cleanup = false, status = 200 } = {}) {
  const expiry = AbortSignal.timeout(timeout);
  const signal = cleanup ? expiry : AbortSignal.any([link.controller.signal, expiry]);
  const res = await request(link, route, { body, signal });
  try {
    check(res.statusCode === status, 'unavailable');
    if (status === 204) return;
    check(/^application\/json\b/i.test(res.headers['content-type'] || ''));
    const parts = [];
    let size = 0;
    for await (const part of res) {
      size += part.length;
      check(size <= MAX_FRAME, 'capacity');
      parts.push(part);
    }
    const result = JSON.parse(Buffer.concat(parts).toString('utf8'));
    return record(result) && Object.hasOwn(result, 'data') ? result.data : result;
  } finally { res.destroy(); }
}

// 长期授权可能替代按次审批，只判断本项目清单是否为空。不要解析或保留其中的内容。
async function noSaved(link, project) {
  const signal = AbortSignal.any([link.controller.signal, AbortSignal.timeout(8000)]);
  const res = await request(link, '/permission/saved?projectID=' + encodeURIComponent(project), { signal });
  try {
    if (res.statusCode !== 200) return false;
    let raw = '';
    for await (const chunk of res) {
      if (raw.length + chunk.length > 48) return false;
      raw += chunk.toString('utf8');
    }
    return /^\s*\{\s*"data"\s*:\s*\[\s*\]\s*\}\s*$/.test(raw);
  } finally { res.destroy(); }
}
async function verify(link, row, proc, version) {
  const endpoint = typeof row?.url === 'string' && /^http:\/\/127\.0\.0\.1:([1-9]\d{0,4})\/?$/.exec(row.url);
  check(endpoint && !link.port && Number(endpoint[1]) >= 1024 && Number(endpoint[1]) <= 65535, 'forbidden');
  link.port = Number(endpoint[1]);
  const signal = AbortSignal.any([link.controller.signal, AbortSignal.timeout(6000)]);
  const res = await request(link, '/info', { anonymous: true, signal });
  res.destroy();
  check(res.statusCode === 401, 'forbidden');
  const info = await json(link, '/info');
  check(info?.pid === proc.child.pid && info.version === version && info.urls?.length === 1 &&
    info.urls[0] === 'http://' + local + ':' + link.port, 'forbidden');
}
async function* events(link) {
  const res = await request(link, feed, { stream: true });
  try {
    check(res.statusCode === 200 && /^text\/event-stream\b/i.test(res.headers['content-type'] || ''));
    let pending = '';
    res.setEncoding('utf8');
    for await (const chunk of res) {
      pending += chunk;
      let start = 0, index;
      while ((index = pending.indexOf('\n', start)) >= 0) {
        const line = pending.slice(start, index).trimEnd();
        start = index + 1;
        if (!line || line.startsWith(':') || !line.startsWith('data:')) continue;
        check(Buffer.byteLength(line) <= MAX_FRAME, 'capacity');
        yield JSON.parse(line.slice(5));
      }
      pending = pending.slice(start);
      check(pending.length <= MAX_FRAME, 'capacity');
    }
  } finally { res.destroy(); }
}
function expire(agent, turn, ms) {
  clearTimeout(turn.timer);
  turn.timer = setTimeout(() => agent.finish(turn, 'error', { code: 'unavailable' })
    .catch(() => agent.close()), ms);
  turn.timer.unref();
}

async function policy(agent, turn) {
  const { spec } = agent;
  const { link } = turn;
  const query = '?location%5Bdirectory%5D=' + encodeURIComponent(spec.cwd);
  const location = await json(link, '/location' + query);
  check(location?.directory === spec.cwd && tag(location.project?.id), 'forbidden');
  const permissions = [{ action: '*', resource: '*', effect: 'deny' }];
  if (spec.permissions.has('files.read')) permissions.push({ action: 'read', resource: '*', effect: 'ask' });
  if (spec.permissions.has('files.write')) permissions.push({ action: 'edit', resource: '*', effect: 'ask' });
  if (permissions.length > 1 && !await noSaved(link, location.project.id)) {
    await agent.publish(turn, 'progress', { label: '无法确认 OpenCode 中此项目没有长期授权。请在电脑检查，或仅授权聊天。' });
    check(false, 'forbidden');
  }
  // 首批返回的内置助手尚未包含项目的禁令。等到本次附加的 shell 和外部目录
  // 禁令确实出现在合并规则中才读取权限，不读取配置总表、任何账号或历史消息。
  let selected;
  for (let i = 0; i < 40; i++) {
    const assistants = await json(link, '/agent' + query);
    check(Array.isArray(assistants));
    const first = assistants[0];
    if (Array.isArray(first?.permissions) && restrictions.every(rule =>
      first.permissions.some(current => isDeepStrictEqual(rule, current)))) {
      selected = first;
      break;
    }
    await delay(120, null, { signal: link.controller.signal });
  }
  check(selected?.id === 'build' && !selected.hidden && selected.mode === 'primary' &&
    Array.isArray(selected.permissions) && selected.permissions.length <= 512, 'forbidden');
  if (permissions.length > 1) for (const rule of selected.permissions) {
    check(['allow', 'ask', 'deny'].includes(rule.effect), 'forbidden');
    if (rule.effect === 'deny') {
      check(typeof rule.action === 'string' && typeof rule.resource === 'string', 'forbidden');
      permissions.push({ action: rule.action, resource: rule.resource, effect: 'deny' });
    }
  }
  return { agent: selected.id, project: location.project.id, permissions };
}
function matches(session, agent, turn) {
  check(nativeSession(session?.id) && (!agent.native || agent.native === session.id) &&
    session.metadata?.douya === turn.owner && !session.parentID && !session.fork && !session.time?.archived &&
    session.location?.directory === agent.spec.cwd && !session.location.workspace &&
    session.agent === turn.policy.agent && session.projectID === turn.policy.project &&
    isDeepStrictEqual(session.permissions, turn.policy.permissions), 'stale');
  check(!session.time?.busy || session.time.idle >= session.time.busy, 'busy');
}
async function bind(agent, turn) {
  const { spec } = agent;
  const { link } = turn;
  turn.policy = await policy(agent, turn);
  // 原生 ID 仍须与宿主持有的会话、目录和工作区绑定。恢复失败禁止新建同名空会话。
  turn.owner = createHash('sha256').update(JSON.stringify([
    'douya-opencode-v1', spec.sessionId, spec.workspaceId, spec.cwd, spec.identity,
  ])).digest('hex');
  const session = agent.native ? await json(link, '/session/' + agent.native) : await json(link, '/session', {
    title: '豆芽', location: { directory: spec.cwd }, agent: turn.policy.agent, metadata: { douya: turn.owner },
    permissions: turn.policy.permissions,
  });
  matches(session, agent, turn);
  link.prefix = '/session/' + session.id;
  for (const suffix of ['/permission', '/inbox']) {
    const pending = await json(link, link.prefix + suffix);
    check(Array.isArray(pending) && !pending.length, 'busy');
  }
  check(available(turn), 'stale');
  agent.native = session.id;
  await agent.publish(turn, 'native.session', { id: session.id });
}

const fields = new Map([
  ['read', ['path', 'offset', 'limit']],
  ['write', ['path', 'content']],
  ['edit', ['path', 'oldString', 'newString', 'replaceAll']],
]);
function fileInput(call) {
  const input = call?.input;
  if (!input || !fields.has(call.name) || Object.keys(input).some(field => !fields.get(call.name).includes(field)))
    return false;
  if (call.name === 'write') return typeof input.content === 'string';
  if (call.name === 'edit') return typeof input.oldString === 'string' && typeof input.newString === 'string' &&
    (input.replaceAll === undefined || typeof input.replaceAll === 'boolean');
  return [input.offset, input.limit].every(value => value === undefined || (Number.isSafeInteger(value) && value >= 0));
}
function fileRequest(agent, helpers, call, data) {
  // worktree_remove 同样会请求 edit，因此必须绑定原始工具名称、步骤、调用和具体文件。
  if (!fileInput(call) ||
      data.action !== (call.name === 'read' ? 'read' : 'edit') || data.source?.type !== 'tool' ||
      data.metadata?.required !== true || !Array.isArray(data.resources) || data.resources.length !== 1) return;
  const file = target(agent.spec, helpers, call.input.path, data.action === 'edit');
  if (!file || file.path !== data.resources[0]) return;
  if (file.write) {
    const preview = data.metadata.files;
    if (!Array.isArray(preview) || preview.length !== 1 || preview[0]?.file !== file.path ||
        preview[0].status !== (file.identity ? 'modified' : 'added')) return;
  }
  return file;
}
const key = (message, id) => message + '/' + id;
async function ask(agent, helpers, turn, data) {
  const { link, calls } = turn;
  check(tag(data.id) && data.id.startsWith('per_') && !turn.decided.has(data.id), 'stale');
  check(turn.decided.size < 96, 'capacity');
  const call = calls.get(key(data.source?.messageID, data.source?.id));
  check(!call?.decision && !turn.approval, 'stale');
  const candidate = fileRequest(agent, helpers, call, data);
  const file = candidate && isDeepStrictEqual(turn.policy, await policy(agent, turn)) && candidate;
  const route = link.prefix + '/permission/' + data.id;
  let allow = false;
  if (file) {
    const approvalId = randomUUID();
    let decide;
    const decision = new Promise(resolve => { decide = resolve; });
    turn.approval = { approvalId, decide };
    expire(agent, turn, 160_000);
    await agent.publish(turn, 'tool', { name: call.name, status: 'started' });
    await agent.publish(turn, 'approval', { approvalId, title: title(file), detail: file.path });
    const selected = await decision;
    check(available(turn), 'stale');
    clearTimeout(turn.timer);
    if (selected === 'allow') {
      const current = await json(link, route);
      allow = isDeepStrictEqual(data, current) && isDeepStrictEqual(turn.policy, await policy(agent, turn)) &&
        sameTarget(agent.spec, helpers, file);
      if (!allow) await agent.publish(turn, 'progress', { label: '文件或申请已变化，已拒绝这次操作' });
    }
  } else await agent.publish(turn, 'progress', { label: '已拒绝超出授权范围的请求' });
  check(available(turn), 'stale');
  const decision = allow ? 'once' : 'reject';
  // 不附加驱使 CLI 继续付费请求的修正消息。官方拒绝可能直接中断本轮。
  if (!allow) turn.rejected = file ? 'user' : 'scope';
  if (call) {
    call.decision = decision;
    if (allow) call.file = file;
    delete call.input;
  }
  turn.decided.set(data.id, { decision, call });
  await json(link, route + '/reply', { decision }, { status: 204 });
}
async function tool(agent, turn, type, data) {
  const { assistantMessageID: message, id } = data;
  check(tag(message) && tag(id) && turn.activeStep === message);
  const token = key(message, id);
  const call = turn.calls.get(token);
  if (type === 'session.tool.input.started') {
    check(!call && tag(data.name) && turn.calls.size < 64);
    turn.calls.set(token, { name: data.name });
    return;
  }
  check(call && !data.executed, 'forbidden');
  if (type === 'session.tool.called') {
    check(!call.input && !call.decision && data.executed === false && record(data.input));
    countInput(turn, data.input);
    call.input = data.input;
    return;
  }
  const ok = type === 'session.tool.success';
  check(!ok || (call.decision === 'once' && call.acknowledged), 'forbidden');
  const name = ['read', 'write', 'edit'].includes(call.name) ? call.name : '其他工具';
  const status = ok ? 'completed' : call.decision === 'reject' ? 'declined' : 'failed';
  turn.calls.delete(token);
  await agent.publish(turn, 'tool.result', { name, status });
  if (ok && call.file?.write)
    await agent.publish(turn, 'file', { path: call.file.path, action: call.file.action });
}

async function run(agent, helpers, turn) {
  const { link } = turn;
  const inbox = 'msg_' + randomBytes(16).toString('hex');
  let connected = false, delivered = false, started = false, stopped = false;
  for await (const row of events(link)) {
    check(available(turn), 'stale');
    const { type, data } = row;
    if (!connected) {
      check(type === 'server.connected' && helpers.workspaceIdentity(agent.spec.cwd) === agent.spec.identity, 'stale');
      connected = true;
      link.submitted = true;
      const ack = await json(link, link.prefix + '/prompt', { id: inbox, text: turn.text, delivery: 'steer' });
      turn.text = undefined;
      check(ack?.sessionID === agent.native && ack.id === inbox, 'stale');
      clearTimeout(turn.timer);
      continue;
    }
    if (data?.sessionID !== agent.native) continue;
    if (type === 'session.inbox.enqueued' || type === 'session.inbox.delivered') {
      check(data.inboxID === inbox && !delivered, 'stale');
      if (type === 'session.inbox.delivered') delivered = true;
      continue;
    }
    if (type === 'session.execution.started') {
      check(!started, 'busy');
      started = true;
      continue;
    }
    // 用户拒绝后 2.6.7 先报告本步失败，再报告本轮中断。只有最终的中断才可记作用户取消。
    if (type === 'session.execution.interrupted' && turn.rejected && turn.rejectionConfirmed) {
      link.submitted = false;
      check(turn.rejected === 'user', 'forbidden');
      await agent.publish(turn, 'progress', { label: '已拒绝文件操作，OpenCode 已停止本轮。' });
      turn.interrupted = true;
      return;
    }
    check(!turn.awaitingInterrupt, 'unavailable');
    if (type === 'session.step.failed' && turn.rejectionConfirmed && turn.activeStep &&
        data.assistantMessageID === turn.activeStep) {
      turn.awaitingInterrupt = true;
      expire(agent, turn, 10_000);
      continue;
    }
    check(!['session.execution.failed', 'session.execution.interrupted', 'session.retry.scheduled', 'session.step.failed']
      .includes(type), 'unavailable');
    check(started && delivered, 'stale');
    const id = data.assistantMessageID;
    if (type === 'session.step.started') {
      check(tag(id) && !turn.activeStep && !turn.steps.has(id) &&
        data.agent === turn.policy.agent && turn.steps.size < 128);
      turn.steps.add(id);
      turn.activeStep = id;
      stopped = false;
      await agent.model(turn, data.model?.id);
    } else if (type === 'session.text.delta' || type === 'session.text.ended') {
      check(id && id === turn.activeStep && Number.isInteger(data.ordinal) && data.ordinal >= 0 && data.ordinal < 1024);
      const ended = type === 'session.text.ended';
      const token = key(id, data.ordinal);
      const text = ended ? data.text : data.delta;
      check(!turn.ended.has(token) && typeof text === 'string' && (!ended || text.startsWith(turn.content.get(token) || '')),
        'stale');
      if (ended) {
        check(turn.ended.size < 2048, 'capacity');
        turn.pending.delete(token);
        turn.ended.add(token);
      } else turn.pending.add(token);
      await agent.append(turn, token, text, ended);
    } else if (type.startsWith('session.tool.')) {
      await tool(agent, turn, type, data);
    } else if (type === 'permission.asked') {
      await ask(agent, helpers, turn, data);
    } else if (type === 'permission.replied') {
      const sent = turn.decided.get(data.requestID);
      check(sent && !sent.acknowledged && sent.decision === data.reply, 'stale');
      sent.acknowledged = true;
      if (sent.call) sent.call.acknowledged = true;
      if (sent.decision === 'reject') turn.rejectionConfirmed = true;
    } else if (type === 'session.step.ended') {
      check(id && id === turn.activeStep && !turn.pending.size &&
        ['stop', 'tool-calls'].includes(data.finish), 'unavailable');
      turn.activeStep = undefined;
      stopped = data.finish === 'stop';
    } else if (type === 'session.execution.succeeded') {
      check(stopped && turn.bytes && !turn.calls.size && !turn.approval && !turn.activeStep, 'unavailable');
      const session = await json(link, link.prefix);
      matches(session, agent, turn);
      check(session.outcome === 'succeeded' && available(turn), 'stale');
      return;
    } else check(false);
  }
  check(false, 'unavailable');
}

function opencode(agent, helpers) {
  const { spec } = agent;
  check(!agent.native || nativeSession(agent.native), 'stale');
  function start(turn) {
    const password = randomBytes(32).toString('base64url');
    const link = turn.link = { controller: new AbortController(),
      auth: 'Basic ' + Buffer.from('opencode:' + password).toString('base64') };
    turn.steps = new Set();
    turn.pending = new Set();
    turn.ended = new Set();
    turn.calls = new Map();
    turn.decided = new Map();
    const previous = spec.env;
    // 官方 stdio 模式在创建工具前移除本次服务密码，关闭 stdin 即退出，不注册后台服务。
    spec.env = { ...previous, OPENCODE_PASSWORD: password, OPENCODE_CONFIG_CONTENT: config,
      OPENCODE_DISABLE_MODELS_FETCH: '1', OPENCODE_DISABLE_AUTOUPDATE: '1',
      OPENCODE_DISABLE_FILEWATCHER: '1', OPENCODE_DISABLE_FFF: '1', OPENCODE_DISABLE_CLAUDE_CODE: '1' };
    try { agent.start(['serve', '--stdio', '--hostname', local, '--port', '0']); }
    finally { spec.env = previous; }
    expire(agent, turn, 40_000);
    agent.proc.exit.then(() => {
      link.exited = true;
      link.auth = '';
      link.controller.abort();
      turn.approval?.decide('cancel');
    });
  }
  async function frame(turn, row) {
    await verify(turn.link, row, agent.proc, spec.bin.version);
    await bind(agent, turn);
    await run(agent, helpers, turn);
    check(available(turn), 'stale');
    turn.complete = true;
    agent.proc.child.stdin.end();
    expire(agent, turn, 10_000);
  }
  function answer(turn, pending, decision) {
    turn.approval = undefined;
    pending.decide(decision);
  }
  function shutdown(turn) {
    const link = turn.link;
    if (!link) return;
    // 终止本次会话，唤醒等待中的审批，再由公共回收逻辑关闭 stdin 和进程组。
    link.controller.abort();
    turn.approval?.decide('cancel');
    if (link.submitted && !turn.complete && !link.exited) {
      return link.interrupt ??= json(link, link.prefix + '/interrupt', {}, { cleanup: true, timeout: 750 })
        .catch(() => {});
    }
  }
  return { start, frame, answer, shutdown };
}

module.exports = { opencode };
