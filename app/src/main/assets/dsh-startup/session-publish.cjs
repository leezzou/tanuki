'use strict';

// DSH 的 JSONL 持久化先同步一个临时文件，再 link(tmp, final)，最后删除临时名。
// Android 私有目录常拒绝 link。对这个已知的提交操作，使用同目录的排他重命名，
// 使最终文件在三个运行器之间都是可移植的普通文件。不要模拟通用的硬链接语义。
const fs = require('node:fs/promises');
const { constants } = require('node:fs');
const path = require('node:path').posix;
const { getSystemErrorName } = require('node:util');
const { syncBuiltinESMExports } = require('node:module');

function sessionPair(home, source, destination) {
  if (typeof home !== 'string' || !home.startsWith('/') || home === '/' ||
      typeof source !== 'string' || typeof destination !== 'string' ||
      !destination.startsWith(home + '/sessions/') || path.normalize(destination) !== destination ||
      destination.includes('\0') || path.dirname(source) !== path.dirname(destination)) return false;
  const parts = destination.slice(home.length + 10).split('/');
  if (parts.length !== 3 || parts.some(part => !part || part === '.' || part === '..')) return false;
  const match = /^session(?:\.v[1-9]\d*)?(\.jsonl(?:\.zstd)?)$/.exec(parts[2]);
  if (!match) return false;
  if (source.startsWith(destination + '.')) return /^[0-9a-f]{12}\.tmp$/.test(source.slice(destination.length + 1));
  const name = path.basename(source);
  return source === path.join(path.dirname(destination), name) &&
    /^session\.migration\.[0-9a-f]{16}\.jsonl(?:\.zstd)?\.tmp$/.test(name) && name.endsWith(match[1] + '.tmp');
}

function failure(code) {
  return Object.assign(new Error(code + ': 会话记录提交失败'), {code, syscall: 'renameat2'});
}

function install(publish = require('./session-publish.node')) {
  const link = fs.link;
  fs.link = async function(source, destination) {
    if (!sessionPair(process.env.DSH_HOME, source, destination)) return link(source, destination);
    const parent = path.dirname(destination);
    if (await fs.realpath(parent) !== parent || !(await fs.lstat(source)).isFile()) throw failure('EACCES');
    const dir = await fs.open(parent, constants.O_DIRECTORY | constants.O_NOFOLLOW | constants.O_RDONLY);
    try {
      const err = publish(dir.fd, path.basename(source), path.basename(destination));
      if (err !== 0) throw failure(getSystemErrorName(-err));
    } finally {
      await dir.close();
    }
  };
  syncBuiltinESMExports();
}

module.exports = {install, sessionPair};
