// 仅用于 DesktopGatewayInteropTest。显式指向 DSH Go runtime/agent-host 目录，动态载入未改动的网关。
// 来源 https://github.com/ccch1mneyyy/dsh-Go，AGPL-3.0-only。项目不分发其服务端代码。
// 网关和两种合成服务仅监听回环，不开启广播或中继，不安装、启动真实 DSH，不读取任何账号。
import { randomBytes, randomUUID, createHash } from 'node:crypto';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { mkdtemp, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { createInterface } from 'node:readline';
import { pathToFileURL } from 'node:url';

const { createAgentRoutes } = await import(pathToFileURL(join(process.argv[2], 'lib/agents/routes.js')));
const { Gateway } = await import(pathToFileURL(join(process.argv[2], 'lib/gateway/gateway.js')));
const root = await mkdtemp(join(tmpdir(), 'douya-desktop-'));
const host = '127.0.0.1';
const token = randomBytes(32).toString('base64url');
const launch = randomBytes(32).toString('base64url');
const seen = { attached: 0, viewed: 0, opened: 0, ended: 0, submitted: 0, fast: 0, full: 0, starts: 0, sent: 0, cancelled: 0, answers: 0, uploads: 0, unexpected: 0 };
const cookies = new Map();
const answerOwner = 'fixture-client-1';
let rejectNext = false;
let absent = false;
let holdNext = false;
let largeNext = false;
const json = (res, value, status = 200) => {
  res.writeHead(status, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify(value));
};
const invalid = res => { ++seen.unexpected; json(res, {}, 400); };
async function body(req) {
  const data = [];
  for await (const chunk of req) data.push(chunk);
  return JSON.parse(Buffer.concat(data));
}
const dsh = createServer(async (req, res) => {
  const route = new URL(req.url, 'http://127.0.0.1');
  if (route.pathname === '/connect' && req.method === 'GET' && !req.headers.cookie &&
      route.searchParams.get('token') === launch) {
    const mode = route.searchParams.get('interactions');
    if (mode !== 'answer' && mode !== 'none') return invalid(res);
    const cookie = 'dsh-auth-' + randomBytes(8).toString('hex') + '=' + randomBytes(16).toString('hex');
    cookies.set(cookie, mode);
    res.writeHead(303, { location: '/must-not-follow', 'set-cookie': cookie + '; HttpOnly; Path=/' });
    return res.end();
  }
  if (req.method !== 'POST' || !cookies.has(req.headers.cookie)) return invalid(res);
  const msg = await body(req);
  if (msg.type !== 'client-request' || !msg.rpcId || route.pathname !== '/api/' + msg.method) return invalid(res);
  let value = { accepted: true };
  const args = msg.payload.args;
  switch (msg.method) {
    case 'session/list':
      value = { items: [{ sessionId: 's1', projections: { values: { title: '电脑会话' } } }] };
      break;
    case 'session/prompt':
      if (args.request.sessionId !== 's1' || args.request.content[0].text !== 'fixture') return invalid(res);
      ++seen.sent;
      if (rejectNext) { rejectNext = false; return req.socket.destroy(); }
      break;
    case 'session/cancel': ++seen.cancelled; break;
    case 'fileUploads/upload':
      if (args.data !== 'a'.repeat(400000)) return invalid(res);
      ++seen.uploads;
      value = { received: 'b'.repeat(500000) };
      break;
    case '$events/result':
      if (cookies.get(req.headers.cookie) !== 'answer' || args.clientId !== answerOwner ||
          args.eventId !== 'test-event' || args.outcome.kind !== 'next') return invalid(res);
      ++seen.answers;
      break;
    default: return invalid(res);
  }
  json(res, { type: 'server-response', rpcId: msg.rpcId, result: { ok: true, value } });
});

// 只接受一个已认证的标准 WebSocket 打开帧，随后返回合成快照或可确认的事件。
dsh.on('upgrade', (req, socket) => {
  if (req.url !== '/api/remote.mux' || !cookies.has(req.headers.cookie)) return socket.destroy();
  const hash = createHash('sha1').update(req.headers['sec-websocket-key'] +
    '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
  socket.on('error', () => {});
  socket.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n' +
    'Sec-WebSocket-Accept: ' + hash + '\r\n\r\n');
  let pending = Buffer.alloc(0);
  function receive(chunk) {
    pending = Buffer.concat([pending, chunk]);
    if (pending.length < 8) return;
    const short = pending[1] & 127;
    if (pending[0] !== 129 || pending[1] < 128 || short > 126) return socket.destroy();
    const size = short === 126 ? pending.readUInt16BE(2) : short;
    const start = short === 126 ? 4 : 2;
    if (pending.length < start + 4 + size) return;
    socket.off('data', receive);
    const message = Buffer.from(pending.subarray(start + 4, start + 4 + size));
    for (let i = 0; i < message.length; ++i) message[i] ^= pending[start + i % 4];
    const open = JSON.parse(message);
    const send = value => {
      const bytes = Buffer.from(JSON.stringify({ type: 'item', streamId: open.streamId, value }));
      const header = bytes.length < 126 ? Buffer.from([129, bytes.length]) : Buffer.from([129,126,bytes.length >> 8,bytes.length & 255]);
      socket.write(Buffer.concat([header, bytes]));
    };
    const mode = cookies.get(req.headers.cookie);
    if (open.type !== 'open') return socket.destroy();
    if (open.endpoint === 'session/follow' && mode === 'none' && open.payload.args.request.assistantStream) {
      send({ type: 'snapshot', records: [], cursor: 0 });
    } else if (open.endpoint === '$events' && mode === 'answer') {
      send({ type: 'ready', clientId: answerOwner });
      send({ type: 'waterfall', event: 'fixture/unhandled', eventId: 'test-event' });
    } else {
      ++seen.unexpected;
      socket.destroy();
    }
  }
  socket.on('data', receive);
});
dsh.listen(0,host);
await once(dsh,'listening');
let scenario = 'ok';
let task;
const live = () => ({
  sessionId:task.sessionId, key:task.key, instanceId: scenario==='changed' ? randomUUID() : task.instanceId,
  backendId:'codex', cwd:scenario==='moved'?'/other':'/fixture', activeTurn:task.activeTurn,
  status:task.activeTurn?'running':'idle', clients:task.clients+(scenario==='another'?1:0),
});
const receipts = () => scenario==='foreign' ? [...task.receipts, {
  type:'input.delivery',clientMessageId:randomUUID(),placement:'turn',state:'accepted',result:{accepted:true}
}] : task.receipts;
// 上游的真实升级和命令分发逻辑调用这个空白合成 Hub，无 CLI、账号、持久偏好或模型。
const hub = {
  start(opts) {
    if (opts.backendId !== 'codex' || opts.target.kind !== 'create' ||
        opts.target.cwd !== '/fixture' || opts.mode != null) {
      ++seen.unexpected;
      throw Error('fixture');
    }
    ++seen.opened;
    const sessionId = randomUUID();
    task = { sessionId, instanceId: randomUUID(), key: 'codex/' + sessionId, clients:0,
      receipts:[],events:[],activeTurn:null };
    return task.key;
  },
  view(key) {
    if (!task || task.key !== key) throw Error('fixture');
    ++seen.viewed;
    return { ...live(),feed:'fixture',submissions:receipts(),capabilities:this.capabilities(key) };
  },
  prepareAttachment(key) {
    if (!task || task.key !== key) throw Error('fixture');
    const current=task;
    return listener => {
      if(current!==task) throw Error('fixture');
      ++seen.attached;
      const events = scenario==='history' ? [{ type:'user.message',text:'private' }] :
        scenario==='reset' ? [...task.events,{type:'session.reset'}] : task.events;
      const view = { ...live(),events,submissions:receipts(),capabilities:this.capabilities(key),
        detach() { --current.clients; } };
      ++task.clients;
      task.push = listener;
      return view;
    };
  },
  capabilities(key) {
    if (!task || key !== task.key) throw Error('fixture');
    const current = scenario === 'unsafe' ? 'auto' : 'read-only';
    return { permissions: true, modes: scenario === 'unset' ? {} : { current }, models: { current:'test' } };
  },
  submit(key, input, placement) {
    if (key !== task.key || placement !== 'turn' || input.text !== 'hello') throw Error('fixture');
    ++seen.submitted;
    const id = input.clientMessageId;
    const turn=task.receipts.length+1;
    const activeTurn = { turn,turnToken:turn };
    task.receipts.push({type:'input.delivery',clientMessageId:id,placement,state:'accepted',result:{accepted:true}});
    const one = (activeTurn,events) => {
      task.activeTurn = activeTurn;
      task.events.push(...events.filter(event=>event.type!=='assistant.delta'));
      task.push({ op:'events',key,instanceId:task.instanceId,activeTurn,events });
    };
    one(activeTurn,[{type:'turn.start',turn,origin:'user',userMessageId:id},
        {type:'user.message',turn,source:'user',id,text:input.text}]);
    one(activeTurn,[{type:'assistant.delta',attemptId:'a',delta:{kind:'text',text:'partial'}}]);
    if (scenario !== 'working') one(null,[
      {type:'assistant.message',canonical:true,attemptId:'a',turn,blocks:[
        { type:'reasoning',text:'private' },{ type:'text',text:'answer' }]},
      { type:'turn.end',turn,reason:{kind:'completed'} }
    ]);
    return { accepted:true };
  },
  async close(key) {
    if (!task || key !== task.key) throw Error('fixture');
    ++seen.ended;
    task = undefined;
    // 上游先移出活动列表，再等待实例回收。模拟回执跨过一次轮询的情况。
    if (scenario === 'slow-close') await new Promise(resolve => setTimeout(resolve, 9200));
  }
};
const routes = createAgentRoutes({ getHub: () => hub });
const agents = createServer(async (req,res) => {
  if (req.method === 'GET') {
    const route = new URL(req.url,'http://127.0.0.1');
    const query = route.searchParams;
    const mode = query.get('mode');
    if (route.pathname !== '/dsh-go/v1/agent-backends' || req.headers.cookie !== 'dsh-go-agents-auth=' + token ||
        !['fast','full'].includes(mode) || query.get('lang') !== 'zh' || query.get('wsl') !== '0' ||
        (query.get('only') !== JSON.stringify(['codex','claude']) &&
         query.get('only') !== JSON.stringify(['codex'])) ||
        query.get('refresh') !== (mode === 'full' ? '1' : null) || query.size !== (mode === 'full' ? 5 : 4))
      return invalid(res);
    ++seen[mode];
    if (holdNext) { holdNext = false; return; }
    if (largeNext) {
      largeNext = false;
      // 超过上限时在响应头阶段就应拒绝，无需等待读取整个正文。
      res.writeHead(200, { 'Content-Length': 524289 });
      return res.flushHeaders();
    }
    // 上游 only 限定检测集合，仍会带回其他后端和已有任务。手机只应消费白名单字段。
    return json(res, { v: 1, backends: [
      { id: 'codex', kind: 'native', installed: mode === 'full', auth: 'ok', cliFound: true,
        status: mode === 'full' ? 'ready' : 'checking', version: '0.177.4' },
      { id: 'claude', kind: 'native', installed: false, cliFound: true, status: 'needs-component',
        install: { kind: 'claude-sdk' } },
      { id: 'acp:agy', kind: 'acp', installed: true },
    ], live: scenario === 'existing' || query.get('only') !== JSON.stringify(['codex'])
      ? [{ key: 'fixture-private-session' }] : task ? [live()] : [] });
  }
  if (req.url !== '/dsh-go/v1/dsh' || req.headers.cookie !== 'dsh-go-agents-auth=' + token ||
      req.method !== 'POST' || (await body(req)).action !== 'start') return invalid(res);
  ++seen.starts;
  if (absent) return json(res, {error:{code:'not-installed'}},409);
  json(res, { v: 1, installed: true, running: true, port: dsh.address().port, token: launch });
});
agents.on('upgrade', (req,socket,head) => {
  if (req.url !== '/dsh-go/v1/agent-backends/channel' || req.headers.cookie !== 'dsh-go-agents-auth=' + token) {
    ++seen.unexpected;
    return socket.destroy();
  }
  routes.upgrade(req,socket,head);
});
agents.listen(0,host);
await once(agents,'listening');
const gateway = new Gateway({
  dataRoot: root, version: 'fixture', name: 'Synthetic PC', token: () => token,
  target: () => ({host,port:agents.address().port}),
  dsh: { endpoint: async () => ({port:dsh.address().port}) },
  env: {}, listen: { host, discoveryPort: null },
});
const input = createInterface({input:process.stdin,crlfDelay:Infinity});
// 专用父子进程管道。仅将新生成的合成配对码交给单测，不向终端输出二维码或日志。
const reply = value => process.stdout.write(JSON.stringify(value) + '\n');
try {
  for await (const op of input) {
    if (op === 'pair') {
      const state = await gateway.pair();
      reply({ link: state.pairing.link, port: state.port });
    } else if (op === 'stop') break;
    else {
      if (op === 'remove') for (const {id} of gateway.state().devices) gateway.remove(id);
      if (op === 'drop') rejectNext = true;
      if (op === 'absent') absent = true;
      if (op === 'hold') holdNext = true;
      if (op === 'large') largeNext = true;
      // history 返回的是独立的“已有任务”反例，之后的测试不能沿用它。
      if (scenario==='history' && op==='unsafe') task=undefined;
      if (['slow-close','existing','working','unsafe','unset','history','ok','moved','changed','another','foreign','reset'].includes(op)) scenario = op;
      reply({ ...seen, devices: gateway.state().devices.length, clients:task?.clients ?? 0 });
    }
  }
} finally {
  routes.dispose();
  gateway.close();
  dsh.closeAllConnections();
  agents.closeAllConnections();
  dsh.close();
  agents.close();
  await rm(root,{recursive:true,force:true});
}
