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
UI_TEST = "com.tanuki.relay.DesktopScreenDeviceTest#pairedComputerNativeScreens"
UI_STAGES = ["paired", "codexselected", "codexopened", "codexsent", "codex", "ended",
             "reconnected", "claudeselected", "claudeopened", "claudesent", "claude",
             "approval", "allowed", "stopping", "cancelled", "disconnected", "forgotten", "clean"]
RESUME_UI_STAGES = UI_STAGES[:-2] + ["saved", "offered", "history", "continued", "finished"] + UI_STAGES[-2:]
STAGES = ["qr", "keystore", "paired", "created", "live", "reconnect", "revoked", "forgotten", "clean"]
NATIVE = ["qr", "keystore", "paired", "codex", "claude", "audited", "revoked", "forgotten", "clean"]
NATIVE_SOURCE = ROOT / "scripts/fixtures/desktop-native-agents.mjs"

# 由空白容器中的正式主机启动 DSH。所有电脑密钥、会话和进程都只存在于本次 tmpfs。
# 协议与测试依赖 https://github.com/ccch1mneyyy/dsh-Go 的 runtime/agent-host。
SERVER = r"""
import { startAgentHost } from '/upstream/lib/server.js';
import { createInterface } from 'node:readline';
import { readFileSync } from 'node:fs';
import { setTimeout as delay } from 'node:timers/promises';
const native = process.env.DOUYA_NATIVE === '1' ? await import('/runtime/fixture.mjs') : undefined;
native?.prepare();
const {gateway,close,dsh,hub} = await startAgentHost({
  host:'127.0.0.1',port:0,dataRoot:'/tmp/fixture',
  gateway:{name:'DouyaFixture',listen:{host:'127.0.0.1',discoveryPort:null},env:{}},
  dsh:{home:'/tmp/home',env:process.env,startMs:55000,detectExternal:false}
});
const reply = data => process.stdout.write('DOUYA-QA:' + JSON.stringify(data) + '\n');
try {
  const state = await gateway.pair();
  if (state.devices.length || state.name !== 'DouyaFixture') throw Error('fixture');
  reply({op:'ready',link:state.pairing.link,port:state.port});
  const fourTurns = 'codex\nclaude\nclaude\nallow\nclaude\ncancel\n';
  let resumed = false, originalDevice;
  for await (const op of createInterface({input:process.stdin})) {
    if (op === 'stop') break;
    if (op === 'revoke') {
      const before = gateway.state();
      if (before.devices.length !== 1 || !before.devices[0].online) throw Error('fixture');
      // 生成一张不对外发送的新码，使监听保留，旧身份必须得到真实的授权拒绝。
      await gateway.pair();
      gateway.remove(before.devices[0].id);
    }
    let verified = op === 'audit' && native && !hub.liveSessions().length && native.verified();
    if ((op === 'audit-ui' || op === 'checkpoint-ui') && native) {
      // 主动结束应移除 Codex。仅断开应让 Claude 在电脑端空闲，不能继续执行、删除会话或自动重连。
      for (let i = 0; i < 60; i++) {
        const live = hub.liveSessions(), devices = gateway.state().devices;
        if (devices.length === 1 && devices[0].online === false && live.length === 1 &&
            live[0].backendId === 'claude' && live[0].status === 'idle' && live[0].clients === 0 &&
            live[0].activeTurn === null && live[0].cwd === '/tmp/workspace' && !hub.busy()) {
          // 只有四轮合成输入。重复发送、重复批准、误拒绝或误取消都不得通过。
          verified = readFileSync('/tmp/ops','utf8') === fourTurns;
          if (verified && op === 'audit-ui') gateway.remove(devices[0].id);
          if (verified && op === 'checkpoint-ui') {
            // 仅保存本轮合成身份供下一次真实 SDK 投递时比对，不把标识或消息输出到审计日志。
            const first = live[0];
            originalDevice = devices[0].id;
            native.expectResume((sessionId,cwd) => {
              const current = hub.liveSessions(), paired = gateway.state().devices;
              if (resumed || current.length !== 1 || paired.length !== 1 ||
                  paired[0].id !== originalDevice || !paired[0].online) return false;
              const next = current[0];
              resumed = first.key === next.key && first.instanceId === next.instanceId &&
                first.sessionId === next.sessionId && next.sessionId === sessionId &&
                next.backendId === 'claude' && next.clients === 1 && next.cwd === first.cwd &&
                cwd === next.cwd && next.startedAt === first.startedAt;
              return resumed;
            });
          }
          break;
        }
        await delay(100);
      }
    }
    if (op === 'audit-resume-ui' && native && resumed) {
      // 必须先收到电脑对原实例的结束回执。只在完全空闲、无残留会话时移除设备。
      for (let i = 0; i < 60; i++) {
        const devices = gateway.state().devices;
        if (devices.length === 1 && devices[0].id === originalDevice && devices[0].online === false &&
            !hub.liveSessions().length && !hub.busy()) {
          verified = readFileSync('/tmp/ops','utf8') === fourTurns + 'claude\nresumed\n';
          if (verified) gateway.remove(originalDevice);
          break;
        }
        await delay(100);
      }
    }
    reply({op,devices:gateway.state().devices.length,verified});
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
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--confirm-test-data", action="store_true")
    parser.add_argument("--adb", default=shutil.which("adb") or str(Path.home() / "Library/Android/sdk/platform-tools/adb"))
    parser.add_argument("--image", default="redfuse-dev:arm64-gcc14-llvm22")
    parser.add_argument("--dshgo", type=Path, default=ROOT / ".build/next/v40/dshgo/runtime/agent-host")
    parser.add_argument("--native-agents", action="store_true",
                        help="不挂载 DSH，改用电脑原生适配器与隔离的合成 Codex、Claude 测试程序")
    parser.add_argument("--ui", action="store_true",
                        help="在 Android 10 及以上的解锁验证模拟器点击原生电脑对话，自动使用隔离的 --native-agents")
    parser.add_argument("--resume-ui", action="store_true",
                        help="扩展 --ui，断开空闲的 Claude 后经界面恢复原实例，继续一轮并结束")
    parser.add_argument("--modules", type=Path, default=ROOT / ".build/next-engine/arm/node_modules")
    parser.add_argument("--node", type=Path, default=ROOT / ".build/next/node-24.24.0-arm64.tar.gz")
    parser.add_argument("--node-version", default="24.24.0")
    args = parser.parse_args(argv)
    args.ui = args.ui or args.resume_ui
    args.native_agents = args.native_agents or args.ui
    require(args.confirm_test_data and re.fullmatch(r"emulator-\d+", args.serial),
            "仅可显式选择空白测试模拟器并指定 --confirm-test-data")
    require(re.fullmatch(r"\d+\.\d+\.\d+", args.node_version), "请指定 Node.js 版本")
    require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:/-]*", args.image), "无效镜像名")
    runtime = NATIVE_SOURCE if args.native_agents else args.modules / "@deepseek-ai/dsh/lib/bin.js"
    for path in [args.dshgo / "lib/server.js", runtime, args.node]:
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
        runtime = ((NATIVE_SOURCE,"/runtime/fixture.mjs") if args.native_agents
                   else (args.modules,"/runtime/node_modules"))
        for path, target in [runtime, (args.node,"/runtime/node.tar.gz"),
                             (args.dshgo,"/upstream")]:
            require("," not in str(path.resolve()), "测试路径中不能含逗号")
            cmd += ["--mount", f"type=bind,source={path.resolve()},target={target},readonly"]
        script = """
tar -xzf /runtime/node.tar.gz --strip-components=2 node-v$1-linux-arm64/bin/node
mkdir /tmp/home /tmp/runtime /tmp/dsh /tmp/bin
if [ "$3" = 1 ]; then
  test ! -e /runtime/node_modules
  ! command -v dsh >/dev/null || exit 2
  exec env -i HOME=/tmp/home TMPDIR=/tmp/runtime LANG=C.UTF-8 DOUYA_NATIVE=1 \\
    PATH=/tmp:/tmp/bin:/usr/bin:/bin DSH_GO_GATEWAY_HOST=127.0.0.1 \\
    OPENAI_API_KEY=fixture-only ANTHROPIC_API_KEY=fixture-only \\
    /tmp/node --input-type=module -e "$2"
fi
ln -s /runtime/node_modules/@deepseek-ai/dsh/lib/bin.js /tmp/bin/dsh
exec env -i HOME=/tmp/home DSH_HOME=/tmp/dsh TMPDIR=/tmp/runtime LANG=C.UTF-8 \\
 PATH=/tmp:/tmp/bin:/usr/local/bin:/usr/bin:/bin DSH_GO_GATEWAY_HOST=127.0.0.1 \\
 /tmp/node --input-type=module -e "$2"
"""
        cmd += [args.image, "/bin/sh", "-ec", script, "fixture", args.node_version, SERVER, "1" if args.native_agents else "0"]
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
        # 界面用例只允许建立网关连接，审计仅由本机脚本按测试阶段发起。
        if self.args.ui and header[-1] != 1:
            return
        if header[-1] == 4 and self.args.native_agents:
            if self.command("audit").get("verified") is True:
                conn.sendall(b"\x01")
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
            number = self.calls
        if self.args.resume_ui and number >= 4:
            # 手机已销毁原页面。只放行一次恢复连接，转发前先确认原实例仍空闲，不能触发重试。
            require(number == 4, "发生额外的恢复连接")
            state = self.command("checkpoint-ui")
            require(state.get("verified") is True and state.get("devices") == 1,
                    "电脑未确认原 Claude 已断开并空闲")
            print("已核对原会话保留、电脑空闲、客户端已断开", flush=True)
        conn.settimeout(None)
        conn.sendall(b"\x01")
        cmd = ["docker", "exec", "--user=20003:20003", "-i", self.name,
               "/tmp/node", "-e", FORWARD, str(self.port)]
        subprocess.run(cmd, stdin=conn, stdout=conn, stderr=subprocess.DEVNULL,
                       timeout=240 if self.args.ui else 120, check=False)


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
            if args.resume_ui:
                origin, expected, connections = "resume-ui", RESUME_UI_STAGES, 4
            elif args.ui:
                origin, expected, connections = "ui", UI_STAGES, 3
            elif args.native_agents:
                origin, expected, connections = "native", NATIVE, 5
            else:
                origin, expected, connections = "dsh", STAGES, 4
            output = adb("shell", "am", "instrument", "-w", "-r", "-e", "douyaFixture", "isolated",
                         "-e", "desktopRun", fixture.run, "-e", "desktopProgram", origin,
                         "-e", "class", UI_TEST if args.ui else TEST, RUNNER, timeout=360 if args.ui else 230)
            stages = re.findall(r"^INSTRUMENTATION_STATUS: desktopStage=([a-z]+)\r?$", output, re.MULTILINE)
            print("完成阶段", " ".join(x for x in stages if x in expected) or "无")
            require(stages == expected and "INSTRUMENTATION_CODE: -1" in output and
                    re.search(r"OK \(1 tests?\)",output) and "FAILURES!!!" not in output,
                    "未通过全部阶段，请检查工作区测试包与容器版本")
            if args.resume_ui:
                audit = fixture.command("audit-resume-ui")
                require(audit.get("verified") is True and audit.get("devices") == 0,
                        "电脑未确认原实例的单次续接、结束与设备移除")
                print("电脑已核对原实例、原目录、五轮输入、单次批准和取消，结束后无残留会话", flush=True)
            elif args.ui:
                audit = fixture.command("audit-ui")
                require(audit.get("verified") is True and audit.get("devices") == 0,
                        "电脑未确认四轮交互、单次授权、取消、保留空闲会话或设备移除")
                print("电脑已核对四轮交互、单次授权、取消、结束与断开", flush=True)
            require(fixture.calls == connections,
                    "连接次数异常，不能确认断线后没有重试")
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
