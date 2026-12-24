import test from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {invoke,respond,tools} from '../app/src/main/assets/dsh-startup/douya-mcp.mjs';

test('工具集只通过本机接口操作，列出能力时不扫描手机',async()=>{
  const calls=[];
  const io={browser:async (method,args)=>{calls.push([method,args]);return {clientId:'hidden',ok:true,result:{authorized:false}};},
    files:async()=>({ok:true,result:{readAllowed:true,writeAllowed:false}}),
    control:async()=>{throw Error('不可用');}};
  const value=await invoke('status',{},io);
  assert.deepEqual(calls,[['status',{}]]);
  assert.match(value.content[0].text,/authorized.*false/);
  assert.doesNotMatch(JSON.stringify(value),/hidden/);
  assert.match(value.content[0].text,/writeAllowed.*false/);
  assert.ok(tools.every(t=>t.inputSchema.additionalProperties===false));
  for(const name of ['browser_view','browser_action','android_screen','android_click','shared_files'])assert.ok(tools.some(t=>t.name===name));
});

test('工具清单与调用权限分离，不能通过查看接口执行或转交身份', async()=>{
  let calls=0;
  const io={browser:async()=>{calls++;return {ok:false,error:'control_revoked'};}};
  for(const [name,args] of [
    ['browser_view',{action:'click'}],['browser_action',{action:'request_control'}],
    ['browser_action',{action:'navigate',clientId:'x'}],['android_click',{id:'../../screen'}],
    ['shared_files',{action:'delete',path:'/phone'}],['command',{code:'id'}],
  ]){
    const result=await invoke(name,args,io);
    assert.equal(result.isError,true);
  }
  assert.equal(calls,0);
  const denied=await invoke('browser_action',{action:'navigate',url:'https://example.org/'},io);
  assert.equal(denied.isError,true);
  assert.match(denied.content[0].text,/control_revoked/);
  assert.equal(calls,1);
});
test('错误文本不外传；手机操作仅向已授权的受控套接字转交',async()=>{
  const io={control:async args=>{assert.deepEqual(args,['click','0000000000000001']);return {ok:true};},
    browser:async()=>{throw Error('synthetic-private-data');}};
  assert.equal((await invoke('android_click',{id:'0000000000000001'},io)).isError,undefined);
  const failed=await invoke('browser_view',{action:'tabs'},io);
  assert.equal(failed.isError,true);
  assert.doesNotMatch(JSON.stringify(failed),/synthetic-private/);
  assert.equal(await respond({jsonrpc:'2.0',method:'notifications/initialized'},io),null);
  assert.equal((await respond({jsonrpc:'2.0',id:2,method:'bogus'},io)).error.code,-32601);
});
test('以标准输入输出完成初始化、工具枚举和无权限探测',async()=>{
  const child=spawn(process.execPath,['app/src/main/assets/dsh-startup/douya-mcp.mjs'],{env:{LANG:'C.UTF-8'}});
  const stream=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  try{
    for(const [id,method,params] of [[0,'initialize',{protocolVersion:'2025-06-18'}],[1,'tools/list',{}],[2,'tools/call',{name:'status',arguments:{}}]]){
      child.stdin.write(JSON.stringify({id,method,jsonrpc:'2.0',params})+'\n');
      const packet=JSON.parse((await stream.next()).value);
      assert.equal(packet.id,id);
      assert.ok(packet.result);
      if(id===1)assert.equal(packet.result.tools.length,tools.length);
      if(id===2)assert.match(packet.result.content[0].text,/unavailable/);
    }
  }finally{child.stdin.end();child.kill();}
});
