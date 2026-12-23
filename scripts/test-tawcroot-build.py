#!/usr/bin/env python3
"""使用合成输入检查 tawcroot 的来源、编译前防护和 ELF 校验。"""
import importlib.util
from pathlib import Path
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


if __name__ == "__main__":
    unittest.main()
