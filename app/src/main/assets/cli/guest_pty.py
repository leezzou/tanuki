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
    # SIGCHLD 可能在大于 PIPE_BUF 的帧写到一半时到达。逐段写完，避免截断 JSON 与尾部字符。
    view = memoryview((json.dumps(event, ensure_ascii=False) + "\n").encode())
    while view:
        count = os.write(1, view)
        if count <= 0:
            raise EOFError
        view = view[count:]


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
        if os.waitpid(pid, os.WNOHANG)[0]:
            return
        try:
            os.killpg(pid, sig)
        except ProcessLookupError:
            os.kill(pid, sig)
        for _ in range(20):
            if os.waitpid(pid, os.WNOHANG)[0]:
                return
            time.sleep(.01)


def receive(fd):
    try:
        return os.read(fd, 32768)
    except BlockingIOError:
        return None
    except OSError as error:
        if error.errno != errno.EIO:
            raise
        return b""


def finish(fd, decode, status):
    # 主程序已退出，但后台作业可能仍持有从端。先排空已经交给 PTY 的尾部字节，
    # 不等其他写入者关闭；持续输出的后台作业不能无限延长退出。
    left = 1024 * 1024
    while left > 0:
        output = receive(fd)
        if not output:
            break
        left -= len(output)
        text = decode.decode(output)
        if text:
            send(data=text)
    text = decode.decode(b"", final=True)
    if text:
        send(data=text)
    code = os.waitstatus_to_exitcode(status)
    send(ok=code == 0, exit=code if code >= 0 else 128 - code)


def session():
    home = os.path.realpath(os.environ["HOME"])
    program = sys.argv[1]
    work, argv = command(program, home)
    fd, slave = os.openpty()
    pid = None
    buffer, pending = bytearray(), bytearray()
    decode = codecs.getincrementaldecoder("utf-8")("replace")
    # 唤醒阻塞中的 select。仅结束亲自启动的主进程，复制到后台作业的描述符不决定终端寿命。
    wake, notify = os.pipe2(os.O_CLOEXEC | os.O_NONBLOCK)
    previous = signal.set_wakeup_fd(notify, warn_on_full_buffer=False)
    signal.signal(signal.SIGCHLD, lambda *_: None)
    eof = False
    try:
        os.set_blocking(fd, False)
        while not stopping:
            readable, writable, _ = select.select(
                [wake] + ([0] if len(pending) < 131072 else []) + ([fd] if pid and not eof else []),
                [fd] if pending and not eof else [], [])
            if wake in readable:
                os.read(wake, 4096)
                if stopping:
                    break
                if pid:
                    done, status = os.waitpid(pid, os.WNOHANG)
                    if done:
                        pid = None
                        finish(fd, decode, status)
                        return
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
                output = receive(fd)
                if output is None:
                    continue
                if not output:
                    eof = True
                else:
                    text = decode.decode(output)
                    if text:
                        send(data=text)
            if eof and pid:
                done, status = os.waitpid(pid, os.WNOHANG)
                if done:
                    pid = None
                    finish(fd, decode, status)
                    return
    finally:
        signal.set_wakeup_fd(previous)
        os.close(wake)
        os.close(notify)
        os.close(fd)
        if slave is not None:
            os.close(slave)
        if pid:
            stop(pid)


stopping = False


def leave(*_):
    global stopping
    stopping = True


signal.signal(signal.SIGHUP, leave)
signal.signal(signal.SIGTERM, leave)
try:
    session()
except Exception:
    sys.exit(1)
