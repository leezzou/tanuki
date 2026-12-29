// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// Gemini CLI 的原生打印与续接协议。真实 Key 只用于向指定模型发送一次纯文字请求。
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const https = require('node:https');
const { createHmac, randomBytes, randomUUID } = require('node:crypto');
const { setTimeout: delay } = require('node:timers/promises');

const windows = process.platform === 'win32';
const uuid = /^[a-f\d]{8}-(?:[a-f\d]{4}-){3}[a-f\d]{12}$/;
const limit = 8 * 1024 * 1024;
const { store: keyStore } = require('./key-store.cjs');
function check(value, code = 'unavailable') {
  if (!value) throw Object.assign(new Error(code), { code });
}

function authorization() {
  return keyStore(process.env, 'GEMINI').current();
}

function configured() { return Boolean(authorization()); }

function privatePath(file, dir = true) {
  const st = fs.lstatSync(file);
  check(dir ? st.isDirectory() : st.isFile() && st.nlink === 1 && st.size <= limit, 'forbidden');
  check(!path.relative(file, fs.realpathSync.native(file)), 'forbidden');
  check(windows || st.uid === process.getuid() && !(st.mode & 0o077), 'forbidden');
}

function create(dir) {
  fs.mkdirSync(dir, { mode: 0o700 });
  return dir;
}

function write(file, data) {
  fs.writeFileSync(file, data, { flag: 'wx', mode: 0o600 });
}

function container(root, cwd) {
  // 无法同时保证机器级策略与隔离设置时拒绝接入。不要跳过管理员的配置。
  check(!process.env.GEMINI_CLI_SYSTEM_SETTINGS_PATH && !process.env.GEMINI_CLI_SYSTEM_DEFAULTS_PATH);
  const system = windows ? 'C:\\ProgramData\\gemini-cli' :
    process.platform === 'darwin' ? '/Library/Application Support/GeminiCli' : '/etc/gemini-cli';
  check(!fs.lstatSync(system, { throwIfNoEntry: false }));
  check(root && path.isAbsolute(root));
  privatePath(root);
  const relative = path.relative(cwd, root);
  check(path.isAbsolute(relative) || relative.startsWith('..' + path.sep), 'forbidden');
  const dir = path.join(root, 'gemini-api');
  if (!fs.lstatSync(dir, { throwIfNoEntry: false })) create(dir);
  privatePath(dir);
  return dir;
}

// 原生项目名与路径用于精确恢复会话。固定的空项目中仅允许两个查找边界，避免
// CLI 向上寻找用户的 .env 或 Git 项目。每次都检查已存在的目录，绝不接管用户项目。
function project(dir, fresh) {
  const cwd = path.join(dir, 'workspace');
  const git = path.join(cwd, '.git');
  const gemini = path.join(cwd, '.gemini');
  const empty = path.join(gemini, '.env');
  if (fresh) {
    create(cwd);
    create(git);
    create(gemini);
    write(empty, '');
  }
  for (const location of [cwd, git, gemini]) privatePath(location);
  privatePath(empty, false);
  check(!fs.statSync(empty).size && fs.readdirSync(git).length === 0 &&
    fs.readdirSync(gemini).length === 1 && fs.readdirSync(cwd).length === 2, 'forbidden');
  return cwd;
}

function isolate(dir, cwd, ticket, endpoint) {
  const home = create(path.join(dir, 'home'));
  const cfg = create(path.join(home, '.gemini'));
  const policy = path.join(home, 'dialog.toml');
  const trust = path.join(home, 'trusted.json');
  write(policy, '[[rule]]\ntoolName = "*"\ndecision = "deny"\npriority = 999\n');
  write(trust, JSON.stringify({ [cwd]: 'TRUST_FOLDER' }));
  write(path.join(cfg, 'settings.json'), JSON.stringify({
    security: { auth: { selectedType: 'gemini-api-key', enforcedType: 'gemini-api-key', useExternal: false } },
    advanced: { ignoreLocalEnv: true }, privacy: { usageStatisticsEnabled: false }, telemetry: { enabled: false },
  }));
  const env = {
    HOME: home, USERPROFILE: home, APPDATA: home, LOCALAPPDATA: home,
    XDG_CONFIG_HOME: home, XDG_DATA_HOME: home, XDG_CACHE_HOME: home, XDG_STATE_HOME: home,
    TMPDIR: home, TMP: home, TEMP: home, PATH: create(path.join(dir, 'bin')),
    LANG: 'en_US.UTF-8', NO_COLOR: '1', NO_PROXY: '127.0.0.1',
    GEMINI_CLI_HOME: home, GEMINI_CLI_TRUSTED_FOLDERS_PATH: trust, GEMINI_CLI_NO_RELAUNCH: 'true',
    GEMINI_FORCE_FILE_STORAGE: 'true', GOOGLE_GENAI_USE_GCA: 'false',
    GOOGLE_GENAI_USE_VERTEXAI: 'false', GEMINI_CLI_USE_COMPUTE_ADC: 'false',
    GEMINI_API_KEY: ticket, GOOGLE_GEMINI_BASE_URL: endpoint,
  };
  if (windows) for (const key of ['SystemRoot', 'WINDIR']) if (process.env[key]) env[key] = process.env[key];
  return { env, cfg, policy };
}

function cleanup(dir) {
  if (dir) fs.rmSync(dir, { recursive: true, force: true, maxRetries: 2, retryDelay: 30 });
}

async function version(bin, cwd, root, openChild) {
  check(configured());
  const dir = fs.mkdtempSync(path.join(container(root, cwd), '.probe-'));
  let proc;
  try {
    const empty = project(dir, true);
    const { env } = isolate(dir, empty, 'version-only', 'http://127.0.0.1:0');
    proc = openChild({ bin, cwd: empty, env }, ['--version']);
    proc.child.stdin.end();
    let output = '';
    proc.child.stdout.on('error', () => {}).setEncoding('utf8').on('data', chunk => {
      if (output.length < 128) output += chunk.slice(0, 128);
    });
    const code = await Promise.race([proc.closed, delay(12000, null, { ref: false })]);
    return code === 0 && output.trim() === bin.version ? bin.version : '';
  } finally {
    await proc?.stop();
    cleanup(dir);
  }
}


// 只保存成功轮次的原生历史。每次在新的 HOME 内恢复精确文件，失败或取消均丢弃本轮临时状态。
function signature(api, scope, data) {
  return createHmac('sha256', api.key).update(scope + '\n').update(data).digest('hex');
}

function history(raw, id, model) {
  const rows = raw.trim().split('\n').map(line => JSON.parse(line));
  check(rows[0]?.sessionId === id && rows[1]?.type === 'user' &&
    rows[1].content?.[0]?.text?.startsWith('<session_context>'), 'stale');
  const contents = [];
  for (const row of rows.slice(2)) {
    if (row.$set || row.$patch) continue;
    const user = contents.length % 2 === 0;
    check(!row.toolCalls?.length && (user ? row.type === 'user' && row.content?.length === 1 :
      row.type === 'gemini' && row.model === model), 'stale');
    const text = user ? row.content[0].text : row.content;
    check(typeof text === 'string' && text.length, 'stale');
    contents.push({ role: user ? 'user' : 'model', parts: [{ text }] });
  }
  check(contents.length && contents.length % 2 === 0, 'stale');
  return contents;
}

function prepare(spec, api, resume) {
  const { root, deviceId, sessionId, workspaceId, cwd, identity } = spec;
  check(uuid.test(deviceId) && uuid.test(sessionId) && (!resume || uuid.test(resume)), 'stale');
  const id = resume || randomUUID();
  const scope = signature(api, 'gemini-v1', JSON.stringify([
    deviceId, sessionId, workspaceId, cwd, identity, api.model, api.base, id,
  ]));
  const dir = path.join(container(root, cwd), scope);
  if (!resume) create(dir);
  privatePath(dir);
  const empty = project(dir, !resume);
  const file = path.join(dir, 'history');
  const state = { scope, dir, cwd: empty, file, id, contents: [] };
  if (resume) {
    privatePath(file, false);
    const data = fs.readFileSync(file, 'utf8');
    const body = data.slice(65);
    check(data.slice(0, 65) === signature(api, scope, body) + '\n', 'stale');
    state.contents = history(body, id, api.model);
    state.previous = body;
  }
  return state;
}

function restore(state, cfg) {
  const project = create(path.join(create(path.join(cfg, 'tmp')), 'workspace'));
  state.chats = create(path.join(project, 'chats'));
  if (state.previous) {
    const time = JSON.parse(state.previous.slice(0, state.previous.indexOf('\n'))).startTime;
    check(/^\d{4}-\d\d-\d\dT\d\d:\d\d:/.test(time), 'stale');
    const name = 'session-' + time.slice(0, 16).replace(':', '-') + '-' + state.id.slice(0, 8) + '.jsonl';
    write(path.join(state.chats, name), state.previous);
  }
}

function commit(state, api, ticket, reply) {
  privatePath(state.chats);
  const files = fs.readdirSync(state.chats);
  check(files.length === 1 && /^session-\d{4}-\d\d-\d\dT\d\d-\d\d-[0-9a-f]{8}\.jsonl$/.test(files[0]) &&
    files[0].endsWith('-' + state.id.slice(0, 8) + '.jsonl'), 'stale');
  const file = path.join(state.chats, files[0]);
  const stat = fs.lstatSync(file);
  check(stat.isFile() && stat.nlink === 1 && stat.size <= limit - 65, 'capacity');
  const data = fs.readFileSync(file, 'utf8');
  check(!data.includes(api.key) && !data.includes(ticket), 'forbidden');
  const confirmed = history(data, state.id, api.model);
  // 官方 CLI 存档会去掉助手正文首尾空白，流式正文保留原样。
  check(confirmed.length === state.contents.length + 1 &&
    confirmed.at(-1).parts[0].text === reply.trim() &&
    confirmed.slice(0, -1).every((m, i) => m.parts[0].text === state.contents[i].parts[0].text), 'stale');
  const next = path.join(state.temp, 'confirmed');
  write(next, signature(api, state.scope, data) + '\n' + data);
  fs.renameSync(next, state.file);
  state.saved = true;
}

function prompt(text) {
  const input = text.trim();
  // 避免官方 CLI 处理文件引用、斜杠命令或 shell 前缀。普通自然语言保持原样。
  return /@|^[!/]/.test(input) ? '以下是用户消息的 JSON 字符串，请按原文回答。\n' +
    JSON.stringify(input).replaceAll('@', '\\u0040') : input;
}

// CLI 原生协议的首条消息还含本机路径、时间与目录列表，且带有一份工具表。
// 仅接受和本会话已确认历史逐条对应的文字，重新构造上游请求，不转交其他字段。
async function requestBody(req, expected) {
  const chunks = [];
  let size = 0;
  for await (const chunk of req) {
    size += chunk.length;
    check(size <= limit, 'capacity');
    chunks.push(chunk);
  }
  const { contents } = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks)));
  check(Array.isArray(contents) && contents.length === expected.length &&
    contents[0]?.parts?.[0]?.text?.startsWith('<session_context>'), 'stale');
  for (const [i, message] of contents.entries()) {
    const { role, parts } = expected[i];
    check(role === message.role && Array.isArray(message.parts) && message.parts.length === (i ? 1 : 2) &&
      message.parts.at(-1).text === parts[0].text && message.parts.every(part =>
        Object.keys(part).length === 1 && typeof part.text === 'string'), 'stale');
  }
  return Buffer.from(JSON.stringify({ contents: expected }));
}

function generated(url, key, body, signal) {
  return new Promise((resolve, reject) => {
    const upstream = (url.protocol === 'https:' ? https : http).request(url, {
      method: 'POST', signal, agent: false, rejectUnauthorized: true,
      headers: { 'Content-Type': 'application/json', 'Content-Length': body.length, 'x-goog-api-key': key },
    }, resolve);
    upstream.setTimeout(120000, () => upstream.destroy());
    upstream.on('error', reject);
    upstream.end(body);
  });
}


// 接口只接受完整的 Gemini SSE。重建文本帧后再交给 CLI，工具调用和任意可执行内容
// 均不会进入原生工具调度器。保留可能与凭据前缀重叠的尾部，防止分帧泄漏。
async function forward(source, res, api, state) {
  check(source.statusCode === 200 && /^text\/event-stream(?:;|$)/i.test(source.headers['content-type']));
  let buffered = '', pending = '', stopped = false, bytes = 0, delivered = 0;
  const decoder = new TextDecoder('utf-8', { fatal: true });
  const secrets = [api.key, state.ticket];
  function send(text, final = false) {
    pending += text;
    check(!secrets.some(s => pending.includes(s)), 'forbidden');
    let keep = 0;
    if (!final) for (const secret of secrets) {
      const end = pending.slice(1 - secret.length);
      let at = end.indexOf(secret[0]);
      while (at >= 0 && !secret.startsWith(end.slice(at))) at = end.indexOf(secret[0], at + 1);
      if (at >= 0) keep = Math.max(keep, end.length - at);
    }
    const safe = pending.slice(0, pending.length - keep);
    pending = pending.slice(safe.length);
    if (!safe && !final) return;
    delivered += Buffer.byteLength(safe);
    check(delivered <= 4 * 1024 * 1024, 'capacity');
    state.reply += safe;
    if (!res.headersSent) res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store' });
    const event = { candidates: [{ index: 0, content: { role: 'model', parts: [{ text: safe }] },
      ...(final ? { finishReason: 'STOP' } : {}) }] };
    res.write('data: ' + JSON.stringify(event) + '\n\n');
  }
  for await (const chunk of source) {
    bytes += chunk.length;
    check(bytes <= limit, 'capacity');
    buffered += decoder.decode(chunk, { stream: true });
    let sep;
    while ((sep = /\r?\n\r?\n/.exec(buffered))) {
      const lines = buffered.slice(0, sep.index).split(/\r?\n/).filter(line => line && !line.startsWith(':'));
      buffered = buffered.slice(sep.index + sep[0].length);
      if (!lines.length) continue;
      check(lines.every(line => line.startsWith('data:')));
      const frame = JSON.parse(lines.map(line => line.slice(5)).join('\n'));
      check(!frame.error && !frame.promptFeedback?.blockReason);
      if (frame.usageMetadata && !frame.candidates?.length) continue;
      check(!stopped && frame.candidates?.length === 1);
      const candidate = frame.candidates[0];
      check(!candidate.index && (!candidate.finishReason || candidate.finishReason === 'STOP'));
      const parts = candidate.content?.parts || [];
      check(Array.isArray(parts));
      for (const part of parts) {
        check(typeof part.text === 'string' &&
          Object.keys(part).every(name => ['text', 'thought', 'thoughtSignature'].includes(name)), 'forbidden');
        if (!part.thought) send(part.text);
      }
      stopped = candidate.finishReason === 'STOP';
    }
  }
  check(stopped && !(buffered + decoder.decode()).trim() && (state.reply + pending).trim());
  send('', true);
  state.done = true;
  res.end();
}

async function bridge(api, state, fail) {
  const route = '/v1beta/models/' + api.model + ':streamGenerateContent?alt=sse';
  const controller = new AbortController();
  const signal = AbortSignal.any([controller.signal, api.signal]);
  const server = http.createServer(async (req, res) => {
    if (req.method !== 'POST' || req.url !== route || req.headers.origin || req.headers.authorization ||
        req.headers.host !== address || req.headers['x-goog-api-key'] !== state.ticket ||
        signal.aborted || state.used) {
      res.writeHead(403).end();
      return;
    }
    state.used = true;
    let source;
    res.on('error', () => controller.abort());
    res.on('close', () => { if (!state.done) controller.abort(); });
    try {
      const body = await requestBody(req, state.contents);
      check(!body.includes(api.key) && !body.includes(state.ticket), 'forbidden');
      source = await generated(new URL(api.base + route), api.key, body, signal);
      await forward(source, res, api, state);
    } catch (error) {
      source?.destroy();
      if (!res.headersSent) res.writeHead(403).end();
      else res.destroy();
      fail(error?.code === 'forbidden' ? 'forbidden' : 'unavailable');
    }
  });
  let address;
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', () => {
      address = '127.0.0.1:' + server.address().port;
      resolve();
    });
  });
  let closing;
  return {
    endpoint: 'http://' + address,
    close: () => closing ??= new Promise(resolve => {
      controller.abort();
      server.close(resolve);
      server.closeAllConnections();
    }),
  };
}

function driver(adapter, { workspaceIdentity }) {
  const { spec } = adapter;
  const api = spec.permit;
  check(api && !api.signal.aborted);
  return {
    async start(turn) {
      check(!api.signal.aborted);
      const state = turn.gemini = prepare(spec, api, adapter.native);
      state.ticket = randomBytes(32).toString('base64url');
      state.reply = '';
      state.prompt = prompt(turn.text);
      state.contents.push({ role: 'user', parts: [{ text: state.prompt }] });
      const fail = code => { void adapter.finish(turn, 'error', { code }).catch(() => adapter.close()); };
      turn.opening = bridge(api, state, fail);
      const relay = await turn.opening;
      if (adapter.closed || turn.finishing || adapter.turn !== turn) return relay.close();
      turn.bridge = relay;
      check(!api.signal.aborted);
      check(workspaceIdentity(spec.cwd) === spec.identity, 'stale');
      state.temp = fs.mkdtempSync(path.join(state.dir, '.turn-'));
      const { env, cfg, policy } = isolate(state.temp, state.cwd, state.ticket, relay.endpoint);
      restore(state, cfg);
      const mode = adapter.native ? '--resume' : '--session-id';
      adapter.start(['--policy', policy, '--model', api.model, '--prompt', '',
        '--output-format', 'stream-json', mode, state.id], { cwd: state.cwd, env });
      adapter.proc.child.stdin.end(state.prompt);
      turn.timer = setTimeout(() => fail('unavailable'), 300000);
      turn.timer.unref();
    },

    async frame(turn, frame) {
      const state = turn.gemini;
      check(!turn.complete);
      if (frame.type === 'init') {
        check(!turn.model && frame.session_id === state.id && frame.model === api.model, 'stale');
        await adapter.model(turn, frame.model);
        return;
      }
      check(turn.model === api.model, 'stale');
      if (frame.type === 'message' && frame.role === 'user') {
        check(!state.asked && frame.content === state.prompt, 'stale');
        state.asked = true;
      } else if (frame.type === 'message' && frame.role === 'assistant') {
        const prior = turn.content.get('gemini') || '';
        check(state.asked && typeof frame.content === 'string' &&
          state.reply.startsWith(frame.content, prior.length), 'forbidden');
        await adapter.append(turn, 'gemini', frame.content);
      } else if (frame.type === 'result') {
        check(state.done && frame.status === 'success' && turn.content.get('gemini') === state.reply);
        turn.complete = true;
      } else check(false, frame.type === 'tool_use' ? 'forbidden' : 'unavailable');
    },

    async commit(turn) {
      check(!api.signal.aborted);
      check(workspaceIdentity(spec.cwd) === spec.identity && !turn.cancelling && !turn.finishing, 'stale');
      const state = turn.gemini;
      commit(state, api, state.ticket, state.reply);
      await adapter.publish(turn, 'native.session', { id: state.id });
      adapter.native = state.id;
    },

    cleanup(turn) {
      const state = turn?.gemini;
      if (!state) return;
      try { cleanup(state.previous || state.saved ? state.temp : state.dir); }
      catch { /* 不将私有路径带入协议。未确认的临时目录永不作为恢复来源。 */ }
    },

    answer() { check(false, 'forbidden'); },
  };
}

module.exports = { configured, version, driver };
