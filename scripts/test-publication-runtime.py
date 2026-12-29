#!/usr/bin/env python3
"""只读复算官方运行时清单。仅使用预先验签并固定的原包，不执行其中的文件或从待发布 ZIP 生成信任依据。"""
import argparse
import hashlib
import io
import json
from pathlib import Path
import runpy
import sys
import tarfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
BUNDLE = ROOT / "host-service/bundle"
BLOCK = 1024 * 1024
SYSTEMS = {"linux": "linux", "windows": "win32", "macos": "darwin"}
HEADERS = {"node_api.h", "node_api_types.h", "js_native_api.h", "js_native_api_types.h", "node_version.h"}


def require(value):
    if not value:
        raise ValueError("官方运行时或独立清单不匹配")


def canonical(obj):
    return hashlib.sha256(json.dumps(obj, sort_keys=True, separators=(",", ":")).encode("ascii")).hexdigest()


def checked(file, checksum, expected=None):
    require(file.is_file() and not file.is_symlink())
    size = file.stat().st_size
    require(0 < size <= 96 * BLOCK and (size == expected if expected else size <= BLOCK))
    data = file.read_bytes()
    require(len(data) == size and hashlib.sha256(data).hexdigest() == checksum)
    return data


def derive(cache):
    lock = json.loads((BUNDLE / "node-lock.json").read_text("utf8"))
    version = lock["version"]
    base = cache / ("v" + version)
    require(not base.is_symlink())
    sums = checked(base / "SHASUMS256.txt", lock["sums256"])
    signed = checked(base / "SHASUMS256.txt.asc", lock["signed256"])
    require(sums in signed)
    targets = {s + "-" + arch for s in SYSTEMS for arch in ("x64", "arm64")}
    require(set(lock["archives"]) == targets)
    trees = {}
    for target, meta in lock["archives"].items():
        system, arch = target.split("-")
        windows = system == "windows"
        prefix = f"node-v{version}-{'win' if windows else SYSTEMS[system]}-{arch}"
        file = prefix + {"windows": ".zip", "linux": ".tar.xz", "macos": ".tar.gz"}[system]
        require(file == meta["file"] and sums.decode("ascii").splitlines().count(meta["sha256"] + "  " + file) == 1)
        source = checked(base / file, meta["sha256"], meta["bytes"])
        node = "node.exe" if windows else "bin/node"
        npm = ("node_modules" if windows else "lib/node_modules") + "/npm/"
        headers = {"include/node/" + item for item in HEADERS} if system == "linux" else set()
        required = headers | {node, "LICENSE", npm + "LICENSE", npm + "package.json", npm + "bin/npm-cli.js"}
        rows = {}

        def record(name, stream, mode=0o100644):
            require(name not in rows)
            digest = hashlib.sha256()
            size = 0
            for chunk in iter(lambda: stream.read(BLOCK), b""):
                digest.update(chunk)
                size += len(chunk)
            if name in required:
                require(size > 0)
            if name == node:
                require(digest.hexdigest() == meta["node256"])
            attrs = (mode << 16) | (16 if name.endswith("/") else 0)
            rows[name] = ["runtime/" + name, 3, attrs, size, digest.hexdigest()]

        def wanted(path):
            root, _, name = path.partition("/")
            return name if root == prefix and (name in required or name.startswith(npm)) else None

        if windows:
            with zipfile.ZipFile(io.BytesIO(source)) as pack:
                for item in pack.infolist():
                    name = wanted(item.filename)
                    if name and not item.is_dir():
                        require((item.external_attr >> 16) & 0o170000 in (0, 0o100000))
                        with pack.open(item) as content:
                            record(name, content, 0o100755 if name == node else 0o100644)
        else:
            with tarfile.open(fileobj=io.BytesIO(source), mode="r:*") as pack:
                for item in pack:
                    name = wanted(item.name)
                    if name and not item.isdir():
                        require(item.isfile())
                        with pack.extractfile(item) as content:
                            record(name, content, 0o100755 if name == node else 0o100644)
        require(required <= rows.keys())
        if headers:
            record("include/node/", io.BytesIO(), 0o40755)
        origin = {k: lock[k] for k in ("version", "npm", "sums256", "signed256", "signer")}
        origin.update({k: meta[k] for k in ("bytes", "sha256", "node256")})
        origin.update(platform=SYSTEMS[system], arch=arch, url=f"https://nodejs.org/dist/v{version}/{file}")
        record("origin.json", io.BytesIO((json.dumps(origin, indent=2, sort_keys=True) + "\n").encode("ascii")))
        record("SHASUMS256.txt", io.BytesIO(sums))
        record("SHASUMS256.txt.asc", io.BytesIO(signed))
        trees[target] = dict(bytes=sum(row[3] for row in rows.values()), members=len(rows),
                             sha256=canonical(sorted(rows.values())))
    return {"nodeLock": canonical(lock), "runtimes": trees}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", required=True, type=Path, help="只读的官方归档缓存")
    option = parser.add_mutually_exclusive_group()
    option.add_argument("--print-trees", action="store_true", help="更新后打印候选清单，由维护者独立核对")
    option.add_argument("--packages", type=Path, help="额外用发布检查程序只读复查六个 ZIP")
    args = parser.parse_args()
    expected = derive(args.cache)
    if args.print_trees:
        print(json.dumps(expected, indent=2, sort_keys=True))
        return
    require(expected == json.loads((BUNDLE / "runtime-trees.json").read_text("utf8")))
    print("六份官方原包与独立清单一致", flush=True)
    if args.packages:
        api = runpy.run_path(str(ROOT / "scripts/check-publication.py"))
        for target in sorted(expected["runtimes"]):
            file = args.packages / f"douya-host-{target}.zip"
            require(file.is_file() and not file.is_symlink())
            with file.open("rb") as stream:
                rows = api["scan_blob"](file.name, api["limited_read"](stream), (b"synthetic-private-user",))
            print(f"{target} 检查结果 {len(rows)}", flush=True)
            require(not rows)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, tarfile.TarError, zipfile.BadZipFile):
        sys.exit("运行时复核失败，请检查官方缓存及清单")
