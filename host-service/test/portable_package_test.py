#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""只用临时数据核对桌面包来源、离线模式和误混版本。"""
import contextlib
import hashlib
import io
import json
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
        release = "host-service/release.json"
        stamp = dict(schemaVersion=1, version="0.1.100", channel="workspacecheck")
        self.assertIn(release, table)
        self.assertIn("host-service/desktop-update.cjs", table)
        self.assertIn("host-service/first-connect.cjs", table)
        table[release] = json.dumps(stamp).encode()
        def kit(items):
            with zipfile.ZipFile(file, "w") as archive:
                for key, data in items.items():
                    info = zipfile.ZipInfo(API["PREFIX"] + key)
                    info.external_attr = 0o100644 << 16
                    archive.writestr(info, data)
        def baseline(path):
            self.assertNotEqual(path, release)
            return table[path.removeprefix("host-service/") if path in (
                "host-service/start.cmd","host-service/start.command","host-service/README.md") else path]
        load = API["load_kit"]
        with patch.dict(load.__globals__, checkout=baseline):
            kit(table)
            loaded = load(file)
            self.assertIn("host-service/host.cjs", loaded)
            self.assertEqual(loaded[release], table[release])
            stable = json.dumps(dict(stamp, channel="production")).encode()
            kit({**table, release: stable})
            self.assertEqual(load(file)[release], stable)
            for change in (dict(schemaVersion=2), dict(version="0.1.71-ci"), dict(channel="unknown"),
                           dict(version="03.02.1"), dict(version=None), dict(schemaVersion=True),
                           dict(url="https://example.invalid")):
                kit({**table, release: json.dumps({**stamp, **change}).encode()})
                with self.assertRaises(ValueError):
                    load(file)
            for invalid in (b"\xff", b"[]" + 512 * b" ", stable[:-1] + b', "schemaVersion": 1}'):
                kit({**table, release: invalid})
                with self.assertRaises(ValueError):
                    load(file)
            for variant in ({k: v for k, v in table.items() if k != release}, dict(table, extra=b"local"), {**table, "host-service/host.cjs":b"changed"},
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
