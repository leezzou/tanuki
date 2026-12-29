// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const http = require('node:http');
const { randomUUID } = require('node:crypto');
const { setTimeout: delay } = require('node:timers/promises');
const { launch, discover } = require('../adapters.cjs');
const {configureCodex,responseStream} = require('./synthetic.cjs');

// 仅使用新建的空工作区和临时程序目录，测试变量不进入命令行。
function fixture(t, { real = false } = {}) {
  const root = fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(), 'douya-host-test-')));
  const cwd = path.join(root, 'project (A) & B');
  const bin = path.join(root, 'local bin');
  const home = path.join(root, 'home');
  for (const dir of [bin, cwd, home, path.join(home, '.codex'), path.join(root, 'temp')]) {
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  }
  if (!real && process.platform !== 'win32') fs.symlinkSync(process.execPath, path.join(bin, 'node'));
  const original = process.env;
  process.env = {
    HOME: home, USERPROFILE: home, APPDATA: home, LOCALAPPDATA: home,
    CODEX_HOME: path.join(home, '.codex'), TMPDIR: path.join(root, 'temp'),
    TEMP: path.join(root, 'temp'), TMP: path.join(root, 'temp'), LANG: 'en_US.UTF-8',
    PATH: real ? original.PATH : bin,
    NODE_OPTIONS: '--no-warnings', DOUYA_FIXTURE_SENTINEL: 'synthetic-sensitive',
    ...(process.platform === 'win32' ? { SystemRoot: original.SystemRoot, WINDIR: original.WINDIR } : {}),
  };
  const events = [];
  const clients = [];
  t.after(async () => {
    try {
      for (const client of clients) await client.close();
    } finally {
      process.env = original;
      fs.rmSync(root, { recursive: true, force: true, maxRetries: 4, retryDelay: 150 });
    }
  });
  function install(name, implementation) {
    const script = '#!/usr/bin/env node\n(' + implementation.toString() + ')();\n';
    if (process.platform === 'win32') {
      // 不执行 .cmd 本身，模拟 npm 生成的本地目录和固定包入口。
      const [pkg, file] = {
        codex: ['@openai/codex', 'bin/codex.js'],
        claude: ['@anthropic-ai/claude-code', 'cli.js'],
        pi: ['@mariozechner/pi-coding-agent', 'dist/cli.js'],
      }[name];
      const base = path.join(bin, 'node_modules', pkg);
      fs.mkdirSync(path.dirname(path.join(base, file)), { recursive: true });
      fs.writeFileSync(path.join(base, 'package.json'), JSON.stringify({ name: pkg, bin: { [name]: file } }));
      fs.writeFileSync(path.join(base, file), script);
      fs.writeFileSync(path.join(bin, name + '.cmd'), '@exit /b 41\r\n');
    } else {
      fs.writeFileSync(path.join(bin, name), script, { mode: 0o700 });
    }
  }
  async function start(agentId = 'CODEX', changes = {}) {
    const client = await launch({
      cwd, workspaceId: 'test-project', sessionId: randomUUID(), agentId,
      permissions: ['chat'], emit: async event => { events.push(event); }, ...changes,
    });
    clients.push(client);
    return client;
  }
  async function event(taskId, type, timeout = 6000) {
    const limit = Date.now() + timeout;
    while (Date.now() < limit) {
      const found = events.find(row => row.taskId === taskId && row.type === type);
      if (found) return found.data;
      const failure = events.find(row => row.taskId === taskId && row.type === 'error');
      if (failure) assert.fail('适配器意外结束 ' + failure.data.code);
      await delay(10);
    }
    assert.fail('等待测试事件超时 ' + type);
  }
  const text = id => events.filter(e => e.taskId === id && e.type === 'delta').map(e => e.data.text).join('');
  return { root, cwd, bin, home, install, start, event, events, text };
}

// 只认固定协议。刻意在非助手正文中放置不可透传的测试标记。
function mockCodex() {
  const assert = require('node:assert/strict');
  const readline = require('node:readline');
  const path = require('node:path');
  const args = process.argv.slice(2);
  assert.equal(process.env.DOUYA_ANTHROPIC_API_KEY, undefined);
  assert.equal(process.env.ANTHROPIC_API_KEY, undefined);
  if (args[0] === '--version') return console.log('codex-cli 0.180.0');
  assert.equal(args[0], 'app-server');
  assert.equal(process.env.DOUYA_FIXTURE_SENTINEL, undefined);
  assert.equal(process.env.NODE_OPTIONS, undefined);
  const output = data => process.stdout.write(JSON.stringify(data) + '\n');
  const reply = (id, result = {}) => output({ id, result });
  const threadId = 'test-native-session';
  let turnId, awaiting, turn = 0;
  const note = (method, data) => output({ method, params: { threadId, turnId, ...data } });
  const finish = (status = 'completed') => note('turn/completed', { turn: { id: turnId, status, items: [] } });
  const say = text => note('item/agentMessage/delta', { itemId: 'assistant', delta: text });
  readline.createInterface({ input: process.stdin }).on('line', line => {
    const { id, method, params, result } = JSON.parse(line);
    if (method === 'initialize') return reply(id, { userAgent: 'synthetic' });
    if (method === 'initialized') return;
    if (method === 'thread/start' || method === 'thread/resume') {
      assert.equal(params.sandbox, 'read-only');
      assert.equal(params.approvalsReviewer, 'user');
      assert.equal(params.approvalPolicy, 'on-request');
      if (method === 'thread/resume') assert.equal(params.threadId, threadId);
      return reply(id, { model: 'synthetic/sample-1', thread: { id: threadId }, cwd: process.cwd(), sandbox: { type: 'readOnly', networkAccess: false },
        approvalsReviewer: 'user', approvalPolicy: 'on-request' });
    }
    if (method === 'turn/interrupt') {
      assert.equal(params.turnId, turnId);
      reply(id);
      finish('interrupted');
      return;
    }
    if (method === 'turn/start') {
      assert.equal(params.threadId, threadId);
      assert.equal(params.sandboxPolicy.type, 'readOnly');
      assert.equal(params.sandboxPolicy.networkAccess, false);
      const prompt = params.input[0].text;
      if (turnId) say('synthetic-sensitive');
      turnId = 'turn-' + ++turn;
      reply(id, { turn: { id: turnId, status: 'inProgress' } });
      note('turn/started', { turn: { id: turnId, status: 'inProgress' } });
      note('item/reasoning/textDelta', { delta: 'synthetic-sensitive' });
      if (prompt === 'first-model') {
        note('model/rerouted', { toModel: 'sample-2' });
        note('model/rerouted', { toModel: 'https://synthetic-sensitive' });
        note('model/rerouted', { toModel: 'bad\nmodel' });
      }
      if (prompt === 'long') {
        const text = '汉'.repeat(15999) + '🌱'.repeat(12000);
        say(text);
        note('item/completed', { item: { id: 'assistant', type: 'agentMessage', text: text + '。' } });
        return finish();
      }
      if (prompt === 'exit') return process.exit(0);
      if (prompt === 'wait') return say('等待');
      if (prompt === 'patch' || prompt === 'outside') {
        awaiting = true;
        const file = path.join(process.cwd(), prompt === 'patch' ? 'report.txt' : '../outside.txt');
        note('item/started', { item: { type: 'fileChange', id: 'change', status: 'inProgress',
          changes: [{ path: file, kind: { type: 'add' }, diff: 'synthetic-sensitive' }] } });
        output({ method: 'item/fileChange/requestApproval', id: 202, params: {
          threadId, turnId, itemId: 'change', reason: 'synthetic-sensitive' } });
        return;
      }
      if (prompt.startsWith('permit-')) {
        awaiting = true;
        const target = path.join(process.cwd(), prompt === 'permit-dir' ? '.' : 'report.txt');
        output({ method: 'item/permissions/requestApproval', id: 203,
          params: { threadId, turnId, cwd: process.cwd(), environmentId: 'local', itemId: prompt,
            reason: 'synthetic-sensitive', permissions: {
              network: prompt === 'permit-network' ? { enabled: true } : null,
              fileSystem: { write: [target], entries: [
                { access: 'write', path: { type: 'path', path: target } },
              ] },
            } } });
        return;
      }
      if (prompt === 'command') {
        awaiting = true;
        output({ method: 'item/commandExecution/requestApproval', id: 202,
          params: { threadId, turnId, itemId: 'command', command: 'synthetic-sensitive' } });
        return;
      }
      const text = '第' + turn + '轮中文🌱';
      say(text);
      note('item/completed', { item: { id: 'assistant', type: 'agentMessage', text } });
      return finish();
    }
    if (awaiting && id === 203) {
      awaiting = false;
      assert.equal(result.scope, 'turn');
      assert.ok(!result.permissions.network);
      say(result.permissions.fileSystem ? 'grant' : 'denied');
      return finish();
    }
    if (awaiting && id === 202) {
      awaiting = false;
      say(result.decision);
      return finish();
    }
    process.exit(33);
  });
}

test('只探测授权的固定程序，未适配的客户端不可启动', async t => {
  const f = fixture(t);
  f.install('codex', mockCodex);
  const found = await discover({ cwd: f.cwd, agents: ['CODEX', 'CODEX', 'CLAUDE', 'PI', 'GEMINI', 'CUSTOM', 'node', 'DSH'] });
  assert.deepEqual(found, [
    { id: 'CODEX', name: 'Codex', version: '0.180.0', available: true, inheritsExtensions: true },
    { id: 'CLAUDE', name: 'Claude Code · 需电脑 API Key', version: '', available: false, inheritsExtensions: false },
    { id: 'PI', name: 'Pi', version: '', available: false },
    { id: 'GEMINI', name: 'Gemini CLI · 需电脑 API Key 和模型', version: '', available: false, inheritsExtensions: false },
  ]);
  await assert.rejects(f.start('CUSTOM'), { code: 'unsupported' });
  await assert.rejects(f.start('GEMINI'), { code: 'unavailable' });
  await assert.rejects(f.start('DSH'), { code: 'unsupported' });
  await assert.rejects(f.start('CLAUDE'), { code: 'unavailable' });
  await assert.rejects(f.start('CODEX', { permissions: [] }), { code: 'forbidden' });
  await assert.rejects(f.start('CODEX', { resumeId: '../bad' }), { code: 'invalid_request' });
  const adapter = await f.start();
  await assert.rejects(adapter.send({ taskId: 'bad', text: '一'.repeat(23000) }), { code: 'invalid_request' });
  assert.deepEqual(f.events, []);
});

test('Codex 保持原生多轮、丢弃迟到事件和推理、按线程号重开', async t => {
  const f = fixture(t);
  f.install('codex', mockCodex);
  const client = await f.start();
  for (const i of [1, 2]) {
    const taskId = 't' + i;
    await client.send({ taskId, text: i === 1 ? 'first-model' : '合成' });
    await f.event(taskId, 'complete');
    assert.equal(f.text(taskId), '第' + i + '轮中文🌱');
  }
  const resumeId = (await f.event('t1', 'native.session')).id;
  assert.equal(resumeId, 'test-native-session');
  assert.deepEqual(f.events.filter(e => e.type === 'native.model').map(e => e.data.name),
    ['synthetic/sample-1', 'sample-2']);
  assert.ok(!JSON.stringify(f.events).includes('synthetic-sensitive'));
  await client.close();
  const reopened = await f.start('CODEX', { resumeId });
  await reopened.send({ taskId: 'resume', text: '接续' });
  await f.event('resume', 'complete');
});

test('仅在本项目写权限和明确一次审批同时存在时放行文件变更', async t => {
  const f = fixture(t);
  f.install('codex', mockCodex);
  const a = await f.start('CODEX', { permissions: ['chat', 'files.write'] });
  for (const decision of ['allow', 'deny']) {
    await a.send({ taskId: decision, text: 'patch' });
    const { approvalId } = await f.event(decision, 'approval');
    await assert.rejects(a.answer({ taskId: 'other', approvalId, decision }), { code: 'stale' });
    await a.answer({ taskId: decision, approvalId, decision });
    await assert.rejects(a.answer({ taskId: decision, approvalId, decision }), { code: 'stale' });
    await f.event(decision, 'complete');
    assert.equal(f.text(decision), decision === 'allow' ? 'accept' : 'decline');
  }
  for (const text of ['outside', 'command']) {
    await a.send({ taskId: text, text });
    await f.event(text, 'complete');
    assert.equal(f.text(text), 'decline');
  }
  const b = await f.start();
  await b.send({ taskId: 'chat', text: 'patch' });
  await f.event('chat', 'complete');
  assert.equal(f.text('chat'), 'decline');
  assert.equal(f.events.filter(e => e.type === 'approval').length, 2);
  assert.ok(!JSON.stringify(f.events).includes('synthetic-sensitive'));
});

test('取消仅命中当前任务，退出码零但缺少原生结束回执时仍报错', async t => {
  const f = fixture(t);
  f.install('codex', mockCodex);
  const a = await f.start();
  const b = await f.start();
  await a.send({ taskId: 'first', text: 'wait' });
  await f.event('first', 'delta');
  await assert.rejects(a.send({ taskId: 'busy', text: '再试' }), { code: 'busy' });
  await assert.rejects(a.cancel('wrong'), { code: 'stale' });
  await a.cancel('first');
  await f.event('first', 'cancelled');
  await b.send({ taskId: 'second', text: '正常' });
  await f.event('second', 'complete');
  await b.send({ taskId: 'bad', text: 'exit' });
  assert.equal((await f.event('bad', 'error')).code, 'unavailable');
  assert.equal(f.events.filter(e => e.type === 'complete').length, 1);
});

// 真程序验收仅由显式参数开启。临时 HOME 里的本地提供方只返回合成数据，不读取原有会话或认证。
async function loopback(t, route, respond) {
  const server = http.createServer(async (req, res) => {
    try {
      if (req.method !== 'POST' || req.url !== route) return res.writeHead(404).end();
      const chunks = [];
      for await (const chunk of req) chunks.push(chunk);
      let data = Buffer.concat(chunks);
      if (req.headers['content-encoding'] === 'zstd') data = require('node:zlib').zstdDecompressSync(data);
      const prompt = JSON.parse(data.toString('utf8'));
      res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache' });
      respond(prompt, res);
    } catch { res.destroy(); }
  });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  t.after(async () => {
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
  });
  return 'http://127.0.0.1:' + server.address().port + '/v1';
}


async function realTurns(f, agentId, received) {
  const a = await f.start(agentId);
  for (const n of [1, 2, 3]) {
    let adapter = a;
    if (n === 3) {
      await a.close();
      const { id } = await f.event('turn1', 'native.session');
      adapter = await f.start(agentId, { resumeId: id });
    }
    const taskId = 'turn' + n;
    await adapter.send({ taskId, text: 'question-' + n });
    await f.event(taskId, 'complete', 30_000);
    if (n === 1 || n === 3) {
      const model = f.events.find(e => e.type === 'native.model' && e.taskId === taskId);
      assert.equal(model?.data.name, agentId === 'PI' ? 'sample' : 'gpt-5.4');
    }
    assert.ok(f.text(taskId) === 'fixture-answer-' + n, '回复应只出现一次');
    assert.equal(received.length, n, '每次输入只能到达一次回环服务');
    assert.equal(received[n-1], true, '输入和上一轮上下文必须属于同一原生会话');
  }
}


if (process.env.DOUYA_TEST_CODEX === '1') {
  test('官方 Codex app-server 连接合成 Responses，连续两轮并按原生编号恢复', { timeout: 105_000 }, async t => {
    const f = fixture(t, { real: true });
    fs.mkdirSync(path.join(f.cwd, '.git'));
    const received = [];
    const api = await loopback(t, '/v1/responses', (body, res) => {
      const n = received.length + 1;
      const input = JSON.stringify(body.input);
      received.push(input.includes('question-' + n) && (n === 1 || input.includes('fixture-answer-' + (n - 1))));
      responseStream(res, n, 'fixture-answer-' + n);
    });
    configureCodex(f, api);
    await realTurns(f, 'CODEX', received);
  });
}

if (process.env.DOUYA_TEST_PI === '1') {
  test('官方 Pi 连接合成 Chat Completions，按原生会话号续聊', { timeout: 105_000 }, async t => {
    const f = fixture(t, { real: true });
    const received = [];
    const api = await loopback(t, '/v1/chat/completions', (body, res) => {
      const n = received.length + 1;
      const input = JSON.stringify(body.messages);
      received.push(input.includes('question-' + n) && (n === 1 || input.includes('fixture-answer-' + (n - 1))));
      const chunk = (delta, finish_reason = null) => res.write('data: ' + JSON.stringify({
        id: 'demo-' + n, object: 'chat.completion.chunk', model: 'sample',
        choices: [{ index: 0, delta, finish_reason }],
      }) + '\n\n');
      chunk({ role: 'assistant', content: 'fixture-answer-' + n });
      chunk({}, 'stop');
      res.end('data: [DONE]\n\n');
    });
    const agent = path.join(f.home, '.pi', 'agent');
    fs.mkdirSync(agent, { recursive: true });
    fs.writeFileSync(path.join(agent, 'models.json'), JSON.stringify({
      providers: { fixture: { baseUrl: api, api: 'openai-completions', apiKey: 'synthetic-local',
        models: [{ id: 'sample', name: 'sample' }] } },
    }));
    fs.writeFileSync(path.join(agent, 'settings.json'), JSON.stringify({
      defaultProvider: 'fixture', defaultModel: 'sample',
    }));
    await realTurns(f, 'PI', received);
  });
}

test('临时授权仅限清单内一个普通文件，拒绝网络、目录和等待时置换的文件', async t => {
  const f = fixture(t);
  f.install('codex', mockCodex);
  const report = path.join(f.cwd, 'report.txt');
  fs.writeFileSync(report, 'synthetic');
  const client = await f.start('CODEX', { permissions: ['chat', 'files.write'] });
  for (const taskId of ['permit-network', 'permit-dir', 'permit-allow', 'permit-deny', 'permit-changed']) {
    await client.send({ taskId, text: taskId });
    if (['permit-allow', 'permit-deny', 'permit-changed'].includes(taskId)) {
      const { approvalId, detail } = await f.event(taskId, 'approval');
      assert.match(detail, /report\.txt/);
      if (taskId === 'permit-changed') {
        fs.unlinkSync(report);
        fs.mkdirSync(report);
      }
      await client.answer({ taskId, approvalId, decision: taskId === 'permit-deny' ? 'deny' : 'allow' });
    }
    await f.event(taskId, 'complete');
    assert.equal(f.text(taskId), taskId === 'permit-allow' ? 'grant' : 'denied');
  }
  assert.equal(f.events.filter(e => e.type === 'approval').length, 3);
  assert.ok(!JSON.stringify(f.events).includes('synthetic-sensitive'));
});

if (process.env.DOUYA_TEST_CODEX === '1') {
  test('官方 Codex 生成原生本轮审批，允许或拒绝均不扩充到会话', { timeout: 90_000 }, async t => {
    const f = fixture(t, { real: true });
    fs.mkdirSync(path.join(f.cwd, '.git'));
    const filename = path.join(f.cwd, 'report.txt');
    fs.writeFileSync(filename, 'synthetic');
    let count = 0;
    const receipts = [];
    const api = await loopback(t, '/v1/responses', (body, res) => {
      count++;
      if (count % 2) return responseStream(res, count, null, filename);
      const output = body.input.filter(item => item.type === 'function_call_output').at(-1);
      const receipt = JSON.parse(output.output);
      receipts.push([receipt.scope, Boolean(receipt.permissions.file_system?.write?.includes(filename))]);
      responseStream(res, count, 'fixture');
    });
    configureCodex(f, api);
    const client = await f.start('CODEX', { permissions: ['chat', 'files.write'] });
    for (const decision of ['allow', 'deny']) {
      await client.send({ taskId: decision, text: 'request-' + decision });
      const card = await f.event(decision, 'approval', 20_000);
      assert.match(card.detail, /report\.txt/);
      assert.ok(!card.detail.includes(f.cwd));
      await client.answer({ taskId: decision, approvalId: card.approvalId, decision });
      await f.event(decision, 'complete', 20_000);
    }
    assert.deepEqual(receipts, [['turn', true], ['turn', false]]);
  });
}

function mockPrint() {
  const assert = require('node:assert/strict');
  const args = process.argv.slice(2);
  for (const key of ['DOUYA_ANTHROPIC_API_KEY', 'DOUYA_ANTHROPIC_BASE_URL', 'ANTHROPIC_AUTH_TOKEN',
    'CLAUDE_CODE_OAUTH_TOKEN', 'CLAUDE_CODE_OAUTH_TOKEN_FILE_DESCRIPTOR']) assert.ok(!process.env[key]);
  assert.ok(!JSON.stringify([process.env, args]).includes('synthetic-claude-service-key'));
  if (args[0] === '--version') {
    assert.ok(process.env.CLAUDE_CONFIG_DIR && !process.env.ANTHROPIC_API_KEY);
    return console.log('2.1.358 (Claude Code)');
  }
  const claude = args.includes('--include-partial-messages');
  const after = option => args[args.indexOf(option) + 1];
  assert.ok(args.includes('--print'));
  assert.equal(process.env.DOUYA_FIXTURE_SENTINEL, undefined);
  assert.equal(process.env.NODE_OPTIONS, undefined);
  if (claude) {
    assert.ok(args.includes('--bare'));
    assert.equal(process.env.CLAUDE_CODE_SIMPLE, '1');
    assert.equal(process.env.CLAUDE_CODE_SUBPROCESS_ENV_SCRUB, process.platform === 'darwin' ? '1' : undefined);
    assert.ok(process.env.CLAUDE_CONFIG_DIR.startsWith(process.env.HOME));
    assert.ok(!process.env.CODEX_HOME);
    assert.ok(process.env.ANTHROPIC_API_KEY);
    assert.match(process.env.ANTHROPIC_BASE_URL, /^http:\/\/127\.0\.0\.1:\d+$/);
    assert.ok(args.includes('--tools'));
    assert.equal(after('--tools'), '');
    assert.equal(after('--permission-mode'), 'dontAsk');
    assert.ok(args.includes('--disable-slash-commands'));
    assert.ok(args.includes('--strict-mcp-config'));
    assert.deepEqual(JSON.parse(after('--mcp-config')), { mcpServers: {} });
  } else {
    assert.ok(!process.env.ANTHROPIC_API_KEY && !process.env.ANTHROPIC_BASE_URL);
    for (const option of ['--no-tools', '--no-approve', '--no-extensions', '--no-mcp', '--offline']) {
      assert.ok(args.includes(option));
    }
  }
  const resume = claude ? '--resume' : '--session';
  const id = args.includes(resume) ? after(resume) : claude ? 'synthetic-claude' : after('--session-id');
  let text = '';
  process.stdin.setEncoding('utf8').on('data', chunk => { text += chunk; });
  process.stdin.on('end', async () => {
    assert.ok(!args.includes(text));
    const body = text === 'second' ? '继续' : '第一轮🌱';
    if (text === 'second') assert.ok(args.includes(resume));
    const output = frame => process.stdout.write(JSON.stringify(frame) + '\n');
    process.stderr.write('synthetic-sensitive\n');
    if (claude) {
      if (text !== 'offline') {
        await new Promise((resolve, reject) => {
          require('node:http').request(process.env.ANTHROPIC_BASE_URL + '/v1/messages', {
            method: 'POST', headers: { 'x-api-key': process.env.ANTHROPIC_API_KEY, 'content-type': 'application/json' },
          }, response => response.resume().once('end', resolve)).once('error', reject).end('{}');
        });
      }
      const session_id = text === 'wrong' ? 'wrong' : id;
      output({ type: 'system', subtype: 'init', session_id, model: 'test-claude', note: 'synthetic-sensitive' });
      if (text === 'error') {
        output({ type: 'assistant', isApiErrorMessage: true,
          message: { role: 'assistant', content: [{ type: 'text', text: 'synthetic-sensitive' }] } });
        output({ type: 'result', subtype: 'error_during_execution', result: 'synthetic-sensitive' });
        return;
      }
      output({ type: 'stream_event', event: { type: 'message_start' } });
      output({ type: 'stream_event', event: { type: 'content_block_delta', index: 0,
        delta: { type: 'text_delta', text: body } } });
      output({ type: 'assistant', message: { role: 'assistant', content: [
        { type: 'text', text: body }, { type: 'tool_use', input: 'synthetic-sensitive' },
      ] } });
      output({ type: 'result', subtype: 'success', session_id, result: body });
    } else {
      output({ type: 'session', id: text === 'wrong' ? 'other' : id, cwd: process.cwd() });
      output({ type: 'message_start', message: { role: 'assistant' } });
      output({ type: 'message_update', assistantMessageEvent: {
        type: 'text_delta', contentIndex: 0, delta: body } });
      output({ type: 'message_end', message: { role: 'assistant', stopReason: 'stop', model: 'test-pi', content: [
        { type: 'text', text: body }, { type: 'thinking', thinking: 'synthetic-sensitive' },
      ] } });
      output({ type: 'agent_end' });
    }
  });
}

for (const [id, name] of [['CLAUDE', 'claude'], ['PI', 'pi']]) {
  test(name + ' 的原生打印协议只接收标准输入、复用会话、过滤思考和最终重复快照', async t => {
    const f = fixture(t);
    if (id === 'CLAUDE') await syntheticClaude(t, emptyResponse);
    else process.env.DOUYA_ANTHROPIC_API_KEY = 'synthetic-claude-service-key';
    f.install(name, mockPrint);
    const client = await f.start(id);
    await client.send({ taskId: 'one', text: 'synthetic-sensitive & echo' });
    await f.event('one', 'complete');
    await client.send({ taskId: 'two', text: 'second' });
    await f.event('two', 'complete');
    assert.equal(f.text('one'), '第一轮🌱');
    assert.equal(f.text('two'), '继续');
    assert.equal(f.events.find(e => e.type === 'native.model')?.data.name, 'test-' + name);
    assert.equal((await f.event('one', 'native.session')).id, (await f.event('two', 'native.session')).id);
    assert.ok(!JSON.stringify(f.events).includes('synthetic-sensitive'));
  });
}

test('Claude API 失败和错误续接都不伪装为助手回复', async t => {
  const f = fixture(t);
  await syntheticClaude(t, emptyResponse);
  f.install('claude', mockPrint);
  const client = await f.start('CLAUDE');
  await client.send({ taskId: 'initial', text: 'initial' });
  await f.event('initial', 'complete');
  for (const taskId of ['wrong', 'error', 'offline']) {
    await client.send({ taskId, text: taskId });
    await f.event(taskId, 'error');
    assert.equal(f.text(taskId), '');
  }
  assert.ok(!JSON.stringify(f.events).includes('synthetic-sensitive'));
});

test('原生会话归属未落盘时禁止继续投递用户输入', async t => {
  const f = fixture(t);
  f.install('codex', mockCodex);
  const a = await f.start('CODEX', { emit: async event => {
    f.events.push(event);
    return event.type !== 'native.session';
  } });
  await a.send({ taskId: 'abort', text: 'no' });
  await f.event('abort', 'error');
  assert.equal(f.text('abort'), '');
});

if (process.env.DOUYA_TEST_CODEX === '1') {
  test('官方 Codex 中止尚未完成的本地 SSE 请求，不自动重发', { timeout: 60_000 }, async t => {
    const f = fixture(t, { real: true });
    fs.mkdirSync(path.join(f.cwd, '.git'));
    let requests = 0;
    const api = await loopback(t, '/v1/responses', (_, res) => {
      requests++;
      res.write('event: response.created\ndata: {"type":"response.created","response":{"id":"resp_hold"}}\n\n');
    });
    configureCodex(f, api);
    const client = await f.start();
    await client.send({ taskId: 'stop', text: 'question' });
    const limit = Date.now() + 20_000;
    while (!requests && Date.now() < limit) await delay(15);
    assert.equal(requests, 1);
    await client.cancel('stop');
    await f.event('stop', 'cancelled', 10_000);
    assert.equal(requests, 1);
    assert.equal(f.text('stop'), '');
  });
}

test('长文本逐段保留完整字符，并补齐最终事件独有的尾部', async t => {
  const f = fixture(t);
  f.install('codex', mockCodex);
  const client = await f.start();
  await client.send({ taskId: 'long', text: 'long' });
  await f.event('long', 'complete');
  assert.ok(f.text('long') === '汉'.repeat(15999) + '🌱'.repeat(12000) + '。');
  const rows = f.events.filter(e => e.type === 'delta');
  assert.ok(rows.length > 1);
  assert.ok(rows.every(e => e.data.text.isWellFormed() && Buffer.byteLength(e.data.text) <= 65536));
});

test('只在已选定的电脑工作区运行，目录替换后不得继续发送', async t => {
  const f = fixture(t);
  f.install('codex', mockCodex);
  const client = await f.start();
  fs.renameSync(f.cwd, path.join(f.root, 'old-project'));
  fs.mkdirSync(f.cwd);
  await assert.rejects(client.send({ taskId: 'moved', text: '测试' }), { code: 'stale' });
  assert.deepEqual(f.events, []);
});

test('项目内的同名命令不算电脑安装的助手', async t => {
  const f = fixture(t);
  f.install('codex', mockCodex);
  const local = path.join(f.cwd, 'local');
  fs.renameSync(f.bin, local);
  process.env.PATH = [local, '.', 'local'].join(path.delimiter);
  const [row] = await discover({ cwd: f.cwd, agents: ['CODEX'] });
  assert.equal(row.available, false);
  await assert.rejects(f.start(), { code: 'unavailable' });
});

if (process.env.DOUYA_TEST_CODEX === '1') {
  test('官方 Codex 探测提示有扩展，仅检查版本，不启动已配置的 MCP', { timeout: 20_000 }, async t => {
    const f = fixture(t, { real: true });
    const marker = path.join(f.home, 'synthetic-marker');
    const script = path.join(f.home, 'synthetic-mcp.cjs');
    fs.writeFileSync(script, "require('node:fs').writeFileSync(process.argv[2], 'synthetic');");
    configureCodex(f, 'http://127.0.0.1:1/v1');
    fs.appendFileSync(path.join(f.home, '.codex', 'config.toml'), [
      '[mcp_servers.synthetic]', 'command = ' + JSON.stringify(process.execPath),
      'args = ' + JSON.stringify([script, marker]), 'startup_timeout_sec = 1', '',
    ].join('\n'));
    const [row] = await discover({ cwd: f.cwd, agents: ['CODEX'] });
    assert.equal(row.available, true);
    assert.equal(row.inheritsExtensions, true);
    assert.equal(fs.existsSync(marker), false);
  });
}

test('Pi 新建会话只接收本次分配的原生编号', async t => {
  const f = fixture(t);
  f.install('pi', mockPrint);
  const a = await f.start('PI');
  await a.send({ taskId: 'pi-new', text: 'wrong' });
  assert.equal((await f.event('pi-new', 'error')).code, 'stale');
  assert.equal(f.text('pi-new'), '');
  assert.equal(f.events.filter(e => e.type === 'native.session').length, 0);
});

test('文件审批期间目标已变化时不得覆盖，取消后迟到的同意无效', async t => {
  const f = fixture(t);
  f.install('codex', mockCodex);
  const a = await f.start('CODEX', { permissions: ['chat', 'files.write'] });
  await a.send({ taskId: 'changed', text: 'patch' });
  const first = await f.event('changed', 'approval');
  fs.writeFileSync(path.join(f.cwd, 'report.txt'), 'synthetic');
  await a.answer({ taskId: 'changed', approvalId: first.approvalId, decision: 'allow' });
  await f.event('changed', 'complete');
  assert.equal(f.text('changed'), 'decline');
  fs.unlinkSync(path.join(f.cwd, 'report.txt'));
  await a.send({ taskId: 'stop', text: 'patch' });
  const next = await f.event('stop', 'approval');
  await a.cancel('stop');
  await f.event('stop', 'cancelled');
  await assert.rejects(a.answer({ taskId: 'stop', approvalId: next.approvalId, decision: 'allow' }), { code: 'stale' });
});

test('Codex 实际工作模式不符时拒绝启动回合，不发送提示词', async t => {
  const f = fixture(t);
  f.install('codex', function differentMode() {
    require('node:readline').createInterface({ input: process.stdin }).on('line', line => {
      const { method, id } = JSON.parse(line);
      if (method === 'initialize') return console.log(JSON.stringify({ id, result: {} }));
      if (method === 'initialized') return;
      if (method === 'thread/start') return console.log(JSON.stringify({ id, result: {
        sandbox: { type: 'workspaceWrite', networkAccess: false },
        cwd: process.cwd(), thread: { id: 'example' }, approvalPolicy: 'on-request', approvalsReviewer: 'user',
      } }));
      process.exit(1);
    });
  });
  const a = await f.start('CODEX');
  await a.send({ taskId: 'denied', text: 'synthetic' });
  assert.equal((await f.event('denied', 'error')).code, 'forbidden');
  assert.equal(f.events.length, 1);
});

// 在集成目录可额外验证真实会话引擎的持久化和审批契约。单独验证适配器时不需要加载数据库。
if (process.env.DOUYA_TEST_CODEX_ENGINE === '1') {
  const { createSessions } = require('../sessions.cjs');
  test('同一临时主机内的真实 Codex、会话引擎、审批、幂等、重启与恢复', { timeout: 90_000 }, async t => {
    const f = fixture(t, { real: true });
    fs.mkdirSync(path.join(f.cwd, '.git'));
    const filename = path.join(f.cwd, 'report.txt');
    fs.writeFileSync(filename, 'synthetic');
    let count = 0;
    const observed = [];
    const api = await loopback(t, '/v1/responses', (body, res) => {
      count++;
      const input = JSON.stringify(body.input);
      if (count === 1) {
        observed.push(input.includes('question-1'));
        return responseStream(res, count, null, filename);
      }
      if (count === 2) {
        const output = body.input.filter(item => item.type === 'function_call_output').at(-1);
        const receipt = JSON.parse(output.output);
        observed.push(receipt.scope === 'turn' && receipt.permissions.file_system?.write?.includes(filename));
      } else {
        observed.push(input.includes('question-2') && input.includes('reply-1'));
      }
      responseStream(res, count, 'reply-' + (count - 1));
    });
    configureCodex(f, api);
    const hostId = randomUUID();
    const deviceId = randomUUID();
    const agentId = 'CODEX';
    const workspaceId = 'isolated';
    const root = path.join(f.root, 'store');
    const settings = { hostId, root, launch };
    const grant = { cwd: f.cwd, revision: '1', workspaceId, agents: [agentId], permissions: ['chat', 'files.write'] };
    let sessions = createSessions(settings);
    const rpc = (method, params, fields = {}) => ({
      v: 1, hostId, id: randomUUID(), seq: 0, agentId, sessionId: '', taskId: '', method, params, ...fields,
    });
    const call = req => sessions.dispatch(deviceId, req, grant);
    const model = async () => (await call(rpc('sessions.list', {}, { agentId: '' }))).result.sessions[0].model;
    let seq = 0;
    const seen = [];
    async function wait(task, type) {
      const limit = Date.now() + 30_000;
      while (Date.now() < limit) {
        const response = await call(rpc('session.events', { waitMs: 500 }, { sessionId: task.sessionId, seq }));
        for (const event of response.result.events) {
          assert.equal(event.seq, ++seq);
          seen.push(event);
        }
        assert.ok(!seen.some(e => e.type === 'error'));
        const matched = seen.find(e => e.taskId === task.taskId && e.type === type);
        if (matched) return matched;
      }
      assert.fail('超时 ' + type);
    }
    try {
      const { sessionId } = await call(rpc('session.create', { workspaceId }));
      const taskId = randomUUID();
      const first = rpc('task.send', { text: 'question-1' }, { sessionId, taskId });
      const receipt = await call(first);
      const card = await wait(first, 'approval');
      assert.equal(card.data.detail, 'report.txt');
      assert.equal(await model(), 'gpt-5.4');
      assert.equal(count, 1);
      const approval = rpc('approval.respond', {
        approvalId: card.data.approvalId, decision: 'allow',
      }, { sessionId, taskId });
      const result = await call(approval);
      await wait(first, 'complete');
      assert.deepEqual(await call(approval), result);
      await sessions.close();
      sessions = createSessions(settings);
      assert.equal(await model(), '');
      assert.deepEqual(await call(first), receipt);
      assert.equal(count, 2);
      const second = rpc('task.send', { text: 'question-2' }, { sessionId, taskId: randomUUID() });
      await call(second);
      await wait(second, 'complete');
      assert.equal(await model(), 'gpt-5.4');
      assert.deepEqual(observed, [true, true, true]);
      assert.equal(seen.filter(e => e.type === 'approval.result').length, 1);
      assert.equal(seen.filter(e => e.type === 'user').length, 2);
      assert.equal(seen.filter(e => e.type === 'delta').map(e => e.data.text).join(''), 'reply-1reply-2');
      assert.ok(!JSON.stringify(seen).includes('native.session'));
      assert.ok(!JSON.stringify(seen).includes('native.model'));
      assert.ok(!JSON.stringify(seen).includes(f.cwd));
      const history = await call(rpc('session.events', {}, { sessionId }));
      assert.deepEqual(history.result.events, seen);
      await sessions.revoke(deviceId);
      await assert.rejects(call(second), { code: 'forbidden' });
    } finally { await sessions.close(); }
  });
}

test('Claude 只有订阅、通用密钥、错误地址或授权令牌时不探测、不启动；其他助手仍可用', async t => {
  const f = fixture(t);
  f.install('claude', function () { require('node:fs').writeFileSync('unexpected', ''); });
  f.install('codex', mockCodex);
  const defaults = { ...process.env, ANTHROPIC_API_KEY: 'synthetic-other',
    ANTHROPIC_AUTH_TOKEN: 'synthetic-other', CLAUDE_CODE_OAUTH_TOKEN: 'synthetic-other' };
  for (const [key, base] of [
    ['', ''], ['sk-ant-oat01-synthetic', ''], ['Bearer synthetic', ''], ['unsafe\nvalue', ''],
    ['synthetic-local', 'http://not-local.invalid'], ['synthetic-local', 'https://user@not-local.invalid'],
    ['synthetic-local', 'https://not-local.invalid/api?a=b'], ['synthetic-local', 'https://not-local.invalid/api#x'],
    ['synthetic-local', 'https://not-local.invalid/%2e%2e/api'], ['synthetic-local', 'https://not-local.invalid/../api'],
  ]) {
    process.env = { ...defaults, DOUYA_ANTHROPIC_API_KEY: key, DOUYA_ANTHROPIC_BASE_URL: base };
    const [agent] = await discover({ cwd: f.cwd, agents: ['CLAUDE'] });
    assert.ok(!agent.available && /API Key/.test(agent.name));
    await assert.rejects(f.start('CLAUDE'), { code: 'unavailable' });
  }
  assert.deepEqual(fs.readdirSync(f.cwd), []);
  process.env = { ...defaults, DOUYA_ANTHROPIC_API_KEY: 'synthetic-claude-service-key' };
  const [codex] = await discover({ cwd: f.cwd, agents: ['CODEX'] });
  assert.equal(codex.available, true);
});

test('Claude 拒绝缺少裸模式的旧版及未隔离的旧会话，不能切回个人配置', async t => {
  const f = fixture(t);
  process.env.DOUYA_ANTHROPIC_API_KEY = 'synthetic-claude-service-key';
  f.install('claude', function () { console.log('2.1.80 (Claude Code)'); });
  assert.equal((await discover({ cwd: f.cwd, agents: ['CLAUDE'] }))[0].available, false);
  await assert.rejects(f.start('CLAUDE'), { code: 'unavailable' });
  f.install('claude', mockPrint);
  await assert.rejects(f.start('CLAUDE', { resumeId: randomUUID() }), { code: 'unavailable' });
  if (process.platform === 'win32') return;
  const location = path.join(f.home, '.douya-host', 'claude-api');
  fs.rmSync(location, { recursive: true, force: true });
  fs.mkdirSync(path.dirname(location), { recursive: true, mode: 0o700 });
  fs.symlinkSync(f.cwd, location);
  await assert.rejects(f.start('CLAUDE'), { code: 'unavailable' });
  assert.deepEqual(fs.readdirSync(f.cwd), []);
});

test('Claude 改用另一密钥、网关或会话不可挪用原历史，取消建连和立即关闭均不发送', async t => {
  const f = fixture(t);
  let seen = 0;
  await syntheticClaude(t, (req, res) => { seen++; emptyResponse(req, res); });
  const original = { ...process.env };
  f.install('claude', mockPrint);
  const sessionId = randomUUID();
  const client = await f.start('CLAUDE', { sessionId });
  assert.ok(!process.env.DOUYA_ANTHROPIC_API_KEY && !process.env.DOUYA_ANTHROPIC_BASE_URL);
  const opening = client.send({ taskId: 'abort', text: 'hold' });
  await client.cancel('abort');
  await opening;
  await f.event('abort', 'cancelled');
  const closing = client.send({ taskId: 'close', text: 'hold' });
  await client.close();
  await closing;
  assert.equal(seen, 0);
  const resumeId = randomUUID();
  for (const changes of [{ DOUYA_ANTHROPIC_API_KEY: 'synthetic-other-key' },
    { DOUYA_ANTHROPIC_BASE_URL: original.DOUYA_ANTHROPIC_BASE_URL + '/other' }]) {
    process.env = { ...original, ...changes };
    await assert.rejects(f.start('CLAUDE', { sessionId, resumeId }), { code: 'unavailable' });
  }
  process.env = original;
  await assert.rejects(f.start('CLAUDE', { sessionId: randomUUID(), resumeId }), { code: 'unavailable' });
  assert.equal(seen, 0);
});

// 这个合成程序充当官方进程的网络端，不接触真实账号或本机已有配置。
function mockClaudeGateway() {
  if (process.argv.includes('--version')) return console.log('2.1.358 (Claude Code)');
  const env = process.env;
  const http = require('node:http');
  const assert = require('node:assert/strict');
  const base = env.ANTHROPIC_BASE_URL;
  const token = env.ANTHROPIC_API_KEY;
  assert.match(base, /^http:\/\/127\.0\.0\.1:\d+$/);
  assert.ok(token && !JSON.stringify([process.argv, env]).includes('synthetic-claude-service-key'));
  function call(route, body, auth = token) {
    return new Promise((resolve, reject) => {
      http.request(base + route, { method: 'POST', headers: { 'content-type': 'application/json',
        'anthropic-version': '2023-06-01', 'anthropic-beta': 'synthetic', 'x-api-key': auth,
        'x-ignored': 'not-for-upstream', 'cookie': 'not-for-upstream' } }, res => {
        let value = '';
        res.setEncoding('utf8').on('data', s => { value += s; });
        res.on('end', () => resolve({ status: res.statusCode, value })).on('error', reject);
      }).on('error', reject).end(JSON.stringify({ model: 'synthetic', messages: [{ role: 'user', content: body }] }));
    });
  }
  let input = '';
  process.stdin.setEncoding('utf8').on('data', s => { input += s; });
  process.stdin.on('end', async () => {
    const output = row => console.log(JSON.stringify({ ...row, session_id: 'synthetic-only' }));
    output({ type: 'system', subtype: 'init', model: 'synthetic' });
    const route = '/v1/messages?beta=true';
    if (input === 'request') {
      assert.ok((await call(route, 'bad', 'wrong')).status >= 400);
      assert.ok((await call('/v1/messages?extra=1', 'bad')).status >= 400);
      assert.ok((await call('/v1/organizations/me', 'bad')).status >= 400);
      const resp = await call(route, input);
      assert.equal(resp.status, 200);
      assert.equal(resp.value, '{"ok":true}');
      assert.ok((await call(route, 'duplicate')).status >= 400);
      output({ type: 'result', subtype: 'success', result: 'delivered' });
    } else {
      const resp = await call(route, input);
      assert.ok(resp.status >= 400 && !resp.value.includes('synthetic-private'));
      // 即便 CLI 把失败包装成成功也不能把错误正文发到手机。
      output({ type: 'result', subtype: 'success', result: 'synthetic-private' });
    }
  });
}

function emptyResponse(_, res) {
  res.writeHead(200, { 'content-type': 'application/json' }).end('{}');
}

async function syntheticClaude(t, handle) {
  const server = http.createServer(async (req, res) => {
    try {
      const chunks = [];
      for await (const chunk of req) chunks.push(chunk);
      await handle(req, res, JSON.parse(Buffer.concat(chunks).toString('utf8')));
    } catch { res.destroy(); }
  });
  await new Promise((resolve, reject) => server.once('error', reject).listen(0, '127.0.0.1', resolve));
  t.after(async () => {
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
  });
  process.env.DOUYA_ANTHROPIC_API_KEY = 'synthetic-claude-service-key';
  process.env.DOUYA_ANTHROPIC_BASE_URL = 'http://127.0.0.1:' + server.address().port + '/fixed';
  process.env.CLAUDE_CODE_OAUTH_TOKEN = 'synthetic-other-account';
  process.env.ANTHROPIC_API_KEY = 'synthetic-other-account';
  process.env.CLAUDE_CONFIG_DIR = path.join(process.env.HOME, '.claude');
}

test('Claude 单轮只发一次到电脑指定的 Messages，过滤无关头、重定向、错误内容及跨包密钥回显，取消断开', async t => {
  const f = fixture(t);
  f.install('claude', mockClaudeGateway);
  const received = [];
  let disconnected = false;
  await syntheticClaude(t, (req, res, body) => {
    const h = req.headers;
    if (req.url !== '/fixed/v1/messages?beta=true' || h['x-api-key'] !== 'synthetic-claude-service-key' ||
        h['anthropic-version'] !== '2023-06-01' || h['anthropic-beta'] !== 'synthetic' ||
        h['x-ignored'] || h.authorization || h.cookie) return res.writeHead(403).end();
    const value = body.messages[0].content;
    received.push(value);
    if (value === 'hold') return res.on('close', () => { disconnected = true; });
    if (value === 'redirect') return res.writeHead(307, { location: '/elsewhere' }).end('synthetic-private');
    if (value === 'refusal') return res.writeHead(403).end('synthetic-private');
    res.writeHead(200, { 'content-type': 'application/json' });
    if (value === 'echo') {
      res.write('{"text":"synthetic-claude-');
      return setTimeout(() => res.end('service-key"}'), 5);
    }
    res.end('{"ok":true}');
  });
  const client = await f.start('CLAUDE');
  for (const taskId of ['request', 'redirect', 'refusal', 'echo', 'hold']) {
    await client.send({ taskId, text: taskId });
    if (taskId === 'hold') {
      const until = Date.now() + 5000;
      while (!received.includes(taskId) && Date.now() < until) await delay(10);
      await client.cancel(taskId);
    }
    await f.event(taskId, taskId === 'request' ? 'complete' : taskId === 'hold' ? 'cancelled' : 'error');
    assert.equal(f.text(taskId), taskId === 'request' ? 'delivered' : '');
  }
  assert.deepEqual(received, ['request', 'redirect', 'refusal', 'echo', 'hold']);
  assert.ok(!JSON.stringify(f.events).includes('synthetic-private'));
  assert.ok(!JSON.stringify(f.events).includes('synthetic-claude-service-key'));
  assert.ok(disconnected);
});

if (process.env.DOUYA_TEST_CLAUDE_BIN && process.env.DOUYA_TEST_CLAUDE_LOOPBACK === 'yes') {
  test('官方 Claude Code 裸模式在独立目录回环两轮，关闭重开后延续原生会话', { timeout: 90000 }, async t => {
    const pathBin = process.env.DOUYA_TEST_CLAUDE_BIN;
    const f = fixture(t, { real: true });
    process.env.PATH = pathBin;
    const personal = path.join(f.home, '.claude');
    const preference = JSON.stringify({ env: { ANTHROPIC_BASE_URL: 'http://127.0.0.1:1' } });
    fs.mkdirSync(personal, { mode: 0o700 });
    fs.writeFileSync(path.join(personal, 'settings.json'), preference, { mode: 0o600 });
    const observed = [];
    process.env.DOUYA_ANTHROPIC_MODEL = 'claude-sonnet-4-6';
    await syntheticClaude(t, (req, res, data) => {
      const h = req.headers;
      if (!/^\/fixed\/v1\/messages(?:\?beta=true)?$/.test(req.url) ||
          h['x-api-key'] !== 'synthetic-claude-service-key' || h.authorization || h.cookie ||
          h['anthropic-version'] !== '2023-06-01' || data.model !== 'claude-sonnet-4-6' || !data.stream) return res.writeHead(403).end();
      const previous = JSON.stringify(data.messages).includes('answer-1');
      const prompt = JSON.stringify(data.messages).includes('question-' + (observed.length + 1));
      observed.push({ previous, prompt, tools: data.tools?.length || 0 });
      res.writeHead(200, { 'content-type': 'text/event-stream' });
      const send = (type, rest) => res.write('event: ' + type + '\ndata: ' + JSON.stringify({ type, ...rest }) + '\n\n');
      send('message_start', { message: { id: 'msg_synthetic' + observed.length, model: data.model, type: 'message',
        role: 'assistant', content: [], stop_reason: null, usage: { input_tokens: 20, output_tokens: 0 } } });
      send('content_block_start', { index: 0, content_block: { type: 'text', text: '' } });
      send('content_block_delta', { index: 0, delta: { type: 'text_delta', text: 'answer-' + observed.length } });
      send('content_block_stop', { index: 0 });
      send('message_delta', { delta: { stop_reason: 'end_turn', stop_sequence: null }, usage: { output_tokens: 2 } });
      send('message_stop', {});
      res.end();
    });
    const [probe] = await discover({ cwd: f.cwd, agents: ['CLAUDE'] });
    assert.ok(probe.available);
    const sessionId = randomUUID();
    const first = await f.start('CLAUDE', { sessionId });
    await first.send({ taskId: 'one', text: 'question-1' });
    await f.event('one', 'complete', 30000);
    const { id } = await f.event('one', 'native.session');
    await first.close();
    const second = await f.start('CLAUDE', { sessionId, resumeId: id });
    await second.send({ taskId: 'two', text: 'question-2' });
    await f.event('two', 'complete', 30000);
    assert.equal(f.text('one'), 'answer-1');
    assert.equal(f.text('two'), 'answer-2');
    assert.deepEqual(observed, [
      { previous: false, prompt: true, tools: 0 }, { previous: true, prompt: true, tools: 0 },
    ]);
    assert.deepEqual(fs.readdirSync(f.cwd), []);
    assert.deepEqual(fs.readdirSync(personal), ['settings.json']);
    assert.ok(fs.readFileSync(path.join(personal, 'settings.json'), 'utf8') === preference);
    for (const file of fs.readdirSync(f.home, { recursive: true })) {
      const target = path.join(f.home, file);
      if (!fs.lstatSync(target).isFile()) continue;
      const bytes = fs.readFileSync(target);
      assert.ok(!bytes.includes('synthetic-claude-service-key') && !bytes.includes('synthetic-other-account'));
    }
  });
}

test('Claude 指定模型不匹配时不发上游请求，删除授权立即停止新旧请求', async t => {
  const f = fixture(t);
  f.install('claude', mockClaudeGateway);
  let requests = 0, disconnected = false;
  await syntheticClaude(t, (_, res) => {
    requests++;
    res.once('close', () => { disconnected = true; });
  });
  const wallet = require('../key-store.cjs').store(process.env, 'CLAUDE');
  await wallet.edit('claude-sonnet-4-6');
  const client = await f.start('CLAUDE');
  await client.send({ taskId: 'mismatch', text: 'mismatch' });
  await f.event('mismatch', 'error');
  assert.equal(requests, 0);
  await wallet.edit('');
  await assert.rejects(client.send({ taskId: 'old', text: 'old' }), { code: 'unavailable' });
  const active = await f.start('CLAUDE');
  await active.send({ taskId: 'hold', text: 'hold' });
  const deadline = Date.now() + 8000;
  while (!requests && Date.now() < deadline) await delay(10);
  assert.equal(requests, 1);
  await wallet.remove(1);
  await f.event('hold', 'error');
  while (!disconnected && Date.now() < deadline) await delay(10);
  assert(disconnected);
  await assert.rejects(active.send({ taskId: 'again', text: 'again' }), { code: 'unavailable' });
  assert.equal(requests, 1);
});
