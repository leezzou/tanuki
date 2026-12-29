#!/bin/sh
# 仅在本窗口运行。版本检查不继承电脑专用渠道。
set -eu
case "$0" in */*) cd -P -- "${0%/*}/" ;; esac
export PATH="$PATH:/opt/homebrew/bin:/usr/local/bin"
checkDouyaNode() (
  unset DOUYA_ANTHROPIC_API_KEY DOUYA_ANTHROPIC_MODEL DOUYA_ANTHROPIC_BASE_URL
  unset DOUYA_GEMINI_API_KEY DOUYA_GEMINI_MODEL DOUYA_GEMINI_BASE_URL
  node "$@"
)
nodeHelp() {
  printf '%s\n' '请到 https://nodejs.org/ 下载并安装 Node.js 长期支持版（至少 22.13）。' \
    '安装后关闭当前窗口，重新打开豆芽电脑端。按回车键关闭。'
  read -r reply || true
  exit 1
}
if ! command -v node >/dev/null 2>&1; then
  printf '%s\n' '没有找到 Node.js。'
  nodeHelp
fi
if ! checkDouyaNode -e "var v=process.versions.node.split('.');process.exit(+v[0]>22 || +v[0]===22 && +v[1]>=13 ? 0 : 1)" 2>/dev/null; then
  printf '%s\n' '当前 Node.js 版本过低或无法运行。'
  checkDouyaNode --version 2>/dev/null || true
  nodeHelp
fi
if [ -f ./host-service/host.cjs ]; then cd ./host-service; fi
node ./host.cjs || { printf '%s\n' '按回车键关闭。'; read -r reply || true; exit 1; }
