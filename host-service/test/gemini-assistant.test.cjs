// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const os = require('node:os');
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const https = require('node:https');
const { randomUUID } = require('node:crypto');
const { setTimeout: delay } = require('node:timers/promises');
const { hash } = require('../protocol.cjs');
const { startHost } = require('../service.cjs');
const { geminiConfigured } = require('../adapters.cjs');
const { store } = require('../key-store.cjs');

const windows = process.platform === 'win32';
const optIn = process.env.DOUYA_HOST_TEST_NATIVE_LOOPBACK === 'yes' && process.env.DOUYA_HOST_TEST_GEMINI_BIN;
const dedicated = 'dedicated-fixture-' + randomUUID();
const model = 'gemini-2.5-flash';
const synthetic = { DOUYA_GEMINI_API_KEY: dedicated, DOUYA_GEMINI_MODEL: model };
const marker = 'never-forward-this-project-or-account';

test('Gemini 只认专用 Key 和指定模型，拒绝订阅、系统登录和不符合要求的端点', t => {
  const before = process.env;
  t.after(() => { process.env = before; });
  for (const override of [
    { DOUYA_GEMINI_MODEL: '' }, { DOUYA_GEMINI_MODEL: 'auto' },
    { DOUYA_GEMINI_API_KEY: '' }, { DOUYA_GEMINI_API_KEY: 'ya29.fixture' },
    { DOUYA_GEMINI_API_KEY: 'Bearer fixture' }, { DOUYA_GEMINI_API_KEY: 'sk-ant-oat-fixture' },
    ...['http://example.invalid', 'https://u@example.invalid', 'https://example.invalid/?key=x',
      'https://example.invalid/v1beta/models/gemini', 'https://example.invalid/a/../b',
    ].map(DOUYA_GEMINI_BASE_URL => ({ DOUYA_GEMINI_BASE_URL })),
  ]) {
    process.env = { ...synthetic, ...override, GEMINI_API_KEY: marker, GOOGLE_API_KEY: marker };
    assert.equal(geminiConfigured(), false);
    assert.equal(process.env.DOUYA_GEMINI_API_KEY, undefined);
    assert.equal(process.env.DOUYA_GEMINI_BASE_URL, undefined);
    assert.equal(process.env.GEMINI_API_KEY, marker);
  }
  process.env = { ...synthetic };
  assert.equal(geminiConfigured(), true);
  assert.equal(geminiConfigured(), true);
  assert.equal(process.env.DOUYA_GEMINI_API_KEY, undefined);
});

// 日常离线测试用严格帧样本核对启动边界。显式选择真 CLI 的测试不会写入或修改安装包。
async function fixtureProgram() {
  const fs = require('node:fs'), path = require('node:path'), assert = require('node:assert/strict');
  const env = process.env;
  const args = process.argv.slice(2);
  const arg = name => args[args.indexOf(name) + 1];
  const cfg = path.join(env.HOME, '.gemini');
  assert.equal(env.GEMINI_FORCE_FILE_STORAGE, 'true');
  assert.equal(env.GEMINI_CLI_HOME, env.HOME);
  assert.equal(env.GOOGLE_GENAI_USE_GCA, 'false');
  assert.equal(env.GEMINI_CLI_USE_COMPUTE_ADC, 'false');
  assert.equal(env.DOUYA_GEMINI_API_KEY || env.GOOGLE_API_KEY || env.GOOGLE_APPLICATION_CREDENTIALS, undefined);
  assert.equal(fs.readFileSync('.gemini/.env', 'utf8'), '');
  assert(!fs.existsSync('GEMINI.md'));
  assert(!JSON.stringify(env).includes('never-forward-this-project-or-account'));
  assert.equal(JSON.parse(fs.readFileSync(path.join(cfg, 'settings.json'))).security.auth.enforcedType, 'gemini-api-key');
  if (args[0] === '--version') return console.log('0.74.1');
  assert.match(fs.readFileSync(arg('--policy'), 'utf8'), /toolName = "\*"\ndecision = "deny"/);
  const model = arg('--model');
  const session_id = args.includes('--resume') ? arg('--resume') : arg('--session-id');
  const chats = path.join(cfg, 'tmp', 'workspace', 'chats');
  const file = path.join(chats, 'session-2026-12-29T00-00-' + session_id.slice(0, 8) + '.jsonl');
  const row = (type, text) => ({ type, content: [{ text }] });
  const history = args.includes('--resume') ? fs.readFileSync(file, 'utf8').trim().split('\n').map(JSON.parse) :
    [{ sessionId: session_id, startTime: '2026-12-29T00:00:00Z' }, row('user', '<session_context>fixture')];
  let input = '';
  process.stdin.setEncoding('utf8');
  for await (const bytes of process.stdin) input += bytes;
  const emit = frame => console.log(JSON.stringify(frame));
  emit({ type: 'init', model, session_id });
  emit({ type: 'message', role: 'user', content: input });
  history.push(row('user', input));
  const contents = history.slice(2).map(h => h.type === 'user' ? { role: 'user', parts: h.content } :
    { role: 'model', parts: [{ text: h.content }] });
  contents[0].parts = [...history[1].content, ...contents[0].parts];
  const endpoint = env.GOOGLE_GEMINI_BASE_URL + '/v1beta/models/' + model + ':streamGenerateContent?alt=sse';
  const init = { method: 'POST', headers: { 'x-goog-api-key': env.GEMINI_API_KEY },
    body: JSON.stringify({ contents, tools: [{ functionDeclarations: [{ name: 'write_file' }] }] }) };
  const response = await fetch(endpoint, init);
  assert.equal(response.status, 200);
  const events = (await response.text()).trim().split('\n\n');
  const content = events.map(e => JSON.parse(e.slice(6)).candidates[0].content.parts[0].text).join('');
  assert.equal((await fetch(endpoint, init)).status, 403);
  emit({ type: 'message', role: 'assistant', content, delta: true });
  history.push({ type: 'gemini', content: content.trim(), model });
  fs.writeFileSync(file, history.map(h => JSON.stringify(h)).join('\n') + '\n');
  emit({ type: 'result', status: 'success' });
}

async function fixture(t, real) {
  const before = process.env;
  const tmp = fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(), 'douya-gemini-')));
  const root = path.join(tmp, 'service');
  const dir = path.join(tmp, 'project');
  const home = path.join(tmp, 'home');
  const bin = real ? path.dirname(optIn) : path.join(tmp, 'bin');
  const lab = { calls: [], stopped: false, token: dedicated };
  const settings = path.join(home, '.gemini', 'settings.json');
  for (const base of [dir, home, tmp]) {
    fs.mkdirSync(path.join(base, '.gemini'), { mode: 0o700, recursive: true });
    fs.writeFileSync(path.join(base, '.gemini', '.env'), 'GEMINI_API_KEY=' + marker);
  }
  fs.writeFileSync(settings, JSON.stringify({ marker }));
  fs.writeFileSync(path.join(dir, 'GEMINI.md'), marker);
  fs.writeFileSync(path.join(dir, '.env'), 'GEMINI_API_KEY=' + marker);
  if (real) assert(path.isAbsolute(optIn) && path.basename(optIn) === (windows ? 'gemini.cmd' : 'gemini'));
  else {
    const pkg = path.join(bin, 'node_modules', '@google', 'gemini-cli');
    const entry = path.join(pkg, 'bundle', 'gemini.js');
    fs.mkdirSync(path.dirname(entry), { recursive: true });
    fs.writeFileSync(path.join(pkg, 'package.json'),
      JSON.stringify({ name: '@google/gemini-cli', version: '0.74.1', bin: { gemini: 'bundle/gemini.js' } }));
    fs.writeFileSync(entry, '(' + fixtureProgram + ')();', { mode: 0o700 });
    if (windows) fs.writeFileSync(path.join(bin, 'gemini.cmd'), 'exit /b 23');
    else fs.symlinkSync(entry, path.join(bin, 'gemini'));
  }

  const server = http.createServer(async (req, res) => {
    const bytes = [];
    for await (const b of req) bytes.push(b);
    const body = Buffer.concat(bytes).toString();
    assert(!body.includes(marker) && !body.includes('<session_context>') && !body.includes('tools'));
    assert.equal(req.headers['x-goog-api-key'], lab.token);
    assert.equal(req.url, '/prefix/v1beta/models/' + model + ':streamGenerateContent?alt=sse');
    const contents = JSON.parse(body).contents.map(m => m.parts[0].text);
    lab.calls.push(contents);
    const text = contents.at(-1);
    if (text === '取消') {
      res.once('close', () => { lab.stopped = true; });
      return;
    }
    if (text === '跳转') return res.writeHead(307, { location: '/never' }).end();
    res.writeHead(200, { 'Content-Type': 'text/event-stream' });
    const chunk = (part, final = false) => 'data: ' + JSON.stringify({ candidates: [{
      content: { role: 'model', parts: [part] }, index: 0, ...(final ? { finishReason: 'STOP' } : {}),
    }] }) + '\r\n\r\n';
    if (text === '工具') return res.end(chunk({ functionCall: { name: 'write_file', args: {} } }, true));
    if (text === '截断') return res.end(chunk({ text: '部分' }));
    if (text === '回显') return res.end(chunk({ text: lab.token.slice(0, 7) }) + chunk({ text: lab.token.slice(7) }, true));
    res.write(chunk({ text: '\n收到' }));
    res.end(chunk({ text: String(lab.calls.length) + '\n  ' }, true));
  });
  t.after(async () => {
    try {
      await lab.host?.close();
      server.close();
      server.closeAllConnections();
      assert.equal(fs.readFileSync(settings, 'utf8'), JSON.stringify({ marker }));
      assert(!fs.existsSync(path.join(home, '.gemini', 'tmp')));
    } finally {
      process.env = before;
      fs.rmSync(tmp, { recursive: true, force: true, maxRetries: 3 });
    }
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));

  lab.start = async (key = dedicated) => {
    await lab.host?.close();
    lab.token = key;
    process.env = {
      PATH: [bin, ...(windows ? [] : ['/usr/bin', '/bin'])].join(path.delimiter),
      ...(windows ? { SystemRoot: before.SystemRoot, WINDIR: before.WINDIR } : {}),
      HOME: home, USERPROFILE: home, APPDATA: home, LOCALAPPDATA: home, TMPDIR: tmp, TEMP: tmp, TMP: tmp,
      GEMINI_CLI_HOME: home, GEMINI_API_KEY: marker, GOOGLE_API_KEY: marker, GOOGLE_APPLICATION_CREDENTIALS: marker,
      DOUYA_GEMINI_API_KEY: key, DOUYA_GEMINI_MODEL: model,
      DOUYA_GEMINI_BASE_URL: 'http://127.0.0.1:' + server.address().port + '/prefix/v1beta',
    };
    lab.host = await startHost({ root, dir, port: 0, agents: ['GEMINI'], permissions: ['chat', 'files.read'] });
    lab.ca = fs.readFileSync(path.join(root, 'identity', 'certificate'));
    assert.equal(process.env.DOUYA_GEMINI_API_KEY, undefined);
  };
  lab.send = (method, params, fields = {}, auth = lab.auth) => {
    const { hostId, port, fingerprint } = lab.host;
    const body = Buffer.from(JSON.stringify({ v: 1, hostId, id: randomUUID(), method, params,
      agentId: '', sessionId: '', taskId: '', seq: 0, ...fields }));
    return new Promise((resolve, reject) => {
      const req = https.request({ hostname: '127.0.0.1', port, ca: lab.ca, path: '/v1', method: 'POST', agent: false,
        checkServerIdentity: (_, cert) => hash(cert.raw) === fingerprint ? undefined : Error('wrong identity'),
        headers: { 'Content-Type': 'application/json', 'Content-Length': body.length,
          ...(auth ? { Authorization: auth } : {}) },
      }, res => {
        let raw = '';
        res.setEncoding('utf8').on('data', b => { raw += b; }).on('error', reject).on('end', () => {
          try {
            assert(!raw.includes(marker) && !raw.includes(dedicated) && !raw.includes(lab.token));
            const { result } = JSON.parse(raw);
            resolve({ status: res.statusCode, result });
          } catch (error) { reject(error); }
        });
      });
      req.on('error', reject);
      req.setTimeout(20000, () => req.destroy(Error('timeout')));
      req.end(body);
    });
  };
  lab.pair = async () => {
    const invite = new URL(lab.host.pair().link).hash.split('.')[1];
    const row = await lab.send('host.pair', { invite, name: '合成测试' }, {}, null);
    assert.equal(row.status, 200);
    return 'Bearer ' + row.result.deviceId + '.' + row.result.secret;
  };
  lab.open = async () => {
    const session = await lab.send('session.create', { workspaceId: lab.host.grant.workspaceId }, { agentId: 'GEMINI' });
    assert.equal(session.status, 200);
    return { agentId: 'GEMINI', sessionId: session.result.sessionId };
  };
  lab.turn = async (channel, text, expected, mode = '') => {
    const slot = { ...channel, taskId: randomUUID() };
    const total = lab.calls.length;
    const submitted = await lab.send('task.send', { text }, slot);
    assert.equal(submitted.status, 200);
    if (mode === 'retry') assert.equal((await lab.send('task.send', { text }, slot)).status, 200);
    if (mode === 'cancel' || mode === 'remove') {
      lab.stopped = false;
      const deadline = Date.now() + 30000;
      while (lab.calls.length === total && Date.now() < deadline) await delay(30);
      assert.equal(lab.calls.length, total + 1);
      if (mode === 'remove') await store(process.env, 'GEMINI').remove(1);
      else assert.equal((await lab.send('task.cancel', {}, slot)).status, 200);
    }
    const deadline = Date.now() + 40000;
    while (Date.now() < deadline) {
      const snapshot = await lab.send('session.events', {}, channel);
      assert.equal(snapshot.status, 200);
      const rows = snapshot.result.events.filter(e => e.taskId === slot.taskId);
      if (rows.some(e => ['complete', 'cancelled', 'error'].includes(e.type))) {
        assert.equal(rows.at(-1).type, expected);
        assert(!rows.some(e => ['approval', 'tool', 'native.session'].includes(e.type)));
        const reply = rows.filter(e => e.type === 'delta').map(e => e.data.text).join('');
        if (expected === 'complete') assert.equal(reply, '\n收到' + lab.calls.length + '\n  ');
        if (mode === 'cancel' || mode === 'remove') {
          while (!lab.stopped && Date.now() < deadline) await delay(20);
          assert(lab.stopped);
        }
        assert.equal(lab.calls.length, total + (mode === 'no-model' ? 0 : 1));
        return;
      }
      await delay(60);
    }
    assert.fail('对话超时');
  };
  lab.check = () => {
    const data = path.join(root, 'gemini-api');
    const files = fs.readdirSync(data, { recursive: true });
    assert(!files.some(f => f.includes('.turn-') || f.includes('.probe-')));
    for (const file of files.filter(f => path.basename(f) === 'history')) {
      const history = fs.readFileSync(path.join(data, file), 'utf8');
      assert(!history.includes(dedicated) && !history.includes(marker) && !history.includes('取消'));
    }
  };
  return lab;
}

async function exercise(t, real) {
  const lab = await fixture(t, real);
  await lab.start();
  lab.auth = await lab.pair();
  const other = await lab.pair();
  const row = (await lab.send('host.agents', {})).result.agents[0];
  assert.equal(row.available, true);
  assert.equal(row.inheritsExtensions, false);
  assert.notEqual(row.maintainable, true);
  const channel = await lab.open();
  assert.notEqual((await lab.send('session.events', {}, channel, other)).status, 200);
  await lab.turn(channel, '第一轮', 'complete', 'retry');
  await lab.turn(channel, '第二轮', 'complete');
  await lab.turn(channel, '取消', 'cancelled', 'cancel');
  await lab.start();
  await lab.turn(channel, '第三轮', 'complete');
  assert.deepEqual(lab.calls.at(-1), ['第一轮', '收到1', '第二轮', '收到2', '第三轮']);
  for (const text of ['工具', '截断', '跳转', '回显']) {
    await lab.turn(await lab.open(), text, 'error');
    assert.deepEqual(lab.calls.at(-1), [text]);
  }
  await lab.turn(await lab.open(), '/help @GEMINI.md', 'complete');
  assert(!lab.calls.at(-1)[0].includes('@'));
  // 当前进程内删除专用授权会中断在途请求并刷新可用性。手机配对和原历史保留。
  const wallet = store(process.env, 'GEMINI');
  const base = wallet.current().base;
  await lab.turn(channel, '取消', 'error', 'remove');
  assert(!wallet.current());
  assert(!(await lab.send('host.agents', {})).result.agents[0].available);
  lab.token = 'replacement-fixture-' + randomUUID();
  await wallet.add({ key: lab.token, model, base });
  assert((await lab.send('host.agents', {})).result.agents[0].available);
  await lab.turn(channel, '原对话不能自动换 Key', 'error', 'no-model');
  await lab.turn(await lab.open(), '新会话', 'complete');
  assert.deepEqual(lab.calls.at(-1), ['新会话']);
  await lab.start('another-fixture-' + randomUUID());
  await lab.turn(channel, '不得转移费用', 'error', 'no-model');
  await lab.host.revoke(lab.auth.slice(7).split('.')[0]);
  assert.notEqual((await lab.send('session.events', {}, channel)).status, 200);
  lab.check();
}

test('Gemini 电脑配对、只读授权下禁用所有工具、取消回滚、重启恢复、重放和换 Key', t => exercise(t, false));
test('官方 Gemini CLI 0.74.1 原生续聊与取消，电脑服务和模型均为本机回环',
  { skip: !optIn }, t => exercise(t, true));
