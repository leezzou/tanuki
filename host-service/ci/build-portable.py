#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""在本机架构构建并运行可信的电脑端候选，无需手机工程或全局 Node。"""
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]


def main():
    scripts = ROOT / "scripts"
    check = runpy.run_path(str(scripts / "check-publication.py"))
    release = runpy.run_path(str(scripts / "prepare-app-release.py"))
    smoke = runpy.run_path(str(ROOT / "host-service/ci/portable.py"))
    target = smoke["host_arch"]()
    with tempfile.TemporaryDirectory(prefix="Douya CI ") as folder:
        dest = Path(folder).resolve()
        # 在临时目录只归档发布脚本允许的电脑端文件，复用正式发布的比对逻辑。
        version = "0.0.1"
        with zipfile.ZipFile(dest / f"Tanuki-{version}-source.zip", "w") as source:
            for name in release["HOST_KIT"]:
                source.write(ROOT / name, "Tanuki-" + version + "/" + name)
        kit = release["desktop_kit"](ROOT, dest, version, "workspacecheck")
        cache = os.environ.get("DOUYA_PORTABLE_CACHE") or str(dest / "cache")
        options = ["--offline"] if os.environ.get("DOUYA_PORTABLE_OFFLINE") == "1" else []
        subprocess.run([sys.executable, "-B", str(scripts / "package-desktop-host.py"),
                        "--kit", kit, "--cache", cache, "--output", dest,
                        "--platform", target, *options], check=True)
        archive = dest / f"douya-host-{target}.zip"
        with archive.open("rb") as package:
            if check["scan_blob"](archive.name, check["limited_read"](package),
                                  (str(ROOT).encode(), str(dest).encode())):
                raise ValueError("电脑端公开归档检查失败")
        subprocess.run([sys.executable, "-B", str(ROOT / "host-service/ci/portable.py"),
                        "--run", archive], check=True, timeout=180)


if __name__ == "__main__":
    main()
