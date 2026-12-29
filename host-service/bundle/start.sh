#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# 只在本进程使用同一目录下的运行时，既不搜索系统 Node 也不写入用户的 shell 配置。
set -eu
unset CDPATH NODE_OPTIONS NODE_PATH NODE_V8_COVERAGE NODE_COMPILE_CACHE NODE_REDIRECT_WARNINGS NODE_INSPECT_RESUME_ON_START
unset NODE_DEBUG NODE_DEBUG_NATIVE NODE_REPL_HISTORY NODE_TLS_REJECT_UNAUTHORIZED
case "$0" in */*) cd -P -- "${0%/*}/" ;; esac
base=$(pwd -P)
runtime="$base/runtime/bin/node"
failure() {
  printf '%s\n' "$1" >&2
  if [ -t 0 ]; then
    printf '按回车键关闭。' >&2
    read -r response || true
  fi
  exit 1
}
# Linux 文件管理器选择“运行”时可能没有终端。只在本次桌面操作中打开已有终端，不经 shell 拼接命令。
if [ "${0##*/}" = start.sh ] && [ "$#" -eq 0 ] && [ ! -t 0 ] &&
   [ -z "${DOUYA_TERMINAL_OPENED:-}" ] && [ -n "${DISPLAY:-}${WAYLAND_DISPLAY:-}" ]; then
  export DOUYA_TERMINAL_OPENED=1
  for terminal in /usr/bin/x-terminal-emulator /usr/bin/konsole /usr/bin/xterm; do
    if [ -x "$terminal" ]; then exec "$terminal" -e "$base/start.sh"; fi
  done
  if [ -x /usr/bin/gnome-terminal ]; then exec /usr/bin/gnome-terminal -- "$base/start.sh"; fi
fi
unset DOUYA_TERMINAL_OPENED
if [ ! -x "$runtime" ] || [ ! -f "$base/host-service/portable.cjs" ]; then
  failure '请完整解压豆芽电脑端，保留 runtime 目录及可执行权限。'
fi
exec "$runtime" --no-global-search-paths --require "$base/host-service/portable.cjs" "$base/host-service/host.cjs" "$@"
