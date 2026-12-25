#!/usr/bin/env python3
"""仅使用临时目录和合成命令，验证豆芽客体 PTY，不读取任何 CLI 账户。"""
import contextlib
import json
import os
from pathlib import Path
import select
import subprocess
import sys
import tempfile
import time
import unittest

SOURCE = Path(__file__).resolve().parents[1] / 'app/src/main/assets/cli/guest_pty.py'


class TerminalTest(unittest.TestCase):
    @contextlib.contextmanager
    def start(self, program='SHELL', substitute=None, outside=False):
        with tempfile.TemporaryDirectory() as root:
            folder = Path(root)
            if substitute:
                base = folder / '.local/share/douya-cli/CLAUDE'
                binary = base / '2.1.0/node_modules/.bin/claude'
                binary.parent.mkdir(parents=True)
                (base/'current').symlink_to('2.1.0')
                target = (folder if outside else binary.parent.parent)/'entry'
                target.write_text(substitute, encoding='utf-8')
                target.chmod(0o700)
                binary.symlink_to(target)
            with subprocess.Popen([sys.executable, '-I', '-u', '-c', SOURCE.read_text(), program],
                                  cwd=folder, env={'PATH':'/usr/bin:/bin', 'HOME':str(folder), 'SYNTHETIC_PRIVATE':'opaque'},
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

    def test_uses_installed_login_binary_without_any_engine(self):
        with self.start('CLAUDE','#!/bin/sh\nprintf "%s %s\\n" "$1" "$2"; stty size\n') as proc:
            self.send(proc,type='open',cols=81,rows=29)
            text = self.read(proc)
            self.assertIn('auth login',text)
            self.assertIn('29 81',text)

    def test_rejects_unsupported_input_and_escaping_link(self):
        for name, cols, outside in [('DSH',80,False),('CLAUDE',80,True),('SHELL',501,False)]:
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
