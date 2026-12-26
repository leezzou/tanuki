#!/usr/bin/env python3
"""仅在指定隔离模拟器上验证 SSH 终端。依赖 paramiko 4 与 cryptography，不安装应用。"""

import argparse
from contextlib import contextmanager
from pathlib import Path
from types import SimpleNamespace
import ssl
import sys
import tempfile
import base64
import hashlib
import io
import logging
import re
import secrets
import socket
import subprocess
import threading
import time

import paramiko
from cryptography.hazmat.primitives.asymmetric import ed25519
from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat


class Endpoint(paramiko.ServerInterface):
    """仅接受临时测试连接与三组固定控制字节，没有命令执行、系统账号和文件访问入口。"""

    def __init__(self):
        self.auth = []
        self.pty = []
        self.sizes = set()
        self.grid = {}
        self.shells = []
        self.closed = set()
        self.first_closed = threading.Event()
        self.done = set()
        self.errors = []
        self.workers = []
        self.names = {}

    def get_allowed_auths(self, username):
        return "password"

    def check_auth_none(self, username):
        self.auth.append("none")
        return paramiko.AUTH_FAILED

    def check_auth_password(self, username, password):
        if username == "fixture" and password == "isolated-test-only":
            self.auth.append("accepted")
            return paramiko.AUTH_SUCCESSFUL
        self.auth.append("denied")
        return paramiko.AUTH_FAILED

    def check_channel_request(self, kind, chanid):
        if kind != "session" or len(self.names) >= 3:
            self.errors.append("channel")
            return paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED
        # 首个页面退出时必须已经收回 SSH 通道，不能等最后断开整台电脑才清理。
        if len(self.names) == 2 and not self.first_closed.wait(2):
            self.errors.append("old-page")
            return paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED
        self.names[chanid] = "ABC"[len(self.names)]
        return paramiko.OPEN_SUCCEEDED

    def check_channel_pty_request(self, channel, term, width, height, pixelwidth, pixelheight, modes):
        name = self.names[channel.get_id()]
        # 当前页的第二个窗口沿用 A 真正交给服务器的尺寸。新页面单独测量。
        expected = self.grid.get("A") if name == "B" else (80, 24)
        if (term != b"xterm-256color" or name in self.grid or (width, height) != expected or
                name == "B" and ("A" not in self.sizes or expected == (80, 24))):
            self.errors.append("initial-size")
            return False
        self.grid[name] = (width, height)
        self.pty.append(name)
        return True

    def check_channel_window_change_request(self, channel, width, height, pixelwidth, pixelheight):
        name = self.names[channel.get_id()]
        if (name not in self.grid or self.grid[name] == (width, height) or
                not 2 <= width <= 500 or not 1 <= height <= 200):
            self.errors.append("resize")
            return False
        self.grid[name] = (width, height)
        self.sizes.add(name)
        return True

    def check_channel_exec_request(self, channel, command):
        self.errors.append("exec")
        return False

    def check_channel_shell_request(self, channel):
        name = self.names[channel.get_id()]
        if name not in self.pty or name in self.shells:
            self.errors.append("shell")
            return False
        self.shells.append(name)
        worker = threading.Thread(target=self.exchange, args=(channel, name), daemon=True)
        self.workers.append(worker)
        worker.start()
        return True

    def exchange(self, channel, name):
        # 夹具只比较指定字节，不回显输入，不启动操作系统 shell。测试失败也不记录收到的内容。
        def expect(byte):
            if channel.recv(1) != byte:
                raise ValueError("input")

        try:
            channel.settimeout(50)
            prompt = f"~{name}-豆芽🌱~".encode()
            channel.sendall(prompt[:10])
            time.sleep(.025)
            channel.sendall(prompt[10:])
            if name == "A":
                expect(b"\x1b")
                # 足够触发显示回执。必须先由 Flutter xterm 解析光标位置查询并送回合法应答。
                channel.sendall(b"z" * 32768 + b"~A-ESC~\x1b[6n")
                response = bytearray()
                while len(response) < 20 and not response.endswith(b"R"):
                    byte = channel.recv(1)
                    if not byte:
                        break
                    response.extend(byte)
                if not re.fullmatch(rb"\x1b\[[1-9][0-9]{0,2};[1-9][0-9]{0,2}R", response):
                    raise ValueError("cursor")
                channel.sendall(b"~A-PARSED~")
                expect(b"\t")
                channel.sendall(b"~A-TAB~")
            elif name == "B":
                expect(b"\t")
                channel.sendall(b"~B-TAB~")
                expect(b"\x1b")
                channel.sendall(b"~B-ESC~")
                # 真实 SSH 服务器可以先关闭输出方向，稍后再单独发送退出码。
                channel.shutdown_write()
                time.sleep(.075)
                channel.send_exit_status(17)
                channel.close()
            else:
                expect(b"\x1b")
                channel.sendall(b"~C-ESC~")
            self.done.add(name)
            if name != "B":
                try:
                    if channel.recv(1):
                        raise ValueError("replay")
                except (EOFError, OSError) as error:
                    if name != "C" or isinstance(error, socket.timeout):
                        raise
            self.closed.add(name)
            if name == "A":
                self.first_closed.set()
        except (ValueError, EOFError, OSError, paramiko.SSHException):
            self.errors.append("exchange-" + name)
            channel.close()


def serve(listener, key, endpoints, stop):
    while not stop.is_set():
        try:
            peer, _ = listener.accept()
        except socket.timeout:
            continue
        with peer:
            peer.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            ssh = paramiko.Transport(peer)
            ssh.add_server_key(key)
            endpoint = Endpoint()
            endpoints.append(endpoint)
            channels = []
            try:
                ssh.start_server(server=endpoint)
                while ssh.is_active() and not stop.is_set():
                    channel = ssh.accept(.05)
                    if channel is not None:
                        channels.append(channel)
            except (EOFError, OSError, paramiko.SSHException):
                pass
            finally:
                ssh.close()
                for worker in endpoint.workers:
                    worker.join(2)


def check_server(endpoints):
    if (len(endpoints) != 2 or endpoints[0].auth or endpoints[0].names or
            endpoints[1].auth not in (["none", "accepted"], ["accepted"])):
        raise RuntimeError("未验证首次指纹探测无认证及整次测试仅登录一次")
    endpoint = endpoints[1]
    if (endpoint.pty != list("ABC") or endpoint.shells != list("ABC") or
            endpoint.sizes != set("ABC") or endpoint.done != set("ABC") or
            endpoint.closed != set("ABC") or endpoint.errors or
            any(thread.is_alive() for thread in endpoint.workers)):
        raise RuntimeError(f"SSH 终端验证失败，窗口数 {len(endpoint.shells)}，"
                           f"尺寸更新 {len(endpoint.sizes)}，关闭 {len(endpoint.closed)}，"
                           f"失败阶段 {endpoint.errors[:3]}")


@contextmanager
def terminal_route(port, through_relay):
    """仅向测试模拟器转发一个回环端口。中继模式使用随用随弃的 TLS 证书。"""
    if not through_relay:
        yield port, []
        return

    sys.path.insert(0, str(Path(__file__).resolve().parent / "remote-relay"))
    try:
        import protocol
        import host_agent
        import relay
        from test_remote_relay import generate_cert
    finally:
        sys.path.pop(0)

    with tempfile.TemporaryDirectory(prefix="douya-ssh-relay-") as work:
        cert, key = generate_cert(Path(work))
        pin = relay._certificate_pin(str(cert))
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain(cert, key)
        rooms = relay.RoomManager(ttl_seconds=120, max_rooms=1)

        class FixtureHandler(relay.RelayHandler):
            manager = rooms

        with relay.RelayServer(("127.0.0.1", 0), FixtureHandler, context, rooms) as server:
            # 这组公开的合成样本只在回环夹具有效。保留真实证书钉扎、挑战应答与 SSH 主机确认。
            room = protocol.b64u_encode(bytes(range(16)))
            agent = host_agent.HostAgent(SimpleNamespace(
                relay=f"127.0.0.1:{server.server_address[1]}", cert_pin=pin, ca_file=None,
                ssh_host="127.0.0.1", ssh_port=port, room=room, host_id="b4" * 16,
                token=protocol.b64u_encode(bytes(range(32)))))
            stopping = threading.Event()
            errors = []

            def host():
                try:
                    agent._run_once()
                except Exception as exc:
                    if not stopping.is_set():
                        errors.append(type(exc).__name__)

            serving = threading.Thread(target=server.serve_forever, daemon=True)
            worker = threading.Thread(target=host, daemon=True)
            serving.start()
            worker.start()
            try:
                limit = time.monotonic() + 6
                while worker.is_alive() and time.monotonic() < limit:
                    try:
                        rooms.get(room)
                        break
                    except protocol.RelayError:
                        time.sleep(.03)
                else:
                    raise RuntimeError(f"回环中继未注册 {errors}")
                yield server.server_address[1], ["-e", "sshFixtureRelayPin", pin]
                if not worker.is_alive() or errors:
                    raise RuntimeError(f"中继主机提前退出 {errors}")
            finally:
                stopping.set()
                channel = agent._relay
                if channel is not None:
                    try:
                        channel.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                server.shutdown()
                worker.join(5)
                serving.join(5)
                if worker.is_alive() or serving.is_alive():
                    raise RuntimeError("测试中继未能停止")


def run(serial, through_relay=False):
    def adb(*args, timeout=12):
        return subprocess.run(["adb", "-s", serial, *args], capture_output=True, text=True,
                              check=True, timeout=timeout).stdout

    # 主机密钥只驻留内存。只申请一个随机回环端口，不覆盖已有的反向转发。
    raw = ed25519.Ed25519PrivateKey.generate().private_bytes(Encoding.PEM, PrivateFormat.OpenSSH, NoEncryption())
    key = paramiko.Ed25519Key.from_private_key(io.StringIO(raw.decode("ascii")))
    fingerprint = base64.urlsafe_b64encode(hashlib.sha256(key.asbytes()).digest()).decode("ascii").rstrip("=")
    endpoints, stop = [], threading.Event()
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(3)
        listener.settimeout(.15)
        port = str(44000 + secrets.randbelow(5000))
        with terminal_route(listener.getsockname()[1], through_relay) as (entry, extra):
            adb("reverse", "--no-rebind", f"tcp:{port}", f"tcp:{entry}")
            try:
                worker = threading.Thread(target=serve, args=(listener, key, endpoints, stop), daemon=True)
                worker.start()
                try:
                    report = adb("shell", "am", "instrument", "-w",
                                 "-e", "douyaFixture", "isolated",
                                 "-e", "sshFixtureTerminal", "true", *extra,
                                 "-e", "sshFixturePort", port,
                                 "-e", "sshFixtureFingerprint", fingerprint,
                                 "-e", "class", "com.tanuki.SshTerminalDeviceTest",
                                 "com.tanuki.modern.rewrite.workspacecheck.test/androidx.test.runner.AndroidJUnitRunner",
                                 timeout=150)
                finally:
                    stop.set()
                    worker.join(7)
            finally:
                adb("reverse", "--remove", f"tcp:{port}")
    if worker.is_alive() or not re.search(r"(?m)^OK \(1 test\)\s*$", report):
        lines = re.findall(r"SshTerminalDeviceTest.kt:([0-9]+)", report)
        stages = re.findall(r"SSH_TEST_([A-Z0-9_]+)", report)
        finished = sorted(name for server in endpoints for name in server.done if name in ("A", "B", "C"))
        raise RuntimeError(f"Android SSH 终端未通过，连接次数 {len(endpoints)}，完成 {finished}，"
                           f"失败阶段 {stages[:3]}，测试代码行号 {lines[:6]}")
    check_server(endpoints)
    if through_relay:
        print("relay=TLS wizard=SSH_ONLY fingerprint=confirmed windows=3 closed=3")
    print("OK (1 test) 真实 Flutter SSH 终端，三窗口、输入路由、解析应答、网格复用与字号重排、退出码、关页释放、断开失效")


if __name__ == "__main__":
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("--serial", required=True)
    options.add_argument("--confirm-test-data", action="store_true", required=True)
    options.add_argument("--relay", action="store_true", help="通过本机 TLS 中继和默认配对向导验证三窗口终端")
    command = options.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", command.serial):
        options.error("仅允许指定测试模拟器")
    logging.getLogger("paramiko").setLevel(logging.CRITICAL)
    run(command.serial, command.relay)
