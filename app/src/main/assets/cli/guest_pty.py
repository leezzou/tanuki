"""从独立管道收发逐行消息。登录输出只交回当前窗口，不记日志。"""
import codecs
import errno
import fcntl
import json
import os
import re
import select
import signal
import struct
import sys
import termios
import time

PROGRAMS = {
    "CLAUDE": ("claude", "auth", "login"),
    "GEMINI": ("gemini",),
    "OPENCODE": ("opencode", "providers", "login"),
    "QWEN": ("qwen",),
    "GOOSE": ("goose", "configure"),
    "PI": ("pi",),
    "ANTIGRAVITY": ("agy", "login"),
}


def command(program, home):
    if program == "SHELL":
        return os.getcwd(), ["/bin/bash", "--noprofile", "--norc", "-i"]
    name, *args = PROGRAMS[program]
    directory = os.path.join(home, ".local/share/douya-cli", program)
    version = os.readlink(os.path.join(directory, "current"))
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise ValueError
    modules = os.path.join(directory, version, "node_modules")
    binary = os.path.realpath(os.path.join(modules, ".bin", name))
    if not (os.path.realpath(modules) == modules and binary.startswith(modules + "/")
            and os.path.isfile(binary) and os.access(binary, os.X_OK)):
        raise ValueError
    return home, [binary, *args]


def resize(fd, request):
    rows, cols = request["rows"], request["cols"]
    if not all(type(n) is int and 1 <= n <= 500 for n in (rows, cols)):
        raise ValueError
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))


def frames(buffer):
    block = os.read(0, 32768)
    if not block:
        raise EOFError
    buffer.extend(block)
    while b"\n" in buffer:
        end = buffer.index(10)
        if end > 65536:
            raise ValueError
        yield json.loads(buffer[:end])
        del buffer[:end + 1]
    if len(buffer) > 65536:
        raise ValueError


def send(**event):
    print(json.dumps(event, ensure_ascii=False), flush=True)


def launch(fd, slave, program, home, work, argv):
    # 子进程独占一个会话和控制终端，不能向 Android 宿主进程组发送信号。
    pid = os.fork()
    if pid:
        return pid
    try:
        os.close(fd)
        os.setsid()
        fcntl.ioctl(slave, termios.TIOCSCTTY, 0)
        for number in (0, 1, 2):
            os.dup2(slave, number)
        os.close(slave)
        for sig in (signal.SIGHUP, signal.SIGTERM, signal.SIGINT, signal.SIGPIPE):
            signal.signal(sig, signal.SIG_DFL)
        os.chdir(work)
        env = dict(HOME=home, PATH=os.environ["PATH"], LANG="C.UTF-8", TERM="xterm-256color", TMPDIR="/tmp")
        if program == "SHELL":
            env["SHELL"] = "/bin/bash"
            env["PS1"] = r"\[\033[32m\]豆芽\[\033[0m\] \w $ "
            env["HISTFILE"] = "/dev/null"
        os.execve(argv[0], argv, env)
    finally:
        os._exit(126)


def stop(pid):
    # 仅回收尚未 wait 的直属子进程及其进程组，关闭主端还会令前台作业收到 HUP。
    for sig in (signal.SIGHUP, signal.SIGKILL):
        try:
            os.killpg(pid, sig)
        except ProcessLookupError:
            os.kill(pid, sig)
        for _ in range(20):
            if os.waitpid(pid, os.WNOHANG)[0]:
                return
            time.sleep(.01)


def session():
    home = os.path.realpath(os.environ["HOME"])
    program = sys.argv[1]
    work, argv = command(program, home)
    fd, slave = os.openpty()
    pid = None
    buffer, pending = bytearray(), bytearray()
    decode = codecs.getincrementaldecoder("utf-8")("replace")
    try:
        os.set_blocking(fd, False)
        while True:
            readable, writable, _ = select.select(
                ([0] if len(pending) < 131072 else []) + ([fd] if pid else []),
                [fd] if pending else [], [])
            if 0 in readable:
                for req in frames(buffer):
                    kind = req["type"]
                    if kind == "open" and not pid:
                        resize(slave, req)
                        pid = launch(fd, slave, program, home, work, argv)
                        os.close(slave)
                        slave = None
                    elif kind == "resize" and pid:
                        resize(fd, req)
                    elif kind == "write" and pid and isinstance(req["data"], str) and 0 < len(req["data"]) <= 8192:
                        pending.extend(req["data"].encode())
                    else:
                        raise ValueError
            if fd in writable:
                try:
                    del pending[:os.write(fd, pending)]
                except BlockingIOError:
                    pass
            if fd in readable:
                try:
                    output = os.read(fd, 32768)
                except BlockingIOError:
                    continue
                except OSError as error:
                    if error.errno != errno.EIO:
                        raise
                    output = b""
                text = decode.decode(output, final=not output)
                if text:
                    send(data=text)
                if not output:
                    status = os.waitpid(pid, 0)[1]
                    pid = None
                    code = os.waitstatus_to_exitcode(status)
                    send(ok=code == 0, exit=code if code >= 0 else 128 - code)
                    return
    finally:
        os.close(fd)
        if slave is not None:
            os.close(slave)
        if pid:
            stop(pid)


def leave(*_):
    raise EOFError


signal.signal(signal.SIGHUP, leave)
signal.signal(signal.SIGTERM, leave)
try:
    session()
except Exception:
    sys.exit(1)
