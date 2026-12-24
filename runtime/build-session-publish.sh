#!/usr/bin/env bash
# 只为客体 Node 构建稳定 ABI 扩展。禁止把 Android 运行库或绝对构建路径带入 Ubuntu。
set -euo pipefail
case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo '此主机不支持 Android NDK 构建' >&2; exit 1 ;;
esac
tools="$1/toolchains/llvm/prebuilt/$host/bin"
target="$2/dsh-startup/session-publish.node"
mkdir -p "$(dirname "$target")"
"$tools/clang" --target=aarch64-linux-gnu -fuse-ld=lld -O2 -fPIC -ffreestanding \
  -fno-stack-protector -fvisibility=hidden -Wall -Wextra -Werror -shared -nostdlib \
  -Wl,--build-id=none,-z,noexecstack,-z,relro,-z,now,-z,max-page-size=16384 \
  app/src/main/cpp/session_publish.c -o "$target"
"$tools/llvm-strip" "$target"
if "$tools/llvm-readelf" -d "$target" | grep -q NEEDED; then
  echo '会话扩展不得引入运行库依赖' >&2
  exit 1
fi
