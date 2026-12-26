"""从独立管道收发逐行消息。登录输出只交回当前窗口，不记日志。"""
import codecs
import errno
import fcntl
import json
import os
import re
import select
import signal
import stat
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


# 对应 setup.cjs 的本机 Ubuntu ARM64 入口。终端不用登录参数，也不把整个依赖目录放进 PATH。
SHELL_ENTRIES = {
    "CODEX": ("codex", "@openai/codex", "vendor/aarch64-unknown-linux-musl/bin/codex"),
    "CLAUDE": ("claude", "@anthropic-ai/claude-code-linux-arm64", "claude"),
    "GEMINI": ("gemini", "@google/gemini-cli", "bundle/gemini.js"),
    "OPENCODE": ("opencode", "opencode-linux-arm64", "bin/opencode"),
    "QWEN": ("qwen", "@qwen-code/qwen-code", "cli-entry.js"),
    "ANTIGRAVITY": ("agy", "", "antigravity"),
    "GOOSE": ("goose", "", "goose"),
    "PI": ("pi", "", "pi/pi"),
}


def checked_file(path):
    info = os.lstat(path)
    if not (stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_size and os.path.realpath(path) == path):
        raise ValueError
    return info


def shell_entry(root, program, name, package, entry):
    directory = os.path.join(root, program)
    if not stat.S_ISDIR(os.lstat(directory).st_mode):
        raise ValueError
    # 仅取一次 current。已打开的终端使用核验时的版本，新终端才采用之后的安装或升级。
    version = os.readlink(os.path.join(directory, "current"))
    if not re.fullmatch(r"(?:0|[1-9][0-9]{0,5})(?:\.(?:0|[1-9][0-9]{0,5})){2}", version):
        raise ValueError
    modules = os.path.join(directory, version, "node_modules")
    folder = os.path.join(modules, ".bin")
    if os.path.realpath(folder) != folder:
        raise ValueError
    target = os.readlink(os.path.join(folder, name))
    # 安装器在客体也装有 musl 加载器时会选择相应的官方包。
    if program in ("CLAUDE", "OPENCODE") and target == os.path.join("..", package + "-musl", entry):
        package += "-musl"
    binary = os.path.join(modules, package, entry)
    if target != os.path.join("..", package, entry):
        raise ValueError
    info = checked_file(binary)
    if not os.access(binary, os.X_OK):
        raise ValueError
    if package:
        meta = os.path.join(modules, package, "package.json")
        if checked_file(meta).st_size >= 1024 * 1024:
            raise ValueError
        with os.fdopen(os.open(meta, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as stream:
            raw = stream.read(1024 * 1024)
            if len(raw) >= 1024 * 1024:
                raise ValueError
            row = json.loads(raw.decode("utf-8"))
        release = version + ("-linux-arm64" if program == "CODEX" else "")
        if not isinstance(row, dict) or row.get("name") != package or row.get("version") != release:
            raise ValueError
    return program, binary, (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns)


# 只有受管入口切换配置，不改变 Bash 和 PATH 上优先的自装程序。使用客体的绝对解释器，
# 保留参数、工作目录、终端和退出状态。-I 忽略 Python 用户启动设置，-S 避免加载 site。
SHELL_RUNNER = r"""
import os
import stat
import sys


def profile():
    base = os.environ["HOME"]
    if not os.path.isabs(base) or os.path.realpath(base) != base or base == "/":
        raise ValueError
    # 并发窗口可为同一工具首次创建目录。只用独立目录，不迁移或探测聊天登录内容。
    for part in (".local", "share", "douya-terminal", program):
        base = os.path.join(base, part)
        try:
            os.mkdir(base, 0o700)
        except FileExistsError:
            pass
        info = os.lstat(base)
        if not stat.S_ISDIR(info.st_mode) or os.path.realpath(base) != base:
            raise ValueError
        if part in ("douya-terminal", program) and info.st_mode & 0o077:
            raise ValueError
    # 专用目录被重定向时直接拒绝，不能回退到交互 Shell 原来的配置或登录。
    for child in (".local", ".local/share", ".local/state", ".config", ".cache", ".codex",
                  ".claude", ".claude.json", ".gemini", ".qwen", ".pi", ".pi/agent",
                  ".local/share/opencode", ".config/opencode", ".config/goose"):
        if os.path.islink(os.path.join(base, child)):
            raise ValueError
    return base


try:
    info = os.lstat(binary)
    if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or os.path.realpath(binary) != binary or
            expected != (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns)):
        raise ValueError
    home = profile()
    # 仅继承终端与基础运行变量。登录路径、旧渠道、服务地址和凭据不能随外层配置带入。
    keep = ("PATH", "PWD", "LANG", "TERM", "SHELL", "TMPDIR", "TZ", "LC_ALL", "LC_CTYPE",
            "COLORTERM", "COLUMNS", "LINES", "NO_COLOR", "SSL_CERT_FILE", "SSL_CERT_DIR")
    env = {k: os.environ[k] for k in keep if k in os.environ}
    env.update(HOME=home, XDG_CONFIG_HOME=home+"/.config", XDG_DATA_HOME=home+"/.local/share",
               XDG_STATE_HOME=home+"/.local/state", XDG_CACHE_HOME=home+"/.cache")
    # 版本切换由豆芽安装器完成，避免 CLI 运行时自行替换已验证的入口。
    if program == "CLAUDE":
        env["DISABLE_AUTOUPDATER"] = env["CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"] = "1"
    if program == "ANTIGRAVITY":
        env["AGY_CLI_DISABLE_AUTO_UPDATE"] = "true"
    if program == "OPENCODE":
        env["OPENCODE_DISABLE_AUTOUPDATE"] = "1"
    os.execve(binary, [binary, *sys.argv[1:]], env)
except (KeyError, ValueError, OSError):
    print("无法启动受管 CLI，请检查安装和终端配置目录。", file=sys.stderr)
    sys.exit(126)
"""


def shell_bins(home):
    root = os.path.join(home, ".local/share/douya-cli")
    if not os.path.isdir(root) or os.path.realpath(root) != root:
        return None
    entries = {}
    for program, (name, package, entry) in SHELL_ENTRIES.items():
        try:
            entries[name] = shell_entry(root, program, name, package, entry)
        except (OSError, ValueError, RecursionError):
            # 未安装或损坏的程序不应阻断用户自己的 shell 和其他可用命令。
            continue
    if not entries:
        return None
    tmp = os.environ.get("TMPDIR", "/tmp")
    if not os.path.isabs(tmp) or os.pathsep in tmp:
        return None
    try:
        directory = os.path.join(tmp, "douya-pty-" + os.urandom(16).hex())
        os.mkdir(directory, 0o700)
        identity = os.lstat(directory)
    except OSError:
        return None
    runners = {}
    try:
        for name, entry in entries.items():
            path = os.path.join(directory, name)
            # 仅嵌入已验证的固定目标和文件身份，绝不把用户命令、登录参数或环境写入文件。
            data = "#!/usr/bin/python3 -IS\nprogram, binary, expected = " + ascii(entry) + SHELL_RUNNER
            flags = os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_WRONLY
            with os.fdopen(os.open(path, flags, 0o500), "wb", buffering=0) as stream:
                try:
                    block = data.encode("utf-8")
                    if stream.write(block) != len(block):
                        raise OSError
                finally:
                    runners[path] = os.fstat(stream.fileno())
        return directory, identity, runners
    except OSError:
        release_bins((directory, identity, runners))
        return None


def release_bins(bins):
    if bins is None:
        return
    directory, identity, runners = bins
    try:
        if not os.path.samestat(os.lstat(directory), identity):
            return
        # 不递归、不跟随链接，不删除可能被用户替换的文件。
        for path, original in runners.items():
            try:
                current = os.lstat(path)
                if (os.path.samestat(current, original) and current.st_size == original.st_size and
                        current.st_mtime_ns == original.st_mtime_ns):
                    os.unlink(path)
            except OSError:
                pass
        os.rmdir(directory)
    except OSError:
        pass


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


def packet(**event):
    return memoryview((json.dumps(event, ensure_ascii=False) + "\n").encode())


def send(view):
    # 管道一次可能只接受 JSON 的前半帧。余下部分必须排在后续数据和退出状态之前。
    try:
        count = os.write(1, view)
    except BlockingIOError:
        return view
    if count <= 0:
        raise EOFError
    return view[count:] if count < len(view) else None


def launch(fd, slave, program, home, work, argv, bins):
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
            if bins:
                env["PATH"] += os.pathsep + bins[0]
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
        failure = None
        try:
            try:
                os.killpg(pid, sig)
            except ProcessLookupError:
                os.kill(pid, sig)
        except (PermissionError, ProcessLookupError) as error:
            # 关闭主端触发的 HUP 可能恰好已让子进程退出。只有确实回收到它才能忽略发信号失败。
            failure = error
        for _ in range(20):
            if os.waitpid(pid, os.WNOHANG)[0]:
                return
            time.sleep(.01)
        if failure:
            raise failure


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
            yield packet(data=text)
    text = decode.decode(b"", final=True)
    if text:
        yield packet(data=text)
    code = os.waitstatus_to_exitcode(status)
    yield packet(ok=code == 0, exit=code if code >= 0 else 128 - code)


def session():
    home = os.path.realpath(os.environ["HOME"])
    program = sys.argv[1]
    work, argv = command(program, home)
    fd, slave = os.openpty()
    pid = None
    buffer, pending = bytearray(), bytearray()
    decode = codecs.getincrementaldecoder("utf-8")("replace")
    # 唤醒阻塞中的 poll。仅结束亲自启动的主进程，复制到后台作业的描述符不决定终端寿命。
    wake, notify = os.pipe2(os.O_CLOEXEC | os.O_NONBLOCK)
    previous = signal.set_wakeup_fd(notify, warn_on_full_buffer=False)
    signal.signal(signal.SIGCHLD, lambda *_: None)
    eof = False
    bins = None
    output = tail = None
    blocking = os.get_blocking(1)
    try:
        os.set_blocking(fd, False)
        os.set_blocking(1, False)
        while not stopping:
            # 最多持有一帧未发完的输出。显示端慢时停读 PTY，仍处理按键、尺寸和退出信号。
            if tail is not None and output is None:
                output = next(tail, None)
                if output is None:
                    return
            poll = select.poll()
            poll.register(wake, select.POLLIN)
            # 双向管道都满或正在退出时仍监听宿主断开。部分系统单独的 HUP 不唤醒
            # 已经阻塞的 poll，只在停读输入时定时复核，正常空闲终端无需定时唤醒。
            accept = tail is None and len(pending) < 131072
            poll.register(0, select.POLLIN if accept else select.POLLHUP)
            if output is not None:
                poll.register(1, select.POLLOUT)
            if pid and not eof:
                events = (select.POLLIN if output is None else 0) | (select.POLLOUT if pending else 0)
                if events:
                    poll.register(fd, events)
            ready = dict(poll.poll(None if accept else 250))
            if wake in ready:
                os.read(wake, 4096)
                if stopping:
                    break
            if pid and (wake in ready or eof):
                done, status = os.waitpid(pid, os.WNOHANG)
                if done:
                    # 先回收直属进程，再按原顺序发完半帧、尾部和退出状态。此时仍可随宿主停止。
                    pid = None
                    pending.clear()
                    tail = finish(fd, decode, status)
                    continue
            if 0 in ready:
                if not ready[0] & select.POLLIN:
                    raise EOFError
                for req in frames(buffer):
                    kind = req["type"]
                    if kind == "open" and not pid:
                        resize(slave, req)
                        if program == "SHELL":
                            bins = shell_bins(home)
                            if bins:
                                output = send(packet(data="豆芽安装的 CLI 与聊天分开登录，本机终端间共用。\r\n"))
                        pid = launch(fd, slave, program, home, work, argv, bins)
                        os.close(slave)
                        slave = None
                    elif kind == "resize" and pid:
                        resize(fd, req)
                    elif kind == "write" and pid and isinstance(req["data"], str) and 0 < len(req["data"]) <= 8192:
                        pending.extend(req["data"].encode())
                    else:
                        raise ValueError
            # 新到的输入在本轮就尝试非阻塞写，不让同时到达的输出再抢先一轮。
            closed = ready.get(fd, 0) & (select.POLLHUP | select.POLLERR)
            if closed:
                pending.clear()
            elif pending and not eof and (0 in ready or ready.get(fd, 0) & select.POLLOUT):
                try:
                    del pending[:os.write(fd, pending)]
                except BlockingIOError:
                    pass
            if 1 in ready:
                output = send(output)
            if output is None and (closed or ready.get(fd, 0) & select.POLLIN):
                block = receive(fd)
                if block is None:
                    continue
                if not block:
                    eof = True
                else:
                    text = decode.decode(block)
                    if text:
                        output = send(packet(data=text))
    finally:
        signal.set_wakeup_fd(previous)
        os.close(wake)
        os.close(notify)
        os.close(fd)
        if slave is not None:
            os.close(slave)
        try:
            if pid:
                stop(pid)
        finally:
            release_bins(bins)
            os.set_blocking(1, blocking)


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
