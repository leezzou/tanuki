#!/usr/bin/env python3
"""提取 Direct 专用的 ARM64 Android 兼容 glibc。只读取已验证的归档，绝不执行包内脚本。"""
import argparse
import hashlib
import io
from pathlib import Path
import subprocess
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PKG = "glibc-2.44-0-aarch64.pkg.tar.xz"
BINARY = (PKG, "https://sync.termux-pacman.dev/gpkg/aarch64/" + PKG,
          9888168, "8725a20d85fa35a094cf092286295668fd5292247128c4bb8101585ba063799c")
PREFIX = "data/data/com.termux/files/usr/glibc/lib/"
LIBRARIES = {
    "ld-linux-aarch64.so.1": "ca4af7c4022222bb405b0b601d818506ea608a2242f3cce43bd0b56b71f94530",
    "libc.so.6": "cb7b001c0d4030119eb9010ae2d747fcbc51108cfb1e0940fa78618d78dc9ae9",
    "libdl.so.2": "9c8504547ea2ae94146760551135ae49b19659ee3f6d913c1f2f055695a7fce7",
    "libm.so.6": "6e070086457ddc46e8fbbd2ed11a63bb0a394e9eeb41bbfbe1825aa286f9cbb1",
    "libpthread.so.0": "adf2a3b38694cdd6b8e6c08f56a64786420cb20d736ceece48c3871147357ff2",
    "libresolv.so.2": "490093f15e8f6a5966e89f61c01887657ababeb154b755c48d91a6e2ab9888f2",
    "librt.so.1": "a941a6c9eb45597c47597e7711e8cd24b039eb488f20337d2a96e35c22daf327",
    "libutil.so.1": "652a19f51c45f7ce9b9cf73dfd7527bf4fe3129934898a6374db6f83042768ff",
}

GLIBC = ("glibc-2.44.tar.xz", "https://ftp.gnu.org/gnu/libc/glibc-2.44.tar.xz", 20620544,
         "37f600f2bef3c5e8300147059568b2a2e40a7ad6ccc65ce942556d49429cc667")
SIGNATURES = (
    (PKG + ".sig", BINARY[1] + ".sig", 438, "bea17f4875adfa91bb81dbaff3cf3820e9a32ac41ae8f206338b69dc261586c6"),
    (GLIBC[0] + ".sig", GLIBC[1] + ".sig", 870, "44aabe605a02a56959bab51b92d985945db66dbd0117debe3d741252b2133ec6"),
)
# 配方版本与包的构建时间都为 2026-08-14 18:30:01 UTC。
RECIPE = "c2b00b9e5c58d87f548b1793149d389f48bf9bc5"
# 上游 get-build-package.sh 拉取浮动分支，此处固定当时最近的构建工具提交。
BUILDER = "8b342428bda24fac9495e9221b6bc3a9dc062f7e"
RECIPE_SHA256 = "2dbc1e032192c0270e65b82826be3a0c9e8a1289aa2f38a2895c91c179015c1e"
KEY = "packages/termux-keyring/termux-pacman.gpg"


def verify(path, size, digest):
    if path.is_symlink() or not path.is_file() or path.stat().st_size != size:
        raise ValueError(f"Direct 依赖路径或大小不符：{path.name}")
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f"Direct 依赖 SHA-256 不符：{path.name}")
    return data


def acquire(name, url, size, digest):
    downloads = ROOT / ".build/downloads"
    downloads.mkdir(parents=True, exist_ok=True)
    if downloads.resolve() != downloads:
        raise ValueError("Direct 缓存目录不能为符号链接")
    cache = downloads / name
    if cache.exists() or cache.is_symlink():
        return verify(cache, size, digest)
    print(f"下载 Direct 依赖 {name}（{size} 字节）", flush=True)
    with tempfile.TemporaryDirectory(dir=downloads) as scratch:
        path = Path(scratch) / name
        subprocess.run(["curl", "-fL", "--proto", "=https", "--proto-redir", "=https", "--retry", "2",
                        "--connect-timeout", "20", "--max-time", "300", "--max-filesize", str(size),
                        "-o", path, url], check=True)
        data = verify(path, size, digest)
        path.replace(cache)
        return data


def libraries(data, expected=LIBRARIES):
    names = {PREFIX + name: name for name in expected}
    found = {}
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:xz") as archive:
        for member in archive:
            name = names.get(member.name)
            if not name:
                continue
            if name in found or not member.isfile() or not 64 <= member.size <= 4 * 1024 * 1024:
                raise ValueError(f"Direct 库重复、类型或大小错误：{name}")
            content = archive.extractfile(member).read()
            # ELF64 小端、ET_DYN、EM_AARCH64。
            if content[:6] != b"\x7fELF\x02\x01" or content[16:20] != b"\x03\x00\xb7\x00":
                raise ValueError(f"Direct 库不是 ARM64：{name}")
            if hashlib.sha256(content).hexdigest() != expected[name]:
                raise ValueError(f"Direct 库 SHA-256 不符：{name}")
            found[name] = content
    if found.keys() != expected.keys():
        raise ValueError("Direct 库不完整")
    return found


def write_libraries(output, files):
    if output.is_symlink() or output.exists() and not output.is_dir():
        raise ValueError("Direct 输出目录被重定向")
    output.mkdir(parents=True, exist_ok=True)
    if any(f.name not in files or f.is_symlink() or not f.is_file() for f in output.iterdir()):
        raise ValueError("Direct 输出目录存在额外的文件或链接")
    with tempfile.TemporaryDirectory(dir=output.parent) as scratch:
        for name, content in files.items():
            stage = Path(scratch) / name
            stage.write_bytes(content)
            stage.replace(output / name)


def copy_project(output, repo, commit, size, digest, files, folders):
    project = repo.split("/")[1]
    url = f"https://codeload.github.com/{repo}/tar.gz/{commit}"
    data = acquire(f"{project}-{commit[:8]}.tar.gz", url, size, digest)
    folder = output / project
    root = f"{project}-{commit}/"
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as archive:
        for item in archive:
            if not item.name.startswith(root) or item.isdir():
                continue
            name = item.name[len(root):]
            if name not in files and not name.startswith(folders):
                continue
            if any(part in ("", "..", ".") for part in name.split("/")):
                raise ValueError("Direct 依赖源码路径非法")
            path = folder / name
            path.parent.mkdir(parents=True, exist_ok=True)
            if item.issym() and name == "scripts/bin/apt-compare-versions" and item.linkname == "../updates/utils/termux_pkg_is_update_needed.sh":
                path.symlink_to(item.linkname)
                continue
            if not item.isfile():
                raise ValueError(f"Direct 依赖源码类型不允许：{name}")
            with path.open("xb") as target:
                target.write(archive.extractfile(item).read())
            path.chmod(0o755 if item.mode & 0o111 else 0o644)
    if any(not (folder / name).is_file() for name in files):
        raise ValueError(f"Direct 构建脚本不完整：{project}")


def write_sources(output):
    # 原样保存 GNU 发布归档和上游签名。配方和工具只复制构建相关目录，不执行任何下载内容。
    output.mkdir(parents=True, exist_ok=False)
    for entry in (GLIBC, *SIGNATURES):
        (output / entry[0]).write_bytes(acquire(*entry))
    copy_project(output, "termux-pacman/glibc-packages", RECIPE, 261442,
                 "bd0b6885222ad27702acbb9109dc0f0e944d8f9f1a847e58166051a598f9c72d",
                 {"LICENSE.md", "repo.json", "get-build-package.sh", ".github/workflows/build.yml",
                  "gpkg/glibc/build.sh", "gpkg/linux-api-headers/build.sh"},
                 ("gpkg/glibc/", "gpkg/linux-api-headers/"))
    copy_project(output, "termux/termux-packages", BUILDER, 10095820,
                 "c5582cd759fb2fc04ec1b735b58cd5df62f1332fc84380c4c27752055e6d6214",
                 {"LICENSE.md", "build-package.sh", "clean.sh", "scripts/run-docker.sh", KEY},
                 ("scripts/", "ndk-patches/"))
    recipe = (output / "glibc-packages/gpkg/glibc/build.sh").read_bytes()
    if hashlib.sha256(recipe).hexdigest() != RECIPE_SHA256 or GLIBC[3].encode() not in recipe:
        raise ValueError("Direct 软件包与 GNU 源码版本不一致")
    verify(output / "termux-packages" / KEY, 1765, "a0d57f1458ff789b5b524159b56aa76439f995b5131fa643080084fff4e7ac5a")
    with (output / "SHA256SUMS").open("w") as checksums:
        for path in sorted(output.rglob("*")):
            if path.is_file() and not path.is_symlink() and path.name != "SHA256SUMS":
                checksums.write(f"{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.relative_to(output)}\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--sources", action="store_true", help="把原版 GNU 归档、构建脚本、补丁和两份签名写入新目录")
    args = parser.parse_args()
    if args.sources:
        write_sources(args.output)
        print("Direct 的 GNU 源码与 Android 补丁均已校验")
    else:
        write_libraries(args.output, libraries(acquire(*BINARY)))
        print(f"Direct ARM64 已核验 {PKG}，提取 {len(LIBRARIES)} 个库")
