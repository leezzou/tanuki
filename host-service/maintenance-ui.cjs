'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 只有电脑终端调用本模块。提示词、手机提交的字段和安装器输出不能充当确认。
const {maintainedAgents,managedStatus}=require('./maintenance.cjs');
const {check}=require('./protocol.cjs');

const labels={CODEX:'Codex',CLAUDE:'Claude Code',PI:'Pi'};
const states={
  pending:'等待电脑确认',installing:'正在获取并安装官方包',verifying:'正在核对版本',
  activating:'正在启用',ready:'已就绪',denied:'已拒绝',cancelled:'已取消',expired:'申请已过期',failed:'未完成',
};
const hints={
  forbidden:'授权已失效',busy:'另一次安装仍在进行，完成后请重新确认',conflict:'状态已变化，请重新查看',
  cancelled:'操作已取消',stale:'已安装的版本发生变化，请重新申请',not_found:'找不到这次申请',
  npm_missing:'请安装包含 npm 的 Node.js',node_version:'请更新电脑上的 Node.js',unsupported:'此平台或助手暂不支持',
  registry:'无法获取官方包清单，请检查电脑网络',install_failed:'安装未完成，请检查电脑网络和 npm 版本',
  invalid_package:'官方包内容未通过校验',invalid_version:'官方程序未通过版本检测',downgrade:'已阻止降级',
  storage:'无法写入专用目录',no_space:'磁盘空间不足',timeout:'操作超时，请检查电脑网络',
  unavailable:'专用副本无法确认，请检查电脑安装',capacity:'等待确认的申请过多，请先处理',
};
const describe=code=>Object.hasOwn(hints,code)?hints[code]:'无法完成操作，请刷新后重试';
const active=job=>['pending','installing','verifying','activating'].includes(job.state);
const subject=job=>(job.action==='install'?'安装 ':'更新 ')+labels[job.agentId]+
  (job.previousVersion?' '+job.previousVersion:'');
const source=(job,devices)=>{
  if (!job.deviceId) return '本机';
  const row=devices.find(d=>d.id===job.deviceId);
  // 名称由手机提供，不能把它作为身份依据。显示本机分配的标识以区分同名手机。
  const name=(row?.name || '已撤销设备').replace(/[\p{Zl}\p{Zp}「」]/gu,' ');
  return '手机「'+name+'」 · '+job.deviceId.slice(0,8);
};

function progress(job,line) {
  if (job.state==='pending' && !job.deviceId) return;
  const owner=job.deviceId?'手机 '+job.deviceId.slice(0,8):'本机';
  const state=job.state==='ready' && job.version===job.previousVersion?'已是最新版本':states[job.state];
  const suffix=job.state==='pending'?'，输入 m 查看申请':
    job.code && job.code!=='cancelled'?' · '+describe(job.code):'';
  line('\n'+owner+' · '+subject(job)+' · '+state+(job.version?' '+job.version:'')+
    ' · '+Math.floor(job.elapsedMs/1000)+' 秒'+suffix);
}

async function review(manager,job,devices,ask,line) {
  line(source(job,devices)+' · '+subject(job)+' · 服务专用副本');
  line('通过 npm 官方仓库获取最新稳定版。新对话优先使用它，已启动的助手与系统安装保持原样。');
  if (job.deviceId) {
    // 确认绑定刚刚显示的申请，收到后续申请时不会改变此处的目标。
    const code=job.jobId.slice(0,6);
    const answer=await ask('输入 '+code+' 仅批准本次申请，直接回车拒绝 ');
    if (answer.trim().toLowerCase()!==code) return manager.deny(job.jobId);
  } else {
    const answer=await ask('确认'+subject(job)+'？[y/N] ');
    if (!['y','yes','是'].includes(answer.trim().toLowerCase())) return manager.deny(job.jobId);
  }
  return manager.approve(job.jobId);
}

async function local(manager,root,agents,ask,line,{agentId,action,wait=false}={}) {
  const options=maintainedAgents.filter(id=>agents.includes(id))
    .map(id=>({id,...managedStatus(root,id)}));
  if (!agentId) {
    if (!options.length) { line('当前助手或平台不支持安装。'); return; }
    options.forEach(({id,maintainable,managedVersion},i)=>line((i+1)+'. '+labels[id]+' · '+
      (!maintainable?'专用副本异常':managedVersion?'更新专用副本 '+managedVersion:'安装专用副本')));
    const text=(await ask('选择助手编号，直接回车返回 ')).trim();
    if (!/^[1-9]\d*$/.test(text)) return;
    agentId=options[Number(text)-1]?.id;
    if (!agentId) return;
  }
  const row=options.find(o=>o.id===agentId);
  check(row?.maintainable,'unavailable');
  action ??= row.managedVersion?'update':'install';
  if (action==='update' && !row.managedVersion) {
    line('还没有专用副本。请运行 node host.cjs --install '+agentId);
    return;
  }
  if (action==='install' && row.managedVersion) {
    line('专用副本已安装 '+row.managedVersion+'。如需更新，请运行 node host.cjs --update '+agentId);
    return;
  }
  const job=manager.requestLocal(agentId,action);
  const decision=await review(manager,job,[],ask,line);
  return wait?manager.wait(decision.jobId):decision;
}

async function menu(server,root,ask,line) {
  const manager=server.maintenance;
  try {
    const devices=server.devices();
    const recent=manager.list().reverse();
    const work=recent.filter(active);
    for (const job of recent.filter(j=>!active(j)).slice(0,3)) progress(job,line);
    work.forEach((job,i)=>line((i+1)+'. '+source(job,devices)+' · '+subject(job)+' · '+states[job.state]));
    const key=(await ask((work.length?'输入编号查看申请或取消任务，':'')+
      'i 本机安装或更新，直接回车返回 ')).trim().toLowerCase();
    if (key==='i') return await local(manager,root,server.grant.agents,ask,line);
    if (!/^[1-9]\d*$/.test(key)) return;
    const job=work[Number(key)-1];
    if (!job) return;
    if (job.state==='pending') return await review(manager,job,devices,ask,line);
    const text=await ask('取消'+source(job,devices)+'的'+subject(job)+'？[y/N] ');
    if (['y','yes','是'].includes(text.trim().toLowerCase())) manager.cancel(job.jobId);
  } catch (e) {
    if (e?.name==='AbortError') throw e;
    line(describe(e?.code));
  }
}

module.exports={active,progress,menu,local,describe};
