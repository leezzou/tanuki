// 仅本机使用。由宿主在同一进程中先校验安装，再启动固定版本的 Codex。
// 浏览器请求走临时私有套接字，授权地址不落盘、不进入聊天或浏览器工具。
async function loginCodex() {
  const net = require('node:net');
  const base = join(fs.realpathSync(process.env.HOME), '.local/share/douya-agents/CODEX');
  const project = join(base, pins[programs.CODEX.main][0]);
  const binary = fileInside(join(project, 'node_modules'), programs.CODEX.executable);
  const temp = fs.mkdtempSync('/tmp/douya-auth-');
  const socket = join(temp, 'request');
  const opener = join(temp, 'xdg-open');
  const bridge = [
    '#!/opt/node/bin/node',
    "const net = require('node:net');",
    "const s = net.createConnection(process.env.DOUYA_LOGIN_SOCKET);",
    "s.on('error', () => process.exit(1));",
    "s.on('connect', () => s.end(process.argv[2]));",
  ].join('\n');
  let child;
  let requested = false;
  let stopped = false;
  const server = net.createServer(stream => {
    let url = '';
    stream.setEncoding('utf8');
    stream.on('error', () => finish(false));
    stream.on('data', data => {
      url += data;
      if (url.length > 8192) finish(false);
    });
    stream.on('end', () => {
      if (requested || !/^https:\/\/auth\.openai\.com\/oauth\/authorize\?[^\s]+$/.test(url)) return finish(false);
      requested = true;
      say('OPEN ' + url);
    });
  });
  function finish(ok) {
    if (stopped) return;
    stopped = true;
    if (child) child.kill();
    server.close();
    try { fs.rmSync(temp, {recursive:true, force:true}); } catch {}
    say(ok ? 'SUCCESS' : 'FAILED');
    process.exit(ok ? 0 : 1);
  }
  process.once('SIGTERM', () => finish(false));
  setTimeout(() => finish(false), 5 * 60_000).unref();
  server.on('error', () => finish(false));
  fs.writeFileSync(opener, bridge, {mode:0o700,flag:'wx'});
  server.listen(socket, () => {
    child = cp.spawn(binary, [], {
      env:{...process.env, PATH:temp + ':' + process.env.PATH, BROWSER:opener, DOUYA_LOGIN_SOCKET:socket},
      stdio:['pipe','pipe','ignore'],
    });
    child.on('error', () => finish(false));
    child.on('exit', () => finish(false));
    child.stdin.on('error', () => finish(false));
    const send = (id,method,params) =>
      child.stdin.write(JSON.stringify({jsonrpc:'2.0',id,method,params}) + '\n');
    let pending = '', expected = 1;
    child.stdout.setEncoding('utf8');
    child.stdout.on('data', data => {
      pending += data;
      if (pending.length > 131072) return finish(false);
      while (pending.includes('\n')) {
        const end = pending.indexOf('\n');
        try {
          const reply = JSON.parse(pending.slice(0,end));
          pending = pending.slice(end+1);
          if (reply.id == null) continue;
          if (reply.id !== expected || reply.error || !reply.result) return finish(false);
          if (expected === 2) return finish(true);
          if (reply.result.protocolVersion !== 1 || !reply.result.authMethods.some(m => m.id === 'chatgpt')) return finish(false);
          expected = 2;
          send(2,'authenticate',{methodId:'chatgpt'});
        } catch { return finish(false); }
      }
    });
    send(1,'initialize',{protocolVersion:1,clientCapabilities:{}});
  });
}
