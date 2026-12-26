#!/usr/bin/env python3
"""隔离的 Android SSH 握手测试。需安装 paramiko 4 和 cryptography。仅运行已安装的测试包。"""

import argparse
import base64
import hashlib
import io
import logging
import re
import secrets
import socket
import subprocess
import threading

import paramiko
from cryptography.hazmat.primitives.asymmetric import ed25519
from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat


class Endpoint(paramiko.ServerInterface):
    """不调用系统账号，不支持打开任何通道。"""

    def __init__(self):
        self.requests = []

    def get_allowed_auths(self, username):
        return "password"

    def check_auth_none(self, username):
        self.requests.append("none")
        return paramiko.AUTH_FAILED

    def check_auth_password(self, username, password):
        if username == "fixture" and password == "isolated-test-only":
            self.requests.append("accepted")
            return paramiko.AUTH_SUCCESSFUL
        self.requests.append("denied")
        return paramiko.AUTH_FAILED

    def check_channel_request(self, kind, chanid):
        self.requests.append("rejected-channel")
        return paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED


def serve(listener, key, seen, stop):
    while not stop.is_set():
        try:
            peer, _ = listener.accept()
        except socket.timeout:
            continue
        with peer:
            ssh = paramiko.Transport(peer)
            ssh.add_server_key(key)
            endpoint = Endpoint()
            seen.append(endpoint.requests)
            try:
                ssh.start_server(server=endpoint)
                while ssh.is_active() and not stop.wait(.02):
                    pass
            except (EOFError, OSError, paramiko.SSHException):
                pass
            finally:
                ssh.close()


def run(serial, ui=False):
    def adb(*options, timeout=10):
        return subprocess.run(["adb", "-s", serial, *options], capture_output=True, text=True,
                              check=True, timeout=timeout).stdout

    # 一次性主机密钥仅用于本进程。手机只收到独立计算出的公钥指纹。
    raw = ed25519.Ed25519PrivateKey.generate().private_bytes(Encoding.PEM, PrivateFormat.OpenSSH, NoEncryption())
    key = paramiko.Ed25519Key.from_private_key(io.StringIO(raw.decode("ascii")))
    fingerprint = base64.urlsafe_b64encode(hashlib.sha256(key.asbytes()).digest()).decode("ascii").rstrip("=")
    seen, stop = [], threading.Event()
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(3)
        listener.settimeout(.15)
        device_port = 44000 + secrets.randbelow(5000)
        device_addr = f"tcp:{device_port}"
        adb("reverse", "--no-rebind", device_addr, f"tcp:{listener.getsockname()[1]}")
        try:
            worker = threading.Thread(target=serve, args=(listener, key, seen, stop), daemon=True)
            worker.start()
            try:
                # 指定唯一的握手用例。同类的本地文件测试没有服务端，不能计入这次连接。
                test = ("com.tanuki.ui.ComputerConnectionDeviceTest#confirmRejectCorrectAndReturn" if ui else
                        "com.tanuki.SshTransportDeviceTest#ed25519Loopback")
                report = adb("shell", "am", "instrument", "-w",
                             "-e", "douyaFixture", "isolated",
                             "-e", "sshFixturePort", str(device_port),
                             "-e", "sshFixtureFingerprint", fingerprint,
                             "-e", "sshFixtureUi", str(ui).lower(),
                             "-e", "class", test,
                             "com.tanuki.modern.rewrite.workspacecheck.test/androidx.test.runner.AndroidJUnitRunner",
                             timeout=105 if ui else 65)
            finally:
                stop.set()
                worker.join(3)
        finally:
            adb("reverse", "--remove", device_addr)
    if worker.is_alive() or not re.search(r"(?m)^OK \(1 test\)\s*$", report):
        lines = re.findall(r"(?:ComputerConnection|SshTransport)DeviceTest.kt:([0-9]+)", report)
        raise RuntimeError(f"Android SSH 未通过，连接次数 {len(seen)}，测试代码行号 {lines[:6]}")
    if ui:
        # 地址检查不带用户凭据，登录时重新确认。随后口令拒绝、原样重试取消、不改草稿再次检查、重新探测、纠正成功。
        if (len(seen) != 7 or seen[:2] != [[], []] or seen[3:6] != [[], [], []] or
                seen[2] not in (["none", "denied"], ["denied"]) or
                seen[6] not in (["none", "accepted"], ["accepted"])):
            raise RuntimeError(f"未验证确认、错误口令、取消和正确登录的认证边界，连接次数 {len(seen)}")
        print("OK (1 test) 连接电脑表单，无凭据检查、密码失败、原样重试、取消、原样无凭据复查、纠正、核对指纹、成功返回和断开")
        return
    if len(seen) != 3 or seen[:2] != [[], []] or seen[2] not in (["none", "accepted"], ["accepted"]):
        raise RuntimeError("未验证首次发现、指纹拒绝和隔离登录的认证边界")
    print("OK (1 test) Ed25519，首次探测与错误指纹无认证，合成口令登录成功，未打开命令通道")


if __name__ == "__main__":
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("--serial", required=True)
    options.add_argument("--confirm-test-data", action="store_true", required=True)
    options.add_argument("--ui", action="store_true", help="从实际连接表单发起，使用独立内存存储")
    command = options.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", command.serial):
        options.error("仅允许指定测试模拟器")
    logging.getLogger("paramiko").setLevel(logging.CRITICAL)
    run(command.serial, command.ui)
