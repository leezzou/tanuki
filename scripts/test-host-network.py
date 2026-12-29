#!/usr/bin/env python3
"""使用临时本地 SSH 服务检验多设备隔离。只允许固定的内置桥和合成消息。"""
import argparse
import base64
import contextlib
import hashlib
import io
from pathlib import Path
import re
import runpy
import secrets
import shutil
import socket
import subprocess
import tempfile
import threading

import paramiko
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ed25519

BASE = runpy.run_path(str(Path(__file__).with_name("test-ssh-team-device.py")))
check, read, frame = (BASE[k] for k in ("check", "read_json", "frame"))
CASE = "com.tanuki.chat.SharedChannelDeviceTest#twoHostsKeepRunningAcrossPhoneAndSessionSwitches"
CLI = r"""#!/usr/bin/env node
'use strict';
const fs = require('node:fs'), path = require('node:path');
const side = path.basename(process.env.HOME);
if (!['A','B'].includes(side) || Object.keys(process.env).some(k=>/KEY|TOKEN|PASSWORD|AUTH|COOKIE/.test(k))) process.exit(2);
const question=fs.readFileSync(0,'utf8').trimEnd();
if (question !== 'only-'+side &&
    !(question.endsWith('only-'+side) && /^Q[0-9a-f-]{36}\n\n你的子任务\nonly-[AB]$/.test(question))) process.exit(3);
const folder = path.dirname(process.env.HOME);
fs.writeFileSync(path.join(folder, side+'.entered'),'',{flag:'wx'});
const wait = new Int32Array(new SharedArrayBuffer(4));
const barrier = path.join(folder,side==='A' ? 'B.entered' : 'A.closed');
const until = Date.now()+48000;
while (!fs.existsSync(barrier)) {
  if (Date.now()>until) process.exit(4);
  Atomics.wait(wait,0,0,15);
}
const emit = x=>console.log(JSON.stringify(x));
emit({type:'thread.started', thread_id:'fixture-'+side});
emit({type:'item.completed',item:{type:'agent_message',text:'confirmed-'+side}});
emit({type:'turn.completed'});
"""


class Host(BASE["Endpoint"]):
    def __init__(self, root, password, side):
        super().__init__(root, password, Path(shutil.which("node")).resolve())
        self.side = side
        (root / "bin/codex").write_text(CLI, encoding="utf-8")

    def check_channel_exec_request(self, channel, command):
        return command == BASE["command"]("CODEX") and super().check_channel_exec_request(channel, command)

    def check_channel_pty_request(self, channel, term, width, height, pixelwidth, pixelheight, modes):
        return False

    def serve(self, listener, key):
        super().serve(listener, key)
        if self.closed.is_set():
            (self.root.parent / (self.side + ".closed")).touch(exist_ok=False)

    def bridge(self, channel, program):
        # 不执行客户端传来的命令。仅将固定的握手、单条固定格式测试问题转给自有 Bridge。
        with subprocess.Popen([self.node, "-e", BASE["BRIDGE"], "--", program], env=self.env, cwd=self.root,
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as proc:
            timer = threading.Timer(65, proc.kill)
            timer.start()
            try:
                channel.settimeout(60)
                source = channel.makefile("rb")
                for row in ({"type": "init", "hostDetails": True}, {"type": "prompt", "text": "only-" + self.side}):
                    msg, data = read(source, "input")
                    if args.team and row["type"] == "prompt":
                        check(set(msg)=={"type","text"} and msg["type"]=="prompt" and
                              re.fullmatch(r"Q[0-9a-f-]{36}\n\n你的子任务\nonly-"+self.side,msg["text"]), "team-route")
                    else:
                        check(msg == row, "input-route")
                    proc.stdin.write(data)
                    proc.stdin.flush()
                    if row["type"] == "init":
                        response, raw = read(proc.stdout, "ready")
                        check(response == {"type": "ready", "cwd": str(self.root.resolve())}, "cwd")
                        channel.sendall(raw)
                    else:
                        # 适配器可先交付正文，再在提交会话时发原生会话编号。
                        pending = [{"type": "text", "text": "confirmed-" + self.side},
                                   {"type": "session", "id": "fixture-" + self.side}]
                        while pending:
                            response, raw = read(proc.stdout, "reply")
                            check(response in pending, "crossed-session")
                            pending.remove(response)
                            channel.sendall(raw)
                        response, raw = read(proc.stdout, "done")
                        check(response == {"type": "done"}, "missing-done")
                        channel.sendall(raw)
                BASE["await_eof"](source)
            finally:
                timer.cancel()
                proc.stdin.close()
                try:
                    check(proc.wait(timeout=5) == 0, "bridge-close")
                except subprocess.TimeoutExpired:
                    proc.kill()
                    raise


@contextlib.contextmanager
def serve(root, side):
    raw = ed25519.Ed25519PrivateKey.generate().private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.OpenSSH, serialization.NoEncryption())
    key = paramiko.Ed25519Key.from_private_key(io.StringIO(raw.decode("ascii")))
    pin = base64.urlsafe_b64encode(hashlib.sha256(key.asbytes()).digest()).decode("ascii").rstrip("=")
    (root / side).mkdir()
    server = Host(root / side, "T" + secrets.token_hex(16)[1:], side)
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(2)
        listener.settimeout(.1)
        thread = threading.Thread(target=server.serve, args=(listener, key), daemon=True)
        thread.start()
        try:
            yield listener.getsockname()[1], key, server.password, pin
            check(server.closed.wait(5) and server.success == 1 and server.count == 2, "disconnect-" + side)
            for worker in server.workers.values():
                worker.join(5)
            check(server.errors.empty() and server.finished.qsize() == 1, "channel-" + side)
        finally:
            server.abort.set()
            thread.join(5)
            for worker in list(server.workers.values()):
                worker.join(5)
            if not server.errors.empty():
                print("夹具阶段", server.errors.get_nowait())


def self_test(hosts):
    with contextlib.ExitStack() as stack:
        connections = {}
        for side, (port, key, password, pin) in hosts.items():
            with paramiko.Transport(("127.0.0.1", port)) as probe:
                probe.start_client(timeout=5)
                check(probe.get_remote_server_key().asbytes() == key.asbytes(), "probe")
            client = stack.enter_context(paramiko.Transport(("127.0.0.1", port)))
            client.start_client(timeout=5)
            check(client.get_remote_server_key().asbytes() == key.asbytes(), "pin")
            client.auth_password("fixture", password)
            channel = client.open_session(timeout=5)
            channel.settimeout(15)
            channel.exec_command(BASE["command"]("CODEX"))
            src = channel.makefile("rb")
            channel.sendall(frame({"type": "init", "hostDetails": True}))
            check(Path(read(src, "init")[0]["cwd"]).name == side, "dir")
            prefix = "Q00000000-0000-0000-0000-000000000000\n\n你的子任务\n" if args.team else ""
            channel.sendall(frame({"type": "prompt", "text": prefix + "only-" + side}))
            connections[side] = client, channel, src
        for side, (client, channel, src) in connections.items():
            results = [read(src, "reply")[0] for _ in range(2)]
            check({"type": "session", "id": "fixture-" + side} in results, "session")
            check({"type": "text", "text": "confirmed-" + side} in results, "answer")
            check(read(src, "done")[0] == {"type": "done"}, "done")
            channel.close()
            client.close()


def android(hosts, serial):
    def adb(*parts, timeout=15):
        result = subprocess.run(["adb", "-s", serial, *parts], capture_output=True, timeout=timeout)
        check(result.returncode == 0, "adb-" + parts[0])
        return result.stdout

    check(re.fullmatch(r"emulator-[0-9]+", serial), "emulator")
    check(adb("emu", "avd", "name").splitlines()[:1] == [b"Pixel_7_API_34_arm64"], "avd")
    check(not adb("reverse", "--list").strip(), "reverse-occupied")
    check(b"ActiveInstrumentation" not in adb("shell", "dumpsys", "activity"), "busy")
    with contextlib.ExitStack() as stack:
        params = ["-e", "douyaFixture", "clean-base", "-e", "twoSshDevices", "yes"]
        if args.team: params += ["-e","teamExercise","yes"]
        for side, (port, key, password, pin) in hosts.items():
            address = "tcp:" + str(port)
            adb("reverse", "--no-rebind", address, address)
            stack.callback(adb, "reverse", "--remove", address)
            params += ["-e", "port" + side, str(port), "-e", "proof" + side, password, "-e", "fingerprint" + side, pin]
        result = adb("shell", "am", "instrument", "-w", "-r", "-e", "class", CASE, *params,
                     BASE["PACKAGE"] + ".test/androidx.test.runner.AndroidJUnitRunner", timeout=340)
        lines = re.findall(rb"(?:line=|SharedChannelDeviceTest.kt:)(\d{1,5})\b", result)
        check(b"phone-plus-two-ssh" in result and re.search(rb"(?m)^OK \(1 test\)\s*$", result)
              and b"INSTRUMENTATION_STATUS_CODE: -" not in result, "instrumentation" +
              "".join(":" + n.decode("ascii") for n in lines[:6]))
        if args.team:
            check(b"three-claimed" in result and b"team-replies-isolated" in result,"team")
            print("协作派发和三份独立结果核验通过")
    check(not adb("reverse", "--list").strip(), "cleanup")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--self-test", action="store_true")
    mode.add_argument("--clean-base-emulator")
    parser.add_argument("--team", action="store_true", help="通过协作预览向三个工作区投递")
    args = parser.parse_args()
    try:
        with tempfile.TemporaryDirectory(prefix="douya-two-") as tmp, contextlib.ExitStack() as stack:
            hosts = {side: stack.enter_context(serve(Path(tmp), side)) for side in ("A", "B")}
            if args.self_test:
                self_test(hosts)
            else:
                android(hosts, args.clean_base_emulator)
        print("通过双 SSH 合成端点检查" if args.self_test else "通过本机 Codex、两条独立 SSH 及会话隔离检查")
    except RuntimeError as exc:
        raise SystemExit(str(exc)) from None
    except Exception as exc:
        raise SystemExit(type(exc).__name__) from None
