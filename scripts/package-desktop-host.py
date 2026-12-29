#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""从已有便携源码包和固定的 Node.js 官方包生成独立桌面附件。需要 Python 3.9+。"""
import argparse
import hashlib
import http.client
import io
import json
import os
from pathlib import Path
import re
import ssl
import stat
import sys
import tarfile
import tempfile
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
BUNDLE = ROOT / "host-service" / "bundle"
SYSTEMS = {"macos": ("darwin", "tar.gz"), "windows": ("win", "zip"), "linux": ("linux", "tar.xz")}
TARGETS = tuple(f"{system}-{cpu}" for system in SYSTEMS for cpu in ("x64", "arm64"))
PREFIX = "Douya-Host/"
BLOCK = 1024 * 1024


def require(ok, text):
    if not ok:
        raise ValueError(text)


def progress(text):
    print(text, flush=True)


def read_lock():
    lock = json.loads((BUNDLE / "node-lock.json").read_text("utf8"))
    for key in ("version", "npm"):
        require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", lock[key]), "版本字段有误")
    require(set(lock["archives"]) == set(TARGETS), "平台清单不完整")
    for target, archive in lock["archives"].items():
        system, cpu = target.split("-")
        platform, suffix = SYSTEMS[system]
        name = f"node-v{lock['version']}-{platform}-{cpu}.{suffix}"
        require(archive["file"] == name and 0 < archive["bytes"] < 96 * BLOCK, "包名或长度有误")
        for field in ("sha256", "node256"):
            require(re.fullmatch("[a-f0-9]{64}", archive[field]), "摘要字段有误")
    for field in ("sums256", "signed256"):
        require(re.fullmatch("[a-f0-9]{64}", lock[field]), "官方清单摘要有误")
    require(re.fullmatch("[A-F0-9]{40}", lock["signer"]), "签名密钥指纹有误")
    return lock


def cache_file(cache, version, name, digest, size, offline):
    """只连固定官网且不跟随重定向。已缓存的内容每次仍检查长度和摘要。"""
    dest = cache / name
    require(not dest.is_symlink(), "缓存不能是符号链接")
    if dest.exists():
        require(dest.is_file() and (dest.stat().st_size == size if size else dest.stat().st_size <= BLOCK),
                f"缓存长度有误，移开后再试 {name}")
        checksum = hashlib.sha256()
        with dest.open("rb") as source:
            for chunk in iter(lambda: source.read(BLOCK), b""):
                checksum.update(chunk)
        require(checksum.hexdigest() == digest, f"缓存校验失败，移开后再试 {name}")
        progress(f"复用已校验的 {name}")
        return dest
    require(not offline, f"离线缓存缺少 {name}")
    started = time.monotonic()
    progress(f"下载 {name}")
    con = http.client.HTTPSConnection("nodejs.org", timeout=90, context=ssl.create_default_context())
    try:
        con.request("GET", f"/dist/v{version}/{name}", headers={"Accept-Encoding": "identity"})
        response = con.getresponse()
        require(response.status == 200 and response.getheader("Content-Encoding") in (None, "identity"),
                f"官网响应异常 HTTP {response.status}")
        length = int(response.getheader("Content-Length", "0"))
        limit = size or BLOCK
        require(0 <= length <= limit and (not length or not size or length == size), "官方文件长度不符")
        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            staged = Path(tmp) / name
            total = mark = 0
            checksum = hashlib.sha256()
            with staged.open("xb") as output:
                for chunk in iter(lambda: response.read(BLOCK), b""):
                    total += len(chunk)
                    require(total <= limit, "下载超出允许长度")
                    checksum.update(chunk)
                    output.write(chunk)
                    if total >= mark or total == size:
                        progress(f"{name}  {total}/{size or length or '?'} 字节  {time.monotonic()-started:.1f} 秒")
                        mark = total + 8 * BLOCK
            require((not size or total == size) and (not length or total == length)
                    and checksum.hexdigest() == digest, f"官方文件校验失败 {name}")
            os.replace(staged, dest)
    finally:
        con.close()
    return dest


def official_sums(cache, lock, offline):
    version = lock["version"]
    base = cache / ("v" + version)
    require(not base.is_symlink(), "禁止使用链接缓存")
    base.mkdir(parents=True, exist_ok=True)
    listing = cache_file(base, version, "SHASUMS256.txt", lock["sums256"], 0, offline)
    # 锁文件更新时离线核验发布签名。日常打包不依赖 GnuPG，固定校验已验签清单及签名原文的完整字节。
    signed = cache_file(base, version, "SHASUMS256.txt.asc", lock["signed256"], 0, offline)
    require(listing.read_bytes() in signed.read_bytes(), "签名正文与官方清单不符")
    rows = listing.read_text("ascii").splitlines()
    for name in lock["archives"].values():
        require(rows.count(name["sha256"] + "  " + name["file"]) == 1, "上游清单与固定摘要不符")
    return base, listing


# 与便携源码包的边界独立核对。新增服务文件时须显式加入，不能把测试目录或本机配置装进去。
KIT = {"LICENSE", "THIRD_PARTY_NOTICES", "README.md", "start.cmd", "start.command", "scripts/douya-ssh.mjs"}
KIT.update("host-service/" + name for name in """
host.cjs protocol.cjs identity.cjs access.cjs adapters.cjs service.cjs sessions.cjs session-store.cjs
files.cjs FILES.md SESSIONS.md maintenance.cjs maintenance-ui.cjs MAINTENANCE.md startup-profile.cjs lan-presence.cjs
native-assistants.cjs opencode-assistant.cjs gemini-assistant.cjs key-store.cjs key-menu.cjs desktop-update.cjs first-connect.cjs release.json
qwen-approval.json NATIVE-ASSISTANTS.md terminal.cjs terminal-runtime.cjs terminal-ui.cjs
terminal-install.cjs TERMINAL.md
""".split())


def checkout(path):
    file = ROOT / path
    require(file.is_file() and file.resolve() == file and 0 < file.stat().st_size <= 2 * BLOCK,
            f"缺少源码或来源异常 {path}")
    return file.read_bytes()


def check_stamp(data):
    message = "电脑端版本标记不完整，请用同一渠道重新生成便携包"
    require(0 < len(data) <= 512, message)

    def unique(pairs):
        row = dict(pairs)
        require(len(row) == len(pairs), message)
        return row

    try:
        row = json.loads(data.decode("utf-8"), object_pairs_hook=unique)
    except ValueError as exc:
        raise ValueError(message) from exc
    part = r"(?:0|[1-9][0-9]{0,7})"
    require(isinstance(row, dict) and set(row) == {"schemaVersion", "version", "channel"}
            and type(row["schemaVersion"]) is int and row["schemaVersion"] == 1
            and isinstance(row["version"], str) and re.fullmatch(rf"{part}\.{part}\.{part}", row["version"])
            and row["channel"] in ("workspacecheck", "production"), message)


def load_kit(kit):
    require(not kit.is_symlink() and kit.is_file() and kit.stat().st_size <= 10 * BLOCK, "请提供普通便携源码包")
    files = {}
    with zipfile.ZipFile(kit) as source:
        entries = source.infolist()
        require(len(entries) == len(KIT) and {f.filename for f in entries} == {PREFIX + f for f in KIT},
                "便携包清单不符，请重新生成同一版本")
        for item in entries:
            require(0 < item.file_size <= 2 * BLOCK and stat.S_ISREG(item.external_attr >> 16),
                    "便携包包含无效文件")
            name = item.filename[len(PREFIX):]
            relative = "host-service/" + name if name in ("README.md", "start.cmd", "start.command") else name
            if name == "host-service/release.json":
                require(item.file_size <= 512, "电脑端版本标记超过长度限制")
                data = source.read(item)
                check_stamp(data)
            else:
                data = source.read(item)
                require(checkout(relative) == data, f"便携包与本次源码不一致 {relative}")
            if name not in ("start.cmd", "start.command"):
                files[name] = data
    return files


class Package:
    def __init__(self, archive, target):
        self.archive = archive
        self.root = f"Douya-Host-{target}/"
        self.hashes = {}
        self.names = set()
        self.directories = 0
        if target.startswith("linux-"):
            # 部分系统默认 umask 为 002。显式保留终端编译器要求的不可组写头文件目录权限。
            info = zipfile.ZipInfo(self.root + "runtime/include/node/")
            info.create_system = 3
            info.external_attr = (0o40755 << 16) | 0x10
            self.archive.writestr(info, b"")
            self.directories += 1

    def copy(self, name, source, size, executable=False):
        parts = name.split("/")
        require(all(part not in ("", ".", "..") and part == part.rstrip(" .") for part in parts) and
                not re.search(r'[\x00-\x1f\x7f:<>?|*"\\]', name) and name.casefold() not in self.names,
                "归档路径无效或重复")
        require(0 <= size < 192 * BLOCK, "解压文件尺寸异常")
        self.names.add(name.casefold())
        info = zipfile.ZipInfo(self.root + name)
        info.create_system = 3
        info.compress_type = zipfile.ZIP_DEFLATED
        info.external_attr = (0o100755 if executable else 0o100644) << 16
        checksum = hashlib.sha256()
        total = 0
        with self.archive.open(info, "w") as output:
            for block in iter(lambda: source.read(BLOCK), b""):
                total += len(block)
                require(total <= size, "文件超出声明长度")
                checksum.update(block)
                output.write(block)
        require(total == size, "文件不完整")
        self.hashes[name] = checksum.hexdigest()

    def write(self, name, data, executable=False):
        self.copy(name, io.BytesIO(data), len(data), executable)

    def finish(self):
        listing = "".join(f"{self.hashes[f]}  {f}\n" for f in sorted(self.hashes))
        self.write("SHA256SUMS", listing.encode("utf8"))


def runtime_files(package, archive, target, lock):
    """按固定前缀流式复制普通文件。永不将上游路径解压到构建主机。"""
    system, cpu = target.split("-")
    platform, suffix = SYSTEMS[system]
    prefix = archive.name.removesuffix("." + suffix) + "/"
    windows = system == "windows"
    node = "node.exe" if windows else "bin/node"
    npm = ("node_modules" if windows else "lib/node_modules") + "/npm/"
    required = {node, "LICENSE", npm + "bin/npm-cli.js", npm + "package.json", npm + "LICENSE"}
    # 与 terminal-install.cjs 的 linuxTools 核对项一致。原包中完整 OpenSSL 开发树不参与终端编译。
    headers = {"include/node/" + name for name in ("node_version.h", "node_api.h", "node_api_types.h",
                                                  "js_native_api.h", "js_native_api_types.h")} if system == "linux" else set()
    required.update(headers)

    def take(path, size, regular, read):
        if not path.startswith(prefix):
            return
        name = path[len(prefix):]
        keep = name in (node, "LICENSE") or name.startswith(npm) or name in headers
        if not keep:
            return
        require(regular, "运行时中有无法安全复制的链接或设备文件")
        if name in required:
            require(size > 0, "运行时缺少完整文件")
            required.remove(name)
        with read() as source:
            if name == npm + "package.json":
                data = source.read()
                meta = json.loads(data)
                require(meta["name"] == "npm" and meta["version"] == lock["npm"], "npm 版本与锁定项不符")
                package.write("runtime/" + name, data)
            else:
                package.copy("runtime/" + name, source, size, name == node)

    if windows:
        with zipfile.ZipFile(archive) as zf:
            for item in zf.infolist():
                if not item.is_dir():
                    regular = stat.S_IFMT(item.external_attr >> 16) in (0, stat.S_IFREG)
                    take(item.filename, item.file_size, regular, lambda: zf.open(item))
    else:
        with tarfile.open(archive, "r:*") as tf:
            for item in tf:
                if not item.isdir():
                    take(item.name, item.size, item.isfile(), lambda: tf.extractfile(item))
    require(not required, "运行时缺少必要文件 " + ", ".join(sorted(required)))
    data = lock["archives"][target]
    require(package.hashes["runtime/" + node] == data["node256"], "运行程序摘要不符")
    manifest = dict(platform="win32" if windows else platform, arch=cpu, version=lock["version"],
                    npm=lock["npm"], url=f"https://nodejs.org/dist/v{lock['version']}/{archive.name}",
                    sha256=data["sha256"], bytes=data["bytes"], node256=data["node256"],
                    sums256=lock["sums256"], signed256=lock["signed256"], signer=lock["signer"])
    package.write("runtime/origin.json", (json.dumps(manifest, sort_keys=True, indent=2) + "\n").encode("ascii"))


def build(target, files, lock, cache, sums, dest, offline):
    started = time.monotonic()
    data = lock["archives"][target]
    source = cache_file(cache, lock["version"], data["file"], data["sha256"], data["bytes"], offline)
    progress(f"组装 {target}")
    output = dest / f"douya-host-{target}.zip"
    require(not output.is_symlink() and (not output.exists() or output.is_file()), "输出路径冲突")
    system = target.split("-")[0]
    launcher = {"macos": "start.command", "linux": "start.sh", "windows": "start.cmd"}[system]
    with tempfile.TemporaryDirectory(dir=dest) as tmp:
        staged = Path(tmp) / output.name
        with zipfile.ZipFile(staged, "x") as result:
            package = Package(result, target)
            for name, payload in sorted(files.items()):
                package.write(name, payload)
            launch = "start.cmd" if system == "windows" else "start.sh"
            script = checkout("host-service/bundle/" + launch).replace(b"\r\n", b"\n")
            package.write(launcher, script.replace(b"\n", b"\r\n") if system == "windows" else script, True)
            package.write("host-service/portable.cjs", checkout("host-service/bundle/portable.cjs"))
            package.write("PORTABLE.md", checkout("host-service/bundle/PORTABLE.md"))
            package.write("runtime/SHASUMS256.txt", sums.read_bytes())
            package.write("runtime/SHASUMS256.txt.asc", (cache / "SHASUMS256.txt.asc").read_bytes())
            runtime_files(package, source, target, lock)
            package.finish()
        with zipfile.ZipFile(staged) as result:
            require(len(result.infolist()) == len(package.hashes) + package.directories and result.testzip() is None, "归档复查失败")
        os.replace(staged, output)
    progress(f"{output.name}  {output.stat().st_size} 字节  {time.monotonic()-started:.1f} 秒")
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kit", required=True, type=Path, help="已核对的同版 douya-host.zip")
    parser.add_argument("--cache", required=True, type=Path, help="专用缓存，按 Node.js 版本隔离")
    parser.add_argument("--output", required=True, type=Path, help="输出目录")
    parser.add_argument("--platform", choices=(*TARGETS, "all"), default="all")
    parser.add_argument("--offline", action="store_true", help="只复用已校验缓存，缺少文件则失败")
    args = parser.parse_args()
    lock = read_lock()
    files = load_kit(args.kit)
    for path in (args.cache, args.output):
        require(not path.is_symlink(), "不允许输出到符号链接")
        path.mkdir(parents=True, exist_ok=True)
    cache, sums = official_sums(args.cache, lock, args.offline)
    for target in TARGETS if args.platform == "all" else (args.platform,):
        build(target, files, lock, cache, sums, args.output, args.offline)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, tarfile.TarError, zipfile.BadZipFile, http.client.HTTPException) as exc:
        print(f"电脑端打包失败，{exc}", file=sys.stderr)
        sys.exit(1)
