// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// 一份专用授权只属于当前电脑进程和指定助手。手机消息、启动记忆和子进程都拿不到它。
const catalogs = new WeakMap();
const defaults = {
  CLAUDE: 'https://api.anthropic.com',
  GEMINI: 'https://generativelanguage.googleapis.com',
};
const supported = id => Object.hasOwn(defaults, id);
function requireValue(ok) {
  if (!ok) throw Object.assign(new Error('unavailable'), { code: 'unavailable' });
}

function details(id, input, env) {
  const key = input.key;
  const model = input.model || '';
  const raw = input.base || defaults[id];
  requireValue(!env.NODE_DEBUG && !env.NODE_DEBUG_NATIVE && typeof key === 'string' &&
    /^[!-~]{1,4096}$/.test(key) && !/^(?:ya29\.|1\/\/|sk-ant-(?:oat|ort|sid|admin)|bearer\b|eyJ[^.]+\.)/i.test(key));
  if (id === 'GEMINI') requireValue(key.length >= 8 && !/^sk-ant-/i.test(key));
  requireValue(typeof raw === 'string' && raw.length <= 2048 &&
    /^https?:\/\/[a-zA-Z0-9.[\]:-]+(?:\/[a-zA-Z0-9._/-]*)?$/.test(raw) && !/\/\.{1,2}(?:\/|$)/.test(raw));
  let url;
  try { url = new URL(raw); } catch { requireValue(false); }
  requireValue(url.hostname && !url.username && !url.password && url.port !== '0');
  if (url.protocol === 'http:') {
    requireValue(['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname));
    if (url.hostname === 'localhost') url.hostname = '127.0.0.1';
  }
  const prefix = url.pathname.replace(/\/+$/, '');
  const base = url.origin + (id === 'GEMINI' ? prefix.replace(/\/v1beta$/, '') : prefix.replace(/\/v1$/, ''));
  requireValue(id === 'GEMINI' ? !/\/models(?:\/|$)/.test(raw) : !base.endsWith('/v1/messages'));
  requireValue(!base.endsWith(id === 'GEMINI' ? '/v1beta' : '/v1'));
  requireValue(typeof model === 'string' && (id === 'GEMINI' ?
    /^gemini-[A-Za-z\d][A-Za-z\d._-]{0,119}$/.test(model) :
    !model || /^claude-[A-Za-z\d][A-Za-z\d._-]{0,119}$/.test(model)));
  requireValue(key.length < 8 || (!raw.includes(key) && !model.includes(key)));
  return { key, model, base };
}

function session(env) {
  if (!catalogs.has(env)) catalogs.set(env, { stores: new Map(), listeners: new Set() });
  return catalogs.get(env);
}

function observe(env, listener) {
  const pool = session(env);
  pool.listeners.add(listener);
  return () => pool.listeners.delete(listener);
}

function store(env, id) {
  requireValue(supported(id));
  const { stores, listeners } = session(env);
  if (stores.has(id)) return stores.get(id);
  const profiles = new Map();
  let next = 1;
  let active = 0;
  let controller, permit;
  function activate(number) {
    const old = controller;
    active = number;
    controller = new AbortController();
    const signal = controller.signal;
    const profile = profiles.get(number);
    permit = profile ? Object.freeze(Object.defineProperty({
      model: profile.model, base: profile.base, signal,
    }, 'key', { get() { requireValue(!signal.aborted); return profile.key; } })) : null;
    // 先失效旧票据，再回收进程。已在读取的响应和等待第二个请求的回环也会收到中断。
    old?.abort();
  }
  function describe(profile) {
    return { model: profile.model, origin: new URL(profile.base).origin, official: profile.base === defaults[id] };
  }
  function select(number, replace = false) {
    requireValue(number === 0 || profiles.has(number));
    if (!replace && active === number) return;
    activate(number);
    return Promise.all([...listeners].map(listener => listener(id)));
  }

  // 延续原有无界面专用入口。只在首次读取时消费，不查询通用变量、项目或个人 CLI。
  const prefix = id === 'CLAUDE' ? 'DOUYA_ANTHROPIC_' : 'DOUYA_GEMINI_';
  const read = name => {
    const key = prefix + name;
    const value = env[key];
    delete env[key];
    return value;
  };
  const supplied = { key: read('API_KEY'), base: read('BASE_URL'), model: read('MODEL') };
  if (supplied.key) {
    try { profiles.set(next, details(id, supplied, env)); next++; }
    catch { /* 不记录或回显原始输入。 */ }
    finally { supplied.key = supplied.base = supplied.model = undefined; }
  }
  activate(profiles.size);
  const value = Object.freeze({
    current: () => permit,
    list: () => Array.from(profiles, ([number, profile]) => ({
      number, selected: active === number, ...describe(profile),
    })),
    preview: data => describe(details(id, data, env)),
    add(data) {
      const profile = details(id, data, env);
      for (const [number, old] of profiles) {
        if (profile.key === old.key && profile.model === old.model && profile.base === old.base)
          return select(number);
      }
      requireValue(profiles.size < 12);
      const number = next++;
      profiles.set(number, profile);
      return select(number);
    },
    edit(model) {
      const old = profiles.get(active);
      requireValue(old);
      if (old.model === model) return;
      profiles.set(active, details(id, { ...old, model }, env));
      old.key = '';
      return select(active, true);
    },
    select: number => select(number),
    remove(number) {
      const old = profiles.get(number);
      requireValue(old);
      old.key = '';
      profiles.delete(number);
      if (active === number) return select(0);
    },
  });
  stores.set(id, value);
  return value;
}

module.exports = { store, supported, observe };
