'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
// 在正式入口读取设置前核对随包运行时。启动方式不改变主机身份、默认授权和本机审批。
const fs = require('node:fs');
const path = require('node:path');
try {
  const root = path.resolve(__dirname, '..', 'runtime');
  const win = process.platform === 'win32';
  const node = path.join(root, win ? 'node.exe' : 'bin/node');
  const npm = path.join(root, win ? 'node_modules/npm' : 'lib/node_modules/npm');
  const origin = JSON.parse(fs.readFileSync(path.join(root, 'origin.json'), 'utf8'));
  const info = JSON.parse(fs.readFileSync(path.join(npm, 'package.json'), 'utf8'));
  if (origin.platform !== process.platform || origin.arch !== process.arch ||
      origin.version !== process.versions.node || info.name !== 'npm' || info.version !== origin.npm ||
      !fs.statSync(path.join(npm, 'bin/npm-cli.js')).isFile() ||
      fs.realpathSync.native(node) !== fs.realpathSync.native(process.execPath)) throw Error();
  const bin = path.dirname(process.execPath);
  if (bin.includes(path.delimiter)) {
    console.error('请将豆芽电脑端放在路径不含“' + path.delimiter + '”的本地文件夹。');
    process.exit(2);
  }
  // 供已有助手的 /usr/bin/env node 和用户批准的安装使用。不会写入系统或用户 PATH。
  const existing = (process.env.PATH || '').split(path.delimiter).filter(entry => path.isAbsolute(entry));
  process.env.PATH = [...new Set([bin, ...existing])].join(path.delimiter);
} catch {
  console.error('豆芽运行文件不完整或版本不匹配。请重新下载适合这台电脑的版本，完整解压到新目录。');
  process.exit(2);
}
