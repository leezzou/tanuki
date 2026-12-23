#!/usr/bin/env python3
"""用合成包覆盖 Direct 的下载、成员校验和输出边界，测试不联网。"""
import hashlib
import io
import runpy
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

direct = runpy.run_path(str(Path(__file__).resolve().parents[1] / "runtime/build-direct.py"))
ELF = b"\x7fELF\x02\x01" + bytes(10) + b"\x03\x00\xb7\x00" + bytes(44)
NAME = "libc.so.6"
EXPECTED = {NAME: hashlib.sha256(ELF).hexdigest()}


def package(*entries, mode="w:xz"):
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode=mode) as archive:
        for name, contents in entries:
            member = tarfile.TarInfo(name)
            if contents is None:
                member.type = tarfile.SYMTYPE
                member.linkname = "../other"
                archive.addfile(member)
            else:
                member.size = len(contents)
                archive.addfile(member, io.BytesIO(contents))
    return data.getvalue()


class DirectBuildTests(unittest.TestCase):
    def test_reads_only_named_arm64_files(self):
        lib = direct["PREFIX"] + NAME
        data = package(("../outside", ELF), ("wrong/" + NAME, None), (lib, ELF))
        self.assertEqual(direct["libraries"](data, EXPECTED), {NAME: ELF})
        self.assertEqual(len(direct["LIBRARIES"]), 8)

    def test_missing_duplicate_link_and_modified_input_fail_closed(self):
        lib = direct["PREFIX"] + NAME
        for members in [[], [(lib, None)], [(lib, ELF)] * 2, [(lib, ELF + b"!")]]:
            with self.assertRaises(ValueError):
                direct["libraries"](package(*members), EXPECTED)
        bad_arch = bytes(len(ELF))
        with self.assertRaises(ValueError):
            direct["libraries"](package((lib, bad_arch)), {NAME: hashlib.sha256(bad_arch).hexdigest()})

    def test_cache_uses_pinned_size_and_digest(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "pkg"
            path.write_bytes(ELF)
            self.assertEqual(direct["verify"](path, len(ELF), EXPECTED[NAME]), ELF)
            link = Path(directory) / "link"
            link.symlink_to(path)
            for file, size, digest in [(link, len(ELF), EXPECTED[NAME]), (path, len(ELF), "0"*64),
                                       (path, 5, EXPECTED[NAME])]:
                with self.assertRaises(ValueError):
                    direct["verify"](file, size, digest)

    def test_only_regular_outputs_and_no_extra_assets(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory) / "assets"
            direct["write_libraries"](out, {NAME: ELF})
            direct["write_libraries"](out, {NAME: ELF})
            self.assertEqual((out / NAME).read_bytes(), ELF)
            other = out / "other"
            other.write_bytes(b"keep")
            with self.assertRaises(ValueError):
                direct["write_libraries"](out, {NAME: ELF})
            self.assertEqual(other.read_bytes(), b"keep")
            other.unlink()
            (out / NAME).unlink()
            (out / NAME).symlink_to(other)
            with self.assertRaises(ValueError):
                direct["write_libraries"](out, {NAME: ELF})
            self.assertFalse(other.exists())

    def test_source_project_rejects_missing_files_escapes_and_links(self):
        copy = direct["copy_project"]
        for extra in (None, ("tools-123/scripts/../../outside", ELF), ("tools-123/scripts/link", None)):
            entries = [("tools-123/scripts/build.sh", ELF), extra] if extra else []
            with tempfile.TemporaryDirectory() as directory:
                data = package(*entries, mode="w:gz")
                with patch.dict(copy.__globals__, acquire=lambda *args: data), self.assertRaises(ValueError):
                    copy(Path(directory), "org/tools", "123", 1, "unused", {"scripts/build.sh"}, ("scripts/",))
                self.assertFalse((Path(directory) / "outside").exists())


if __name__ == "__main__":
    unittest.main()
