#!/usr/bin/env python3
"""在已装配套测试 APK 的空闲 ARM64 测试模拟器上执行一次 Flutter 画面回放。"""
import argparse
import re
import subprocess
import sys


PACKAGE = "com.tanuki.modern.rewrite.workspacecheck"
TEST = "com.tanuki.FlutterChatFollowDeviceTest#streamKeepsReadingLineAndReturnsToLatest"
RUNNER = PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"
PREFIX = "INSTRUMENTATION_STATUS: chatFollow="


def verify(report):
    # 一次调用必须完整输出这 12 个阶段。假设跳过、只返回 OK、缺帧、重复或乱序都算失败。
    rows = [line[len(PREFIX):].strip() for line in report.splitlines() if line.startswith(PREFIX)]
    for row in rows:
        if re.fullmatch(r"[a-zA-Z0-9= 甲乙丙丁戊己庚辛壬合成-]{1,100}", row):
            print(row, flush=True)
    if (len(re.findall(r"^OK \(1 test\)\s*$", report, re.M)) != 1 or len(rows) != 12 or
            re.search(r"FAILURES!!!|INSTRUMENTATION_(?:FAILED|ABORTED)|Tests run:|Process crashed", report)):
        # 只给出测试方法的行号，不打印系统日志和运行参数。
        location = re.search(r"FlutterChatFollowDeviceTest\.kt:(\d+)\)", report)
        suffix = "，测试行号 " + location[1] if location else ""
        raise RuntimeError(f"回放未完成，已收到 {len(rows)}/12 个阶段{suffix}")

    def fields(index, expression):
        match = re.fullmatch(expression, rows[index])
        if not match:
            raise RuntimeError(f"第 {index + 1} 条画面结果缺失或顺序错误")
        return tuple(map(int, match.groups()))

    _, tolerance, density = fields(0, r"start top=(\d+) tolerance=(\d+) density=(\d+)")
    advance, = fields(1, r"follow advance=(-?\d+)")
    movement, noise = fields(2, r"hold movement=(-?\d+) noise=(\d+)")
    if (density <= 0 or tolerance != max(2, (density + 999) // 1000) or
            advance <= tolerance or movement * 1000 <= 96 * density or noise > tolerance):
        raise RuntimeError("未确认底部跟随、手指上翻和阅读位置稳定")
    drift = [fields(3 + n, rf"chunk index={n} drift=(\d+)")[0] for n in range(6)]
    drift.extend(fields(9, r"stored drift=(\d+)"))
    ink, = fields(10, r"returned ink=(\d+)")
    fields(11, r"verified chunks=6")
    if max(drift) > tolerance or ink < 16:
        raise RuntimeError("画面偏移超过允许值，或未能确认回到最新消息")
    return max(drift), tolerance


def run(serial, expected_version):
    def adb(*args, timeout=12):
        return subprocess.run(["adb", "-s", serial, *args], capture_output=True, text=True,
                              check=True, timeout=timeout).stdout.strip()

    if not re.fullmatch(r"emulator-[0-9]+", serial):
        raise RuntimeError("只能指定测试模拟器")
    if (adb("shell", "getprop", "ro.build.type") != "userdebug" or
            adb("shell", "getprop", "ro.hardware") not in ("ranchu", "goldfish") or
            adb("shell", "getprop", "ro.product.cpu.abi") != "arm64-v8a"):
        raise RuntimeError("需要 ARM64 调试模拟器")
    version = adb("shell", f"dumpsys package {PACKAGE} | sed -n 's/.*versionName=//p' | head -1")
    if not re.fullmatch(r"[0-9]+(?:\.[0-9]+)+(?:[-+][a-zA-Z0-9.-]+)?", version):
        raise RuntimeError("没有识别到工作区验证包版本")
    if expected_version is not None and version != expected_version:
        raise RuntimeError(f"设备上的验证包版本为 {version}，与指定版本不符")
    if (adb("shell", "dumpsys activity | grep -c ActiveInstrumentation || true") != "0" or
            adb("shell", f"run-as {PACKAGE} sh -c 'if test -f files/.runtime.lock; "
                "then stat -c %s files/.runtime.lock; else echo 0; fi'") != "0"):
        raise RuntimeError("环境或其他仪器测试仍在使用中")
    print(f"豆芽 {version} · {serial}", flush=True)
    # 使用原始状态行。简写输出把第一条阶段信息接在类名后面，无法逐行核对。
    report = adb("shell", "am", "instrument", "-w", "-r", "-e", "douyaFixture", "isolated",
                 "-e", "douyaChatFollow", "yes", "-e", "class", TEST, RUNNER, timeout=180)
    peak, tolerance = verify(report)
    print(f"OK (1 test) 六次流式增量和落盘的最大偏移 {peak} px，允许 {tolerance} px，已返回最新消息")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--confirm-test-data", action="store_true", required=True,
                        help="确认已选择无真实数据、无安装或运行任务的隔离模拟器")
    parser.add_argument("--expect-version", help="可选，启动测试前核验设备上工作区包的版本名")
    options = parser.parse_args()
    try:
        run(options.serial, options.expect_version)
    except (RuntimeError, OSError, subprocess.SubprocessError) as exc:
        sys.exit(str(exc))
