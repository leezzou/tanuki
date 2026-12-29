#!/bin/bash
# 两个独立的 CI 作业使用同一份官方 Linux SDK 摘要，下载成功后才向后续步骤提供路径。
set -euo pipefail
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
cd "$RUNNER_TEMP"
curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 \
  https://storage.googleapis.com/flutter_infra_release/releases/stable/linux/flutter_linux_3.50.4-stable.tar.xz \
  -o flutter.tar.xz
echo '42e2c5ae1fb14b1653570b17d5f7b30d11cc3fb412d03e695ef8150bb8abf468  flutter.tar.xz' | sha256sum -c -
tar -xJf flutter.tar.xz
rm flutter.tar.xz
echo "FLUTTER_ROOT=$RUNNER_TEMP/flutter" >> "$GITHUB_ENV"
