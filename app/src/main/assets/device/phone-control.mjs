#!/usr/bin/env node
// 仅调用已在手机上手动授权的本机套接字。一次调用对应一次屏幕确认。
import { readFile } from 'node:fs/promises';
import { createConnection } from 'node:net';
import { pathToFileURL } from 'node:url';

export function parseAction(args) {
  if (args.length === 1 && args[0] === 'screen') return 'screen';
  if (args.length === 2 && args[0] === 'click' && /^[a-f0-9]{16}$/.test(args[1])) return args.join(' ');
  throw new Error('invalid_request');
}

export async function run(args) {
  const action = parseAction(args);
  const address = await readFile(new URL('./control-address', import.meta.url), 'utf8');
  if (!/^tanuki-control-[a-f0-9-]{36}$/.test(address)) throw new Error('control_unavailable');
  return new Promise((resolve, reject) => {
    const client = createConnection({path: '\0' + address});
    let text = '';
    const timer = setTimeout(() => client.destroy(new Error('timeout')), 25000);
    client.setEncoding('utf8');
    client.on('connect', () => client.write(action + '\n'));
    client.on('error', reject);
    client.on('data', chunk => {
      text += chunk;
      if (text.length > 131072) client.destroy(new Error('response_too_large'));
    });
    client.on('close', () => {
      clearTimeout(timer);
      try { resolve(JSON.parse(text)); } catch { reject(new Error('control_unavailable')); }
    });
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const value = await run(process.argv.slice(2));
    console.log(JSON.stringify(value));
    if (value.error) process.exitCode = 1;
  } catch {
    console.error('手机协助不可用。请在豆芽中选择本机助手，限时授权目标应用并确认操作。');
    process.exitCode = 1;
  }
}
