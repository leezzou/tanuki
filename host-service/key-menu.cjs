// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const { PassThrough } = require('node:stream');
const { createInterface } = require('node:readline/promises');
const { store, supported } = require('./key-store.cjs');

// 普通输入使用原生行编辑。密钥字节不交给 readline，禁用历史并要求 TTY 已关闭回显。
// 仅接收当前问题的一行，粘贴进来的额外行不能成为下一次确认。
function terminal(input, output, signal) {
  if (!input.isTTY || !output.isTTY || typeof input.setRawMode !== 'function') throw Error('interactive_only');
  const keyboard = new PassThrough();
  keyboard.setRawMode = enabled => input.setRawMode(enabled);
  const dialog = createInterface({ input: keyboard, output, terminal: true, historySize: 0 });
  let hidden, waiting = false;
  const end = () => dialog.close();
  const data = chunk => {
    const bytes = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    if (bytes.includes(3) || bytes.includes(4)) return end();
    if (hidden) return hidden.read(bytes);
    if (!waiting) return;
    const stop = bytes.findIndex(value => value === 10 || value === 13);
    keyboard.write(stop < 0 ? bytes : bytes.subarray(0, stop + 1));
    if (stop >= 0) waiting = false;
  };
  input.on('data', data);
  input.once('end', end);
  dialog.once('close', () => {
    input.removeListener('data', data);
    input.removeListener('end', end);
    input.pause();
    hidden?.cancel();
    keyboard.destroy();
  });
  async function ask(question, until) {
    waiting = true;
    // 下载完成时只撤销这一行的取消提示，保留原服务的对话和退出信号。
    try { return await dialog.question(question, { signal: until ? AbortSignal.any([signal, until]) : signal }); }
    finally { waiting = false; }
  }
  function secret() {
    if (!input.isRaw || waiting || hidden || signal.aborted) throw Error('interactive_only');
    const buf = Buffer.alloc(4096);
    let length = 0, invalid = false;
    return new Promise((resolve, reject) => {
      function finish(cancel = false) {
        const key = cancel || invalid ? '' : buf.toString('ascii', 0, length);
        buf.fill(0);
        hidden = undefined;
        output.write('\n');
        if (cancel) reject(Object.assign(Error('cancelled'), { name: 'AbortError' }));
        else if (invalid) reject(Error('invalid_request'));
        else resolve(key);
      }
      hidden = {
        cancel: () => finish(true),
        read(bytes) {
          for (const [i, byte] of bytes.entries()) {
            if (byte === 10 || byte === 13) {
              if (bytes.subarray(i + 1).some(n => n !== 10 && n !== 13)) invalid = true;
              finish();
              return;
            }
            if (byte === 21) { length = 0; invalid = false; buf.fill(0); }
            else if (byte === 8 || byte === 127) { if (length) buf[--length] = 0; }
            else if (byte >= 33 && byte <= 126 && length < buf.length) buf[length++] = byte;
            else invalid = true;
          }
        },
      };
      output.write('API Key（输入不显示，直接回车取消） ');
    });
  }
  return { dialog, ask, secret };
}

const label = { CLAUDE: 'Claude Code', GEMINI: 'Gemini CLI' };
function summary(row) {
  return (row.model || 'Claude Code 默认模型') + ' · ' + (row.official ? '官方 API' : row.origin);
}

async function menu(agents, ui, running = false) {
  const allowed = agents.filter(supported);
  if (!allowed.length || !ui.secret) return;
  const ask = async text => (await ui.ask(text)).trim();
  const yes = async text => /^[yY]$/.test(await ask(text + ' [y/N] '));
  const { print } = ui;
  print('电脑专用 API Key · 只在本次进程保留');
  let id = allowed[0];
  if (allowed.length > 1) {
    allowed.forEach((agent, i) => print((i + 1) + ' ' + label[agent]));
    const choice = await ask('助手编号（回车返回） ');
    if (!/^[12]$/.test(choice)) return;
    id = allowed[Number(choice) - 1];
  }
  const name = label[id];
  const wallet = store(process.env, id);
  const rows = wallet.list();
  const current = rows.find(row => row.selected);
  function warn(enabling = true) {
    if (!running) return;
    if (current) print('将中断 ' + name + ' 当前任务，原会话不会改用其他 Key。');
    if (enabling) print('已授权这款助手的手机可在新会话使用启用的渠道。');
  }
  const modelInput = () => ask(id === 'CLAUDE' ?
    'Claude 模型 ID（回车用 CLI 默认） ' : 'Gemini 模型 ID（如 gemini-2.5-flash） ');
  try {
    print(name + (current ? ' · 已启用 #' + current.number : ' · 未启用'));
    for (const row of rows) print('#' + row.number + ' ' + summary(row));
    let op = 'a';
    if (rows.length) {
      print('a 新增    d 删除' + (current ? '    m 更换模型    0 停用' : ''));
      op = (await ask('输入编号切换，或输入操作（回车返回） ')).toLowerCase();
      if (!op) return;
    }
    if (op === 'a') {
      if (rows.length >= 12) return print('已保存 12 个渠道，请先删除一个。');
      const model = await modelInput();
      const base = await ask('API 根地址（回车用官方地址） ');
      const key = await ui.secret();
      if (!key) return;
      const data = { key, model, base };
      const row = wallet.preview(data);
      print(name + ' · ' + summary(row));
      if (!row.official) print('自定义服务将收到密钥和对话，请核对地址。');
      warn();
      if (!await yes('新增并启用这个渠道？')) return;
      await wallet.add(data);
    } else if (op === 'd') {
      const value = await ask('删除哪个编号？ ');
      const row = rows.find(r => String(r.number) === value);
      if (!row) return;
      if (row.selected) warn(false);
      if (!await yes('删除 #' + row.number + (row.selected ? ' 并停用此助手？' : '？'))) return;
      await wallet.remove(row.number);
      print('已删除 #' + row.number + '。');
    } else if (op === 'm' && current) {
      const model = await modelInput();
      if (model === current.model) return;
      warn();
      if (!await yes('确认更换 #' + current.number + ' 的模型？')) return;
      await wallet.edit(model);
    } else if (op === '0' && current) {
      warn(false);
      if (!await yes('暂时停用 ' + name + '？')) return;
      await wallet.select(0);
    } else {
      const row = rows.find(r => String(r.number) === op);
      if (!row || row.selected) return;
      print(name + ' · ' + summary(row));
      warn();
      if (!await yes('切换到 #' + row.number + '？')) return;
      await wallet.select(row.number);
    }
    const selected = wallet.list().find(row => row.selected);
    print(name + (selected ? ' · 已启用 #' + selected.number + ' · ' + summary(selected) : ' · 已停用'));
    if (running && (current?.number !== selected?.number || op === 'm')) {
      print(selected ? '请在手机重新检测助手，并新建对话。' : '已暂停这款助手，请在手机重新检测。');
    }
  } catch (error) {
    if (error.name === 'AbortError') throw error;
    print('无法保存，请核对专用 API Key、完整模型 ID 和 API 根地址。');
  }
}

const enabled = (agents, ui) => Boolean(ui.secret) && agents.some(supported);
function review(config, ui) {
  const agents = config.agents.filter(supported);
  let available = 0;
  for (const id of agents) {
    const row = store(process.env, id).list().find(r => r.selected);
    if (row) available++;
    ui.print(label[id] + ' · ' + (row ? summary(row) : '未配置，按 k 添加专用 API Key'));
  }
  // 记住的启动范围不包含上一次密钥。纯对话模式下没有可用渠道时留在设置页。
  return Boolean(agents.length && !available && agents.length === config.agents.length &&
    !(agents.includes('CLAUDE') && config.permissions.includes('install')));
}

module.exports = { terminal, menu, enabled, review };
