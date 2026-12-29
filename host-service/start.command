#!/bin/sh
# 仅在本窗口运行。找不到 Node.js 时给出安装入口。
set -eu
case "$0" in */*) cd -P -- "${0%/*}/" ;; esac
export PATH="$PATH:/opt/homebrew/bin:/usr/local/bin"
if ! command -v node >/dev/null 2>&1; then
  printf '%s\n' '请先从 https://nodejs.org 安装 Node.js 长期支持版，然后重新打开。'
  read -r reply || true
  exit 1
fi
if [ -f ./host-service/host.cjs ]; then cd ./host-service; fi
node ./host.cjs || { printf '%s\n' '按回车键关闭。'; read -r reply || true; exit 1; }
