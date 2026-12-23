#!/usr/bin/env python3
"""使用合成输入检查 tawcroot 的来源、编译前防护和 ELF 校验。"""
import importlib.util
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("tawc", Path(__file__).resolve().parents[1] / "runtime/build-tawcroot.py")
tawc = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tawc)


class BuildTests(unittest.TestCase):
    def test_rejects_corrupt_archive_without_extracting(self):
        with tempfile.TemporaryDirectory() as scratch:
            archive = Path(scratch) / "input.tar.gz"
            archive.write_bytes(b"corrupt")
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                tawc.verify(archive)
            link = Path(scratch) / "link"
            link.symlink_to(archive)
            with self.assertRaisesRegex(ValueError, "符号链接"):
                tawc.verify(link)

    def test_patch_must_match_exactly_once(self):
        for content in ("missing", "anchor anchor"):
            with self.assertRaises(ValueError):
                tawc.once(content, "anchor", "fixed")

    def test_only_freestanding_arm64_executable(self):
        header = "  Type: EXEC (Executable file)\n  Machine: AArch64\n  Entry point address: 0x2000000040\n"
        tawc.check_elf(header)
        for original, changed in (("AArch64", "X86_64"), ("EXEC", "DYN"), ("2000000040", "2100000040"), ("\n", "\n INTERP ")):
            with self.assertRaises(ValueError):
                tawc.check_elf(header.replace(original, changed))

    @unittest.skipUnless(shutil.which("cc"), "需要 C 编译器")
    def test_explicit_shm_bind_uses_host_files_but_parent_bind_keeps_emulation(self):
        # 模拟上游 view_below 的返回约定：精确绑定时返回原始后缀，否则返回其子串或空指针。
        fragment = """
        #include <stddef.h>
        #include <string.h>
        struct fs_path { int fd; const char *path; };
        enum { SHM_PEEK_NONE, SHM_PEEK_DIR, SHM_PEEK_NAME };
        static const char *tawcroot_view_below(int fd, const char *path, const char *dir) {
            if (fd == 1) return path;
            if (fd == 2) return path + strlen("shm/");
            if (fd == 3) return path + strlen(dir) + 1;
            return NULL;
        }
        static int classify(const struct fs_path *t) {
            const char *rel = tawcroot_view_below(t->fd, t->path, "dev/shm");
            if (!rel) return SHM_PEEK_NONE;
            return *rel ? SHM_PEEK_NAME : SHM_PEEK_DIR;
        }
        int main(void) {
            return classify(&(struct fs_path){1, "file"}) != SHM_PEEK_NONE ||
                   classify(&(struct fs_path){1, ""}) != SHM_PEEK_NONE ||
                   classify(&(struct fs_path){2, "shm/file"}) != SHM_PEEK_NAME ||
                   classify(&(struct fs_path){3, "dev/shm/"}) != SHM_PEEK_DIR ||
                   classify(&(struct fs_path){4, "other"}) != SHM_PEEK_NONE;
        }
        """
        with tempfile.TemporaryDirectory() as scratch:
            exe = Path(scratch) / "shm"
            subprocess.run(["cc", "-std=c11", "-x", "c", "-", "-o", exe],
                           input=tawc.honor_shared_memory_mount(fragment), text=True, check=True)
            subprocess.run([exe], check=True)


if __name__ == "__main__":
    unittest.main()
