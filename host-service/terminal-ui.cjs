'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 本模块只由电脑前台调用。请求与审批始终以原设备和原终端标识为准。
const descriptions={
  disabled:'终端已关闭。',
  foreground:'请在电脑前台运行豆芽，才能启用终端。',
  forbidden:'请使用普通用户开始，检查原项目和手机授权。',
  dependency:'缺少 node-pty 1.1.0。可在电脑终端菜单直接安装，或查看 host-service/TERMINAL.md。',
  invalid_package:'专用组件不完整、版本不符或权限异常。请核对 host-service/TERMINAL.md。',
  helper:'macOS 启动辅助文件不可执行。请核对 host-service/TERMINAL.md 后手动处理。',
  unsupported:'当前系统或处理器不支持终端。请核对 host-service/TERMINAL.md。',
  busy:'终端还在关闭，请稍后再试。',
  conflict:'申请已发生变化。请重新查看。',
  stale:'申请已失效。请重新核对手机和项目。',
  not_found:'申请已结束或手机已被撤销。',
};
const describe=code=>Object.hasOwn(descriptions,code)?descriptions[code]:'终端不可用。请检查电脑权限和专用组件。';
const active=job=>job.state==='pending' || job.state==='running';
const yes=s=>['y','yes','是','允许'].includes(s.trim().toLowerCase());
const safe=value=>String(value).replace(/[\p{Zl}\p{Zp}\p{Cc}\p{Cf}\p{Cs}「」]/gu,' ');
const warning='终端具有电脑当前普通用户的权限，可访问项目之外的文件和网络。只允许可信手机和项目。';
const status={
  pending:'等待电脑批准，输入 t 查看',running:'已启动',closed:'已关闭',exited:'已退出',
  expired:'已超时',denied:'已拒绝',failed:'未能启动，请检查专用组件',
};
function progress(job,line) {
  const state=status[job.state];
  if(state) line('\n终端 '+job.terminalId.slice(0,8)+' · 手机 '+job.deviceId.slice(0,8)+' · '+state);
}
async function invitation(server,ask) {
  if(!server.terminal.available) return {terminal:false};
  // 不继承前一张二维码的选择。启用终端本身也不授予下一部手机申请权。
  return {terminal:yes(await ask('允许这张新二维码配对的手机申请终端？每次仍须在电脑上批准 [y/N] '))};
}
async function temporary(server,ask,line) {
  line('在手机的电脑对话中打开「对话操作 → 连接与权限」。');
  const code=(await ask('输入手机上的 8 位编号，直接回车返回 ')).trim().toLowerCase();
  if(!code) return;
  const lookup=()=>{
    if(!/^[0-9a-f]{8}$/.test(code)) return;
    const hits=server.devices().filter(d=>d.id.slice(0,8)===code);
    if(hits.length===1) return hits[0];
  };
  const target=lookup();
  if(!target) {line('没有唯一匹配的手机。请在原手机上核对完整编号。');return;}
  line('手机「'+safe(target.name)+'」 · '+code+'  项目 '+safe(server.grant.cwd));
  line(warning);
  line('每次启动终端都需要电脑批准。关闭服务或停用终端会清除本次许可。');
  if(!yes(await ask('允许这部手机临时申请终端？[y/N] '))) return;
  if(lookup()?.id!==target.id) {line('设备已变化，请重新核对。');return;}
  server.allowTerminal(target.id);
  line('已允许申请。请在手机「连接与权限」中点「刷新电脑能力」。');
}
async function menu(server,ask,line,install) {
  try {
    const manager=server.terminal;
    if(!manager.available) {
      const needsPackage=manager.reason==='dependency' && typeof install==='function';
      if(manager.reason!=='disabled') line(describe(manager.reason));
      if(needsPackage && !await install()) return;
      line('启动项目  '+safe(server.grant.cwd));
      line(warning);
      line('已授权的手机可重新申请。其他已配对手机可以单独临时授权。');
      if(!yes(await ask('本次允许手机申请交互式终端？[y/N] '))) return;
      let enabled=server.enableTerminal();
      if(!enabled.available && enabled.reason==='dependency' && !needsPackage && typeof install==='function') {
        line(describe(enabled.reason));
        if(!await install()) return;
        enabled=server.enableTerminal();
      }
      if(!enabled.available) {line(describe(enabled.reason));return;}
      line('终端已启用。输入 t 再选 a 临时授权已有手机，输入 p 配对新手机。');
      return;
    }
    const devices=server.devices();
    const jobs=manager.list().filter(active);
    const owner=job=>{
      const phone=devices.find(item=>item.id===job.deviceId);
      return '手机「'+safe(phone?.name || '已撤销')+'」 · '+job.deviceId.slice(0,8);
    };
    if(!jobs.length) line('暂无终端申请。输入 p 为新配对的手机授权。');
    jobs.forEach((job,i)=>line((i+1)+'. '+owner(job)+' · 终端 '+job.terminalId.slice(0,8)+' · '+
      (job.state==='pending'?'等待批准':'运行中')));
    const choice=(await ask((jobs.length?'输入编号查看申请或停止终端，':'')+
      'a 临时授权已有手机，off 停用全部终端，直接回车返回 ')).trim().toLowerCase();
    if(choice==='a') return await temporary(server,ask,line);
    if(choice==='off') {
      if(yes(await ask('停用会关闭全部终端，清除临时许可和未用的终端邀请。继续？[y/N] '))) {
        await server.disableTerminal();
        line('终端已停用。助手对话和文件授权保持原样。');
      }
      return;
    }
    if(!/^[1-9]\d*$/.test(choice)) return;
    const job=jobs[Number(choice)-1];
    if(!job) return;
    const code=job.terminalId.slice(0,8);
    line(owner(job)+' · 终端 '+code+' · '+job.cols+'×'+job.rows);
    if(job.state==='pending') {
      line('启动项目  '+safe(server.grant.cwd));
      line(warning);
      const answer=await ask('核对手机与项目。输入 '+code+' 只批准这一次，直接回车拒绝 ');
      if(answer.trim().toLowerCase()!==code) return manager.deny(job.terminalId);
      // 等待输入期间可能有新请求。只处理刚显示的申请，不重新按下标取值。
      return await manager.approve(job.terminalId);
    }
    if(yes(await ask('关闭这个终端？正在运行的任务可能中断 [y/N] '))) {
      return await manager.stop(job.terminalId);
    }
  } catch(e) {
    if(e?.name==='AbortError') throw e;
    line(describe(e?.code));
  }
}
module.exports={active,describe,warning,progress,invitation,menu};
