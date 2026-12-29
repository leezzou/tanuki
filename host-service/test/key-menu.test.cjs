// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { PassThrough } = require('node:stream');
const { randomUUID } = require('node:crypto');
const { store, observe } = require('../key-store.cjs');
const { menu, terminal, enabled } = require('../key-menu.cjs');
const model = 'gemini-2.5-flash';
const key = 'synthetic-' + randomUUID();

test('电脑专用授权与通用账号隔离，停用或删除后无隐式回退，改模型立即使旧授权失效', async () => {
  const env = {
    ANTHROPIC_API_KEY: 'personal', GEMINI_API_KEY: 'personal', GOOGLE_API_KEY: 'personal',
    DOUYA_ANTHROPIC_API_KEY: key, DOUYA_ANTHROPIC_MODEL: 'claude-sonnet-4-6',
  };
  const claude = store(env, 'CLAUDE');
  const prior = claude.current();
  const gemini = store(env, 'GEMINI');
  assert.equal(env.DOUYA_ANTHROPIC_API_KEY, undefined);
  assert.equal(env.DOUYA_ANTHROPIC_MODEL, undefined);
  assert.equal(prior.model, 'claude-sonnet-4-6');
  assert.equal(gemini.current(), null);
  const seen = [];
  const detach = observe(env, id => seen.push(id));
  await gemini.add({ key, model });
  const first = gemini.current();
  assert(!JSON.stringify([first, gemini.list(), gemini]).includes(key));
  assert.throws(() => gemini.add({ key, model, base: 'http://service.example' }));
  assert.throws(() => gemini.add({ key: 'ya29.' + key, model }));
  assert.throws(() => gemini.edit('other'));
  assert.equal(first, gemini.current());
  await gemini.add({ key: 'second-' + key, model });
  assert(first.signal.aborted);
  assert.throws(() => first.key);
  const second = gemini.current();
  await gemini.remove(1);
  assert.equal(second, gemini.current());
  await gemini.edit('gemini-2.5-pro');
  assert(second.signal.aborted);
  assert.equal(gemini.current().model, 'gemini-2.5-pro');
  await gemini.add({ key, model });
  await gemini.remove(3);
  assert.equal(gemini.current(), null);
  assert.equal(gemini.list().length, 1);
  assert.equal(claude.current(), prior);
  assert(!prior.signal.aborted);
  assert.deepEqual(seen, Array(5).fill('GEMINI'));
  detach();
  await claude.remove(1);
  assert.equal(store(env, 'CLAUDE').current(), null);
  assert.equal(seen.length, 5);
});

test('菜单在展示端点和模型后确认授权，不显示密钥，用户可取消、切换、停用和删除', async t => {
  const before = process.env;
  t.after(() => { process.env = before; });
  process.env = { ANTHROPIC_AUTH_TOKEN: 'never-use', GEMINI_API_KEY: 'never-use' };
  const ids = ['CLAUDE', 'GEMINI'];
  const wallet = store(process.env, 'GEMINI');
  const transcript = [];
  async function choose(value, ...answers) {
    const ui = {
      ask: async prompt => { transcript.push(prompt); return answers.shift(); },
      secret: async () => value,
      print: line => transcript.push(line),
    };
    assert.equal(enabled(ids, ui), true);
    assert.equal(enabled(['CODEX'], ui), false);
    assert.equal(enabled(ids, {}), false);
    await menu(ids, ui, true);
    assert.equal(answers.length, 0);
    assert(!transcript.join('\n').includes(key));
  }
  await choose(key, '2', model, '', 'n');
  assert(!wallet.current());
  await choose(key, '2', model, '', 'y');
  await choose('other-' + key, '2', 'a', model, 'https://gateway.example/custom', 'y');
  assert.equal(wallet.current().base, 'https://gateway.example/custom');
  assert(transcript.some(line => line.includes('自定义服务')));
  await choose('', '2', '1', 'n');
  assert.equal(wallet.current().base, 'https://gateway.example/custom');
  await choose('', '2', '1', 'y');
  assert.equal(wallet.current().key, key);
  await choose('', '2', 'm', 'gemini-2.5-pro', 'y');
  assert.equal(wallet.current().model, 'gemini-2.5-pro');
  await choose('', '2', '0', 'y');
  assert(!wallet.current());
  await choose('', '2', '2', 'y');
  await choose('', '2', 'd', '2', 'y');
  assert(!wallet.current());
  assert(!store(process.env, 'CLAUDE').current());
});

test('TTY 输入密钥不回显，不保留历史，多行粘贴不代替确认，退出恢复终端', async () => {
  const ac = new AbortController();
  const input = new PassThrough();
  const output = new PassThrough();
  let transcript = '';
  output.on('data', data => { transcript += data.toString('utf8'); });
  assert.throws(() => terminal(input, output, ac.signal));
  input.isTTY = output.isTTY = true;
  input.setRawMode = on => { input.isRaw = on; };
  const { dialog, ask, secret } = terminal(input, output, ac.signal);
  assert(input.isRaw);
  const visible = ask('编号 ');
  input.write('2\r');
  assert.equal(await visible, '2');
  const hidden = secret();
  input.write('误输入\x15');
  input.write(key + 'X');
  input.write('\x7f\r');
  assert.equal(await hidden, key);
  const twice = secret();
  input.write(key + '\ry\r');
  await assert.rejects(twice);
  const confirm = ask('确认 ');
  input.write('n\r');
  assert.equal(await confirm, 'n');
  const cancelled = secret();
  input.write(key + '\x03');
  await assert.rejects(cancelled, { name: 'AbortError' });
  assert(!input.isRaw);
  assert(!transcript.includes(key));
  assert.deepEqual(dialog.history, []);
});
