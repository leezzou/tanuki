'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 仅在 CI 新建的临时 HOME 中模拟用户确认，使用和普通用户完全相同的固定包、验证与原生加载路径。
const path=require('node:path');
const {privateDir,storageRoot}=require('../identity.cjs');
const {offer}=require('../terminal-install.cjs');
const {probe}=require('../terminal-runtime.cjs');

async function installPty(env,verify) {
  const root=storageRoot();
  verify(env.CI==='true' && process.env.HOME===env.HOME && path.dirname(root)===env.HOME);
  const fixture=privateDir(root);
  let prompts=0;
  const installed=await offer({
    ask:async question=>{
      if(++prompts===1) return 'y';
      const challenge=/\b[a-f0-9]{8}\b/.exec(question);
      verify(prompts===2 && challenge);
      return challenge[0];
    },line:()=>{},
  });
  verify(installed && prompts===2 && probe(fixture).available);
  return fixture;
}
module.exports={installPty};
