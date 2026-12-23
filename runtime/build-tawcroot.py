#!/usr/bin/env python3
"""固定上游 tawcroot 的 MIT 源码，使用项目已有 NDK 构建 Android ARM64 加载器。"""
import hashlib
import io
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile

COMMIT = "dbbb0028b95c229b61c32f65f5d3138e68b210e1"
SHA256 = "fd5239f7bc72e36de7cbbceee1defe556f3ef87d89bf4b710f903dcaf24102c3"
ROOT = Path(__file__).resolve().parents[1]


def verify(path):
    if path.is_symlink():
        raise ValueError("tawcroot 下载缓存不能是符号链接")
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != SHA256:
        raise ValueError("tawcroot 归档 SHA-256 不匹配")
    return data


def source_archive():
    downloads = ROOT / ".build/downloads"
    downloads.mkdir(parents=True, exist_ok=True)
    path = downloads / f"tawc-{COMMIT[:8]}.tar.gz"
    if not path.exists():
        with tempfile.TemporaryDirectory(dir=downloads) as tmp:
            new = Path(tmp) / "tawc.tar.gz"
            subprocess.run(["curl", "-fL", "--proto", "=https", "--proto-redir", "=https", "--retry", "2",
                            f"https://codeload.github.com/wmww/tawc/tar.gz/{COMMIT}", "-o", new], check=True)
            verify(new)
            new.replace(path)
    return verify(path)


def once(source, match, replacement):
    if source.count(match) != 1:
        raise ValueError("上游结构已变化，拒绝应用兼容修改")
    return source.replace(match, replacement, 1)


def honor_shared_memory_mount(source):
    # 当前上游 view_below 对精确目录绑定返回原始后缀指针，对父目录绑定则先跳过目录名。
    # 前者交给普通路径翻译，沿用宿主的读写限制和共享目录；后者仍使用内置 IPC 代理。
    return once(source, "if (!rel) return SHM_PEEK_NONE;", "if (!rel || rel == t->path) return SHM_PEEK_NONE;")


def prepare(directory):
    # 只复制编译需要的普通源码，不执行上游脚本或跟随链接。
    pattern = re.compile(rf"tawc-{COMMIT}/tawcroot/((?:include(?:/arch)?|src)/[A-Za-z0-9_]+\.[ch]|src/arch/aarch64_(?:stub|loader_jump)\.S)")
    with tarfile.open(fileobj=io.BytesIO(source_archive()), mode="r:gz") as archive:
        for item in archive:
            match = pattern.fullmatch(item.name)
            if match and item.isfile():
                dst = directory / match[1]
                dst.parent.mkdir(parents=True, exist_ok=True)
                with dst.open("xb") as stream:
                    shutil.copyfileobj(archive.extractfile(item), stream)

    # 禁止客体收到虚假的 seccomp 安装成功。不改变宿主自身的过滤器和只读查询语义。
    path = directory / "src/syscalls_control.c"
    source = once(path.read_text(), "return 0;  /* fake accept */", "return TAWC_EPERM;")
    source = once(source, "return 0;  /* fake accept, strict */", "return TAWC_EPERM;")
    source = once(source, "return 0;\n}\n\n/* SECCOMP_GET_ACTION_AVAIL", "return TAWC_EPERM;\n}\n\n/* SECCOMP_GET_ACTION_AVAIL")
    path.write_text(source)
    # 不创建与 PRoot 格式不兼容的硬链接存储，内核拒绝硬链接时让工具自行选择复制。
    path = directory / "src/supervisor.c"
    path.write_text(once(path.read_text(), "tawcroot_linkstore_configure(args->store_host_path);", "tawcroot_linkstore_configure(NULL);"))
    path = directory / "src/syscalls_link.c"
    path.write_text(once(path.read_text(), "if (in_bind || fs_path_in_bind(tnew))",
                         "if (tawcroot_linkstore_state() == TAWCROOT_STORE_OFF) return TAWC_EXDEV;\n\tif (in_bind || fs_path_in_bind(tnew))"))
    path = directory / "src/syscalls_fs.c"
    path.write_text(honor_shared_memory_mount(path.read_text()))


def check_elf(output):
    entry = re.search(r"Entry point address:\s*(0x[0-9a-fA-F]+)", output)
    if not (re.search(r"Type:\s*EXEC\b", output) and re.search(r"Machine:\s*AArch64\b", output)
            and "INTERP" not in output and entry
            and 0x2000000000 <= int(entry[1], 16) < 0x2000100000):
        raise ValueError("tawcroot 必须为固定基址的静态 ARM64 可执行文件")


def build(tools, target):
    target.parent.mkdir(parents=True, exist_ok=True)
    if target.is_symlink() or target.parent.resolve() != target.parent.absolute():
        raise ValueError("tawcroot 输出路径不能是符号链接")
    with tempfile.TemporaryDirectory(dir=ROOT / ".build") as tmp:
        source = Path(tmp)
        prepare(source)
        sources = sorted((source / "src").glob("*.c")) + sorted((source / "src/arch").glob("*.S"))
        artifact = source / "libtawcroot.so"
        subprocess.run([tools / "aarch64-linux-android29-clang", "-O2", "-fno-strict-aliasing", "-ffreestanding",
                        "-fno-stack-protector", "-fvisibility=hidden", "-fno-exceptions", "-fno-asynchronous-unwind-tables",
                        "-Wall", "-Wextra", "-Werror", "-Wframe-larger-than=1024", "-D_GNU_SOURCE", "-mno-outline-atomics",
                        "-Iinclude", f"-ffile-prefix-map={source}=.", "-static", "-nostdlib", "-nostartfiles",
                        "-Wl,--build-id=none,-z,noexecstack,-z,relro,-z,max-page-size=16384,--image-base=0x2000000000",
                        "-Wl,-soname,libtawcroot.so", *sources, "-o", artifact], cwd=source, check=True)
        subprocess.run([tools / "llvm-strip", artifact], check=True)
        check_elf(subprocess.check_output([tools / "llvm-readelf", "-h", "-l", artifact], text=True))
        artifact.replace(target)
    print("已校验 tawcroot ARM64 " + COMMIT)


if __name__ == "__main__":
    build(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).absolute())
