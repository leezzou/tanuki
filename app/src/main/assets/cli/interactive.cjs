'use strict';

// 只在手机的专属登录管道中运行，不挂入 DSH 会话和终端历史。
const fs = require('node:fs');
const path = require('node:path');
const readline = require('node:readline');
const programs = {
  CLAUDE: ['claude','auth','login'],
  GEMINI: ['gemini'],
  OPENCODE: ['opencode','providers','login'],
  QWEN: ['qwen'],
  GOOSE: ['goose','configure'],
  PI: ['pi'],
  ANTIGRAVITY: ['agy','login']
};
const program = process.argv[1];
if (!Object.hasOwn(programs, program)) process.exit(1);
const [cmd, ...args] = programs[program];
const home = fs.realpathSync(process.env.HOME);
const directory = path.join(home,'.local/share/douya-cli',program);
const version = fs.readlinkSync(path.join(directory,'current'));
if (!/^\d+\.\d+\.\d+$/.test(version)) process.exit(1);
const modules = path.join(directory,version,'node_modules');
const binary = fs.realpathSync(path.join(modules,'.bin',cmd));
if (!binary.startsWith(modules + '/') || !fs.statSync(binary).isFile()) process.exit(1);
const send = value => process.stdout.write(JSON.stringify(value)+'\n');
let term;
function stop() {
  try { term?.kill(); } catch {}
  process.exit(1);
}
process.once('SIGTERM', stop);
const input = readline.createInterface({input:process.stdin,crlfDelay:Infinity});
input.once('close',stop);
input.on('line',line=>{
  const row=JSON.parse(line);
  if (row.type==='write' && term && typeof row.data==='string') return term.write(row.data);
  const {cols,rows}=row;
  if (![cols,rows].every(v=>Number.isInteger(v) && v>0 && v<=500)) return stop();
  if (row.type==='resize' && term) return term.resize(cols,rows);
  if (row.type!=='open' || term || !/^\d+\.\d+\.\d+(-[a-zA-Z0-9.-]+)?$/.test(row.engine)) return stop();
  const req = require('node:module').createRequire('/opt/engines/'+row.engine+'/node_modules/@deepseek-ai/dsh/lib/bin.js');
  const pty = req('node-pty');
  term=pty.spawn(binary,args,{name:'xterm-256color',cols,rows,cwd:home,
    env:{HOME:home,PATH:process.env.PATH,LANG:'C.UTF-8',TERM:'xterm-256color',TMPDIR:'/tmp'}});
  term.onData(data=>send({data}));
  term.onExit(({exitCode})=>{
    process.stdout.write(JSON.stringify({ok:exitCode===0})+'\n',()=>process.exit(0));
  });
});
