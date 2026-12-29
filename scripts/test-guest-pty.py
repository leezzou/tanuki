#!/usr/bin/env python3
"""仅使用临时目录和合成命令，验证豆芽客体 PTY，不读取任何 CLI 账户。"""
import contextlib
import json
import os
from pathlib import Path
import select
import shutil
import subprocess
import sys
import tempfile
import time
import unittest

SOURCE = Path(__file__).resolve().parents[1] / 'app/src/main/assets/cli/guest_pty.py'

# 通过真的 PTY 写到从端再次不可写。宿主在收到独立回执前不读标准输出，
# 不能用恢复读取后才排到的回显冒充按键已送达。控制字、代理对和尾部半个字符都要按序交付。
PATTERN = '豆芽🌱\x00"\\\tXYZ'.encode()
BLOCKED = f'#!{sys.executable} -I\npattern = {PATTERN!r}\n' + r'''
import os
from pathlib import Path
import select
import sys
import termios
import tty

tty.setraw(0)
rest = memoryview(pattern * 65536)
os.set_blocking(1, False)
while rest:
    try:
        rest = rest[os.write(1, rest):]
    except BlockingIOError:
        if not select.select([], [1], [], .2)[1]:
            break
if not rest:
    sys.exit(70)
os.set_blocking(1, True)
Path('pid').write_text(str(os.getpid()))
Path('blocked').touch()
key = os.read(0, 1)
cols, rows = os.get_terminal_size(0)
Path('key').write_bytes(key + bytes([cols, rows]))
Path('received').touch()
if key == b'!':
    # macOS 关闭从端会丢弃仍在从端内核队列里的字节，Linux 主端则可继续读取。
    count = len(pattern) * 65536 - len(rest)
    if sys.platform == 'darwin':
        import fcntl
        import struct
        count -= struct.unpack('i', fcntl.ioctl(1, termios.TIOCOUTQ, bytes(4)))[0]
    Path('amount').write_text(str(count))
    sys.exit(19)
while rest:
    rest = rest[os.write(1, rest):]
os.write(1, b'\xf0\x9f')
termios.tcdrain(1)
sys.exit(37)
'''


# 与官方安装器的 Linux ARM64 入口相同。全部是合成脚本，不执行主机现有的同名 CLI。
PROGRAMS = {
    "CODEX": ("codex", "@openai/codex/vendor/aarch64-unknown-linux-musl/bin/codex", "@openai/codex"),
    "CLAUDE": ("claude", "@anthropic-ai/claude-code-linux-arm64/claude", "@anthropic-ai/claude-code-linux-arm64"),
    "GEMINI": ("gemini", "@google/gemini-cli/bundle/gemini.js", "@google/gemini-cli"),
    "OPENCODE": ("opencode", "opencode-linux-arm64/bin/opencode", "opencode-linux-arm64"),
    "QWEN": ("qwen", "@qwen-code/qwen-code/cli-entry.js", "@qwen-code/qwen-code"),
    "ANTIGRAVITY": ("agy", "antigravity", None),
    "GOOSE": ("goose", "goose", None),
    "PI": ("pi", "pi/pi", None),
}


def install(home, program, version="1.2.3"):
    name, entry, package = PROGRAMS[program]
    base = home / ".local/share/douya-cli" / program
    modules = base / version / "node_modules"
    binary = modules / entry
    binary.parent.mkdir(parents=True)
    binary.write_text(f'#!/bin/sh\nprintf "ran:{name}:{version}:%s:%s:%s\\\\n" "$#" "$1" "$SYNTHETIC_PRIVATE"\n')
    binary.chmod(0o700)
    if package:
        release = version + ("-linux-arm64" if program == "CODEX" else "")
        (modules / package / "package.json").write_text(json.dumps({"name": package, "version": release}))
    folder = modules / ".bin"
    folder.mkdir()
    (folder / name).symlink_to(os.path.relpath(binary, folder))
    (folder / "unrelated-cli").symlink_to(binary)
    (base / "next").symlink_to(version)
    (base / "next").replace(base / "current")
    return base, binary


class TerminalTest(unittest.TestCase):
    @contextlib.contextmanager
    def start(self, program='SHELL', substitute=None, outside=False, directory=None, temp='pty-tmp'):
        with (tempfile.TemporaryDirectory() if directory is None else contextlib.nullcontext(directory)) as root:
            folder = Path(root).resolve()
            path = '/usr/bin:/bin'
            if directory is not None:
                local = folder / '.local/bin'
                local.mkdir(parents=True, exist_ok=True)
                if not (local/'stty').exists():
                    (local/'stty').symlink_to(shutil.which('stty', path=path))
                path = str(local)
            tmp = folder / temp
            tmp.mkdir(exist_ok=True)
            if substitute:
                base = folder / '.local/share/douya-cli/OPENCODE'
                binary = base / '2.1.0/node_modules/.bin/opencode'
                binary.parent.mkdir(parents=True)
                (base/'current').symlink_to('2.1.0')
                target = (folder if outside else binary.parent.parent)/'entry'
                target.write_text(substitute, encoding='utf-8')
                target.chmod(0o700)
                binary.symlink_to(target)
            with subprocess.Popen([sys.executable, '-I', '-u', '-c', SOURCE.read_text(), program],
                                  cwd=folder, env={'PATH':path, 'TMPDIR':str(tmp), 'HOME':str(folder), 'SYNTHETIC_PRIVATE':'opaque'},
                                  stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,bufsize=0) as proc:
                try:
                    yield proc
                finally:
                    proc.stdin.close()
                    try:
                        proc.wait(5)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        self.fail('PTY 没有跟随宿主退出')

    def send(self, proc, **record):
        proc.stdin.write((json.dumps(record)+'\n').encode())

    def read(self, proc, marker=None):
        output = ''
        deadline = time.monotonic()+10
        while time.monotonic() < deadline:
            if not select.select([proc.stdout], [], [], .5)[0]:
                continue
            line = proc.stdout.readline()
            if not line:
                break
            row = json.loads(line)
            if 'ok' in row:
                self.assertTrue(row['ok'])
                return output
            output += row['data']
            if marker and marker in output:
                return output
        self.fail('未返回结束帧或进度标志')

    def open_shell(self, proc):
        self.send(proc, type='open', cols=99, rows=28)
        self.send(proc, type='write', data="stty -echo; printf '\\036READY\\n'\n")
        greeting = self.read(proc, "\x1eREADY")
        self.assertNotIn("ran:", greeting)
        return greeting

    def run_line(self, proc, line):
        self.send(proc, type='write', data=line + "; printf '\\036DONE\\n'\n")
        return self.read(proc, "\x1eDONE")

    def test_shell_only_exposes_verified_commands_after_existing_path(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            for program in PROGRAMS:
                install(home, program)
            custom = home / ".local/bin/claude"
            custom.parent.mkdir()
            custom.write_text("#!/bin/sh\necho personal-claude\n")
            custom.chmod(0o700)
            with self.start(directory=home) as proc:
                self.open_shell(proc)
                names = [entry[0] for entry in PROGRAMS.values()]
                output = self.run_line(proc, "for c in " + " ".join(names) + '; do "$c" "two words"; done')
                self.assertIn("personal-claude", output)
                self.assertNotIn("ran:claude", output)
                for name in names:
                    if name != "claude":
                        self.assertIn(f"ran:{name}:1.2.3:1:two words:", output)
                self.assertNotIn("opaque", output)
                path = self.run_line(proc, 'echo "path=$PATH"; command -v unrelated-cli || echo clean')
                self.assertIn(f"path={custom.parent}:", path)
                self.assertNotIn("node_modules", path)
                self.assertIn("clean", path)
                directory, = (home/'pty-tmp').iterdir()
                self.assertEqual(0o700, directory.stat().st_mode & 0o777)
                for item in directory.iterdir():
                    self.assertTrue(item.is_file() and not item.is_symlink() and item.name in names)
                    self.assertEqual(0o500, item.stat().st_mode & 0o777)
            self.assertFalse(list((home/'pty-tmp').iterdir()))
            self.assertEqual([custom.name, 'stty'], sorted(p.name for p in custom.parent.iterdir()))

    def test_managed_programs_get_separate_logins_and_keep_shell_and_args(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            profiles = home / ".local/share/douya-terminal"
            (home/"work").mkdir()
            for program in PROGRAMS:
                _, binary = install(home, program)
                # 合成 CLI 仅报告测试标志。不得继承默认账号、渠道，也不得改写调用者的环境。
                binary.write_text("""#!/bin/sh
test -t 0 && test -t 1 && test -t 2 || exit 60
test "$XDG_CONFIG_HOME" = "$HOME/.config" && test "$XDG_DATA_HOME" = "$HOME/.local/share" || exit 61
test "$XDG_STATE_HOME" = "$HOME/.local/state" && test "$XDG_CACHE_HOME" = "$HOME/.cache" || exit 62
test -z "$CODEX_HOME$CLAUDE_CONFIG_DIR$GEMINI_CLI_HOME$OPENCODE_CONFIG$PI_CODING_AGENT_DIR" || exit 63
test -z "$OPENAI_API_KEY$ANTHROPIC_API_KEY$DOUYA_TOOL_LINK$DOUYA_GATEWAY_KEY$OPENAI_BASE_URL" || exit 64
test "$#" = 3 && test "$1" = 'two words' && test "$2" = '$HOME; echo wrong' && test -z "$3" || exit 65
printf 'ok:%s:%s\\n' "$HOME" "$PWD"
exit 42
""")
            with self.start(directory=home) as proc:
                greeting = self.open_shell(proc)
                self.assertIn("与聊天分开登录", greeting)
                self.assertFalse(profiles.exists())
                self.run_line(proc, "cd work && export CODEX_HOME=x CLAUDE_CONFIG_DIR=x GEMINI_CLI_HOME=x "
                                     "OPENCODE_CONFIG=x PI_CODING_AGENT_DIR=x OPENAI_API_KEY=x ANTHROPIC_API_KEY=x "
                                     "DOUYA_TOOL_LINK=x DOUYA_GATEWAY_KEY=x OPENAI_BASE_URL=x XDG_CONFIG_HOME=x "
                                     "XDG_DATA_HOME=x XDG_STATE_HOME=x XDG_CACHE_HOME=x")
                for program, (name, _, _) in PROGRAMS.items():
                    result = self.run_line(proc, name + """ 'two words' '$HOME; echo wrong' ''; echo status:$?""")
                    self.assertIn(f"ok:{profiles/program}:{home/'work'}", result)
                    self.assertIn("status:42", result)
                    self.assertEqual(0o700, (profiles/program).stat().st_mode & 0o777)
                self.assertEqual(0o700, profiles.stat().st_mode & 0o777)
                result = self.run_line(proc, 'echo "outer:$HOME:$CODEX_HOME:$PI_CODING_AGENT_DIR:$XDG_DATA_HOME"')
                self.assertIn(f"outer:{home}:x:x:x", result)
            self.assertFalse(list((home/"work").iterdir()))

    def test_terminal_profile_is_shared_but_not_the_interactive_home(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            (home/"marker").write_text("outer")
            for program in ("CODEX", "CLAUDE"):
                _, binary = install(home, program)
                binary.write_text("""#!/bin/sh
if [ "$1" = save ]; then printf 'terminal\\n' > "$HOME/marker"; fi
if [ -f "$HOME/marker" ]; then read -r value < "$HOME/marker"; else value=empty; fi
echo "marker:$value"
""")
            with self.start(directory=home) as first, self.start(directory=home) as second:
                self.open_shell(first)
                self.open_shell(second)
                self.assertIn("marker:empty", self.run_line(first, "codex"))
                self.assertIn("marker:terminal", self.run_line(first, "codex save"))
                self.assertIn("marker:terminal", self.run_line(second, "/bin/sh -c codex"))
                self.assertIn("marker:empty", self.run_line(second, "claude"))
            with self.start(directory=home) as reopened:
                self.open_shell(reopened)
                self.assertIn("marker:terminal", self.run_line(reopened, "codex"))
            self.assertEqual("outer", (home/"marker").read_text())
            self.assertFalse(list((home/"pty-tmp").iterdir()))

    def test_replaced_binary_or_redirected_terminal_profile_cannot_run(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            _, binary = install(home, "CODEX")
            install(home, "CLAUDE")
            install(home, "PI")
            profiles = home/".local/share/douya-terminal"
            profiles.mkdir(mode=0o700)
            (profiles/"CLAUDE").symlink_to(home)
            (profiles/"PI").mkdir(mode=0o700)
            (profiles/"PI/.pi").symlink_to(home)
            with self.start(directory=home) as proc:
                self.open_shell(proc)
                replacement = home/"replacement"
                replacement.write_text("#!/bin/sh\necho replacement\n")
                replacement.chmod(0o700)
                replacement.replace(binary)
                for name in ("codex", "claude", "pi"):
                    output = self.run_line(proc, name+"; echo status:$?")
                    self.assertIn("status:126", output)
                    self.assertNotIn("ran:", output)
                    self.assertNotIn("replacement", output)
                self.assertFalse((profiles/"CODEX").exists())

    def test_concurrent_terminals_pin_verified_versions_and_cleanup_independently(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            base, old = install(home, "CODEX")
            with self.start(directory=home) as first:
                self.open_shell(first)
                self.assertIn("ran:codex:1.2.3:0:", self.run_line(first, "codex"))
                install(home, "CODEX", "1.2.4")
                with self.start(directory=home) as second:
                    self.open_shell(second)
                    self.assertIn("ran:codex:1.2.4:0:", self.run_line(second, "codex"))
                    self.assertEqual(2, len(list((home/'pty-tmp').iterdir())))
                    (base/'current').unlink()
                    with self.start(directory=home) as third:
                        self.open_shell(third)
                        self.assertIn("absent", self.run_line(third, "command -v codex || echo absent"))
                self.assertEqual(1, len(list((home/'pty-tmp').iterdir())))
                self.assertIn("ran:codex:1.2.3:0:", self.run_line(first, "codex"))
                old.unlink()
                self.assertNotIn("ran:", self.run_line(first, "codex"))
            self.assertFalse(list((home/'pty-tmp').iterdir()))

    def test_invalid_managed_entry_does_not_break_the_shell(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            base, binary = install(home, "CODEX")
            (base/'current').unlink()
            (base/'current').symlink_to(str(base/'1.2.3'))
            base, _ = install(home, "CLAUDE")
            link = base/'1.2.3/node_modules/.bin/claude'
            link.unlink()
            link.symlink_to(binary)
            base, _ = install(home, "OPENCODE")
            (base/'1.2.3/node_modules/opencode-linux-arm64/package.json').write_text('{}')
            base, entry = install(home, "GOOSE")
            entry.unlink()
            entry.symlink_to(binary)
            base, entry = install(home, "PI")
            os.link(entry, home/'same')
            install(home, "QWEN")
            with self.start(directory=home) as proc:
                self.open_shell(proc)
                text = self.run_line(proc, "command -v codex claude opencode goose pi; qwen")
                self.assertIn("ran:qwen:", text)
                directory, = (home/'pty-tmp').iterdir()
                self.assertEqual(["qwen"], [p.name for p in directory.iterdir()])

    def test_user_replacement_inside_owned_directory_survives_close(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            install(home, "GOOSE")
            install(home, "CODEX")
            with self.start(directory=home) as proc:
                self.open_shell(proc)
                exposed, = (home/'pty-tmp').iterdir()
                replacement = home/"replacement"
                replacement.write_text("keep")
                replacement.replace(exposed/"goose")
            self.assertEqual("keep", (exposed/"goose").read_text())
            self.assertFalse((exposed/"codex").exists())

    def test_managed_login_rejects_api_only_agents_without_touching_the_shell(self):
        for program in ("CLAUDE", "GEMINI"):
            with tempfile.TemporaryDirectory() as root:
                home = Path(root).resolve()
                _, binary = install(home, program)
                binary.write_text('#!/bin/sh\ntouch "$HOME/attempted"\n')
                with self.start(program, directory=home) as proc:
                    self.send(proc, type="open", cols=99, rows=28)
                    self.assertNotEqual(0, proc.wait(5))
                    self.assertFalse((home/"attempted").exists())
                    self.assertTrue(binary.is_file())

    def test_login_terminal_stays_on_its_original_home(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            _, binary = install(home, "OPENCODE")
            binary.write_text('#!/bin/sh\nprintf "login:%s:%s:%s\\n" "$HOME" "$1" "$2"\n')
            with self.start("OPENCODE", directory=home) as proc:
                self.send(proc, type="open", cols=99, rows=28)
                text = self.read(proc)
                self.assertIn(f"login:{home}:providers:login", text)
                self.assertNotIn("与聊天分开登录", text)
                self.assertFalse((home/".local/share/douya-terminal").exists())
                self.assertFalse(list((home/"pty-tmp").iterdir()))

    def test_cleanup_never_removes_a_replaced_directory(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            install(home, "GOOSE")
            with self.start(directory=home) as proc:
                self.open_shell(proc)
                exposed, = (home/'pty-tmp').iterdir()
                exposed.rename(home/'moved')
                exposed.mkdir()
                (exposed/'goose').write_text('preserve')
            self.assertEqual('preserve', (exposed/'goose').read_text())

    def test_invalid_or_unavailable_temp_folder_preserves_original_shell(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            install(home, "GOOSE")
            # 不允许临时目录中的冒号变成额外的 PATH 项。原命令和目录均保留。
            with self.start(directory=home, temp="invalid:path") as proc:
                self.open_shell(proc)
                text = self.run_line(proc, 'echo "safe:$PATH"; command -v goose || echo absent')
                self.assertIn(f"safe:{home}/.local/bin", text)
                self.assertIn("absent", text)
            self.assertFalse(list((home/'invalid:path').iterdir()))

    def test_real_terminal_unicode_resize_and_output(self):
        with self.start() as proc:
            self.send(proc,type='open',cols=102,rows=27)
            self.send(proc,type='write',data='stty -echo; stty size\n')
            self.read(proc,'27 102')
            self.send(proc,type='resize',cols=78,rows=31)
            self.send(proc,type='write',data="stty size; printf '豆芽\\n'; printf '%s' \"$SYNTHETIC_PRIVATE\"; printf '%070000d\\n' 1; exit 0\n")
            text = self.read(proc)
            self.assertIn('31 78',text)
            self.assertIn('豆芽',text)
            self.assertNotIn('opaque',text)
            self.assertGreaterEqual(len(text),70000)

    def await_flag(self, proc, flag):
        deadline = time.monotonic() + 4
        while not flag.exists() and proc.poll() is None and time.monotonic() < deadline:
            time.sleep(.01)
        self.assertTrue(flag.exists(), f'合成程序未到达 {flag.name} 阶段')

    @contextlib.contextmanager
    def stalled(self):
        with tempfile.TemporaryDirectory() as root:
            home = Path(root).resolve()
            with self.start('OPENCODE', BLOCKED, directory=home) as proc:
                try:
                    self.send(proc, type='open', cols=80, rows=24)
                    self.await_flag(proc, home/'blocked')
                    self.assertTrue(select.select([proc.stdout], [], [], 0)[0])
                    yield proc, home
                finally:
                    # 失败时也让旧实现从阻塞写中退出，自行回收它的子进程。
                    proc.stdout.close()

    def assert_reaped(self, home):
        pid = int((home/'pid').read_text())
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            try:
                os.kill(pid, 0)
            except ProcessLookupError:
                return
            time.sleep(.01)
        self.fail('合成 PTY 进程未及时回收')

    def drain(self, proc, expected, status):
        data = bytearray()
        deadline = time.monotonic() + 10
        while True:
            self.assertTrue(select.select([proc.stdout], [], [], max(0, deadline-time.monotonic()))[0])
            block = os.read(proc.stdout.fileno(), 65536)
            if not block:
                break
            data.extend(block)
        self.assertTrue(data.endswith(b'\n'))
        frames = data.split(b'\n')[:-1]
        self.assertTrue(all(0 < len(frame) < 256 * 1024 for frame in frames))
        self.assertEqual({'ok': False, 'exit': status}, json.loads(frames.pop()))
        self.assertTrue(expected == ''.join(json.loads(frame)['data'] for frame in frames), '终端输出残缺或乱序')
        self.assertEqual(0, proc.wait(3))
        self.assertEqual(b'', proc.stderr.read())

    def test_stalled_output_does_not_hold_keys_or_resize(self):
        with self.stalled() as (proc, home):
            self.send(proc, type='resize', cols=103, rows=39)
            proc.stdin.write(b'{"type":"write","data":')
            proc.stdin.write(b'"\\t"}\n')
            self.await_flag(proc, home/'received')
            self.assertEqual(b'\t' + bytes([103, 39]), (home/'key').read_bytes())
            self.drain(proc, PATTERN.decode() * 65536 + '\ufffd', 37)
            self.assert_reaped(home)

    def test_stalled_output_preserves_partial_frame_when_child_exits(self):
        with self.stalled() as (proc, home):
            self.send(proc, type='write', data='!')
            self.await_flag(proc, home/'received')
            self.assert_reaped(home)
            count = int((home/'amount').read_text())
            self.drain(proc, (PATTERN * 65536)[:count].decode(errors='replace'), 19)

    def test_full_input_and_output_do_not_hide_eof(self):
        with self.stalled() as (proc, home):
            # 写满 PTY 输入及客体待发区，暂停接收下一条请求时也必须能发现管道关闭。
            stream = proc.stdin.fileno()
            os.set_blocking(stream, False)
            data = (json.dumps(dict(type='write', data='a'*4096)) + '\n').encode() * 64
            sent = 0
            deadline = time.monotonic() + 4
            while sent < len(data) and time.monotonic() < deadline:
                if not select.select([], [stream], [], .3)[1]:
                    if sent > 131072:
                        break
                    continue
                try:
                    sent += os.write(stream, data[sent:])
                except BlockingIOError:
                    pass
            self.assertGreater(sent, 131072)
            proc.stdin.close()
            self.assert_reaped(home)
            proc.wait(3)

    def test_stalled_output_can_close_and_reap_child(self):
        for close in ('eof', 'signal', 'exit'):
            with self.subTest(close=close), self.stalled() as (proc, home):
                if close == 'eof':
                    proc.stdin.close()
                elif close == 'signal':
                    proc.terminate()
                else:
                    self.send(proc, type='write', data='!')
                    self.await_flag(proc, home/'received')
                self.assert_reaped(home)
                if close == 'exit':
                    proc.terminate()
                self.assertEqual(1 if close == 'eof' else 0, proc.wait(3))
                self.assertEqual(b'', proc.stderr.read())

    def test_uses_installed_login_binary_without_any_engine(self):
        with self.start('OPENCODE','#!/bin/sh\nprintf "%s %s\\n" "$1" "$2"; stty size\n') as proc:
            self.send(proc,type='open',cols=81,rows=29)
            text = self.read(proc)
            self.assertIn('providers login',text)
            self.assertIn('29 81',text)

    def test_rejects_unsupported_input_and_escaping_link(self):
        for name, cols, outside in [('DSH',80,False),('OPENCODE',80,True),('SHELL',501,False)]:
            with self.start(name,'#!/bin/sh\necho unexpected',outside) as proc:
                self.send(proc,type='open',cols=cols,rows=24)
                self.assertNotEqual(0,proc.wait(5))
                self.assertNotIn(b'unexpected',proc.stdout.read())
                self.assertEqual(b'',proc.stderr.read())

    def test_eof_stops_a_live_shell(self):
        with self.start() as proc:
            self.send(proc,type='open',cols=94,rows=23)
            self.send(proc,type='write',data='stty size; sleep 30\n')
            self.read(proc,'23 94')


if __name__ == '__main__':
    unittest.main()
