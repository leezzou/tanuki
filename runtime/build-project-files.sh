#!/usr/bin/env bash
# 独立构建宿主工作区工具，不依赖 PRoot、Root 守护进程或 Ubuntu。
set -euo pipefail
case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo '此主机不支持 Android NDK 构建' >&2; exit 1 ;;
esac
tools="$1/toolchains/llvm/prebuilt/$host/bin"
target="$2/arm64-v8a/libdouya-project.so"
mkdir -p "$(dirname "$target")"
"$tools/aarch64-linux-android26-clang" -std=gnu11 -O2 -fPIC -shared \
  -fstack-protector-strong -D_FORTIFY_SOURCE=2 -fvisibility=hidden -Wall -Wextra -Werror \
  -Wl,-soname,libdouya-project.so,-z,noexecstack,-z,relro,-z,now,-z,max-page-size=16384,--build-id=sha1 \
  app/src/main/cpp/project_files.c -o "$target"
"$tools/llvm-strip" "$target"
