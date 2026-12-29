// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// 只在电脑前台使用。选择文件夹、列出本机地址都不会发起网络请求或签发授权。
const fs=require('node:fs');
const path=require('node:path');
const {networkInterfaces}=require('node:os');
const {execFile}=require('node:child_process');
const {promisify}=require('node:util');
const {selectedLink}=require('./lan-presence.cjs');

function executable(file) {
  try {fs.accessSync(file,fs.constants.X_OK);return fs.statSync(file).isFile();}
  catch {return false;}
}

// 仅启动固定系统程序。命令不拼接任何用户输入，不继承渠道变量、代理和用户程序搜索路径。
function folderPicker({platform=process.platform,env=process.env,run=promisify(execFile),executable:exists=executable}={}) {
  const windows=platform==='win32';
  const child={};
  const copy=names=>{for (const name of names) if(env[name])child[name]=env[name];};
  let file,args;
  if (windows) {
    const root=env.SystemRoot || 'C:\\Windows';
    if (!/^[a-z]:\\[^\\<>:"/|?*]+$/i.test(root) || /[. ]$/.test(root)) return;
    const folder=path.win32.join(root,'System32','WindowsPowerShell','v1.0');
    copy(['SystemRoot','SystemDrive','WINDIR','USERPROFILE','LOCALAPPDATA','APPDATA','TEMP','TMP','ProgramData','ProgramFiles']);
    child.PATH=path.win32.join(root,'System32');
    child.PSModulePath=path.win32.join(folder,'Modules');
    file=path.win32.join(folder,'powershell.exe');
    args=['-NoLogo','-NoProfile','-NonInteractive','-STA','-Command',
      "$ErrorActionPreference='Stop';[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false);"+
      'Add-Type -AssemblyName System.Windows.Forms;[Windows.Forms.Application]::EnableVisualStyles();'+
      '$d=[Windows.Forms.FolderBrowserDialog]::new();try{'+
      "$d.Description='选择一个可信项目文件夹';$d.ShowNewFolderButton=$false;"+
      'if($d.ShowDialog() -eq [Windows.Forms.DialogResult]::OK){[Console]::WriteLine($d.SelectedPath)}'+
      '}finally{$d.Dispose()}'];
  } else {
    child.PATH='/usr/bin:/bin';
    copy(['HOME','LANG','LC_ALL','LC_CTYPE','TMPDIR']);
    if(platform==='darwin'){
      file='/usr/bin/osascript';
      args=['-e','try\nreturn POSIX path of (choose folder with prompt "选择一个可信项目文件夹")\non error number -128\nreturn ""\nend try'];
    } else if(platform==='linux' && (env.WAYLAND_DISPLAY || env.DISPLAY)) {
      copy(['DISPLAY','XAUTHORITY','WAYLAND_DISPLAY','XDG_RUNTIME_DIR','DBUS_SESSION_BUS_ADDRESS']);
      const title='选择一个可信项目文件夹';
      if(exists('/usr/bin/zenity')){
        file='/usr/bin/zenity';args=['--file-selection','--directory','--title='+title];
      } else if(exists('/usr/bin/kdialog')){
        file='/usr/bin/kdialog';args=['--title',title,'--getexistingdirectory'];
      } else return;
    } else return;
  }
  return async signal=>{
    if(signal?.aborted)return null;
    let result;
    try {
      result=await run(file,args,{env:child,shell:false,windowsHide:true,encoding:'buffer',
        timeout:300000,maxBuffer:16384,signal});
    } catch(e) {
      if(signal?.aborted || platform==='linux' && e.code===1)return null;
      throw Error('unavailable');
    }
    if(signal?.aborted)return null;
    // 仅去掉命令附加的换行。路径可包含引号、空格、反斜线和其他普通字符，绝不再做终端反转义。
    const value=new TextDecoder('utf-8',{fatal:true}).decode(result.stdout).replace(windows?/\r?\n$/:/\n$/,'');
    if(!value)return null;
    const paths=windows?path.win32:path.posix;
    if(!paths.isAbsolute(value) || (windows && !/^[a-z]:\\/i.test(value)) || paths.parse(value).root===value ||
        /[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]/u.test(value)) throw Error('invalid_request');
    return value;
  };
}

// 仅看本机网卡，不尝试连接网关或扫描局域网。重用附近找回的子网及唯一归属核验。
function networkPlan(interfaces) {
  const choices=new Map();
  if (!interfaces) {
    try {interfaces=networkInterfaces();} catch {return {choices};}
  }
  for(const [name,items] of Object.entries(interfaces)) for(const {address} of items||[]) {
    const link=selectedLink(address,()=>interfaces);
    if(!link || /\.(0|255)$/.test(address))continue;
    const wifi=/^(?:wl|Wi-?Fi|无线局域网)/i.test(name);
    const label=(wifi?'无线网络':'局域网')+' · '+name;
    choices.set(address,{address,label,link,wifi});
  }
  // 同时插着网线或开着隧道时，可优先建议唯一明确的无线接口。en0 等名称不代表一定是无线。
  const best=[...choices.values()].filter(row=>choices.size===1 || row.wifi);
  return {choices,preferred:best.length===1?best[0]:undefined};
}

// 小窗口先提供可复制链接。只允许在当前邀请的菜单上补画一次，绝不因窗口变化重新签发。
function waitForQr({screen,expires,signal,live,fits,draw}) {
  if (!screen?.on || !screen.off || signal?.aborted || !Number.isFinite(expires) || expires<=Date.now())return;
  const timer=setTimeout(clear,Math.min(180000,expires-Date.now()));
  timer.unref();
  function clear() {
    clearTimeout(timer);
    screen.off('resize',resize);
    signal?.removeEventListener('abort',clear);
    draw=undefined;
  }
  function resize() {
    try {
      if (signal?.aborted || expires<=Date.now() || !live())return clear();
      if (fits()) { const render=draw;clear();render(); }
    } catch { clear(); }
  }
  screen.on('resize',resize);
  signal?.addEventListener('abort',clear,{once:true});
  return clear;
}

module.exports={folderPicker,networkPlan,waitForQr};
