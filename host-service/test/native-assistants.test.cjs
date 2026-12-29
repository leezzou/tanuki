// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const { randomUUID } = require('node:crypto');
const { createRequire } = require('node:module');
const { spawn } = require('node:child_process');
const vm = require('node:vm');
const net = require('node:net');
const { setTimeout: delay } = require('node:timers/promises');
const { discover, launch } = require('../adapters.cjs');

// 仅串行运行。测试进程和所有子进程只见临时家目录、临时项目和指定的模拟安装。
function fixture(t, id, real = false, api = { launch, discover }) {
  const root = fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(), 'douya-native-')));
  const dir = (...parts) => {
    const name = path.join(root, ...parts);
    fs.mkdirSync(name, { mode: 0o700, recursive: true });
    return name;
  };
  const cwd = dir('project (B) & C');
  const home = dir('home');
  const tmp = dir('tmp');
  const bin = dir('bin');
  const before = process.env;
  const opened = [];
  process.env = {
    HOME: home, USERPROFILE: home, APPDATA: home, LOCALAPPDATA: home,
    TMPDIR: tmp, TEMP: tmp, TMP: tmp, LANG: 'en_US.UTF-8',
    XDG_CONFIG_HOME: dir('home', '.config'), XDG_CACHE_HOME: dir('cache'),
    XDG_DATA_HOME: dir('data'), XDG_STATE_HOME: dir('state'),
    ...(before.SystemRoot ? { SystemRoot: before.SystemRoot, WINDIR: before.SystemRoot } : {}),
    PATH: [real || bin, cwd].join(path.delimiter),
    DOUYA_SYNTHETIC: 'never-forward', OPENAI_API_KEY: 'never-forward',
    NODE_OPTIONS: '--no-warnings',
  };
  t.after(async () => {
    try { for (const a of opened) await a.close(); }
    finally {
      process.env = before;
      fs.rmSync(root, { recursive: true, force: true, maxRetries: 4 });
    }
  });
  function install(command, name, version, relative, source) {
    const pkg = dir('bin', 'node_modules', name);
    const entry = path.join(pkg, relative);
    fs.mkdirSync(path.dirname(entry), { recursive: true });
    fs.writeFileSync(path.join(pkg, 'package.json'), JSON.stringify({
      name, version, bin: { [command]: './' + relative },
    }));
    fs.writeFileSync(entry, source, { mode: 0o700 });
    if (process.platform === 'win32') fs.writeFileSync(path.join(bin, command + '.cmd'), 'exit /b 29');
    else fs.symlinkSync(entry, path.join(bin, command));
    return entry;
  }
  async function start(permissions = ['chat', 'files.read', 'files.write'], resumeId, sessionId = randomUUID()) {
    const events = [];
    const adapter = await api.launch({ agentId: id, cwd, sessionId, workspaceId: 'fixture',
      emit: row => { events.push(row); return true; }, resumeId, permissions });
    opened.push(adapter);
    let taskId;
    const send = async text => {
      taskId = randomUUID();
      await adapter.send({ taskId, text });
      return taskId;
    };
    const until = async (type, expected = 1) => {
      const end = Date.now() + (real ? 40_000 : 6500);
      while (Date.now() < end) {
        const rows = events.filter(e => e.taskId === taskId);
        const wanted = rows.filter(e => e.type === type)[expected - 1];
        if (wanted) return wanted.data;
        if (rows.some(e => ['complete', 'error', 'cancelled'].includes(e.type))) break;
        await delay(real ? 30 : 8);
      }
      // 失败时也只显示事件种类和安全错误码，不打印工具内容、目录、登录状态或模型请求。
      assert.fail('未收到 ' + type + '，已有 ' + events.map(e => e.type +
        (e.type === 'error' ? '/' + e.data.code : '')).join(','));
    };
    return { sessionId, events, send, until, close: () => adapter.close(), cancel: () => adapter.cancel(taskId),
      answer: (approvalId, decision) => adapter.answer({ taskId, approvalId, decision }) };
  }
  return { cwd, home, root, dir, bin, install, start, discover: async () => (await api.discover({ cwd, agents: [id] }))[0] };
}

// 固定的合成客户端用真实管道收发控制帧。模拟执行结果但绝不执行传入的命令。
function qwenFixture() {
  const fs = require('node:fs'), path = require('node:path');
  const args = process.argv.slice(2);
  const check = ok => { if (!ok) process.exit(37); };
  const value = key => args[args.indexOf(key) + 1];
  const send = x => process.stdout.write(JSON.stringify(x) + '\n');
  const request = (request_id, response) => send({ type: 'control_response',
    response: { request_id, subtype: 'success', response } });
  check(!process.env.DOUYA_SYNTHETIC && !process.env.OPENAI_API_KEY && !process.env.NODE_OPTIONS &&
    !process.env.PATH.split(path.delimiter).includes(process.cwd()));
  if (args[0] === '--version') {
    process.stdout.write(fs.existsSync('preview.txt') ? '0.32.0-preview\n' : '0.32.0\n');
    return;
  }
  check(value('--input-format') === 'stream-json' && value('--output-format') === 'stream-json');
  check(!['--allowed-tools', '--safe-mode', '--bare', '--yolo', '--acp', '--approval-mode'].some(a => args.includes(a)));
  check(args.includes('--exclude-tools') && args.includes('run_shell_command') && args.includes('agent'));
  const policy = JSON.parse(fs.readFileSync(process.env.QWEN_CODE_SYSTEM_DEFAULTS_PATH, 'utf8'));
  check(policy.tools.approvalMode === 'default' && policy.permissions.ask.includes('write_file') &&
    policy.permissions.ask.includes('read_file') && policy.permissions.ask.includes('edit'));
  const session_id = args.includes('--resume') ? value('--resume') : value('--session-id');
  const mode = fs.existsSync('mode.txt') ? fs.readFileSync('mode.txt', 'utf8') : '';
  const tools = ['read_file', 'write_file', 'edit'].filter(name => !args.includes(name));
  const frame = item => send({ session_id, parent_tool_use_id: null, ...item });
  const stream = event => frame({ type: 'stream_event', event });
  let task = '', call, checked = false;
  function complete() {
    stream({ type: 'message_start' });
    stream({ type: 'content_block_delta', index: 0, delta: { type: 'thinking_delta', text: 'not-public' } });
    stream({ type: 'content_block_delta', index: 1, delta: { type: 'text_delta', text: '合成' } });
    frame({ type: 'assistant', message: { role: 'assistant', content: [
      { type: 'thinking', thinking: 'not-public' }, { type: 'text', text: task === 'conflict' ? '漏帧' : '合成回答' },
    ] } });
    frame({ type: 'result', subtype: 'success', is_error: false,
      terminal_reason: task === 'limit' ? 'max_turns' : 'completed', result: '合成回答' });
    if (task === 'late-error') process.exitCode = 17;
    process.stdin.pause();
  }
  const reader = require('node:readline').createInterface({ input: process.stdin });
  reader.on('close', () => {
    if (call && call.awaiting) fs.writeFileSync('follow-up.txt', 'unexpected');
  });
  reader.on('line', line => {
    const item = JSON.parse(line);
    if (item.request?.subtype === 'interrupt') {
      fs.writeFileSync('interrupted.txt', 'yes');
      process.exit(0);
    }
    if (item.request?.subtype === 'initialize') return request(item.request_id, {
      subtype: 'initialize', capabilities: { can_handle_can_use_tool: true },
      session_id: mode === 'wrong' ? 'bad' : session_id,
    });
    if (item.request?.subtype === 'can_use_tool') {
      checked = true;
      return request(item.request_id, {
        subtype: 'can_use_tool', behavior: mode === 'automatic' ? 'allow' : 'deny',
        message: 'Tool execution requires manual approval. Update permission mode or approve via host.',
      });
    }
    if (item.type === 'user') {
      check(checked && item.session_id === session_id && item.message.role === 'user');
      task = typeof item.message.content === 'string' ? item.message.content : item.message.content[0].text;
      check(!args.includes(task));
      fs.writeFileSync('received.txt', 'yes');
      frame({ type: 'system', subtype: 'init', qwen_code_version: '0.32.0', cwd: process.cwd(),
        tools: task === 'extra' ? ['run_shell_command'] : tools, model: 'test-model',
        permission_mode: 'default', mcp_servers: [] });
      if (task === 'wait') return;
      if (task === 'wrong-session') return frame({ type: 'assistant', session_id: 'wrong' });
      if (['chat', 'limit', 'late-error', 'conflict'].includes(task)) return complete();
      const name = task === 'read' ? 'read_file' : 'write_file';
      const target = { outside: '../external.txt', secret: 'token.json', shadow: '.env',
        hidden: 'inside/.ssh/id_rsa', linked: 'linked.txt', hard: 'hard.txt' }[task] || 'demo.txt';
      const input = { file_path: path.resolve(target), ...(task === 'read' ? {} : { content: 'not-public' }) };
      call = { type: 'tool_use', name, id: 'call_1', input };
      frame({ type: 'assistant', message: { role: 'assistant', content: [call] } });
      if (task === 'skipped') {
        frame({ type: 'user', message: { role: 'user', content: [
          { type: 'tool_result', tool_use_id: call.id, is_error: false, content: 'not-public' },
        ] } });
        return complete();
      }
      call.awaiting = true;
      send({ type: 'control_request', request_id: 'ask_1', request: {
        subtype: 'can_use_tool', tool_name: name, tool_use_id: call.id,
        input: task === 'switched' ? { ...input, file_path: path.resolve('other.txt') } : input,
        blocked_path: null, permission_suggestions: [{ type: 'allowAlways' }],
      } });
      return;
    }
    check(item.type === 'control_response' && item.response.request_id === 'ask_1');
    call.awaiting = false;
    const decision = item.response.response;
    check(['allow', 'deny'].includes(decision.behavior) && !decision.updatedInput && !decision.updatedPermissions);
    const allowed = decision.behavior === 'allow';
    if (allowed && call.name === 'write_file') fs.writeFileSync('approved.txt', 'yes');
    frame({ type: 'user', message: { role: 'user', content: [
      { type: 'tool_result', tool_use_id: call.id, is_error: !allowed, content: 'not-public' },
    ] } });
    complete();
  });
}

function qwen(t, version = '0.32.0') {
  const fixtureQwen = fixture(t, 'QWEN');
  fixtureQwen.install('qwen', '@qwen-code/qwen-code', version, 'cli-entry.js',
    '(' + qwenFixture.toString() + ')()');
  return fixtureQwen;
}

test('Qwen 会话引擎持久化审批结果，恢复只补事件，不重发写请求', async t => {
  const { createSessions } = require('../sessions.cjs');
  const f = qwen(t);
  const hostId = randomUUID(), device = randomUUID(), workspaceId = 'fixture';
  const root = f.dir('private'), agentId = 'QWEN';
  const grant = { revision: 'test', workspaceId, cwd: f.cwd, agents: [agentId],
    permissions: ['chat', 'files.read', 'files.write'] };
  const start = () => createSessions({ root, hostId, launch: args => launch(args, root) });
  let sessions = start();
  const request = (method, params, fields) => ({ v: 1, id: randomUUID(), hostId, agentId,
    sessionId: '', taskId: '', seq: 0, method, params, ...fields });
  const send = frame => sessions.dispatch(device, frame, grant);
  try {
    const { sessionId } = await send(request('session.create', { workspaceId }));
    const task = { sessionId, taskId: randomUUID() };
    const command = request('task.send', { text: 'write' }, task);
    const events = async (seq = 0) =>
      (await send(request('session.events', {}, { sessionId, seq }))).result.events;
    const wait = async type => {
      const end = Date.now() + 8500;
      while (Date.now() < end) {
        const rows = await events();
        const row = rows.find(e => e.type === type);
        if (row) return row;
        assert.ok(!rows.some(e => e.type === 'error'));
        await delay(20);
      }
      assert.fail('未收到 ' + type);
    };
    await send(command);
    const approval = await wait('approval');
    assert.equal(approval.data.detail, 'demo.txt');
    const response = request('approval.respond',
      { approvalId: approval.data.approvalId, decision: 'allow' }, task);
    await send(response);
    const done = await wait('complete');
    assert.ok((await events(approval.seq)).some(e => e.type === 'file'));
    assert.equal(fs.existsSync(path.join(f.cwd, 'approved.txt')), true);
    await sessions.close();
    sessions = start();
    await send(command);
    await send(response);
    assert.deepEqual(await events(done.seq), []);
    assert.equal((await events()).filter(e => e.type === 'user').length, 1);
    assert.ok(!JSON.stringify(await events()).includes('not-public'));
  } finally {
    await sessions.close();
  }
});

test('Qwen 只识别已核验 npm 入口，版本不匹配不探测执行', async t => {
  const f = qwen(t, '0.25.0');
  assert.equal((await f.discover()).available, false);
  await assert.rejects(f.start(), { code: 'unavailable' });
});

test('不以非正式版本替代已核验 CLI，版本查询期间也不允许换项目', async t => {
  const f = qwen(t);
  fs.writeFileSync(path.join(f.cwd, 'preview.txt'), 'fixture');
  assert.equal((await f.discover()).available, false);
  await assert.rejects(f.start(), { code: 'unavailable' });
  if (process.platform === 'win32') return;
  fs.rmSync(path.join(f.cwd, 'preview.txt'));
  const opening = f.start();
  fs.renameSync(f.cwd, path.join(f.root, 'original'));
  fs.mkdirSync(f.cwd);
  await assert.rejects(opening, { code: 'stale' });
});

test('Qwen 核对审批模式后才交付首句和真实会话，同一 ID 续接并合并增量', async t => {
  const f = qwen(t);
  assert.deepEqual(await f.discover(), {
    id: 'QWEN', name: 'Qwen Code', version: '0.32.0', available: true, inheritsExtensions: true,
  });
  const a = await f.start();
  await a.send('chat');
  const { id } = await a.until('native.session');
  await a.until('complete');
  await a.send('chat');
  assert.equal((await a.until('native.session')).id, id);
  await a.until('complete');
  await a.close();
  const b = await f.start(['chat'], id);
  await b.send('chat');
  assert.equal((await b.until('native.session')).id, id);
  await b.until('complete');
  assert.equal(a.events.filter(e => e.type === 'delta').map(e => e.data.text).join(''), '合成回答合成回答');
  assert.equal(JSON.stringify(a.events).includes('not-public'), false);
});

test('Qwen 不替换现有系统默认层，不在自动审批模式或身份冲突时发出问题', async t => {
  const f = qwen(t);
  for (const mode of ['automatic', 'wrong']) {
    fs.writeFileSync(path.join(f.cwd, 'mode.txt'), mode);
    const a = await f.start();
    await a.send('chat');
    await a.until('error');
    assert.equal(fs.existsSync(path.join(f.cwd, 'received.txt')), false);
  }
  process.env.QWEN_CODE_SYSTEM_DEFAULTS_PATH = path.join(f.root, 'unreadable.json');
  assert.equal((await f.discover()).available, false);
  await assert.rejects(f.start(), { code: 'unavailable' });
});

test('Qwen 仅放行当前任务的单次文件申请，过期/重复答复无效；等审批可取消', async t => {
  const f = qwen(t);
  const a = await f.start();
  await a.send('write');
  const card = await a.until('approval');
  assert.equal(card.detail, 'demo.txt');
  await assert.rejects(a.answer('wrong', 'allow'), { code: 'stale' });
  assert.equal(fs.existsSync(path.join(f.cwd, 'approved.txt')), false);
  await a.answer(card.approvalId, 'allow');
  await assert.rejects(a.answer(card.approvalId, 'allow'), { code: 'stale' });
  await a.until('complete');
  assert.equal(fs.existsSync(path.join(f.cwd, 'approved.txt')), true);
  fs.writeFileSync(path.join(f.cwd, 'demo.txt'), 'synthetic');
  await a.send('read');
  const read = await a.until('approval');
  await a.answer(read.approvalId, 'deny');
  await a.until('complete');
  assert.equal((await a.until('tool.result')).status, 'declined');
  await a.send('read');
  const pending = await a.until('approval');
  await a.cancel();
  await a.until('cancelled');
  assert.equal(fs.existsSync(path.join(f.cwd, 'interrupted.txt')), true);
  assert.equal(fs.existsSync(path.join(f.cwd, 'follow-up.txt')), false);
  await assert.rejects(a.answer(pending.approvalId, 'allow'), { code: 'stale' });
  assert.equal(JSON.stringify(a.events).includes('not-public'), false);
});

test('Qwen 复查文件身份，不接受越界、敏感名、链接和被替换的参数', async t => {
  const f = qwen(t);
  const a = await f.start();
  await a.send('write');
  const { approvalId } = await a.until('approval');
  fs.writeFileSync(path.join(f.cwd, 'demo.txt'), 'changed');
  await a.answer(approvalId, 'allow');
  await a.until('complete');
  assert.equal((await a.until('tool.result')).status, 'declined');
  const cases = ['outside', 'secret', 'shadow', 'hidden', 'switched', 'hard'];
  fs.linkSync(path.join(f.cwd, 'demo.txt'), path.join(f.cwd, 'hard.txt'));
  if (process.platform !== 'win32') {
    fs.symlinkSync(path.join(f.cwd, 'demo.txt'), path.join(f.cwd, 'linked.txt'));
    cases.push('linked');
  }
  for (const prompt of cases) {
    await a.send(prompt);
    await a.until('complete');
    assert.equal((await a.until('tool.result')).status, 'declined');
  }
  assert.equal(a.events.filter(e => e.type === 'approval').length, 1);
  assert.equal(fs.existsSync(path.join(f.cwd, 'approved.txt')), false);
  const b = await f.start(['chat']);
  await b.send('write');
  await b.until('complete');
  assert.equal(b.events.some(e => e.type === 'approval'), false);
  assert.equal(fs.existsSync(path.join(f.cwd, 'approved.txt')), false);
});

test('Qwen 终帧、会话、工具或审批不一致，不伪造成功', async t => {
  const f = qwen(t);
  for (const prompt of ['extra', 'wrong-session', 'skipped', 'limit', 'late-error', 'conflict']) {
    const a = await f.start();
    await a.send(prompt);
    await a.until('error');
    assert.equal(a.events.some(e => e.type === 'complete'), false);
    await a.close();
  }
});

test('Qwen 不把手机消息当作本机指令，也不隐式展开文件', async t => {
  const f = qwen(t);
  for (const value of ['@demo.txt hello', 'x@.env', ' /clear', '!echo test']) {
    const a = await f.start();
    await a.send(value);
    await a.until('error');
    assert.equal(fs.existsSync(path.join(f.cwd, 'received.txt')), false);
  }
});

// 真实程序回归只接受操作者指定的独立测试安装目录，不回退当前系统 PATH。
const optIn = process.env.DOUYA_HOST_TEST_NATIVE_LOOPBACK === 'yes';
const qwenBin = optIn && process.env.DOUYA_HOST_TEST_QWEN_BIN;
function pendingStream() {
  let started = false, stopped = false;
  async function waitFor(check) {
    const end = Date.now() + 25_000;
    while (!check() && Date.now() < end) await delay(20);
    assert.equal(check(), true);
  }
  return {
    hold: res => {
      started = true;
      res.once('close', () => { stopped = true; });
    },
    started: () => waitFor(() => started),
    stopped: () => waitFor(() => stopped),
  };
}
async function loopback(t, respond) {
  const failures = [];
  const server = http.createServer(async (req, res) => {
    try {
      // 官方客户端启动时会读取本机模型清单，单独响应，不能记成一次推理。
      if (req.method === 'GET' && req.url === '/v1/models') {
        return res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({
          object: 'list', data: [{ id: 'isolated-model', object: 'model', owned_by: 'fixture' }],
        }));
      }
      if (req.method === 'GET' && req.url === '/props') return res.writeHead(404).end();
      if (req.method !== 'POST' || req.url !== '/v1/chat/completions') {
        failures.push('unexpected-route');
        return res.writeHead(404).end();
      }
      const chunks = [];
      let bytes = 0;
      for await (const chunk of req) {
        bytes += chunk.length;
        if (bytes > 4 * 1024 * 1024) throw Error('size');
        chunks.push(chunk);
      }
      const body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
      if (!body.stream || !Array.isArray(body.messages)) throw Error('request');
      const delta = await respond(body, req);
      const info = { id: 'chatcmpl-test', object: 'chat.completion.chunk', model: body.model,
        created: Math.floor(Date.now() / 1000) };
      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      if (delta.hold) {
        // 保持模型流未结束。手机取消或撤权必须令上游也断开，不能只变更本地事件状态。
        delta.hold(res);
        res.write('data: ' + JSON.stringify({ ...info, choices: [{ index: 0,
          delta: { role: 'assistant', content: 'partial' }, finish_reason: null }] }) + '\n\n');
        return;
      }
      const finish = delta.tool_calls ? 'tool_calls' : 'stop';
      for (const [part, reason] of [[{ role: 'assistant' }, null], [delta, null], [{}, finish]]) {
        const row = { ...info, choices: [{ index: 0, delta: part, finish_reason: reason }] };
        if (reason) row.usage = { prompt_tokens: 23, completion_tokens: 7, total_tokens: 30 };
        res.write('data: ' + JSON.stringify(row) + '\n\n');
      }
      res.end('data: [DONE]\n\n');
    } catch {
      failures.push('unexpected-request');
      res.writeHead(403).end();
    }
  });
  await new Promise((resolve, reject) => server.once('error', reject).listen(0, '127.0.0.1', resolve));
  t.after(() => {
    server.closeAllConnections();
    server.close();
    assert.equal(failures.length, 0);
  });
  return 'http://127.0.0.1:' + server.address().port + '/v1';
}
const toolCall = (id, name, input) => ({ tool_calls: [{ id, index: 0, type: 'function',
  function: { name, arguments: JSON.stringify(input) } }] });
function qwenSettings(f, baseUrl, permissions) {
  const model = 'isolated-model';
  const cfg = {
    $version: 4, security: { auth: { selectedType: 'openai' } },
    env: { OPENAI_API_KEY: randomUUID(), OPENAI_BASE_URL: baseUrl, OPENAI_MODEL: model },
    model: { name: model }, modelProviders: { openai: [{ id: model, envKey: 'OPENAI_API_KEY', baseUrl }] },
    permissions,
  };
  fs.writeFileSync(path.join(f.dir('home', '.qwen'), 'settings.json'), JSON.stringify(cfg), { mode: 0o600 });
}

test('官方 Qwen Code + 本机合成模型：单次读写、重启续接、拒绝、取消、原有禁止规则', {
  skip: !qwenBin, timeout: 170_000,
}, async t => {
  assert.equal(path.isAbsolute(qwenBin), true);
  const policyFile = path.join(__dirname, '..', 'qwen-approval.json');
  const originalPolicy = fs.readFileSync(policyFile);
  t.after(() => assert.equal(fs.readFileSync(policyFile).equals(originalPolicy), true));
  const f = fixture(t, 'QWEN', qwenBin);
  const read = path.join(f.cwd, 'reader.txt'), written = path.join(f.cwd, 'written.txt');
  const blocked = path.join(f.cwd, 'blocked.txt');
  const secret = randomUUID();
  fs.writeFileSync(read, secret);
  let calls = 0, readBack = false, resumed = false, blockedByQwen = false;
  const interrupted = pendingStream();
  const url = await loopback(t, async ({ model, messages, tools }) => {
    if (model !== 'isolated-model' || (tools || []).some(tool =>
      !['read_file', 'edit', 'write_file'].includes(tool.function?.name))) throw Error('mode');
    const last = messages.at(-1);
    switch (++calls) {
      case 1: return toolCall('read_1', 'read_file', { file_path: read });
      case 2:
        readBack = last.role === 'tool' && JSON.stringify(last.content).includes(secret);
        return toolCall('write_1', 'write_file', { file_path: written, content: 'synthetic file' });
      case 3: return { content: 'first synthetic answer' };
      case 4:
        resumed = messages.some(e => e.role === 'assistant' && JSON.stringify(e).includes('first synthetic answer'));
        return toolCall('write_2', 'write_file', { file_path: blocked, content: 'decline me' });
      case 5: return { content: 'second synthetic answer' };
      case 6: return toolCall('write_3', 'write_file', { file_path: blocked, content: 'cancel me' });
      case 7:
        blockedByQwen = !(tools || []).some(tool => tool.function?.name === 'write_file');
        return toolCall('write_4', 'write_file', { file_path: blocked, content: 'local deny' });
      case 8: return { content: 'third synthetic answer' };
      case 9:
        if (tools?.length) throw Error('unexpected-tools');
        return { content: 'chat only' };
      case 10:
        if (tools?.length !== 1 || tools[0].function?.name !== 'read_file') throw Error('read-only');
        return toolCall('write_5', 'write_file', { file_path: blocked, content: 'not granted' });
      case 11: return { content: 'read only' };
      case 12: return interrupted;
      default: throw Error('retry');
    }
  });
  qwenSettings(f, url, { allow: ['Read', 'Read(*)', 'Write', 'Write(*)', 'Edit', 'Edit(*)'] });
  assert.equal((await f.discover()).available, true);
  const a = await f.start();
  await a.send('first synthetic request');
  const { id } = await a.until('native.session');
  const readCard = await a.until('approval');
  assert.equal(readCard.detail === 'reader.txt' && calls === 1, true);
  await a.answer(readCard.approvalId, 'allow');
  const writeCard = await a.until('approval', 2);
  assert.equal(writeCard.detail === 'written.txt' && !fs.existsSync(written) && calls === 2, true);
  await a.answer(writeCard.approvalId, 'allow');
  await a.until('complete');
  assert.equal(readBack && fs.readFileSync(written, 'utf8') === 'synthetic file', true);
  assert.equal(a.events.filter(e => e.type === 'delta').map(e => e.data.text).join('') === 'first synthetic answer', true);
  assert.equal(JSON.stringify(a.events).includes(secret), false);
  await a.close();
  const b = await f.start(undefined, id);
  await b.send('second synthetic request');
  assert.equal((await b.until('native.session')).id === id, true);
  const denied = await b.until('approval');
  assert.equal(resumed && calls === 4, true);
  await b.answer(denied.approvalId, 'deny');
  await b.until('complete');
  assert.equal(fs.existsSync(blocked), false);
  await b.send('third synthetic request');
  await b.until('approval');
  await b.cancel();
  await b.until('cancelled');
  await b.close();
  assert.equal(calls, 6);
  qwenSettings(f, url, { deny: ['Write'] });
  const c = await f.start();
  await c.send('fourth synthetic request');
  await c.until('complete');
  assert.equal(blockedByQwen && !c.events.some(e => e.type === 'approval') && !fs.existsSync(blocked), true);
  await c.close();
  const d = await f.start(['chat']);
  await d.send('chat only');
  await d.until('complete');
  assert.equal(calls, 9);
  qwenSettings(f, url, {});
  const e = await f.start(['chat', 'files.read']);
  await e.send('read only');
  await e.until('complete');
  assert.equal(calls, 11);
  assert.equal(!e.events.some(event => event.type === 'approval') && !fs.existsSync(blocked), true);
  await d.send('wait for stream');
  await interrupted.started();
  await d.cancel();
  await d.until('cancelled');
  await interrupted.stopped();
  assert.equal(calls, 12);
});

// 拦截原生二进制启动边界。真实程序测试只观测 stdout 的随机回环端口，不记录任何正文或凭据。
function openCode(t, real = false) {
  const sourceFile = path.join(__dirname, '..', 'adapters.cjs');
  const load = createRequire(sourceFile);
  const source = vm.compileFunction(fs.readFileSync(sourceFile, 'utf8'), ['module', 'require', 'process']);
  const mod = { exports: {} };
  const ports = [];
  function run(file, args, options) {
    assert.equal(options.shell, false);
    if (process.platform === 'win32' && file === path.join(process.env.SystemRoot, 'System32', 'taskkill.exe'))
      return spawn(file, args, options);
    assert.equal(args[0] === '--version' || args[0] === 'serve', true);
    assert.equal(!!(options.env.OPENAI_API_KEY || options.env.NODE_OPTIONS || options.env.DOUYA_SYNTHETIC), false);
    const child = real ? spawn(file, args, options) : spawn(process.execPath, [path.join(f.root, 'fixture.cjs'), ...args], options);
    if (args[0] === 'serve') {
      let buffer = '';
      child.stdout.on('data', function capture(chunk) {
        buffer += chunk.toString('utf8');
        if (buffer.length > 512 || buffer.includes('\n')) {
          child.stdout.removeListener('data', capture);
          const port = /127\.0\.0\.1:(\d{1,5})/.exec(buffer);
          if (port) ports.push(Number(port[1]));
          buffer = '';
        }
      });
    }
    return child;
  }
  source(mod, name => name === 'node:child_process' ? { spawn: run } : load(name), process);
  const f = fixture(t, 'OPENCODE', real, mod.exports);
  if (!real) {
    // 仅供入口身份检查使用的极小镜像头，不执行这段合成数据。
    const image = Buffer.alloc(128);
    if (process.platform === 'win32') {
      image.write('MZ');
      image.writeUInt32LE(64, 60);
      image.write('PE\0\0', 64);
    } else image.writeUInt32BE(process.platform === 'darwin' ? 0xfeedfacf : 0x7f454c46);
    f.install('opencode', '@opencode/cli', '2.6.7', 'bin/opencode.exe', image);
    fs.writeFileSync(path.join(f.root, 'fixture.cjs'), '(' + openCodeFixture.toString() + ')()');
  }
  async function released() {
    assert.ok(ports.length > 0);
    // 只核对此测试刚启动的本机 CLI 所报告的端口。
    const port = ports.at(-1);
    const stopped = await new Promise(resolve => {
      const socket = net.connect({ host: '127.0.0.1', port });
      socket.setTimeout(1200);
      socket.once('connect', () => { socket.destroy(); resolve(false); });
      socket.once('timeout', () => { socket.destroy(); resolve(false); });
      socket.once('error', e => resolve(e.code === 'ECONNREFUSED'));
    });
    assert.equal(stopped, true);
  }
  return { ...f, released };
}

function openCodeFixture() {
  const fs = require('node:fs'), http = require('node:http');
  const args = process.argv.slice(2);
  if (args[0] === '--version') return process.stdout.write('opencode v2.6.7\n');
  const valid = ok => { if (!ok) process.exit(89); };
  valid(args.includes('--stdio') && args[args.indexOf('--hostname') + 1] === '127.0.0.1' &&
    args[args.indexOf('--port') + 1] === '0' && !args.includes('--auto'));
  const password = process.env.OPENCODE_PASSWORD;
  const config = JSON.parse(process.env.OPENCODE_CONFIG_CONTENT);
  valid(password?.length >= 32 && config.automations === false && config.share === 'disabled' &&
    config.policies.some(p => p.action === 'experimental.tool.auto' && p.effect === 'deny') &&
    config.policies.some(p => p.action === 'experimental.permission.save' && p.effect === 'deny'));
  const auth = 'Basic ' + Buffer.from('opencode:' + password).toString('base64');
  const directory = process.cwd();
  const mode = fs.existsSync('mode.txt') ? fs.readFileSync('mode.txt', 'utf8') : '';
  const projectID = 'fixture', sessionID = 'ses_demo';
  const prefix = '/api/session/' + sessionID;
  const assistantMessageID = 'msg_assistant';
  const call = { assistantMessageID, id: 'call_fixture' };
  let session = fs.existsSync('synthetic.json') ? JSON.parse(fs.readFileSync('synthetic.json')) : null;
  let prompt, stream, request, loaded = false;
  const opened = new Set();
  const event = (type, data = {}) => stream.write('data: ' +
    JSON.stringify({ type, data: { sessionID, ...data } }) + '\n\n');
  const save = () => fs.writeFileSync('synthetic.json', JSON.stringify(session));
  function complete() {
    event('session.text.delta', { sessionID: 'ses_elsewhere', assistantMessageID, ordinal: 0, delta: 'not-public' });
    event('session.text.delta', { assistantMessageID, ordinal: 0, delta: '合成' });
    if (prompt !== 'partial') event('session.text.ended', { assistantMessageID, ordinal: 0,
      text: prompt === 'conflict' ? '漏帧' : '合成回答' });
    if (prompt === 'late') event('session.text.delta', { assistantMessageID, ordinal: 0, delta: '越过终帧' });
    event('session.step.ended', { assistantMessageID, finish: prompt === 'length' ? 'length' : 'stop' });
    session.time.idle = 4;
    session.outcome = 'succeeded';
    save();
    event('session.execution.succeeded');
  }
  const server = http.createServer(async (req, res) => {
    const raw = [];
    for await (const chunk of req) raw.push(chunk);
    const body = raw.length ? JSON.parse(Buffer.concat(raw)) : {};
    const url = new URL(req.url, origin);
    const route = url.pathname;
    function send(data) {
      if (data === undefined) return res.writeHead(204).end();
      res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(data));
    }
    if (req.headers.authorization !== auth) {
      if (mode === 'unprotected') return send({ version: '2.6.7', pid: process.pid, urls: [origin] });
      return res.writeHead(401).end();
    }
    if (route === '/api/info') return send({ version: '2.6.7', pid: mode === 'foreign' ? 0 : process.pid, urls: [origin] });
    if (route === '/api/location') return send({ directory, project: { id: projectID } });
    if (route === '/api/agent') {
      // 第一批只有内置工具，后续才完成电脑配置和本次限制的合并。
      const permissions = [{ action: '*', resource: '*', effect: 'allow' }];
      if (loaded) permissions.push({ action: 'edit', resource: 'excluded.txt', effect: 'deny' }, ...config.permissions);
      loaded = true;
      return send({ location: { directory }, data: [{ id: 'build', mode: 'primary', hidden: false, permissions }] });
    }
    if (route === '/api/permission/saved') {
      valid(url.searchParams.get('projectID') === projectID);
      return send({ data: mode === 'saved' ? [{ action: 'read' }] : [] });
    }
    if (route === '/api/session' && req.method === 'POST') {
      valid(!session && body.location.directory === directory && body.agent === 'build');
      valid(body.permissions.every(p => ['ask', 'deny'].includes(p.effect)) &&
        body.permissions[0].action === '*' && body.permissions[0].effect === 'deny');
      if (body.permissions.some(p => p.action === 'edit' && p.effect === 'ask'))
        valid(body.permissions.some(p => p.resource === 'excluded.txt' && p.effect === 'deny'));
      session = { ...body, id: sessionID, projectID, time: { created: 1, updated: 1 } };
      save();
      return send({ data: session });
    }
    if (route === prefix) return send({ data: mode === 'moved' ? { ...session, location: { directory: '/' } } : session });
    if (route === prefix + '/inbox' || route === prefix + '/permission') return send({ data: [] });
    if (route === '/api/event') {
      stream = res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      return event('server.connected', { sessionID: undefined });
    }
    if (route === prefix + '/interrupt') {
      fs.writeFileSync('interrupted.txt', 'yes');
      event('session.execution.interrupted');
      return send({ data: { interrupted: true } });
    }
    if (route === prefix + '/prompt') {
      valid(req.method === 'POST' && !prompt && typeof body.text === 'string' && body.id.startsWith('msg_'));
      prompt = body.text;
      fs.writeFileSync('received.txt', 'yes');
      send({ data: { id: body.id, sessionID, time: { created: 2 } } });
      event('session.execution.started');
      event('session.inbox.delivered', { inboxID: prompt === 'wrong-inbox' ? 'msg_wrong' : body.id });
      event('session.step.started', { assistantMessageID, agent: 'build', model: { providerID: 'fixture', id: 'model' } });
      if (prompt === 'wait') return;
      if (['chat', 'length', 'wrong-inbox', 'partial', 'late', 'conflict'].includes(prompt)) return complete();
      const file = prompt === 'secret' ? 'token.json' : 'demo.txt';
      const name = prompt === 'worktree' ? 'opencode_worktree_remove' : 'write';
      event('session.tool.input.started', { ...call, name });
      event('session.tool.called', { ...call, input: { path: file, content: 'not-public',
        ...(prompt === 'extra' ? { other: 'extra.txt' } : {}) }, executed: false });
      request = { id: 'per_abc', sessionID, action: 'edit', resources: [prompt === 'switched' ? 'other.txt' : file],
        metadata: { required: true, files: [{ file, status: 'added', patch: 'not-public' }] },
        source: { type: 'tool', messageID: assistantMessageID, id: call.id } };
      event('permission.asked', request);
      return;
    }
    if (route === prefix + '/permission/per_abc') return send({ data: request });
    if (route === prefix + '/permission/per_abc/reply') {
      valid(req.method === 'POST' && ['once', 'reject'].includes(body.decision));
      if (body.decision === 'once') fs.writeFileSync('approved.txt', 'yes');
      send();
      if (prompt !== 'no-answer') event('permission.replied', { requestID: request.id, reply: body.decision });
      event(body.decision === 'once' ? 'session.tool.success' : 'session.tool.failed', { ...call, content: 'not-public' });
      if (prompt === 'rejected' || prompt === 'failed-after-rejection') {
        event('session.step.failed', { assistantMessageID });
        return event(prompt === 'rejected' ? 'session.execution.interrupted' : 'session.execution.failed');
      }
      return complete();
    }
    res.writeHead(404).end();
  });
  let origin;
  server.on('connection', socket => { opened.add(socket); socket.once('close', () => opened.delete(socket)); });
  server.listen(0, '127.0.0.1', () => {
    origin = 'http://127.0.0.1:' + server.address().port;
    process.stdout.write(JSON.stringify({ url: origin }) + '\n');
  });
  process.stdin.resume();
  process.stdin.on('end', () => {
    const stop = () => {
      for (const socket of opened) socket.destroy();
      server.close();
    };
    if (mode === 'drain') setTimeout(stop, 130);
    else stop();
  });
}

test('OpenCode 仅与自己的受保护回环服务通信，长期授权或监听归属异常时不发出问题', async t => {
  const f = openCode(t);
  assert.equal((await f.discover()).available, true);
  for (const mode of ['unprotected', 'foreign', 'saved']) {
    fs.writeFileSync(path.join(f.cwd, 'mode.txt'), mode);
    const a = await f.start();
    await a.send('chat');
    await a.until('error');
    await f.released();
    assert.equal(fs.existsSync(path.join(f.cwd, 'received.txt')), false);
  }
});

test('OpenCode 复用自己的原生会话，过滤其他会话增量，不显示输入、补丁或服务密码', async t => {
  const f = openCode(t);
  const a = await f.start();
  await a.send('write');
  const { id } = await a.until('native.session');
  const { approvalId } = await a.until('approval');
  assert.equal(fs.existsSync(path.join(f.cwd, 'approved.txt')), false);
  await a.answer(approvalId, 'allow');
  await a.until('complete');
  assert.equal((await a.until('tool.result')).status, 'completed');
  assert.equal(fs.existsSync(path.join(f.cwd, 'approved.txt')), true);
  assert.equal(a.events.filter(e => e.type === 'delta').map(e => e.data.text).join(''), '合成回答');
  assert.equal(JSON.stringify(a.events).includes('not-public'), false);
  await f.released();
  await a.close();
  const b = await f.start(undefined, id, a.sessionId);
  await b.send('chat');
  await b.until('complete');
  assert.equal((await b.until('native.session')).id, id);
  await f.released();
  fs.rmSync(path.join(f.cwd, 'received.txt'));
  const foreign = await f.start(undefined, id);
  await foreign.send('chat');
  await foreign.until('error');
  assert.equal(fs.existsSync(path.join(f.cwd, 'received.txt')), false);
  fs.writeFileSync(path.join(f.cwd, 'mode.txt'), 'moved');
  await b.send('chat');
  await b.until('error');
  assert.equal(fs.existsSync(path.join(f.cwd, 'received.txt')), false);
});

test('OpenCode 拒绝同名权限下的工作树操作、换参及敏感文件', async t => {
  const f = openCode(t);
  const a = await f.start();
  for (const prompt of ['worktree', 'switched', 'secret', 'extra']) {
    await a.send(prompt);
    await a.until('complete');
    assert.equal((await a.until('tool.result')).status, 'declined');
    await f.released();
  }
  assert.equal(a.events.some(e => e.type === 'approval'), false);
  assert.equal(fs.existsSync(path.join(f.cwd, 'approved.txt')), false);
});

test('OpenCode 只读设备不处理写申请，原生取消后回收监听', async t => {
  const f = openCode(t);
  const a = await f.start(['chat', 'files.read']);
  await a.send('write');
  await a.until('complete');
  assert.equal(a.events.some(e => e.type === 'approval'), false);
  await a.send('wait');
  await a.until('native.model');
  await a.cancel();
  await a.until('cancelled');
  await f.released();
  assert.equal(fs.existsSync(path.join(f.cwd, 'interrupted.txt')), true);
  assert.equal(fs.existsSync(path.join(f.cwd, 'approved.txt')), false);
});

test('OpenCode 断流和关页并发时，close 返回前必须完成进程与监听回收', async t => {
  const f = openCode(t);
  fs.writeFileSync(path.join(f.cwd, 'mode.txt'), 'drain');
  const a = await f.start(['chat']);
  await a.send('wait');
  await a.until('native.model');
  await a.close();
  await f.released();
  assert.equal(a.events.some(e => e.type === 'complete'), false);
});

test('OpenCode 不把截断、错轮或冲突的原生会话当作成功', async t => {
  const f = openCode(t);
  const a = await f.start(['chat']);
  for (const prompt of ['length', 'wrong-inbox', 'partial', 'late', 'conflict']) {
    await a.send(prompt);
    await a.until('error');
    await f.released();
  }
  assert.equal(a.events.some(e => e.type === 'complete'), false);
});

test('OpenCode 审批回执缺失时不宣告成功，确认期间文件变更不能授权', async t => {
  const f = openCode(t);
  const a = await f.start();
  await a.send('write');
  const { approvalId } = await a.until('approval');
  fs.writeFileSync(path.join(f.cwd, 'demo.txt'), 'local change');
  await a.answer(approvalId, 'allow');
  await a.until('complete');
  assert.equal((await a.until('tool.result')).status, 'declined');
  assert.equal(fs.existsSync(path.join(f.cwd, 'approved.txt')), false);
  fs.rmSync(path.join(f.cwd, 'demo.txt'));
  await a.send('no-answer');
  const approval = await a.until('approval');
  await a.answer(approval.approvalId, 'allow');
  await a.until('error');
  await f.released();
  assert.equal(a.events.some(e => e.type === 'tool.result' && e.data.status === 'completed'), false);
});

test('OpenCode 拒绝后以官方执行终态区分用户中断和其他错误', async t => {
  const f = openCode(t);
  const a = await f.start();
  for (const [prompt, expected] of [['rejected', 'cancelled'], ['failed-after-rejection', 'error']]) {
    await a.send(prompt);
    const { approvalId } = await a.until('approval');
    await a.answer(approvalId, 'deny');
    await a.until(expected);
    await f.released();
  }
  assert.equal(a.events.some(event => event.type === 'complete'), false);
});

const openCodeBin = optIn && process.env.DOUYA_HOST_TEST_OPENCODE_BIN;
function openCodeSettings(f, baseURL) {
  const provider = { name: 'synthetic', package: '@ai-sdk/openai-compatible',
    settings: { baseURL, apiKey: randomUUID() }, models: {
      'isolated-model': { name: 'Synthetic', limit: { context: 16384, output: 4096 }, capabilities: { tools: true } },
    } };
  const cfg = { model: 'synthetic/isolated-model', providers: { synthetic: provider },
    permissions: [{ action: 'edit', resource: 'guarded.txt', effect: 'deny' }] };
  fs.writeFileSync(path.join(f.dir('home', '.config', 'opencode'), 'opencode.json'), JSON.stringify(cfg),
    { mode: 0o600, flag: 'wx' });
}

test('官方 OpenCode + 本机合成模型：确认读写、同号续接、拒绝、暂停中断、只读和端口清理', {
  skip: !openCodeBin, timeout: 190_000,
}, async t => {
  assert.equal(path.isAbsolute(openCodeBin), true);
  const f = openCode(t, openCodeBin);
  const written = path.join(f.cwd, 'written.txt');
  const secret = randomUUID();
  fs.writeFileSync(path.join(f.cwd, 'reader.txt'), secret);
  let calls = 0, readBack = false, resumed = false, readonly = false;
  const interrupted = pendingStream();
  const revoked = pendingStream();
  const url = await loopback(t, async ({ model, messages, tools }) => {
    if (model !== 'isolated-model' || (tools || []).some(tool =>
      !['read', 'edit', 'write', 'opencode_worktree_remove'].includes(tool.function?.name))) throw Error('mode');
    const last = messages.at(-1);
    switch (++calls) {
      case 1: return toolCall('read_1', 'read', { path: 'reader.txt' });
      case 2:
        readBack = last.role === 'tool' && JSON.stringify(last.content).includes(secret);
        return toolCall('write_1', 'write', { path: 'written.txt', content: 'synthetic file' });
      case 3: return { content: 'first synthetic answer' };
      case 4:
        resumed = messages.some(e => e.role === 'assistant' && JSON.stringify(e).includes('first synthetic answer'));
        return toolCall('write_2', 'write', { path: 'blocked.txt', content: 'decline me' });
      case 5: return toolCall('write_3', 'write', { path: 'guarded.txt', content: 'local deny' });
      case 6: return { content: 'third synthetic answer' };
      case 7: return toolCall('write_4', 'write', { path: 'token.json', content: 'sensitive name' });
      case 8: return toolCall('write_5', 'write', { path: 'cancelled.txt', content: 'stop' });
      case 9:
        readonly = !(tools || []).some(tool => ['write', 'edit'].includes(tool.function?.name));
        return toolCall('write_6', 'write', { path: 'readonly.txt', content: 'no grant' });
      case 10: return { content: 'read only' };
      case 11:
        if (tools?.length) throw Error('unexpected-tools');
        return { content: 'chat only' };
      case 12: return interrupted;
      case 13: return revoked;
      default: throw Error('retry');
    }
  });
  openCodeSettings(f, url);
  assert.equal((await f.discover()).available, true);
  const a = await f.start();
  await a.send('first synthetic request');
  const { id } = await a.until('native.session');
  const read = await a.until('approval');
  assert.equal(read.detail === 'reader.txt' && calls === 1, true);
  await a.answer(read.approvalId, 'allow');
  const write = await a.until('approval', 2);
  assert.equal(readBack && write.detail === 'written.txt' && !fs.existsSync(written) && calls === 2, true);
  await a.answer(write.approvalId, 'allow');
  await a.until('complete');
  await f.released();
  assert.equal(fs.readFileSync(written, 'utf8') === 'synthetic file', true);
  assert.equal(a.events.filter(e => e.type === 'delta').map(e => e.data.text).join('') === 'first synthetic answer', true);
  assert.equal(JSON.stringify(a.events).includes(secret), false);
  await a.close();
  const b = await f.start(undefined, id, a.sessionId);
  await b.send('second synthetic request');
  assert.equal((await b.until('native.session')).id === id, true);
  const deny = await b.until('approval');
  assert.equal(resumed && calls === 4, true);
  await b.answer(deny.approvalId, 'deny');
  await b.until('cancelled');
  await f.released();
  assert.equal(calls, 4);
  await b.send('third synthetic request');
  await b.until('complete');
  await f.released();
  await b.send('fourth synthetic request');
  assert.equal((await b.until('error')).code, 'forbidden');
  await f.released();
  assert.equal(b.events.filter(e => e.type === 'approval').length, 1);
  await b.send('cancel synthetic request');
  await b.until('approval');
  await b.cancel();
  await b.until('cancelled');
  await f.released();
  await b.close();
  assert.equal(calls, 8);
  const c = await f.start(['chat', 'files.read']);
  await c.send('read only');
  await c.until('complete');
  await f.released();
  assert.equal(readonly && !c.events.some(e => e.type === 'approval'), true);
  const d = await f.start(['chat']);
  await d.send('chat only');
  await d.until('complete');
  await f.released();
  assert.equal(calls, 11);
  await d.send('wait for stream');
  await interrupted.started();
  await d.cancel();
  await d.until('cancelled');
  await interrupted.stopped();
  await f.released();
  await c.send('disconnect');
  await revoked.started();
  await c.close();
  await revoked.stopped();
  await f.released();
  assert.equal(calls, 13);
  assert.equal(c.events.filter(event => event.type === 'complete').length, 1);
  for (const name of ['blocked.txt', 'guarded.txt', 'token.json', 'cancelled.txt', 'readonly.txt']) {
    assert.equal(fs.existsSync(path.join(f.cwd, name)), false);
  }
});
