#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""只用临时数据核对桌面包来源、离线模式和误混版本。"""
import contextlib
import hashlib
import io
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch
import zipfile

API = runpy.run_path(str(Path(__file__).resolve().parents[2] / "scripts/package-desktop-host.py"))


class DesktopPackageTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)

    def test_offline_never_connects_and_rechecks_cached_bytes(self):
        def read():
            return API["cache_file"](self.root, "1.2.3", "fixture", hashlib.sha256(b"same").hexdigest(), 4, True)
        with patch("http.client.HTTPSConnection", side_effect=AssertionError("离线模式禁止联网")):
            with self.assertRaises(ValueError):
                read()
            cache = self.root / "fixture"
            cache.write_bytes(b"same")
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(read(), cache)
            cache.write_bytes(b"edit")
            with self.assertRaises(ValueError):
                read()
            self.assertEqual(cache.read_bytes(), b"edit")

    def test_release_kit_is_complete_and_matches_source(self):
        file = self.root / "douya-host.zip"
        table = {key: key.encode() for key in API["KIT"]}
        def kit(items):
            with zipfile.ZipFile(file, "w") as archive:
                for key, data in items.items():
                    info = zipfile.ZipInfo(API["PREFIX"] + key)
                    info.external_attr = 0o100644 << 16
                    archive.writestr(info, data)
        def baseline(path):
            return table[path.removeprefix("host-service/") if path in (
                "host-service/start.cmd","host-service/start.command","host-service/README.md") else path]
        load = API["load_kit"]
        with patch.dict(load.__globals__, checkout=baseline):
            kit(table)
            self.assertIn("host-service/host.cjs", load(file))
            for variant in (dict(table, extra=b"local"), {**table, "host-service/host.cjs":b"changed"},
                            {k: v for k, v in table.items() if k != "LICENSE"}):
                kit(variant)
                with self.assertRaises(ValueError):
                    load(file)

    def test_platform_lock_and_licenses(self):
        lock = API["read_lock"]()
        self.assertEqual(len(lock["archives"]), 6)
        for platform, data in lock["archives"].items():
            self.assertEqual(len(data["node256"]), 64)
            self.assertIn(platform.split("-")[1], data["file"])
        self.assertTrue({"LICENSE", "THIRD_PARTY_NOTICES", "scripts/douya-ssh.mjs"} <= API["KIT"])

    def test_output_is_reproducible_and_rejects_duplicate_names(self):
        def package():
            stream = io.BytesIO()
            with zipfile.ZipFile(stream, "w") as archive:
                output = API["Package"](archive, "linux-arm64")
                output.write("start.sh", b"fixture", True)
                output.write("LICENSE", b"notice")
                with self.assertRaises(ValueError):
                    output.write("License", b"changed")
                output.finish()
            return stream.getvalue()
        self.assertEqual(package(), package())


if __name__ == "__main__":
    unittest.main()
