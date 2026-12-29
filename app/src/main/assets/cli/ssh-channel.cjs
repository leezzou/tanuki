'use strict';

// 只拼入 SSH 检测和受限代理桥。凭据由远端用户单独授权，永不进入清单或手机帧。
const douyaSshChannel = (() => {
  const fs = require('node:fs');
  const path = require('node:path');
  const {createHash} = require('node:crypto');
  const defaults = {
    CLAUDE:['anthropic','https://api.anthropic.com'],
    GEMINI:['google','https://generativelanguage.googleapis.com']
  };
  const metadata = stat => [stat.dev,stat.ino,stat.ctimeNs,stat.mtimeNs,stat.size].join(':');
  function directory(name,uid,privateDir) {
    const stat = fs.lstatSync(name,{bigint:true});
    if (!stat.isDirectory() || fs.realpathSync(name)!==name || stat.uid!==uid ||
        (privateDir ? (stat.mode & 0o7777n)!==0o700n : (stat.mode & 0o022n)!==0n)) throw Error();
    return metadata(stat);
  }
  function parse(program,bytes,revision) {
    const parsed = JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(bytes));
    if (!parsed || Array.isArray(parsed) ||
        Object.keys(parsed).some(k=>!['apiKey','model','baseUrl'].includes(k))) return;
    const [provider,defaultUrl] = defaults[program];
    const {apiKey,model,baseUrl=defaultUrl} = parsed;
    if (typeof apiKey!=='string' || !/^[!-~]{8,8192}$/.test(apiKey) ||
        /^(?:Bearer\s|sk-ant-(?:oat|ort|sid|admin)|ya29\.)/i.test(apiKey) ||
        typeof model!=='string' || !/^[a-zA-Z0-9][a-zA-Z0-9_:./+@-]{0,179}$/.test(model) ||
        !model.split('/').every(p=>p && p!=='.' && p!=='..') || model.includes(apiKey) ||
        typeof baseUrl!=='string' || baseUrl.length>2048 || baseUrl.includes(apiKey) ||
        !/^https?:\/\/[a-zA-Z0-9.:[\]-]+(?:\/[a-zA-Z0-9_./~-]*)?$/.test(baseUrl) ||
        baseUrl.split('/').some(p=>p==='.' || p==='..')) return;
    const url = new URL(baseUrl);
    if (!url.hostname || url.username || url.password || url.search || url.hash ||
        (url.protocol!=='https:' && (url.protocol!=='http:' ||
          !['localhost','127.0.0.1','[::1]'].includes(url.hostname)))) return;
    if (url.protocol==='http:' && url.hostname==='localhost') url.hostname='127.0.0.1';
    return {provider,apiKey,model,baseUrl:url.href,revision};
  }

  // 不信任链接、宽松权限或远程命令参数。每轮及每次请求重读，撤销或换渠道后须重新选择。
  function read(program) {
    if (!Object.hasOwn(defaults,program) || !process.getuid || !process.getuid()) return;
    let fd;
    try {
      const uid = BigInt(process.getuid());
      const home = process.env.HOME;
      directory(home,uid,false);
      const dir = path.join(home,'.douya-ssh');
      const initial = directory(dir,uid,true);
      const name = path.join(dir,program.toLowerCase()+'.json');
      const {O_RDONLY,O_NOFOLLOW,O_NONBLOCK} = fs.constants;
      if (!O_NOFOLLOW || !O_NONBLOCK) return;
      const before = fs.lstatSync(name,{bigint:true});
      if (!before.isFile() || before.nlink!==1n || before.uid!==uid || before.size<1n ||
          before.size>16384n || (before.mode & 0o7777n)!==0o600n) return;
      fd = fs.openSync(name,O_RDONLY|O_NOFOLLOW|O_NONBLOCK);
      const stamp = metadata(before);
      if (metadata(fs.fstatSync(fd,{bigint:true}))!==stamp || directory(dir,uid,true)!==initial) return;
      const bytes = Buffer.alloc(Number(before.size)+1);
      if (fs.readSync(fd,bytes)!==Number(before.size) || metadata(fs.fstatSync(fd,{bigint:true}))!==stamp ||
          metadata(fs.lstatSync(name,{bigint:true}))!==stamp || directory(dir,uid,true)!==initial) return;
      // 修订号只取设备、文件和时间戳等元数据，不携带密钥、模型、端点或其校验值。
      const revision = createHash('sha256').update(program+':'+stamp).digest('hex').slice(0,32).toUpperCase();
      try { return parse(program,bytes.subarray(0,-1),revision); } finally { bytes.fill(0); }
    } catch {} finally {
      if (fd!==undefined) try { fs.closeSync(fd); } catch {}
    }
  }
  function inventory(row) {
    const [program,state] = row.split(' ');
    if (state!=='AVAILABLE' && state!=='INSTALLED') return row;
    const channel = read(program);
    return channel ? row+' SSH_'+channel.revision : row;
  }
  // 每轮创建空白 HOME 和工作目录，阻止读取个人会话、项目 .env、Hook 与 MCP 配置。
  // 这是可信 SSH 主机上的对话模式，不能把独立目录描述成恶意程序沙箱。
  function isolate(program,env,turn) {
    const temp = fs.realpathSync('/tmp');
    if (program==='GEMINI') {
      for (let dir=temp;;dir=path.dirname(dir)) {
        for (const name of ['.gemini','.env'])
          if (fs.lstatSync(path.join(dir,name),{throwIfNoEntry:false})) throw Error();
        if (dir===path.dirname(dir)) break;
      }
    }
    turn.temp = fs.mkdtempSync(path.join(temp,'douya-dialog-'));
    env.HOME = path.join(turn.temp,'home');
    turn.cwd = path.join(turn.temp,'work');
    fs.mkdirSync(env.HOME,{mode:0o700});
    fs.mkdirSync(turn.cwd,{mode:0o700});
    env.TMPDIR = turn.temp;
    if (program==='GEMINI') {
      // 仅信任本轮新建的空目录，绝不信任 SSH 登录目录、父目录或用户项目。
      env.GEMINI_CLI_TRUSTED_FOLDERS_PATH = path.join(env.HOME,'trustedFolders.json');
      fs.writeFileSync(env.GEMINI_CLI_TRUSTED_FOLDERS_PATH,JSON.stringify({[turn.cwd]:'TRUST_FOLDER'}),
        {mode:0o600,flag:'wx'});
      // 即使供应商返回未声明的工具调用，也不允许在电脑上执行。
      turn.sshPolicy = path.join(env.HOME,'dialog.toml');
      fs.writeFileSync(turn.sshPolicy,'[[rule]]\ntoolName = "*"\ndecision = "deny"\npriority = 999\n',
        {mode:0o600,flag:'wx'});
    }
  }
  return {read,inventory,isolate};
})();
