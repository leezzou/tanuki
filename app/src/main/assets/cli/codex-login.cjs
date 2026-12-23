// 由本机 setup.cjs 校验受管二进制后调用。只向登录界面交付官方入口和一次性设备码。
// 不读取 Codex 配置、不记录 CLI 输出。令牌由官方 CLI 自行保存。
function loginCodex(binary) {
  const url = 'https://auth.openai.com/codex/device';
  const child = cp.spawn(binary,['login','--device-auth'],{
    env:{HOME:process.env.HOME,PATH:search.join(':'),LANG:'C.UTF-8',NO_COLOR:'1'},
    cwd:fs.realpathSync(process.env.HOME),stdio:['ignore','pipe','ignore']
  });
  let pending = '', found = false, delivered = false, stopped = false;
  function stop() {
    if (stopped) return;
    stopped = true;
    child.kill('SIGTERM');
    setTimeout(() => child.kill('SIGKILL'),1500).unref();
  }
  process.once('SIGTERM',stop);
  process.once('SIGINT',stop);
  const timer = setTimeout(stop,900000).unref();
  child.on('error',stop);
  child.stdout.setEncoding('utf8');
  child.stdout.on('data',part => {
    if (delivered || stopped) return;
    pending += part;
    if (pending.length > 16384) return stop();
    const lines = pending.split('\n');
    pending = lines.pop();
    for (const raw of lines) {
      const line = raw.replace(/\x1b\[[\d;]*m/g,'').trim();
      if (line === url) found = true;
      else if (found && /^[A-Z0-9]{3,9}-[A-Z0-9]{3,9}$/.test(line)) {
        delivered = true;
        pending = '';
        say('DEVICE ' + url + ' ' + line);
        return;
      }
    }
  });
  child.once('close',code => {
    clearTimeout(timer);
    say(delivered && !stopped && code === 0 ? 'SUCCESS' : 'FAILED');
  });
}
