#!/usr/bin/env python3
"""在隔离的 ARM64 userdebug AVD 上复测特权后端。设备仅授权 shell，应用不获得 su。"""
import argparse
import hashlib
import json
import math
from pathlib import Path
import os
import re
import selectors
import shlex
import statistics
import subprocess
import tempfile
import textwrap
import time

ROOT = Path(__file__).resolve().parents[1]
NATIVE = ROOT / "app/src/main/cpp/douya-root"
PACKAGE = "com.tanuki.modern.rewrite.workspacecheck"
BASE = f"/data/user/0/{PACKAGE}/files"
ENV = ["HOME=/home/tanuki", "LANG=C.UTF-8", "PATH=/opt/node/bin:/usr/local/bin:/usr/bin:/bin",
       "TMPDIR=/tmp", "TERM=xterm-256color", "DSH_HOME=/dsh-data"]
TAG = b"DOUYA_ROOT_V1 "


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def build(binary, compiler):
    files = sorted(f for f in NATIVE.glob("*.c") if f.name != "launcher.c")
    subprocess.run([compiler, "-O2", "-std=gnu11", "-static", "-fno-pie", "-Wall", "-Wextra", "-Werror",
                    "-fstack-protector-strong", "-D_FORTIFY_SOURCE=2", "-ffunction-sections", "-fdata-sections",
                    "-Wl,-z,max-page-size=16384,-z,relro,-z,now,-z,noexecstack,--gc-sections,--build-id=sha1",
                    "-I", str(NATIVE), *files, ROOT / "scripts/root-fixture.c", "-o", binary], check=True)
    return binary.read_bytes()


def benchmark_source(kind="workload"):
    # 两条固定命令均取自设备测试，禁止从参数接收源代码、命令或路径。
    source = (ROOT / "app/src/androidTest/kotlin/com/tanuki/RuntimeBackendDeviceTest.kt").read_text()
    body = source.split("fun commandBenchmarks()", 1)[1].split("RuntimePerformance(", 1)[0]
    require(kind in ("workload", "start"), "未知基准")
    name = "code" if kind == "workload" else "startup"
    code = body.split(f'val {name} = """', 1)[1].split('"""', 1)[0]
    if kind == "workload":
        require(all(part in code for part in (
            "douya-check-", "--offline", "--ignore-scripts", "nodePeakKiB", "shellHot"
        )), "需重新核对工作负载")
    else:
        require("DOUYA_NODE_READY" in code, "缺少启动标记")
    return textwrap.dedent(code).strip()


METRICS = ("shell", "shellHot", "files", "git", "npm", "guestMs", "nodeUserUs", "nodeSystemUs", "nodePeakKiB")


def benchmark_result(data):
    # 只处理白名单数值。无权限取得的峰值内存使用 JSON null，不用零填充。
    lines = data.splitlines()
    require(lines and 1 <= len(lines[-1]) <= 1024, "缺少基准结果")
    result = json.loads(lines[-1])
    require(isinstance(result, dict) and set(result) == set(METRICS), "工作负载结果缺失")
    for key in METRICS:
        value = result[key]
        if key == "nodePeakKiB" and value is None:
            continue
        require(type(value) in (int, float) and 0 <= value < 10**12 and math.isfinite(value), "基准值不合法")
        if key.startswith("node"):
            require(type(value) is int and (key != "nodePeakKiB" or value > 0), "进程指标不合法")
    return result


def terminal(command):
    process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    pending = bytearray()
    wait = selectors.DefaultSelector()
    wait.register(process.stdout, selectors.EVENT_READ)

    def send(**data):
        process.stdin.write(json.dumps(data).encode() + b"\n")
        process.stdin.flush()

    def receive(end):
        result = []
        size = 0
        until = time.monotonic() + 25
        while time.monotonic() < until:
            if b"\n" not in pending:
                require(wait.select(max(0, until - time.monotonic())), "终端超时")
                part = os.read(process.stdout.fileno(), 65536)
                require(part, "终端提前关闭")
                pending.extend(part)
                require(len(pending) <= 512 * 1024, "消息过长")
                continue
            n = pending.index(10)
            row = bytes(pending[:n])
            del pending[:n+1]
            if row.startswith(TAG + b"ready "):
                continue
            obj = json.loads(row)
            if end is None:
                if "data" in obj:
                    continue
                return obj
            piece = obj["data"]
            result.append(piece)
            size += len(piece)
            require(size < 1_050_000, "输出超过预期")
            if end in "".join(result[-12:]):
                return "".join(result)
        raise TimeoutError("终端无响应")

    def write(text):
        send(type="write", data=text + "\n")

    try:
        begin = time.perf_counter()
        send(type="open", cols=83, rows=29)
        write(r"stty -echo; stty size; pwd; printf '\036ok\036'")
        hello = receive("\036ok\036")
        start = round((time.perf_counter() - begin)*1000, 1)
        require("29 83" in hello and "/workspaces" in hello, "终端初始化失败")
        send(type="resize", cols=95, rows=31)
        write(r"stty size; printf '\036resize\036'")
        require("31 95" in receive("\036resize\036"), "终端尺寸未生效")
        delays = []
        for _ in range(30):
            before = time.perf_counter_ns()
            write(r"printf '\036pong\036'")
            receive("\036pong\036")
            delays.append((time.perf_counter_ns()-before)//1000)
        before = time.perf_counter()
        write("python3 -I -c \"print('z'*1048576)\"; printf '\\036end\\036'")
        require(receive("\036end\036").count("z") == 1048576, "终端输出丢失")
        mib = round((time.perf_counter()-before)*1000, 1)
        write("exit 7")
        last = receive(None)
        require(last.get("exit") == 7, "终端未回传退出码")
        print(json.dumps(dict(transport="adb", openMs=start, medianUs=statistics.median(delays),
                              p95Us=sorted(delays)[28], MiBms=mib)))
    finally:
        wait.close()
        process.stdin.close()
        try:
            process.wait(timeout=8)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
        process.stdout.close()


class Device:
    def __init__(self, serial):
        require(re.fullmatch(r"emulator-\d+", serial), "只允许显式指定的模拟器")
        self.adb = ["adb", "-s", serial, "shell", "-T"]
        self.slot = None

    def shell(self, cmd, data=b""):
        result = subprocess.run([*self.adb, cmd], input=data, capture_output=True, timeout=15)
        require(result.returncode == 0, "模拟器检查或夹具管理失败")
        return result.stdout.decode().strip()

    def check_device(self):
        require(self.shell("getprop ro.kernel.qemu") == "1" and self.shell("getprop ro.build.type") == "userdebug"
                and self.shell("getprop ro.product.cpu.abi") == "arm64-v8a"
                and self.shell("am get-current-user") == "0", "仅支持隔离 ARM64 userdebug AVD")
        self.shell("! dumpsys activity | grep -q ActiveInstrumentation")
        self.shell("! ps -A -o NAME | grep -Eq '^(apt|apt-get|dpkg|node|npm|codex|claude|proot|libproot.so|libtawcroot.so|libdouya-runtime.*)$'")
        require(self.shell("su 0 id -u") == "0", "该 AVD 未提供 shell 的 su 0 能力")
        uid = self.shell(f"run-as {PACKAGE} id -u")
        require(uid.isdigit() and 10000 <= int(uid) < 20000, "应用身份无效")
        require(self.shell(f"su 0 stat -c %u {BASE}") == uid, "应用目录身份不符")
        self.shell(f"run-as {PACKAGE} sh -c 'test -d files/runtime/ubuntu && test ! -e files/state/installed.json'")
        self.uid = int(uid)

    def install(self, binary):
        directory = self.shell("su 0 mktemp -d /data/local/tmp/douya-qa-XXXXXXXX")
        require(re.fullmatch(r"/data/local/tmp/douya-qa-[A-Za-z0-9]{8}", directory) and
                self.shell(f"su 0 stat -c '%u:%a' {directory}") == "0:700", "临时目录身份无效")
        self.slot = directory + "/fixture"
        self.shell(f"su 0 sh -c 'umask 077; cat > {self.slot} && chmod 700 {self.slot}'", binary)
        require(self.shell(f"su 0 sha256sum {self.slot}").split()[0] == hashlib.sha256(binary).hexdigest(),
                "夹具校验失败")

    def cleanup(self):
        if self.slot:
            self.shell(f"su 0 rm -f {self.slot} && su 0 rmdir {self.slot[:-8]}")

    def command(self, argv):
        line = shlex.join(["su", "0", self.slot, PACKAGE] + argv)
        return [*self.adb, f"set -o pipefail; cat | {line} 2>&1 | cat"]

    def guest(self, argv, mode, flags=0, project=""):
        return self.command([str(mode), str(flags), project, str(len(ENV)), *ENV, *argv])

    def run(self, command, success=True):
        result = subprocess.run(command, input=b"", stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=70)
        stage = re.search(rb"DOUYA_ROOT_V1 stage ([0-9]+)", result.stdout)
        require((result.returncode == 0) == success, "客体执行结果不符，退出码 %s，阶段 %s" %
                (result.returncode, stage[1].decode() if stage else "未报告"))
        return result.stdout

    def measure(self, mode, flags):
        # ADB 外部墙钟含传输；只有 Node 内部工作负载跨启动方式使用同一计时边界。
        start = self.guest(["/opt/node/bin/node", "-e", benchmark_source("start")], mode, flags=flags)
        cli = self.guest(["/opt/node/bin/node", "-e", benchmark_source()], mode, flags=flags)
        meta = dict(version=2, transport="adb", engine="CHROOT" if mode == 1 else "DROIDSPACES",
                    privateProc=mode == 2 or bool(flags & 32))
        samples = []
        for n in range(1, 4):
            before = time.perf_counter_ns()
            ready = self.run(start)
            start_ms = round((time.perf_counter_ns() - before) / 1e6, 3)
            require(ready.splitlines()[-1:] == [b"DOUYA_NODE_READY"], "启动负载未完成")
            before = time.perf_counter_ns()
            data = self.run(cli)
            total_ms = round((time.perf_counter_ns() - before) / 1e6, 3)
            row = dict(startMs=start_ms, totalMs=total_ms, **benchmark_result(data))
            samples.append(row)
            print(json.dumps(dict(**meta, status="sample", run=n, **row)))
        medians = {}
        for key in samples[0]:
            values = [row[key] for row in samples]
            medians[key] = statistics.median(values) if None not in values else None
        print(json.dumps(dict(**meta, status="median", runs=len(samples), **medians)))
        pty = (ROOT / "app/src/main/assets/cli/guest_pty.py").read_text()
        terminal(self.guest(["/usr/bin/python3", "-I", "-u", "-c", pty, "SHELL"], mode, flags=flags))

    def verify(self, bench):
        output = self.run(self.command(["probe"]))
        require(re.fullmatch(rb"DOUYA_ROOT_V1 [1-9][0-9]*\s*", output), "能力探测失败")
        bits = int(output.split()[1])
        print(f"kernelFlags={bits}")
        chroot = 1 | 2 | 128 | 256 | 1024 | 4096
        full = chroot | 4 | 8 | 16 | 512 | 8192
        require(bits & chroot == chroot, "内核未通过 chroot 能力检查")
        modes = [(1, 0)]
        if bits & 8192:
            require(bits & 4, "私有 proc 探测与 PID 命名空间不一致")
            modes.append((1, 32))
        if bits & full == full:
            modes.append((2, 0))
        else:
            print("DroidSpaces unavailable")
            if bench:
                print(json.dumps(dict(version=2, transport="adb", engine="DROIDSPACES",
                                      status="untested", reason="kernel_missing")))
        self.run(self.command(["prepare", "guest"]))
        self.run(self.guest(["/bin/true"], 2, flags=32), False)
        if not bits & 4:
            self.run(self.guest(["/bin/true"], 1, flags=32), False)
        for mode, flags in modes:
            print(f"mode={mode} flags={flags}")
            private_pid = mode == 2 or bool(flags & 32)
            check = self.run(self.guest(["/usr/bin/python3", "-I", "-c", CHECK, str(int(private_pid))],
                                        mode, flags=flags))
            match = re.match(rb"DOUYA_ROOT_V1 ready (\d+)\n", check)
            require(match and b"DOUYA_GUEST_OK" in check, "客体身份或权限检查失败")
            leader = int(match[1])
            self.shell(f"test ! -d /proc/{leader}")
            self.run(self.guest(["/bin/false"], mode, flags=flags), False)
            self.run(self.guest(["/bin/true"], mode, flags=flags, project="../"), False)
            orphan = self.run(self.guest(["/usr/bin/python3", "-I", "-c", ADOPTED], mode, flags=flags))
            require(b"DETACHED_OK" in orphan and b"DETACHED_LEAK" not in orphan, "脱离会话的子进程未回收")
            if bits & 32:
                self.run(self.guest(["/usr/bin/python3", "-I", "-c", OFFLINE], mode, flags=16 | flags))
            if bench:
                self.measure(mode, flags)
            self.check_device()
            print("guest verified")
        self.shell("! su 0 cat /proc/self/mountinfo | grep -q '/mnt/douya'")
        self.shell(f"su 0 sh -c '! ls /sys/fs/cgroup/uid_{self.uid} 2>/dev/null | grep -q ^douya-'")
        print("OK")


# 只在受控夹具执行固定代码，不写入用户项目，不读取已有凭据。
CHECK = r'''import os,sys,ctypes,tempfile,subprocess,pty,pathlib
from pathlib import Path
assert os.getuid()>=10000 and os.getgid()==os.getuid() and os.getgroups()==[3003]
assert os.getcwd()=='/workspaces'
for entry in ('shadow','shadow-','gshadow','gshadow-','passwd-','group-'):
 assert not os.access('/etc/'+entry, os.R_OK)
lib=ctypes.CDLL(None,use_errno=True)
assert lib.prctl(39,0,0,0,0)==1
assert lib.prctl(23,21,0,0,0)==0
assert all(not os.path.exists(p) for p in ['/system/bin/sh','/system/xbin/su','/data/adb','/dev/binder','/data/user/0/com.android.settings','/data/user/0/com.tanuki.modern.rewrite.workspacecheck/shared_prefs','/data/user/0/com.tanuki.modern.rewrite.workspacecheck/files/state'])
if sys.argv[1]=='1':
 assert os.getpid()==2 and os.getppid()==1
 assert os.readlink('/proc/self')=='2' and not os.access('/proc/sys',os.R_OK)
 status=Path('/proc/self/status').read_text().splitlines()
 fields={l.split(':',1)[0]:l.split(':',1)[1].strip() for l in status if ':' in l}
 assert int(fields['CapEff'],16)==int(fields['CapBnd'],16)==0 and fields['NoNewPrivs']=='1'
 assert fields['Seccomp']=='2'
 fd=os.open('/workspaces',os.O_RDONLY|os.O_DIRECTORY)
 try:
  assert os.readlink('/proc/self/fd/'+str(fd))=='/workspaces'
  assert os.path.samefile('/dev/fd/'+str(fd), '/workspaces')
 finally:
  os.close(fd)
else:
 assert not os.path.lexists('/proc/self') and not os.path.lexists('/proc/1/root')
assert not os.access('/opt/node',os.W_OK) and os.access('/home/tanuki',os.W_OK)
assert not os.access('/usr',os.W_OK)
with tempfile.TemporaryDirectory(prefix='.douya-check-',dir='/workspaces') as d:
 p=Path(d)/'ok';p.write_text('linux');assert p.read_text()=='linux'
 print('git',subprocess.check_output(['/usr/bin/git','--version'],text=True).strip(),flush=True)
 print('node',subprocess.check_output(['/opt/node/bin/node','-e','console.log(process.getuid(),process.execPath,process.version,require("node:child_process").execFileSync("/bin/sh",["-c","echo ok"]).toString().trim())'],text=True).strip(),flush=True)
 m,s=pty.openpty()
 print('terminal',os.ttyname(s),flush=True)
 os.close(m);os.close(s)
print('DOUYA_GUEST_OK',flush=True)'''
ADOPTED = r'''import os,time
r,w=os.pipe()
if os.fork()==0:
 os.close(r);os.setsid()
 os.write(w,b'X');os.close(w)
 time.sleep(4)
 print('DETACHED_LEAK',flush=True)
 os._exit(1)
os.close(w)
assert os.read(r,1)==b'X'
os.close(r)
print('DETACHED_OK',flush=True)
'''
OFFLINE = r'''import errno, socket
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
    try:
        sock.connect(("192.0.2.1", 9))
    except OSError as err:
        assert err.errno == errno.ENETUNREACH
    else:
        raise AssertionError("网络未隔离")
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--compiler", required=True, help="NDK aarch64-linux-android26-clang 的路径")
    parser.add_argument("--confirm-test-data", action="store_true", required=True)
    parser.add_argument("--benchmark", action="store_true")
    args = parser.parse_args()
    device = Device(args.serial)
    device.check_device()
    with tempfile.TemporaryDirectory(prefix="douya-fixture-") as work:
        binary = build(Path(work) / "fixture", args.compiler)
    try:
        device.install(binary)
        device.verify(args.benchmark)
    finally:
        device.cleanup()


if __name__ == "__main__":
    main()
