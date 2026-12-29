#!/usr/bin/env python3
"""从固定的 Magpie Git 对象编译单次请求转换器，不导入桌面账号、设置或工作树。"""
from pathlib import Path
from tempfile import TemporaryDirectory
import argparse
import json
import os
import subprocess

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
CACHE = ROOT / ".build" / "magpie-core"
PIN = "350975bb6f449cb5fd44acb6f8ee1273b15bdcd0"
TREE = "2b0292ecf39ec1220fb616721e0dcef438f9b9ae"
TAG = "v0.1.7125"
URL = "https://github.com/yetone/magpie.git"
PKG = "./cmd/douya-mobile"


def source(directory):
    # 允许本地镜像及离线重建，只提取固定提交中的文件，不编译镜像工作树。
    repo = Path(os.environ.get("DOUYA_MAGPIE_REPOSITORY", CACHE / PIN)).resolve()
    if not repo.exists():
        if "DOUYA_MAGPIE_REPOSITORY" in os.environ:
            raise SystemExit("指定的 Magpie Git 仓库不存在")
        print("获取 Magpie " + TAG, flush=True)
        subprocess.run(["git", "clone", "--bare", "--depth=1", "--single-branch",
                        "--branch", TAG, "--no-tags", URL, str(repo)], check=True)
    git = ["git", "--no-replace-objects", "-C", str(repo)]
    if subprocess.check_output([*git, "rev-parse", "--verify", PIN + "^{tree}"], text=True).strip() != TREE:
        raise SystemExit("Magpie 提交与源码树不一致")
    with subprocess.Popen([*git, "archive", "--format=tar", PIN, "go.mod", "go.sum",
                           "internal", "third_party", "LICENSE"], stdout=subprocess.PIPE) as source_tar:
        subprocess.run(["tar", "-xf", "-", "-C", str(directory)], stdin=source_tar.stdout, check=True)
        if source_tar.wait() != 0:
            raise SystemExit("无法读取固定的 Magpie 源码")
    if (directory / "LICENSE").read_bytes() != (ROOT / "app/src/main/assets/licenses/Magpie-MIT.txt").read_bytes():
        raise SystemExit("Magpie 许可文本不一致")


def notices(directory, common, env, destination):
    # 仅汇总实际参与本目标构建的模块，保留上游替换模块的原文。
    fmt = "{{if .Module}}{{.Module.Path}}|{{.Module.Version}}|{{.Module.Dir}}{{end}}"
    listing = subprocess.check_output(["go", "list", "-deps", *common, "-f", fmt, PKG],
                                      env=env, cwd=directory, text=True)
    lines = ["Magpie " + TAG + " (" + PIN + ")", URL]
    for item in sorted(set(listing.splitlines()) - {""}):
        name, version, location = item.split("|", 2)
        lines += ["\n" + name + " " + version]
        texts = sorted(f for f in Path(location).iterdir()
                       if f.is_file() and f.name.lower().startswith(("license", "copying", "notice")))
        if not texts:
            raise SystemExit("缺少依赖许可 " + name)
        lines.extend(f.read_text(encoding="utf-8") for f in texts)
    goroot = Path(subprocess.check_output(["go", "env", "GOROOT"], env=env, text=True).strip())
    go_license = goroot / "LICENSE"
    if not go_license.is_file():
        go_license = goroot.parent / "LICENSE"
    lines.extend(["\nGo", go_license.read_text(encoding="utf-8")])
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text("\n".join(lines) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--host", action="store_true", help="编译本机合成协议测试版")
    args = parser.parse_args()
    out = args.output.resolve()
    env = dict(os.environ, CGO_ENABLED="0", GOWORK="off", GOFLAGS="")
    if not args.host:
        env.update(GOOS="android", GOARCH="arm64")
    CACHE.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=CACHE) as raw:
        directory = Path(raw)
        source(directory)
        overlay = directory / "overlay.json"
        files = {
            str(directory / "internal/gateway/douya_mobile.go"): str(HERE / "core.go"),
            str(directory / PKG / "main.go"): str(HERE / "main.go")
        }
        if args.host:
            # go vet 需要实际的包目录。测试文件只覆盖主机测试构建，不随 Android 包分发。
            (directory / PKG).mkdir(parents=True, exist_ok=True)
            files[str(directory / PKG / "main_test.go")] = str(HERE / "core_test.go")
        overlay.write_text(json.dumps({"Replace": files}))
        common = ["-trimpath", "-mod=readonly", "-buildvcs=false", "-overlay", str(overlay)]
        if args.host:
            subprocess.run(["go", "test", *common, "-count=1", "-run", "^TestMobileOutput", PKG],
                           env=env, cwd=directory, check=True)
        binary = out / ("gateway-test" if args.host else "jniLibs/arm64-v8a/libdouya-magpie.so")
        binary.parent.mkdir(parents=True, exist_ok=True)
        print("编译 Magpie 协议转换器 " + TAG, flush=True)
        subprocess.run(["go", "build", *common, "-p", "4", "-ldflags=-s -w", "-o", str(binary), PKG],
                       env=env, cwd=directory, check=True)
        if not args.host:
            notices(directory, common, env, out / "assets/licenses/Magpie-dependencies.txt")


if __name__ == "__main__":
    main()
