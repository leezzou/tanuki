#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""审核已构建的电脑端附件。--run 仅用于本机刚生成的可信包和普通用户。"""
import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import platform
import re
import shutil
import socket
import ssl
import stat
import subprocess
import sys
import tempfile
import time
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[1]
LOCK = json.loads((ROOT / "bundle" / "node-lock.json").read_text("utf8"))
SYSTEMS = {"win32": "windows", "darwin": "macos", "linux": "linux"}
START = {"windows": "start.cmd", "linux": "start.sh", "macos": "start.command"}
stage = "开始"


def progress(text):
    global stage
    stage = text
    print(text, flush=True)


def check(result):
    if not result:
        raise ValueError("未满足验收条件")


def host_arch():
    cpu = platform.machine().lower()
    return SYSTEMS[sys.platform] + "-" + {"amd64": "x64", "x86_64": "x64",
                                         "aarch64": "arm64", "arm64": "arm64"}[cpu]


def check_cpu(head, system, arch):
    arm = arch == "arm64"
    if system == "macos":
        check(head[:4] == bytes.fromhex("cffaedfe"))
        check(int.from_bytes(head[4:8], "little") == (0x100000c if arm else 0x1000007))
    elif system == "linux":
        check(head[:6] == b"\x7fELF\x02\x01")
        check(int.from_bytes(head[18:20], "little") == (183 if arm else 62))
    else:
        offset = int.from_bytes(head[60:64], "little")
        check(head[:2] == b"MZ" and head[offset:offset + 4] == b"PE\0\0")
        check(int.from_bytes(head[offset+4:offset+6], "little") == (0xaa64 if arm else 0x8664))


def audit(file, dest=None):
    target = file.stem.removeprefix("douya-host-")
    check(file.name == "douya-host-" + target + ".zip" and target in LOCK["archives"])
    system, cpu = target.split("-")
    prefix = "Douya-Host-" + target + "/"
    node = "runtime/node.exe" if system == "windows" else "runtime/bin/node"
    npm = "runtime/" + ("" if system == "windows" else "lib/") + "node_modules/npm/"
    check(dest is None or target == host_arch())
    progress("检查 " + target)
    with zipfile.ZipFile(file) as archive:
        expected = LOCK["archives"][target]
        source = json.loads(archive.read(prefix + "runtime/origin.json"))
        check(SYSTEMS[source["platform"]] == system and source["arch"] == cpu)
        check(source["version"] == LOCK["version"] and source["npm"] == LOCK["npm"])
        check(source["sha256"] == expected["sha256"] and source["bytes"] == expected["bytes"])
        check(source["url"] == "https://nodejs.org/dist/v" + LOCK["version"] + "/" + expected["file"])
        sums = archive.read(prefix + "runtime/SHASUMS256.txt")
        check(hashlib.sha256(sums).hexdigest() == source["sums256"] == LOCK["sums256"])
        check(expected["sha256"] + "  " + expected["file"] in sums.decode("ascii").splitlines())
        signed = archive.read(prefix + "runtime/SHASUMS256.txt.asc")
        check(hashlib.sha256(signed).hexdigest() == source["signed256"] == LOCK["signed256"])
        check(sums in signed and source["signer"] == LOCK["signer"])
        records = {}
        for row in archive.read(prefix + "SHA256SUMS").decode("utf8").splitlines():
            digest, path = row.split("  ", 1)
            check(path not in records and re.fullmatch("[a-f0-9]{64}", digest))
            records[path] = digest
        required = {START[system], node, npm + "LICENSE", npm + "bin/npm-cli.js", "runtime/LICENSE",
                    "scripts/douya-ssh.mjs", "LICENSE", "THIRD_PARTY_NOTICES", "host-service/host.cjs",
                    "host-service/portable.cjs", "host-service/lan-presence.cjs",
                    "host-service/desktop-update.cjs", "host-service/first-connect.cjs", "host-service/release.json",
                    "host-service/terminal-install.cjs", "host-service/terminal.cjs"}
        if system == "linux":
            required.update("runtime/include/node/" + f for f in
                            ("node_api.h","node_api_types.h","js_native_api.h","js_native_api_types.h","node_version.h"))
        check(required <= records.keys() and len(records) + 1 + int(system == "linux") == len(archive.infolist()))
        release_file = prefix + "host-service/release.json"
        check(0 < archive.getinfo(release_file).file_size <= 512)
        stamp = json.loads(archive.read(release_file))
        check(set(stamp) == {"schemaVersion", "version", "channel"} and type(stamp["schemaVersion"]) is int
              and stamp["schemaVersion"] == 1 and stamp["channel"] in ("workspacecheck", "production")
              and re.fullmatch(r"(?:0|[1-9][0-9]{0,7})(?:\.(?:0|[1-9][0-9]{0,7})){2}", stamp["version"]))
        check(records[node] == expected["node256"] == source["node256"])
        check(set(START.values()).intersection(records) == {START[system]})
        checked_cpu = False
        for item in archive.infolist():
            if item.is_dir():
                check(system == "linux" and item.filename == prefix + "runtime/include/node/")
                check(item.external_attr >> 16 == 0o40755)
                if dest:
                    (dest / "runtime/include/node").mkdir(mode=0o755, parents=True)
                continue
            check(item.filename.startswith(prefix) and stat.S_ISREG(item.external_attr >> 16))
            name = item.filename[len(prefix):]
            check(not re.search(r'[\x00-\x1f\x7f:<>?|*"\\]', name))
            check(all(part not in ("", ".", "..") for part in name.split("/")))
            check(not name.startswith(("host-service/test/", "host-service/ci/")))
            executable = name in (node, START[system])
            check(bool(item.external_attr >> 16 & 0o111) == executable)
            checksum = hashlib.sha256()
            with archive.open(item) as data:
                path = dest / name if dest else None
                if path:
                    path.parent.mkdir(parents=True, exist_ok=True)
                with (path.open("xb") if path else open(os.devnull, "wb")) as out:
                    for block in iter(lambda: data.read(1024 * 1024), b""):
                        if name == node and not checked_cpu:
                            check_cpu(block, system, cpu)
                            checked_cpu = True
                        checksum.update(block)
                        if path:
                            out.write(block)
                if path and executable:
                    path.chmod(0o755)
            if name != "SHA256SUMS":
                check(checksum.hexdigest() == records.pop(name))
        check(not records and checked_cpu)
    return START[system], node, npm + "bin/npm-cli.js"


def fixture_env(root):
    env = {"HOME": str(root / "home"), "PATH": str(root / "bin"), "TMPDIR": str(root / "tmp"),
           "LANG": "en_US.UTF-8", "TERM": "xterm-256color", "NPM_CONFIG_OFFLINE": "true"}
    for d in ("home", "tmp", "bin", "project"):
        (root / d).mkdir(mode=0o700)
    if sys.platform == "win32":
        for key in ("SystemRoot", "WINDIR", "COMSPEC", "PATHEXT", "SystemDrive"):
            if os.environ.get(key):
                env[key] = os.environ[key]
        env.update(USERPROFILE=env["HOME"], TEMP=env["TMPDIR"], TMP=env["TMPDIR"],
                   LOCALAPPDATA=str(root / "local"), APPDATA=str(root / "appdata"))
        for d in ("local", "appdata"):
            (root / d).mkdir()
        env["PATH"] += ";" + str(Path(env["SystemRoot"]) / "System32")
    check(not shutil.which("node", path=env["PATH"]))
    return env


def paired(home, port, invite, project):
    # 邀请和本次配对得到的临时标识只在内存中处理。使用测试 HOME 里刚生成的公有证书。
    host, pin, ticket = invite.groups()
    context = ssl.create_default_context(cafile=str(home / ".douya-host/identity/certificate"))
    check(context.verify_mode == ssl.CERT_REQUIRED and context.check_hostname)

    def rpc(method, params, auth=None):
        frame = dict(v=1, hostId=host, agentId="", sessionId="", taskId="", seq=0,
                     id=str(uuid.uuid4()), method=method, params=params)
        body = json.dumps(frame).encode("ascii")
        with socket.create_connection(("127.0.0.1", port), timeout=10) as connection:
            with context.wrap_socket(connection, server_hostname="douya-host.localhost") as tls:
                digest = hashlib.sha256(tls.getpeercert(binary_form=True)).digest()
                check(base64.urlsafe_b64encode(digest).decode().rstrip("=") == pin)
                header = (f"POST /v1 HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n"
                          f"Content-Type: application/json\r\nContent-Length: {len(body)}\r\nConnection: close\r\n")
                if auth:
                    header += "Authorization: Bearer " + auth + "\r\n"
                tls.sendall((header + "\r\n").encode("ascii") + body)
                response = http.client.HTTPResponse(tls)
                response.begin()
                check(response.status == 200 and response.getheader("cache-control") == "no-store")
                data = json.loads(response.read(128 * 1024))
                check(data["id"] == frame["id"] and data["hostId"] == host)
                return data["result"]

    progress("校验证书并配对")
    phone = rpc("host.pair", {"invite": ticket, "name": "Synthetic"})
    auth = phone["deviceId"] + "." + phone["secret"]
    progress("检查项目、助手及默认权限")
    info = rpc("host.info", {}, auth)
    check(info["agents"] == ["CODEX"] and info["cwd"] == str(project))
    check(info["permissions"] == ["chat"] and info["terminal"] is False)
    inventory = rpc("host.agents", {}, auth)["agents"]
    check(len(inventory) == 1 and inventory[0]["available"] and inventory[0]["version"] == "0.0.1")
    check(rpc("host.revoke", {}, auth)["revoked"] is True)


def interactive(root, launcher, node, env, first=False):
    import fcntl
    import pty
    import select
    import struct
    import termios

    check(os.getuid() != 0 and os.geteuid() == os.getuid())
    # 只实现 --version 的合成助手。运行时必须来自刚解压的包；不执行模型任务或本机 CLI。
    fixture = root / "bin/codex"
    fixture.write_text("#!/usr/bin/env node\n" +
                       "if (process.argv.length !== 3 || process.argv[2] !== '--version' || process.execPath !== " +
                       json.dumps(str(node)) + ") process.exit(2);\nconsole.log('codex-cli 0.0.1');\n", "utf8")
    fixture.chmod(0o700)
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    project = root / "project"
    argv = [str(launcher), "--workspace", str(project), "--listen", "127.0.0.1", "--port", str(port),
            "--name", "Fixture", "--agents", "CODEX", "--files", "none"]
    master, slave = pty.openpty()
    fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 120, 220, 0, 0))
    proc = subprocess.Popen(argv[:1] if first else argv, cwd=root, env=env, stdin=slave, stdout=slave, stderr=slave,
                            start_new_session=True)
    os.close(slave)
    stream = bytearray()

    def expect(text):
        deadline = time.monotonic() + 35
        needle = text.encode()
        while needle not in stream:
            remaining = deadline - time.monotonic()
            check(remaining > 0 and select.select([master], [], [], remaining)[0])
            chunk = os.read(master, 16384)
            check(chunk and len(stream) < 128 * 1024)
            stream.extend(chunk)
        end = stream.index(needle) + len(needle)
        section = bytes(stream[:end]).decode("utf8", "replace")
        del stream[:end]
        return section

    def closed():
        with socket.socket() as probe:
            probe.settimeout(2)
            check(probe.connect_ex(("127.0.0.1", port)) != 0)

    try:
        if first:
            progress("检查解压后无参数启动和回车退出")
            check("u 检查电脑端更新" in expect("项目文件夹（可拖入）"))
            os.write(master, b"\r")
        else:
            progress("检查首次启动和助手发现")
            expect("每次须电脑批准 [y/N]")
            os.write(master, b"\r")
            check("0.0.1" in expect("助手编号"))
            os.write(master, b"1\r")
            review = expect("选择操作")
            check(all(x in review for x in ("文件  关闭", "终端  关闭", "安装申请  关闭", f"127.0.0.1:{port}")))
            closed()
            progress("确认本机回环邀请")
            os.write(master, b"p\r")
            display = expect("核对主机指纹")
            invite = re.search(r"douya-host://127\.0\.0\.1:" + str(port) +
                               r"/v1/([0-9a-f-]{36})#([A-Za-z0-9_-]{43})\.([A-Za-z0-9_-]{43})", display)
            check(invite)
            expect("操作（? 帮助）")
            paired(root / "home", port, invite, project)
            progress("检查退出与释放端口")
            os.write(master, b"q\r")
        # 关闭期间仍要消费终端队列，部分系统会等待最后一行送到终端才释放 TTY。
        deadline = time.monotonic() + 12
        while proc.poll() is None and time.monotonic() < deadline:
            if select.select([master], [], [], 0.2)[0]:
                try:
                    if not os.read(master, 16384):
                        break
                except OSError:
                    break
        check(proc.wait(timeout=2) == 0)
        closed()
        check(not any(project.iterdir()))
    finally:
        os.close(master)
        if proc.poll() is None:
            proc.terminate()
            proc.wait(timeout=10)


def run(archive):
    with tempfile.TemporaryDirectory(prefix="Douya test ") as folder:
        root = Path(folder).resolve()
        package = root / "Douya 临时"
        launch, runtime, npm = audit(archive, package)
        env = fixture_env(root)
        node = package / runtime
        start = package / launch
        progress("验证独立 Node、npm 和无全局 Node 启动")
        for args, answer in (([str(node), "--version"], "v" + LOCK["version"]),
                             ([str(node), str(package / npm), "--version"], LOCK["npm"])):
            result = subprocess.run(args, cwd=root, env=env, stdin=subprocess.DEVNULL, capture_output=True, timeout=15)
            check(result.returncode == 0 and result.stdout.decode().strip() == answer)
        launch_env = dict(env, NODE_OPTIONS="--invalid-test-option")
        if sys.platform == "win32":
            args = [env["COMSPEC"], "/d", "/c", "start.cmd", "--help"]
        else:
            args = [str(start), "--help"]
        result = subprocess.run(args, cwd=package, env=launch_env, stdin=subprocess.DEVNULL,
                                capture_output=True, timeout=15)
        check(result.returncode == 0 and "--check-update" in result.stdout.decode())
        stamp = json.loads((package / "host-service/release.json").read_bytes())
        result = subprocess.run([*args[:-1], "--version"], cwd=package, env=launch_env, stdin=subprocess.DEVNULL,
                                capture_output=True, timeout=15)
        channel = "预发布渠道" if stamp["channel"] == "workspacecheck" else "正式渠道"
        check(result.returncode == 0 and "豆芽电脑端 " + stamp["version"] + " · " + channel in result.stdout.decode())
        check(not (root / "home/.douya-host").exists() and not (root / "local/DouyaHost").exists())
        if sys.platform != "win32":
            interactive(root, start, node, launch_env, first=True)
            interactive(root, start, node, launch_env)
        else:
            progress("Windows 已检查启动帮助，未运行交互配对")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archives", nargs="+", type=Path)
    parser.add_argument("--run", action="store_true", help="仅运行本机架构，Unix 下同时验证终端内配对")
    args = parser.parse_args()
    for file in args.archives:
        if args.run:
            run(file)
        else:
            audit(file)
    progress("检查完成")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        # 不记录邀请、证书、请求、回包或终端内容。
        import traceback
        line = [f.lineno for f in traceback.extract_tb(exc.__traceback__) if f.filename == __file__][-1]
        print(f"失败 {stage}  {type(exc).__name__}  L{line}", file=sys.stderr)
        sys.exit(1)
