#!/usr/bin/env python3
"""在无网络的专用调试模拟器上测试两台电脑。只向日志写入固定阶段与行号。"""
import argparse
import contextlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile


PACKAGE = "com.tanuki.modern.rewrite.workspacecheck"
TEST = "com.tanuki.host.net.DesktopHostsDeviceTest#independentHostsRecoverWithoutResending"
ROOT = Path(__file__).resolve().parents[1]
STAGES = ("pair", "connect", "two-files", "terminal-epoch", "create", "waiting", "both-active", "return", "answer",
          "finish-a", "resume-b", "catch-up", "drop-a", "lost-a", "second-b", "recreate", "restore-b", "restore-history",
          "files-roundtrip", "two-tasks", "team-read-interrupted", "team-background", "team-result", "keep-paused", "catch-up-a", "archived", "restored", "archived-history", "archive-verified",
          "key-store-restored", "reject-wrong-address", "restart-address", "timing-verified", "timing-restored",
          "team-index-restored", "team-index-forgotten")


def require(value, message):
    if not value:
        raise RuntimeError(message)


def main(serial, native):
    def adb(*args, timeout=25):
        result = subprocess.run(["adb", "-s", serial, *args], timeout=timeout,
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=False)
        require(result.returncode == 0, "adb-" + args[0])
        return result.stdout.replace(b"\r", b"")

    require(re.fullmatch("emulator-[0-9]+", serial), "emulator")
    require(adb("emu", "avd", "name").splitlines()[:1] == [b"Pixel_7_API_34_arm64"], "avd")
    require(adb("shell", "am", "get-current-user").strip() == b"0", "user")
    require(not adb("reverse", "--list").strip(), "reverse-occupied")
    require(b"ActiveInstrumentation" not in adb("shell", "dumpsys", "activity"), "busy")
    require(adb("shell", "run-as", PACKAGE, "stat", "-c", "%s", "files/.runtime.lock").strip() == b"0", "runtime")
    # Android 的 pm 命令输出 target=，同时核对仪器、执行器和目标包，避免同机上的其他安装干扰。
    expected = (f"instrumentation:{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner "
                f"(target={PACKAGE})").encode()
    require(expected in adb("shell", "pm", "list", "instrumentation").splitlines(), "target")
    for setting in ("wifi_on", "mobile_data"):
        require(adb("shell", "settings", "get", "global", setting).strip() == b"0", "network")
    require(not re.search(rb" (apt(-get)?|dpkg|node|proot|tawcroot|npm|claude|codex)$",
                          adb("shell", "ps", "-A"), re.MULTILINE), "active-process")

    with tempfile.TemporaryDirectory(prefix="douya-phone-") as temp:
        env = {"HOME": temp, "TMPDIR": temp, "PATH": os.environ["PATH"], "LANG": "en_US.UTF-8"}
        command = ["node", "test/phone.cjs"] + (["--codex"] if native else [])
        with subprocess.Popen(command, cwd=ROOT / "host-service", env=env, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as service:
            try:
                ready = service.stdout.readline(512)
                require(ready, "service-start")
                ports = json.loads(ready)["ports"]
                require(len(ports) == len(set(ports)) == 4 and
                        all(type(n) == int and 1024 <= n <= 65535 for n in ports), "ports")
                with contextlib.ExitStack() as pipes:
                    for port in ports:
                        name = "tcp:" + str(port)
                        adb("reverse", "--no-rebind", name, name)
                        pipes.callback(adb, "reverse", "--remove", name)
                    result = adb("shell", "am", "instrument", "-w", "-r", "--user", "0",
                                 "-e", "class", TEST, "-e", "desktopTest", "yes",
                                 "-e", "control", str(ports[0]), "-e", "codex", "yes" if native else "no",
                                 PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner", timeout=285)
                    ok = "desktop-codex-ok" if native else "desktop-ok"
                    stages = [s for s in (*STAGES, ok) if ("desktopFixture=" + s).encode() in result]
                    lines = re.findall(rb"(?:DesktopScenario|DesktopHostsDeviceTest)\.kt:(\d{1,5})", result)
                    require(len(stages) == len(STAGES) + 1 and re.search(rb"(?m)^OK \(1 test\)\s*$", result)
                            and b"INSTRUMENTATION_STATUS_CODE: -" not in result,
                            "instrumentation " + (stages[-1] if stages else "start") +
                            "".join(":" + n.decode("ascii") for n in lines[:6]))
            finally:
                if service.poll() is None:
                    service.stdin.close()
                try:
                    service.wait(25)
                except subprocess.TimeoutExpired:
                    service.terminate()
                    service.wait(10)
            require(service.returncode == 0, "shutdown")
        require(not adb("reverse", "--list").strip(), "cleanup")
    print("通过两台 HTTPS 电脑、跨任务审批、断线补读、配对重载、协作历史重开、移除和撤权检查", ok)


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("--clean-base-emulator", required=True)
    cli.add_argument("--codex", action="store_true", help="第二台电脑运行官方 Codex 并使用合成模型")
    options = cli.parse_args()
    try:
        main(options.clean_base_emulator, options.codex)
    except RuntimeError as exception:
        raise SystemExit(str(exception)) from None
    except Exception as exception:
        raise SystemExit(type(exception).__name__) from None
