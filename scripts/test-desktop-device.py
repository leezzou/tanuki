#!/usr/bin/env python3
"""Android 互操作测试。只使用指定的空白工作区验证包、已安装容器镜像和本机只读源码依赖。"""

import argparse
import base64
import contextlib
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import select
import shutil
import socketserver
import subprocess
import sys
import threading
import time

ROOT = Path(__file__).resolve().parents[1]
APP = "com.tanuki.modern.rewrite.workspacecheck"
RUNNER = APP + ".test/androidx.test.runner.AndroidJUnitRunner"
TEST = "com.tanuki.relay.DesktopGatewayDeviceTest#imagePairRealDesktopAndNativeChat"
STAGES = ["qr", "keystore", "paired", "created", "live", "reconnect", "revoked", "forgotten", "clean"]

# 由空白容器中的正式主机启动 DSH。所有电脑密钥、会话和进程都只存在于本次 tmpfs。
# 协议与测试依赖 https://github.com/ccch1mneyyy/dsh-Go 的 runtime/agent-host。
SERVER = r"""
import { startAgentHost } from '/upstream/lib/server.js';
import { createInterface } from 'node:readline';
const {gateway,close,dsh} = await startAgentHost({
  host:'127.0.0.1',port:0,dataRoot:'/tmp/fixture',
  gateway:{name:'DouyaFixture',listen:{host:'127.0.0.1',discoveryPort:null},env:{}},
  dsh:{home:'/tmp/home',env:process.env,startMs:55000,detectExternal:false}
});
const reply = data => process.stdout.write('DOUYA-QA:' + JSON.stringify(data) + '\n');
try {
  const state = await gateway.pair();
  if (state.devices.length || state.name !== 'DouyaFixture') throw Error('fixture');
  reply({op:'ready',link:state.pairing.link,port:state.port});
  for await (const op of createInterface({input:process.stdin})) {
    if (op === 'stop') break;
    if (op === 'revoke') {
      const before = gateway.state();
      if (before.devices.length !== 1 || !before.devices[0].online) throw Error('fixture');
      // 生成一张不对外发送的新码，使监听保留，旧身份必须得到真实的授权拒绝。
      await gateway.pair();
      gateway.remove(before.devices[0].id);
    }
    reply({op,devices:gateway.state().devices.length});
  }
} finally {
  await dsh.stop().catch(()=>{});
  await close();
}
"""

# 仅字节转发到容器内这一个地址，端口来自本次官方网关，不能由手机指定。
FORWARD = r"""
const net = require('node:net');
const stream = net.connect({host:'127.0.0.1',port:Number(process.argv[1])});
stream.on('error',()=>process.exitCode=1);
stream.on('close',()=>process.stdin.destroy());
process.stdin.pipe(stream);
stream.pipe(process.stdout);
"""

def require(value, message):
    if not value:
        raise RuntimeError(message)


def settings(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--confirm-test-data", action="store_true")
    parser.add_argument("--adb", default=shutil.which("adb") or str(Path.home() / "Library/Android/sdk/platform-tools/adb"))
    parser.add_argument("--image", default="redfuse-dev:arm64-gcc14-llvm22")
    parser.add_argument("--dshgo", type=Path, default=ROOT / ".build/next/v40/dshgo/runtime/agent-host")
    parser.add_argument("--modules", type=Path, default=ROOT / ".build/next-engine/arm/node_modules")
    parser.add_argument("--node", type=Path, default=ROOT / ".build/next/node-24.24.0-arm64.tar.gz")
    parser.add_argument("--node-version", default="24.24.0")
    args = parser.parse_args(argv)
    require(args.confirm_test_data and re.fullmatch(r"emulator-\d+", args.serial),
            "仅可显式选择空白测试模拟器并指定 --confirm-test-data")
    require(re.fullmatch(r"\d+\.\d+\.\d+", args.node_version), "请指定 Node.js 版本")
    require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:/-]*", args.image), "无效镜像名")
    for path in [args.dshgo / "lib/server.js", args.modules / "@deepseek-ai/dsh/lib/bin.js", args.node]:
        require(path.is_file(), "缺少本地只读依赖，请通过 --dshgo、--modules 和 --node 指定路径")
    return args


class Fixture:
    def __init__(self, args):
        self.args = args
        self.run = secrets.token_hex(16)
        self.name = "douya-qa-" + self.run
        self.capability = secrets.token_bytes(32)
        self.lock = threading.Lock()
        self.slots = threading.BoundedSemaphore(6)
        self.process = None
        self.pending = b""
        self.calls = 0

    def command(self, op, timeout=12):
        with self.lock:
            if op != "ready":
                self.process.stdin.write(op.encode() + b"\n")
                self.process.stdin.flush()
            deadline = time.monotonic() + timeout
            while True:
                while b"\n" in self.pending:
                    line, self.pending = self.pending.split(b"\n", 1)
                    if line.startswith(b"DOUYA-QA:"):
                        msg = json.loads(line[9:])
                        require(msg.get("op") == op, "测试主机回复顺序不一致")
                        return msg
                left = deadline - time.monotonic()
                require(left > 0 and select.select([self.process.stdout], [], [], left)[0],
                        "隔离主机响应超时")
                block = os.read(self.process.stdout.fileno(), 8192)
                require(block and len(self.pending) < 65536, "隔离主机启动失败或异常退出")
                self.pending += block

    def start(self):
        args = self.args
        cmd = ["docker", "run", "--rm", "--name", self.name, "--pull=never", "--network=none",
               "--user=20003:20003", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
               "--tmpfs=/tmp:rw,exec,nosuid,nodev,size=410m", "--pids-limit=100", "--memory=850m",
               "--cpus=1", "--workdir=/tmp", "-i"]
        for path, target in [(args.modules,"/runtime/node_modules"), (args.node,"/runtime/node.tar.gz"),
                             (args.dshgo,"/upstream")]:
            require("," not in str(path.resolve()), "测试路径中不能含逗号")
            cmd += ["--mount", f"type=bind,source={path.resolve()},target={target},readonly"]
        script = """
tar -xzf /runtime/node.tar.gz --strip-components=2 node-v$1-linux-arm64/bin/node
mkdir /tmp/home /tmp/runtime /tmp/dsh /tmp/bin
ln -s /runtime/node_modules/@deepseek-ai/dsh/lib/bin.js /tmp/bin/dsh
exec env -i HOME=/tmp/home DSH_HOME=/tmp/dsh TMPDIR=/tmp/runtime LANG=C.UTF-8 \\
 PATH=/tmp:/tmp/bin:/usr/local/bin:/usr/bin:/bin DSH_GO_GATEWAY_HOST=127.0.0.1 \\
 /tmp/node --input-type=module -e "$2"
"""
        cmd += [args.image, "/bin/sh", "-ec", script, "fixture", args.node_version, SERVER]
        self.process = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                        stderr=subprocess.DEVNULL, bufsize=0)
        ready = self.command("ready", 60)
        self.port = ready["port"]
        self.link = ready["link"]
        require(type(self.port) is int and 0 < self.port < 65536 and
                self.link.startswith("dshgo://pair?v=1&") and self.link.endswith(f"&a=127.0.0.1:{self.port}"),
                "仅允许本次隔离主机的回环配对码")

    def stop(self):
        if self.process is None:
            return
        with contextlib.suppress(OSError):
            self.process.stdin.write(b"stop\n")
            self.process.stdin.close()
        try:
            self.process.wait(timeout=8)
        except subprocess.TimeoutExpired:
            # 只停止带本次随机标识的独立容器，不接触本机的 Node 或 DSH 实例。
            subprocess.run(["docker", "stop", "--time=2", self.name], stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, timeout=8, check=False)
            self.process.wait(timeout=6)
        self.process.stdout.close()

    def data(self, port):
        return json.dumps({"v":1, "run":self.run, "port":port, "gatewayPort":self.port,
                           "link":self.link, "cap":base64.urlsafe_b64encode(self.capability).rstrip(b"=").decode()}).encode()

    def connection(self, conn):
        conn.settimeout(5)
        header = bytearray()
        while len(header) < 33:
            data = conn.recv(33 - len(header))
            if not data:
                return
            header.extend(data)
        if not hmac.compare_digest(header[:32], self.capability):
            return
        if header[-1] in (2,3):
            state = self.command("revoke" if header[-1] == 2 else "state")
            if state["devices"] == 0:
                conn.sendall(b"\x01")
            return
        if header[-1] != 1:
            return
        with self.lock:
            if self.calls >= 8:
                return
            self.calls += 1
        conn.settimeout(None)
        conn.sendall(b"\x01")
        cmd = ["docker", "exec", "--user=20003:20003", "-i", self.name,
               "/tmp/node", "-e", FORWARD, str(self.port)]
        subprocess.run(cmd, stdin=conn, stdout=conn, stderr=subprocess.DEVNULL, timeout=120, check=False)


@contextlib.contextmanager
def desktop(args):
    fixture = Fixture(args)

    class Handler(socketserver.BaseRequestHandler):
        def handle(self):
            if fixture.slots.acquire(blocking=False):
                try:
                    fixture.connection(self.request)
                except (OSError, RuntimeError, subprocess.SubprocessError):
                    pass
                finally:
                    fixture.slots.release()

    try:
        fixture.start()
        with socketserver.ThreadingTCPServer(("127.0.0.1",0), Handler) as bridge:
            bridge.daemon_threads = True
            serving = threading.Thread(target=bridge.serve_forever,daemon=True)
            serving.start()
            try:
                yield fixture, bridge.server_address[1]
            finally:
                bridge.shutdown()
                serving.join(timeout=2)
    finally:
        fixture.stop()

def verify(args):
    def adb(*params, data=None, timeout=12):
        proc = subprocess.run([args.adb, "-s", args.serial, *params], input=data, timeout=timeout,
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        require(proc.returncode == 0, "ADB 操作失败，请检查模拟器、run-as 和验证包")
        return proc.stdout.decode(errors="replace")

    require(adb("get-state").strip() == "device", "指定模拟器不在线")
    require(RUNNER in adb("shell", "pm", "list", "instrumentation", APP), "请先安装工作区验证包和测试包")
    require(adb("shell", "run-as", APP, "id", "-u").strip().isdigit(), "测试包不支持 run-as")
    print("已确认指定模拟器与测试包，启动空白隔离电脑", flush=True)
    with desktop(args) as (fixture, port):
        reverse = 49152 + secrets.randbelow(16384)
        source, target = f"tcp:{reverse}", f"tcp:{port}"
        name = f"cache/douya-desktop-{fixture.run}.json"
        installed = False
        adb("reverse", "--no-rebind", source, target)
        try:
            # 不将二维码、临时能力、密文或服务令牌放进命令行、日志、共享目录。
            adb("shell", "-T", f"run-as {APP} sh -c 'umask 077; set -C; cat > {name}'",
                data=fixture.data(reverse))
            installed = True
            output = adb("shell", "am", "instrument", "-w", "-r", "-e", "douyaFixture", "isolated",
                         "-e", "desktopRun", fixture.run, "-e", "class", TEST, RUNNER, timeout=180)
            stages = re.findall(r"INSTRUMENTATION_STATUS: desktopStage=([a-z]+)", output)
            print("完成阶段", " ".join(x for x in stages if x in STAGES) or "无")
            require(stages == STAGES and "INSTRUMENTATION_CODE: -1" in output and
                    re.search(r"OK \(1 tests?\)",output) and "FAILURES!!!" not in output,
                    "未通过全部阶段，请检查工作区测试包与容器版本")
            require(fixture.calls == 4, "连接次数异常，不能确认断线后没有重试")
        finally:
            try:
                if installed:
                    adb("shell", "run-as", APP, "rm", "-f", name)
            finally:
                if any(row.split()[-2:] == [source,target] for row in adb("reverse","--list").splitlines()):
                    adb("reverse", "--remove", source)
    print("通过 1/1，未调用模型。临时转发和测试容器已关闭。")


if __name__ == "__main__":
    try:
        verify(settings())
    except RuntimeError as error:
        print(error, file=sys.stderr)
        sys.exit(1)
    except Exception as error:
        # 异常可能附带命令行或输入，不能原样打印。
        print("互操作测试未完成", type(error).__name__, file=sys.stderr)
        sys.exit(1)
