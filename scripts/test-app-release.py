#!/usr/bin/env python3
"""发布打包的离线回归；只用合成 APK 字节与元数据，不签名、不运行 Gradle。"""
import hashlib
import contextlib
import io
import json
import zipfile
import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location("app_release", ROOT / "scripts/prepare-app-release.py")
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


class AppReleaseTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="tanuki-release-test-")
        self.addCleanup(self.temp.cleanup)
        self.apk = Path(self.temp.name) / "fixture.apk"
        self.apk.write_bytes(b"synthetic-apk-no-private-data")
        self.metadata = dict(actual_package="com.tanuki.modern.workspacecheck", actual_version="0.1.1", actual_code=2,
                             min_sdk=26, certificate="a" * 64)

    def entry(self, **changes):
        return release.entry_for(self.apk, "workspacecheck", "0.1.1", 2, **(self.metadata | changes))

    def test_version_is_explicit_safe_and_code_increases_past_development(self):
        for name in ("0.1.1", "1.2.3-rc.1"):
            release.validate_version(name, 2)
        for name in ("", "latest", "../1.0.0", "v1.2.3", "1.2.3\n", "1.2.3;echo bad"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                release.validate_version(name, 2)
        for code in (-1, 0, 1, 2_100_000_001):
            with self.assertRaises(ValueError):
                release.validate_version("0.1.1", code)

    def test_workspace_build_is_isolated_and_receives_confirmed_version(self):
        command = release.build_command("workspacecheck", "0.1.1", 2)
        self.assertIn("scripts/workspace-verification.init.gradle", command)
        self.assertIn("-PtanukiVersionName=0.1.1", command)
        self.assertIn("-PtanukiVersionCode=2", command)
        self.assertIn("-PdevelopmentReleaseSigning=true", command)
        self.assertIn(":app:assembleModernRelease", command)

    def test_integrity_uses_actual_apk_bytes_and_identity(self):
        entry = self.entry()
        self.assertEqual(hashlib.sha256(self.apk.read_bytes()).hexdigest(), entry["sha256"])
        self.assertEqual(self.apk.stat().st_size, entry["bytes"])
        self.assertEqual("com.tanuki.modern.workspacecheck", entry["packageName"])
        self.assertEqual(2, entry["versionCode"])

    def test_wrong_package_version_or_sdk_cannot_be_published(self):
        for changes in (dict(actual_package="com.tanuki.modern"), dict(actual_version="0.1.0-dev"), dict(actual_code=1),
                        dict(min_sdk=35), dict(certificate="")):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                self.entry(**changes)

    def test_certificate_is_parsed_only_from_one_actual_signer(self):
        text = "Signer #1 certificate SHA-256 digest: " + "a" * 64
        self.assertEqual("a" * 64, release.certificate_digest(text))
        for unsafe in ("", text + "\n" + text.replace("#1", "#2"), "Signer #1 public key SHA-256 digest: " + "a" * 64):
            with self.assertRaises(ValueError):
                release.certificate_digest(unsafe)

    def test_desktop_bundles_follow_phone_links_and_reject_stale_or_missing_zips(self):
        root = Path(self.temp.name)
        expected = {f"douya-host-{system}-{cpu}.zip" for system in ("windows", "macos", "linux")
                    for cpu in ("arm64", "x64")}
        kit = root / "douya-host.zip"
        kit.write_bytes(b"fixture")
        with mock.patch.object(release, "run") as command:
            self.assertEqual([], release.desktop_bundles(root, "0.1.64", kit))
            command.assert_not_called()
            with self.assertRaisesRegex(ValueError, "缺少"):
                release.desktop_bundles(root, "0.1.65", kit)
            self.assertEqual(1, command.call_count)
            command.reset_mock()
            for name in expected:
                (root / name).write_bytes(b"fixture")
            bundles = release.desktop_bundles(root, "0.1.65", kit)
            self.assertEqual(expected, {path.name for path in bundles})
            self.assertIn("scripts/package-desktop-host.py", command.call_args_list[0][0][0])
            self.assertIn("host-service/ci/portable.py", command.call_args_list[1][0][0])
            self.assertEqual(6, len(release.desktop_bundles(root, "0.1.100", kit)))
            (root / "douya-host-unknown-x64.zip").write_bytes(b"fixture")
            with self.assertRaisesRegex(ValueError, "冲突"):
                release.desktop_bundles(root, "0.1.65", kit)

    def test_desktop_kit_is_reproducible_and_only_contains_verified_public_files(self):
        root = Path(self.temp.name)
        directory = root / "out"
        directory.mkdir()
        source = directory / "Tanuki-0.1.1-source.zip"
        with zipfile.ZipFile(source, "w") as archive:
            for name in release.HOST_KIT:
                item = root / name
                item.parent.mkdir(exist_ok=True, parents=True)
                item.write_bytes(f"synthetic {name}".encode())
                archive.write(item, "Tanuki-0.1.1/" + name)
            archive.writestr("Tanuki-0.1.1/host-service/test/private.cjs", "excluded")
            archive.writestr("Tanuki-0.1.1/host-service/ci/pty.cjs", "excluded")
            archive.writestr("Tanuki-0.1.1/host-service/terminal-runtime/node_modules/node-pty/pty.node", "excluded")
        result = release.desktop_kit(root, directory, "0.1.1", "workspacecheck")
        self.assertEqual(directory / "douya-host.zip", result)
        original = result.read_bytes()
        self.assertEqual(original, release.desktop_kit(root, directory, "0.1.1", "workspacecheck").read_bytes())
        with zipfile.ZipFile(result) as kit:
            expected = {"Douya-Host/" + name for name in release.HOST_KIT.values()}
            stamp = "Douya-Host/host-service/release.json"
            self.assertEqual(expected | {stamp}, set(kit.namelist()))
            self.assertEqual(len(kit.namelist()), len(release.HOST_KIT) + 1)
            self.assertEqual(json.loads(kit.read(stamp)), dict(schemaVersion=1, version="0.1.1", channel="workspacecheck"))
            self.assertNotIn("host-service/release.json", release.HOST_KIT)
            for name in ("startup-profile.cjs", "lan-presence.cjs", "terminal.cjs", "terminal-runtime.cjs", "terminal-ui.cjs",
                         "terminal-install.cjs", "TERMINAL.md", "native-assistants.cjs", "opencode-assistant.cjs", "gemini-assistant.cjs", "key-store.cjs", "key-menu.cjs",
                         "qwen-approval.json", "NATIVE-ASSISTANTS.md"):
                self.assertIn("Douya-Host/host-service/" + name, kit.namelist())
            self.assertFalse(any("/ci/" in name or "/test/" in name or "/node_modules/" in name or
                                 name.endswith(".node") for name in kit.namelist()))
            self.assertTrue(kit.getinfo("Douya-Host/start.command").external_attr >> 16 & 0o100)
            for origin, name in release.HOST_KIT.items():
                self.assertEqual((root / origin).read_bytes(), kit.read("Douya-Host/" + name))
        (root / "host-service/release.json").write_bytes(b"not used")
        result = release.desktop_kit(root, directory, "0.1.1", "production")
        with zipfile.ZipFile(result) as kit:
            self.assertEqual(json.loads(kit.read(stamp))["channel"], "production")
            self.assertIn("Douya-Host/host-service/desktop-update.cjs", kit.namelist())
        self.assertEqual(original, release.desktop_kit(root, directory, "0.1.1", "workspacecheck").read_bytes())
        for v, ch in (("0.1.01", "workspacecheck"), ("1.2.3-ci", "production"), ("1.0.2", "invalid")):
            with self.assertRaisesRegex(ValueError, "版本号"):
                release.desktop_kit(root, directory, v, ch)
        terminal = root / "host-service/terminal-runtime.cjs"
        data = terminal.read_bytes()
        terminal.write_bytes(b"x" * len(data))
        with self.assertRaises(ValueError):
            release.desktop_kit(root, directory, "0.1.1", "workspacecheck")
        self.assertEqual(original, result.read_bytes())
        terminal.write_bytes(data)
        (root / "host-service/host.cjs").write_text("mismatch")
        with self.assertRaises(ValueError):
            release.desktop_kit(root, directory, "0.1.1", "workspacecheck")
        self.assertEqual(original, result.read_bytes())
        with zipfile.ZipFile(source, "w") as archive:
            archive.writestr("Tanuki-0.1.1/README.md", "unrelated")
        with self.assertRaises(ValueError):
            release.desktop_kit(root, directory, "0.1.1", "workspacecheck")
        self.assertEqual(original, result.read_bytes())

    def test_cli_missing_version_cannot_trigger_a_build(self):
        result = subprocess.run([sys.executable, str(ROOT / "scripts/prepare-app-release.py"), "--channel", "workspacecheck"], capture_output=True, text=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("--version", result.stderr)

    def test_verified_apk_requires_a_complete_paired_hash(self):
        value = hashlib.sha256(self.apk.read_bytes()).hexdigest()
        self.assertEqual(value, release.verified_options(self.apk, value.upper()))
        self.assertIsNone(release.verified_options(None, None))
        for apk, checksum in ((self.apk, None), (None, value), (self.apk, ""),
                              (self.apk, "a" * 63), (self.apk, "g" * 64), (self.apk, value + "\n")):
            with self.subTest(checksum=checksum), self.assertRaises(ValueError):
                release.verified_options(apk, checksum)

    def test_verified_apk_rejects_missing_empty_and_changed_files(self):
        checksum = hashlib.sha256(self.apk.read_bytes()).hexdigest()
        for path in (self.apk.with_name("missing.apk"), self.apk.parent):
            with self.subTest(path=path.name), self.assertRaises(ValueError):
                with release.verified_copy(path, checksum):
                    self.fail("不应接受非文件")
        for content in (b"", b"changed-apk"):
            self.apk.write_bytes(content)
            with self.subTest(content=content), self.assertRaises(ValueError):
                with release.verified_copy(self.apk, checksum):
                    self.fail("不应接受空文件或不匹配的字节")
        with self.apk.open("wb") as output:
            output.truncate(256 * 1024 * 1024 + 1)
        with self.assertRaises(ValueError):
            with release.verified_copy(self.apk, checksum):
                self.fail("不应读取超出发布上限的文件")

    def run_preparation(self, *, verified=True, metadata=None, replace_original=False, automatic=False,
                        include_ssh_helper=False, archived_helper=None):
        original = self.apk.read_bytes()
        root = self.apk.parent
        calls = []
        inspected = []
        arguments = ["prepare-app-release.py", "--version", "0.1.1", "--version-code", "2", "--channel", "workspacecheck"]
        if verified:
            arguments += ["--verified-apk", str(self.apk), "--verified-apk-sha256", hashlib.sha256(original).hexdigest()]
        if include_ssh_helper:
            arguments += ["--include-ssh-helper"]
        if automatic:
            arguments += ["--source-commit", "c" * 40, "--merge-base", "a" * 40]

        def run(command, label, **kwargs):
            calls.append(label)
            if label == "核对合并父提交":
                return "a" * 40
            if label == "核对合并变更":
                return "scripts/example.py\ndocs/handoffs/20261112-0100-synthetic.md\n"
            if label == "确认本次合并交接":
                self.assertIn("--pr", command)
                self.assertIn("--changed-file", command)
                self.assertNotIn("--release", command)
            if label == "确认最新交接":
                # 发布入口必须使用只读严格模式，而不是普通 PR 模式。
                self.assertIn("--release", command)
                self.assertIn("--shared-stamp", command)
            if label == "构建指定渠道":
                target = release.build_apk_path(root, "workspacecheck", "0.1.1")
                target.parent.mkdir(parents=True)
                target.write_bytes(original)
            if label == "打包原生对应源码":
                target = root / "artifacts/sources/native/Tanuki-native-corresponding-sources.tar.gz"
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(b"synthetic-native-source")
            if label == "打包本次完整源码":
                with zipfile.ZipFile(root / "artifacts/sources/Tanuki-0.1.1-source.zip", "w") as archive:
                    archive.writestr("Tanuki-0.1.1/fixture.txt", b"synthetic-public-source")
                    if archived_helper is not None:
                        archive.writestr("Tanuki-0.1.1/scripts/douya-ssh.mjs", archived_helper)
            return ""

        def inspect(apk, sdk):
            inspected.append(apk)
            self.assertEqual(original, apk.read_bytes())
            if verified:
                self.assertNotEqual(self.apk, apk)
            if replace_original:
                self.apk.write_bytes(b"another-build-overwrote-the-original")
                self.assertEqual(original, apk.read_bytes())
            return metadata or (self.metadata | {"certificate": "371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f"})

        with mock.patch.object(release, "ROOT", root), mock.patch.object(release, "run", side_effect=run), \
                mock.patch.object(release, "inspect_archive", side_effect=inspect), mock.patch.object(release, "inspect_workspace_payload"), \
                mock.patch.object(sys, "argv", arguments), mock.patch.object(release, "pinned_source", return_value="b" * 40), \
                contextlib.redirect_stdout(io.StringIO()):
            release.main()
        return root / "artifacts/releases/0.1.1", original, calls, inspected

    def test_verified_mode_packages_stable_tested_bytes_without_rebuilding(self):
        bundle, expected, calls, inspected = self.run_preparation(replace_original=True)
        self.assertNotIn("构建指定渠道", calls)
        self.assertIn("确认最新交接", calls)
        self.assertIn("打包原生对应源码", calls)
        self.assertIn("打包本次完整源码", calls)
        self.assertEqual(1, len(inspected))
        self.assertFalse(inspected[0].exists(), "临时固定副本结束后应清理")
        self.assertEqual(expected, (bundle / "Tanuki-0.1.1-workspacecheck-arm64-release.apk").read_bytes())
        self.assertEqual(6, len(list(bundle.iterdir())))
        checksums = (bundle / "RELEASE-SHA256SUMS").read_text()
        self.assertIn(hashlib.sha256(expected).hexdigest(), checksums)

    def helper(self):
        directory = self.apk.parent / "scripts"
        directory.mkdir(exist_ok=True)
        script = directory / "douya-ssh.mjs"
        script.write_bytes(b"// synthetic offline SSH helper\n")
        return script

    def test_requested_ssh_helper_is_a_separate_verified_attachment_only(self):
        helper = self.helper()
        for pinned in (False, True):
            with self.subTest(merge_base=pinned):
                bundle, _, _, _ = self.run_preparation(automatic=pinned, include_ssh_helper=True,
                                                       archived_helper=helper.read_bytes())
                self.assertEqual(7, len(list(bundle.iterdir())))
                self.assertEqual(helper.read_bytes(), (bundle / helper.name).read_bytes())
                sums = (bundle / "RELEASE-SHA256SUMS").read_text().splitlines()
                self.assertCountEqual(sums, [f"{release.digest(p)}  {p.name}" for p in bundle.iterdir()
                                             if p.name != "RELEASE-SHA256SUMS"])
                document = json.loads((bundle / "app-update.json").read_text())
                self.assertEqual(["Tanuki-0.1.1-workspacecheck-arm64-release.apk"],
                                 [item["assetName"] for item in document["packages"]])

    def test_ssh_helper_defaults_to_existing_six_even_if_in_the_source_tree(self):
        helper = self.helper()
        bundle, _, _, _ = self.run_preparation(automatic=True, archived_helper=helper.read_bytes())
        self.assertEqual(6, len(list(bundle.iterdir())))
        self.assertFalse((bundle / helper.name).exists())
        self.assertNotIn(helper.name, (bundle / "RELEASE-SHA256SUMS").read_text())

    def test_missing_empty_or_linked_ssh_helper_stops_explicit_request(self):
        with self.assertRaisesRegex(ValueError, "douya-ssh"):
            self.run_preparation(include_ssh_helper=True)
        helper = self.helper()
        helper.write_bytes(b"")
        with self.assertRaisesRegex(ValueError, "douya-ssh"):
            self.run_preparation(include_ssh_helper=True, archived_helper=b"")
        helper.unlink()
        helper.symlink_to(self.apk)
        with self.assertRaisesRegex(ValueError, "douya-ssh"):
            self.run_preparation(include_ssh_helper=True, archived_helper=self.apk.read_bytes())

    def test_ssh_helper_must_match_the_packed_source(self):
        helper = self.helper()
        bundle = self.apk.parent / "artifacts/releases/0.1.1"
        for content in (None, b"short", b"X" * helper.stat().st_size):
            with self.subTest(archived=content), self.assertRaisesRegex(ValueError, "douya-ssh"):
                self.run_preparation(include_ssh_helper=True, archived_helper=content)
            self.assertFalse((bundle / helper.name).exists())
            self.assertFalse((bundle / "RELEASE-SHA256SUMS").exists())

    def test_corrupt_ssh_helper_copy_is_not_published(self):
        helper = self.helper()
        write = Path.write_bytes

        def corrupt(path, data):
            return write(path, data + b"changed" if path.name == helper.name else data)

        with mock.patch.object(Path, "write_bytes", corrupt), self.assertRaisesRegex(ValueError, "校验失败"):
            self.run_preparation(include_ssh_helper=True, archived_helper=helper.read_bytes())
        bundle = self.apk.parent / "artifacts/releases/0.1.1"
        self.assertFalse((bundle / helper.name).exists())
        self.assertFalse((bundle / "RELEASE-SHA256SUMS").exists())

    def test_ssh_helper_cannot_follow_output_link_or_survive_as_an_unlisted_asset(self):
        helper = self.helper()
        bundle = self.apk.parent / "artifacts/releases/0.1.1"
        bundle.mkdir(parents=True)
        target = bundle / helper.name
        target.symlink_to(self.apk)
        original = self.apk.read_bytes()
        with self.assertRaisesRegex(ValueError, "douya-ssh"):
            self.run_preparation(include_ssh_helper=True, archived_helper=helper.read_bytes())
        self.assertEqual(original, self.apk.read_bytes())
        target.unlink()
        target.write_bytes(b"keep")
        with self.assertRaisesRegex(ValueError, "douya-ssh"):
            self.run_preparation()
        self.assertEqual(b"keep", target.read_bytes())

    def test_automatic_mode_binds_source_and_checks_pr_handoff_without_shared_restamp(self):
        bundle, _, calls, _ = self.run_preparation(automatic=True)
        manifest = json.loads((bundle / "app-update.json").read_text())
        self.assertEqual("c" * 40, manifest["sourceCommit"])
        self.assertEqual("b" * 40, manifest["sourceTree"])
        self.assertIn("确认本次合并交接", calls)
        self.assertNotIn("确认最新交接", calls)

    def test_merge_mode_without_source_binding_is_rejected_before_build(self):
        arguments = ["prepare", "--version", "0.1.1", "--version-code", "2", "--channel", "workspacecheck", "--merge-base", "a" * 40]
        with mock.patch.object(sys, "argv", arguments), mock.patch.object(release, "ROOT", self.apk.parent), \
                mock.patch.object(release, "run") as run:
            with self.assertRaisesRegex(ValueError, "绑定提交"):
                release.main()
            run.assert_not_called()

    def test_force_native_flag_only_changes_native_task_cache_policy(self):
        command = release.build_command("workspacecheck", "0.1.100", 100, True)
        self.assertIn("-PtanukiForceNative=true", command)
        self.assertIn("scripts/native-cache.init.gradle", command)
        self.assertNotIn("--rerun-tasks", command)
        self.assertNotIn("-PtanukiForceNative=true", release.build_command("workspacecheck", "0.1.100", 100))

    def test_force_native_cannot_rebuild_fixed_apk_or_production(self):
        for channel, extra in (("workspacecheck", ["--verified-apk", str(self.apk)]), ("production", [])):
            arguments = ["prepare", "--version", "0.1.1", "--version-code", "2", "--channel", channel, "--force-native", *extra]
            with mock.patch.object(sys, "argv", arguments), mock.patch.object(release, "run") as run:
                with self.assertRaisesRegex(ValueError, "强制 native 仅用于"):
                    release.main()
                run.assert_not_called()

    def test_production_cannot_use_automatic_merge_handoff_exception(self):
        options = mock.Mock(version="0.1.1", version_code=2, channel="production", source_commit="c" * 40, merge_base="a" * 40)
        with mock.patch.object(release, "ROOT", self.apk.parent), mock.patch.object(release, "pinned_source", return_value="b" * 40), \
                mock.patch.object(release, "run") as run:
            with self.assertRaisesRegex(ValueError, "production 仍需严格"):
                release.prepare(options, None, None)
            run.assert_not_called()

    def test_verified_mode_still_rejects_wrong_actual_identity(self):
        with self.assertRaises(ValueError):
            self.run_preparation(metadata=self.metadata | {"actual_package": "com.tanuki.modern"})
        self.assertFalse((self.apk.parent / "artifacts/releases/0.1.1/app-update.json").exists())

    def test_default_preparation_still_runs_the_channel_build(self):
        bundle, expected, calls, inspected = self.run_preparation(verified=False)
        self.assertIn("构建指定渠道", calls)
        self.assertEqual(release.build_apk_path(self.apk.parent, "workspacecheck", "0.1.1"), inspected[0])
        self.assertEqual(expected, (bundle / "Tanuki-0.1.1-workspacecheck-arm64-release.apk").read_bytes())

    def test_verified_cli_bad_hash_fails_before_external_tools(self):
        arguments = ["prepare-app-release.py", "--version", "0.1.1", "--version-code", "2", "--channel", "workspacecheck",
                     "--verified-apk", str(self.apk), "--verified-apk-sha256", "a" * 64]
        with mock.patch.object(sys, "argv", arguments), mock.patch.object(release, "run") as run:
            with self.assertRaises(ValueError):
                release.main()
            run.assert_not_called()

    def test_source_archive_keeps_confirmed_root_directory(self):
        spec = importlib.util.spec_from_file_location("source_package", ROOT / "scripts/package-source.py")
        source = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(source)
        source.ROOT = self.apk.parent
        source.FILES, source.TREES, source.EXTRAS = ("fixture.txt",), (), ()
        (source.ROOT / "fixture.txt").write_text("synthetic-public-source")
        (source.ROOT / "docs").mkdir()
        (source.ROOT / "docs/ARTIFACTS.md").write_text("合成目录说明")
        with contextlib.redirect_stdout(io.StringIO()):
            source.main("0.1.1")
        output = source.ROOT / "artifacts/sources/Tanuki-0.1.1-source.zip"
        with zipfile.ZipFile(output) as archive:
            self.assertEqual(["Tanuki-0.1.1/fixture.txt"], archive.namelist())
        expected = f"{hashlib.sha256(output.read_bytes()).hexdigest()}  sources/{output.name}\n"
        self.assertEqual(expected, (source.ROOT / "artifacts/SOURCE-SHA256SUMS").read_text())
        self.assertEqual("合成目录说明", (source.ROOT / "artifacts/README.md").read_text())
        self.assertFalse((source.ROOT / "artifacts" / output.name).exists())

    def test_release_collects_only_categorized_source_outputs(self):
        root = self.apk.parent
        sources = root / "artifacts/sources"
        (sources / "native").mkdir(parents=True)
        (sources / "Tanuki-0.1.1-source.zip").write_bytes(b"synthetic-source")
        (sources / "native/Tanuki-native-corresponding-sources.tar.gz").write_bytes(b"synthetic-native")
        bundle = root / "artifacts/releases/0.1.1"
        bundle.mkdir(parents=True)
        release.copy_source_attachments(root, bundle, "0.1.1")
        self.assertEqual(b"synthetic-source", (bundle / "Tanuki-0.1.1-source.zip").read_bytes())
        self.assertEqual(b"synthetic-native", (bundle / "Tanuki-native-corresponding-sources.tar.gz").read_bytes())
        self.assertIn("  Tanuki-native-corresponding-sources.tar.gz\n", (bundle / "native-source-SHA256SUMS").read_text())
        self.assertEqual(3, len(list(bundle.iterdir())))

    def test_native_source_allowlist_follows_new_directory_only(self):
        spec = importlib.util.spec_from_file_location("source_package", ROOT / "scripts/package-source.py")
        source = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(source)
        expected = {"artifacts/sources/native/Tanuki-native-corresponding-sources.tar.gz", "artifacts/sources/native/native-source-SHA256SUMS"}
        self.assertEqual(expected, set(source.EXTRAS))
        for name in expected:
            self.assertTrue(source.public_name(Path(name)))
        self.assertFalse(source.public_name(Path("artifacts/archive/old.apk")))
        self.assertFalse(source.public_name(Path("artifacts/Tanuki-native-corresponding-sources.tar.gz")))

    def test_production_apk_is_staged_separately_from_release_bundles(self):
        path = release.build_apk_path(self.apk.parent, "production", "0.1.1")
        self.assertEqual(self.apk.parent / "artifacts/builds/production/0.1.1/Tanuki-0.1.1-arm64-release.apk", path)
        self.assertIn('artifacts/builds/production/$TANUKI_VERSION_NAME', (ROOT / "scripts/sign-release.sh").read_text())
        self.assertEqual(self.apk.parent / "app/build/outputs/apk/modern/release/app-modern-release.apk",
                         release.build_apk_path(self.apk.parent, "workspacecheck", "0.1.1"))

    def test_workspace_payload_requires_sdk_non_debuggable_and_native_arm64(self):
        def archive(libraries):
            with zipfile.ZipFile(self.apk, "w") as output:
                for name, content in libraries.items():
                    output.writestr(name, content)
        elf = b"\x7fELF\x02\x01" + b"\x00" * 12 + b"\xb7\x00"
        required = {"lib/arm64-v8a/" + n: elf for n in ("libproot.so", "libproot-loader.so", "libsupervisor.so")}
        archive(required)
        def inspect(command, label, **kwargs):
            return {"target-sdk": "28", "min-sdk": "26", "debuggable": "false"}[command[2]]
        with mock.patch.object(release, "run", side_effect=inspect):
            release.inspect_workspace_payload(self.apk, Path("/synthetic-sdk"))
            for changes in ({}, {"lib/arm64-v8a/libproot.so": b""}, {"lib/x86/libother.so": b"synthetic"}):
                archive(changes if not changes else required | changes)
                with self.assertRaises(ValueError):
                    release.inspect_workspace_payload(self.apk, Path("/synthetic-sdk"))
        archive(required)
        for values in (("34", "false", "26"), ("28", "false", "27"), ("28", "true", "26")):
            with mock.patch.object(release, "run", side_effect=values), self.assertRaises(ValueError):
                release.inspect_workspace_payload(self.apk, Path("/synthetic-sdk"))

    def test_douya_requires_flutter_aot_and_tawcroot_without_rejecting_old_apks(self):
        elf = b"\x7fELF\x02\x01" + b"\x00" * 12 + b"\xb7\x00"
        base = {f"lib/arm64-v8a/{n}.so": elf for n in ("libproot", "libproot-loader", "libsupervisor")}
        extra = {f"lib/arm64-v8a/{n}.so": elf for n in ("libflutter", "libapp", "libtawcroot")}
        extra["assets/flutter_assets/AssetManifest.bin"] = b"{}"

        def check(contents, version="0.1.22", code=27, target="34"):
            with zipfile.ZipFile(self.apk, "w") as archive:
                for name, data in contents.items():
                    archive.writestr(name, data)
            with mock.patch.object(release, "run", side_effect=[target, "false", "26"]):
                release.inspect_workspace_payload(self.apk, Path("/synthetic-sdk"), version, code)

        check(base, "0.1.21", 26)
        check(base | extra)
        direct = {"assets/direct-arm64/" + name: elf for name in (
            "ld-linux-aarch64.so.1", "libc.so.6", "libdl.so.2", "libm.so.6", "libpthread.so.0",
            "libresolv.so.2", "librt.so.1", "libutil.so.1")}
        direct["assets/direct.cjs"] = b"preload"
        direct["assets/acp/setup.cjs"] = b"installer"
        check(base | extra | direct, "0.1.23", 28, "28")
        cli = {k: v for k, v in direct.items() if "acp/" not in k}
        cli.update({"assets/cli/" + name: b"cli" for name in ("setup.cjs", "bridge.cjs", "codex-login.cjs", "guest_pty.py")})
        check(base | extra | cli, "0.1.25", 30, "28")
        manager={"lib/arm64-v8a/libdouya-runtime.so":elf}
        check(base | extra | cli | manager, "0.1.42", 47, "28")
        extensions = {"lib/arm64-v8a/libdouya-project.so": elf, "assets/cli/mcp-session.cjs": b"client",
                      "assets/cli/local-tools.cjs": b"bridge", "assets/tools/douya-mcp.mjs": b"tools"}
        current = base | extra | cli | manager | extensions
        check(current, "0.1.44", 49, "28")
        gateway = {"lib/arm64-v8a/libdouya-magpie.so": elf, "assets/licenses/Magpie-MIT.txt": b"MIT",
                   "assets/licenses/Magpie-dependencies.txt": b"notices"}
        check(current | gateway, "0.1.59", 64, "28")
        for absent in gateway:
            with self.subTest(missing=absent), self.assertRaises(ValueError):
                check({k:v for k,v in (current | gateway).items() if k != absent}, "0.1.59", 64, "28")
        for absent in extensions:
            with self.subTest(missing=absent), self.assertRaises(ValueError):
                check({k:v for k,v in current.items() if k != absent}, "0.1.44", 49, "28")
        with self.assertRaises(ValueError):
            check(base | extra | cli, "0.1.42", 47, "28")
        with self.assertRaises(ValueError):
            check(base | extra | cli | direct, "0.1.25", 30, "28")
        for absent in cli:
            with self.assertRaises(ValueError):
                check(base | extra | {k:v for k,v in cli.items() if k != absent}, "0.1.25", 30, "28")
        for absent in direct:
            with self.assertRaises(ValueError):
                check(base | extra | {k:v for k,v in direct.items() if k != absent}, "0.1.23", 28, "28")
        with self.assertRaises(ValueError):
            check(base | extra | direct, "0.1.23", 28, "34")
        for name in extra:
            with self.subTest(missing=name), self.assertRaises(ValueError):
                check({k: v for k, v in (base | extra).items() if k != name})
            with self.subTest(empty=name), self.assertRaises(ValueError):
                check(base | extra | {name: b""})
        for version, code in (("0.1.22", 27), ("0.1.100", 26), ("0.1.21", 27)):
            with self.subTest(version=version, code=code), self.assertRaises(ValueError):
                check(base, version, code)
        with self.assertRaises(ValueError):
            check(base | {"lib/arm64-v8a/libflutter.so": elf}, "0.1.14", 19)
        with self.assertRaises(ValueError):
            check(base | extra | {"lib/arm64-v8a/libapp.so": b"x" * 20})
        with self.assertRaises(ValueError):
            check(base | extra | {"assets/flutter_assets/kernel_blob.bin": b"debug"})

    def test_device_preflight_accepts_complete_debug_or_aot_but_not_a_partial_chat(self):
        spec = importlib.util.spec_from_file_location("device_fixture", ROOT / "scripts/device-preflight.py")
        preflight = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(preflight)
        legacy = set(preflight.REQUIRED_LIBS)
        common = legacy | {"lib/arm64-v8a/libtawcroot.so", "lib/arm64-v8a/libflutter.so",
                           "assets/flutter_assets/AssetManifest.bin"}
        debug = common | {"assets/flutter_assets/kernel_blob.bin", "assets/flutter_assets/isolate_snapshot_data"}
        aot = common | {"lib/arm64-v8a/libapp.so"}

        def check(names, version="0.1.14", code=19):
            with zipfile.ZipFile(self.apk, "w") as archive:
                for name in names:
                    archive.writestr(name, b"synthetic")
            preflight.apk_abis(self.apk, version, code)

        check(legacy, "0.1.21", 26)
        check(debug)
        check(aot)
        for missing in debug - legacy:
            with self.subTest(missing=missing), self.assertRaises(preflight.GateError):
                check(debug - {missing})
        with self.assertRaises(preflight.GateError):
            check(legacy, "0.1.22", 27)
        with self.assertRaises(preflight.GateError):
            check(debug | aot)

    def test_source_pin_requires_exact_clean_commit(self):
        with mock.patch.object(release, "run", side_effect=["a" * 40, "", "b" * 40]):
            self.assertEqual("b" * 40, release.pinned_source("a" * 40))
        for output in (["c" * 40, ""], ["a" * 40, " M source.txt"]):
            with mock.patch.object(release, "run", side_effect=output), self.assertRaises(ValueError):
                release.pinned_source("a" * 40)

    def test_native_checksum_is_relative_to_the_published_bundle(self):
        native = self.apk.parent / "Tanuki-native-corresponding-sources.tar.gz"
        native.write_bytes(b"synthetic-native-sources")
        release.native_checksum(self.apk.parent)
        expected = f"{hashlib.sha256(native.read_bytes()).hexdigest()}  {native.name}\n"
        self.assertEqual(expected, (native.parent / "native-source-SHA256SUMS").read_text())
        self.assertNotIn("artifacts/", expected)

    def test_existing_bundle_must_be_same_version_and_match_local_apks(self):
        entry = self.entry()
        # 合成文件名必须与条目相符，不能靠清单描述不存在的附件。
        good = self.apk.with_name(entry["assetName"])
        good.write_bytes(self.apk.read_bytes())
        self.assertEqual([entry], release.prior_entries(self.apk.parent, "0.1.1", 2, {"schemaVersion": 1, "packages": [entry]}))
        good.write_bytes(b"corrupted")
        with self.assertRaises(ValueError):
            release.prior_entries(self.apk.parent, "0.1.1", 2, {"schemaVersion": 1, "packages": [entry]})


if __name__ == "__main__":
    unittest.main()
