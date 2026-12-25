#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
TANUKI_PROOT="$PWD/.build/sources/termux-proot"
TANUKI_COMMIT=b27d81a68d765f3462e807f4a14e01a03f8e89ea
[ "$(git -C "$TANUKI_PROOT" rev-parse HEAD)" = "$TANUKI_COMMIT" ]
[ "$(shasum -a 256 .build/downloads/talloc.tar.gz | awk '{print $1}')" = dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd ]
mkdir -p artifacts/sources/native .build
cp docs/ARTIFACTS.md artifacts/README.md
TANUKI_STAGE="$(mktemp -d "$PWD/.build/native-source-package.XXXXXX")"
trap 'rm -rf "$TANUKI_STAGE"' EXIT
mkdir -p "$TANUKI_STAGE/.build/sources/termux-proot" "$TANUKI_STAGE/runtime/patches" "$TANUKI_STAGE/app/src/main/cpp" "$TANUKI_STAGE/licenses"
# 仅复制固定公开提交中的路径，内容使用实际参与构建的源码（包含本地补丁）。
while IFS= read -r -d '' path; do
  mkdir -p "$TANUKI_STAGE/.build/sources/termux-proot/$(dirname "$path")"
  cp -Pp "$TANUKI_PROOT/$path" "$TANUKI_STAGE/.build/sources/termux-proot/$path"
done < <(git -C "$TANUKI_PROOT" ls-tree -r --name-only -z "$TANUKI_COMMIT")
# 最小公开Git元数据保留固定HEAD与版本核验能力。
# 不复制开发者的配置、远端、索引、钩子或引用日志。
TANUKI_BUNDLE_GIT="$TANUKI_STAGE/.build/sources/termux-proot/.git"
mkdir -p "$TANUKI_BUNDLE_GIT/objects/pack" "$TANUKI_BUNDLE_GIT/refs/tags"
printf '%s\n' "$TANUKI_COMMIT" > "$TANUKI_BUNDLE_GIT/HEAD"
printf '%s\n' "$TANUKI_COMMIT" > "$TANUKI_BUNDLE_GIT/refs/tags/v5.1.107.101"
printf '[core]\nrepositoryformatversion = 0\nbare = false\nfilemode = true\n' > "$TANUKI_BUNDLE_GIT/config"
if [ -f "$TANUKI_PROOT/.git/shallow" ]; then cp "$TANUKI_PROOT/.git/shallow" "$TANUKI_BUNDLE_GIT/shallow"; fi
printf '%s\n' "$TANUKI_COMMIT" | git -C "$TANUKI_PROOT" pack-objects --revs "$TANUKI_BUNDLE_GIT/objects/pack/pack" >/dev/null
git -C "$TANUKI_STAGE/.build/sources/termux-proot" read-tree "$TANUKI_COMMIT"
tar -xzf .build/downloads/talloc.tar.gz -C "$TANUKI_STAGE/.build/sources"
cmp .build/sources/talloc-2.4.3/talloc.c "$TANUKI_STAGE/.build/sources/talloc-2.4.3/talloc.c"
cmp .build/sources/talloc-2.4.3/talloc.h "$TANUKI_STAGE/.build/sources/talloc-2.4.3/talloc.h"
cp runtime/build-native-runtime.sh runtime/build-tawcroot.py runtime/build-direct.py "$TANUKI_STAGE/runtime/"
python3 -B runtime/build-direct.py --sources "$TANUKI_STAGE/direct"
(cd "$TANUKI_STAGE/direct" && shasum -a 256 -c SHA256SUMS >/dev/null)
cp runtime/patches/proot-exitkill.patch "$TANUKI_STAGE/runtime/patches/"
cp app/src/main/cpp/supervisor.c app/src/main/cpp/project_files.c "$TANUKI_STAGE/app/src/main/cpp/"
cp runtime/build-project-files.sh "$TANUKI_STAGE/runtime/"
cp -R app/src/main/cpp/douya-root "$TANUKI_STAGE/app/src/main/cpp/"
cp LICENSE THIRD_PARTY_NOTICES "$TANUKI_STAGE/"
cp -R licenses/. "$TANUKI_STAGE/licenses/"
cat > "$TANUKI_STAGE/NATIVE-SOURCE-README.txt" <<'README'
只解压到全新目录。在 Apple Silicon macOS 设置 ANDROID_SDK_ROOT 指向含 NDK 27.2.12479018 的 SDK，
再运行 bash runtime/build-native-runtime.sh。完整对应的 PRoot/talloc 源码和补丁已包含。
项目文件工具用 bash runtime/build-project-files.sh <Android NDK 目录> <输出目录> 单独构建。
同一脚本构建豆芽的管理组件。app/src/main/cpp/douya-root 包含适配 DroidSpaces 的全部源码和修改说明。
tawcroot 为 MIT 组件，首次按构建脚本固定版本联网下载并校验。SDK/JDK 需自行提供。

Direct 在 Ubuntu 外独立加载 ARM64 版 GNU C Library 2.44。执行
python3 -B runtime/build-direct.py out/direct-arm64
会下载并验证 Termux Pacman 的 glibc-2.44-0-aarch64.pkg.tar.xz，只提取八个原始库文件。
库、归档和签名的固定散列见该脚本。许可证和第三方署名见 licenses/direct/ 和 THIRD_PARTY_NOTICES。
本附件不包含 Android 设备数据、签名私钥或上游编译环境。

在 direct/ 目录下执行 sha256sum -c SHA256SUMS 可核对以下材料。
  glibc-2.44.tar.xz 为 GNU 原始发布件，附带 .sig 签名。
  glibc-packages/ 包含 termux-pacman/glibc-packages 的 glibc 配方、全部补丁、附加源码及工作流。
  版本 c2b00b9e5c58d87f548b1793149d389f48bf9bc5 与包记录的时间 2026-08-14 18:30:01 UTC 一致。
  termux-packages/ 包括 termux/termux-packages 的构建脚本、NDK 补丁及公开验签密钥。
  上游工作流未记录实际拉取的构建工具版本。此处固定当时的 8b342428bda24fac9495e9221b6bc3a9dc062f7e。
  不能保证不同公共工具链、依赖仓库和构建镜像生成的字节完全相同。

包和源码签名复核（在 direct/ 中运行，需 gpgv 和网络）
  gpgv --keyring "$PWD/termux-packages/packages/termux-keyring/termux-pacman.gpg" \
    glibc-2.44-0-aarch64.pkg.tar.xz.sig ../.build/downloads/glibc-2.44-0-aarch64.pkg.tar.xz
  curl -fsSL --proto '=https' https://ftp.gnu.org/gnu/gnu-keyring.gpg -o gnu-keyring.gpg
  gpgv --keyring "$PWD/gnu-keyring.gpg" glibc-2.44.tar.xz.sig glibc-2.44.tar.xz
签名密钥指纹分别为 998DE27318E867EA976BA877389CEED64573DFCA 和 FD19E6D31B192EE4DC63EAD3DC2B16215ED5412A。

重新编译可使用独立的 Linux 构建机和上游 CGCT 环境。先阅读 glibc-packages/.github/workflows/build.yml。
在 direct/ 新建工作副本，使用固定脚本替代 get-build-package.sh 对浮动分支的下载。
  cp -a glibc-packages rebuild
  cp -a termux-packages/{build-package.sh,clean.sh,scripts,ndk-patches} rebuild/
  cd rebuild
  mkdir -p packages root-packages x11-packages
  TERMUX_BUILDER_IMAGE_NAME=ghcr.io/termux/package-builder-cgct ./scripts/run-docker.sh \
    ./build-package.sh -I -a aarch64 --format pacman --library glibc gpkg/glibc
依赖工具和 Linux 头文件会按上游配置联网获取；gpkg/glibc/build.sh 指定了同一 GNU 源码及其 SHA-256。
如需对个人版本使用自行修改的库，从重编的 ARM64 包中取出 runtime/build-direct.py 所列文件。
在完整应用源码中更新 runtime/build-direct.py 的包来源、大小和各项散列，再构建和签名自己的 APK。
README
# 不携带打包者的登录名、数字身份、时间戳或macOS扩展属性。
TANUKI_STAGE="$TANUKI_STAGE" python3 - <<'PY'
import gzip
import os
from pathlib import Path
import tarfile


def public_metadata(info):
    info.uid = info.gid = 0
    info.uname = info.gname = "root"
    info.mtime = 0
    info.pax_headers = {}
    return info


output = Path("artifacts/sources/native/Tanuki-native-corresponding-sources.tar.gz")
with output.open("wb") as stream:
    with gzip.GzipFile(filename="", mode="wb", fileobj=stream, mtime=0) as compressed:
        with tarfile.open(fileobj=compressed, mode="w", format=tarfile.PAX_FORMAT) as archive:
            archive.add(os.environ["TANUKI_STAGE"], arcname=".", filter=public_metadata)
PY
(cd artifacts/sources/native && shasum -a 256 Tanuki-native-corresponding-sources.tar.gz > native-source-SHA256SUMS)
printf '%s\n' 'artifacts/sources/native/Tanuki-native-corresponding-sources.tar.gz'
