#!/usr/bin/env python3
"""仅在离线、无特权 Linux 容器内运行，进程、文件和命令全部为本用例临时创建。"""
import fcntl
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]
NATIVE = ROOT / 'app/src/main/cpp/supervisor.c'
PTY = ROOT / 'app/src/main/assets/cli/guest_pty.py'
SESSION = r'''
import os, signal, sys, time
assert "DOUYA_GUEST_LEASE" not in os.environ and "DOUYA_GUEST_BOOT" not in os.environ
r, w = os.pipe()
child = os.fork()
if not child:
    os.close(r)
    os.setsid()
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
    for no in range(3):
        os.dup2(os.open('/dev/null', os.O_RDWR),no)
    os.write(w,b'1')
    os.close(w)
    time.sleep(3)
    os._exit(0)
os.close(w)
assert os.read(r,1) == b'1'
os.close(r)
if sys.argv[1] == 'ignore':
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
print(child,flush=True)
if sys.argv[1] in ('hold', 'ignore'):
    time.sleep(4)
sys.exit(37)
'''


def alive(pid):
    try:
        status = Path(f'/proc/{pid}/stat').read_text().rsplit(') ', 1)[1]
        return status.split()[0] not in ('X', 'Z')
    except FileNotFoundError:
        return False


@unittest.skipUnless(sys.platform == 'linux' and os.getuid() != 0 and
                     os.environ.get('DOUYA_SANDBOX_TEST') == '1', '仅在非特权隔离容器执行')
class Supervisor(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temp.cleanup)
        cls.root = Path(cls.temp.name)
        cls.binary = cls.root / 'supervisor'
        cls.legacy = cls.root / 'legacy'
        cls.hidden = cls.root / 'hidden'
        cls.no_space = cls.root / 'no_space'
        cls.fallback = cls.root / 'fallback'
        cls.loader = cls.root / 'libtawcroot.so'
        fixture = cls.root / 'loader.c'
        # 使用相同文件身份、进程名和启动格式。不会访问任何真实 IPC 对象。
        fixture.write_text('''
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <assert.h>
#include <unistd.h>
#include <sys/wait.h>
int main(int argc,char **argv) {
    if (!strcmp(argv[0],"tawcroot-ipc")) {
        assert(argc == 3 && write(atoi(argv[2]),"1",1)==1);
        close(atoi(argv[2]));
        sleep(3);
        return 0;
    }
    int pipes[2];
    assert(pipe(pipes)==0);
    pid_t id=fork();
    assert(id >= 0);
    if (!id) {
        char fd[32];
        snprintf(fd,sizeof(fd),"%d",pipes[1]);
        assert(setsid()>=0);
        close(pipes[0]);
        close(0); close(1); close(2);
        execl(argv[0],"tawcroot-ipc","--ipc-broker",fd,(char*)0);
        _exit(127);
    }
    if (argc>1 && !fork()) {
        close(pipes[0]); close(pipes[1]);
        close(0); close(1); close(2);
        sleep(3);
        _exit(0);
    }
    close(pipes[1]);
    char reply;
    assert(read(pipes[0],&reply,1)==1);
    printf("%d\\n",id);
    return 0;
}
''')
        subprocess.run(['cc','-Wall','-Wextra','-Werror',fixture,'-o',cls.loader],check=True)
        command = ['cc', '-std=gnu11', '-Wall', '-Wextra', '-Werror', '-D_FORTIFY_SOURCE=2', '-O2', NATIVE]
        subprocess.run(command + ['-o', cls.binary], check=True)
        # 模拟缺少收养能力的内核。只改变测试构建的系统调用返回值。
        fake = cls.root / 'unavailable.c'
        fake.write_text('''
#include <errno.h>
#include <sys/prctl.h>
int __real_prctl(int op,...);
int __wrap_prctl(int op, unsigned long value) {
    if (op==PR_SET_CHILD_SUBREAPER) { errno=EINVAL; return -1; }
    return __real_prctl(op,value,0,0,0);
}
''')
        subprocess.run(command + [fake, '-Wl,--wrap=prctl', '-o', cls.legacy], check=True)
        fake.write_text("""
#include <errno.h>
#include <stdio.h>
#include <sys/wait.h>
FILE *__wrap_fopen(const char *path, const char *mode) {
    (void)path; (void)mode; errno=ENOENT; return NULL;
}
int __wrap_waitid(idtype_t kind,id_t id,siginfo_t *info,int options) {
    (void)kind; (void)id; (void)info; (void)options; errno=ENOSYS; return -1;
}
""")
        subprocess.run(command + [fake, '-Wl,--wrap=fopen', '-o', cls.fallback], check=True)
        subprocess.run(command + [fake, '-Wl,--wrap=waitid', '-o', cls.hidden], check=True)
        with fake.open('a') as stream:
            stream.write("""
#include <unistd.h>
ssize_t __wrap_pwrite(int fd,const void *p,size_t n,off_t pos) {
    (void)fd; (void)p; (void)n; (void)pos; errno=ENOSPC; return -1;
}
int __wrap_ftruncate(int fd,off_t n) { (void)fd; (void)n; errno=ENOSPC; return -1; }
""")
        subprocess.run(command + [fake, '-Wl,--wrap=waitid', '-Wl,--wrap=pwrite',
            '-Wl,--wrap=ftruncate', '-o', cls.no_space], check=True)

    def setUp(self):
        case = tempfile.TemporaryDirectory(dir=self.root)
        self.addCleanup(case.cleanup)
        self.work = Path(case.name)
        self.lease = self.work / '.runtime.lock'
        self.lease.touch()
        self.env = {'PATH': '/usr/bin:/bin', 'HOME': str(self.work), 'DOUYA_GUEST_LEASE': str(self.lease), 'DOUYA_GUEST_BOOT': '12'}

    def start(self, *command, binary=None):
        return subprocess.Popen([binary or self.binary, *command], cwd=self.work, env=self.env,
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def locked(self):
        with self.lease.open('r+b') as lock:
            try:
                fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB, 3)
            except BlockingIOError:
                return True
            return False

    def test_status_and_separate_session(self):
        with self.start(sys.executable, '-I', '-c', SESSION, 'exit') as proc:
            child = int(proc.stdout.readline())
            self.assertTrue(self.locked())
            self.assertEqual(b'', proc.stdout.read(1))
            self.assertEqual(37, proc.wait(2))
            self.assertFalse(alive(child))
        self.assertFalse(self.locked())
        self.assertEqual(b'', self.lease.read_bytes())

    def test_stopping_one_session_never_stops_its_neighbor(self):
        with self.start(sys.executable, '-I', '-c', SESSION, 'hold') as a, \
                self.start(sys.executable, '-I', '-c', SESSION, 'hold') as b:
            first, second = int(a.stdout.readline()), int(b.stdout.readline())
            a.terminate()
            self.assertEqual(128 + signal.SIGTERM, a.wait(2))
            self.assertFalse(alive(first))
            self.assertTrue(alive(second) and self.locked())
            b.terminate()
            self.assertEqual(128 + signal.SIGTERM, b.wait(2))
            self.assertFalse(alive(second))
        self.assertFalse(self.locked())
        self.assertEqual(b'', self.lease.read_bytes())

    def test_host_death(self):
        host = r'''
import subprocess, sys, os
p = subprocess.Popen(sys.argv[1:], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
print(p.pid, int(p.stdout.readline()),flush=True)
os._exit(0)
'''
        output = subprocess.check_output([sys.executable, '-I', '-c', host, self.binary,
                                         sys.executable, '-I', '-c', SESSION, 'hold'],
                                         cwd=self.work, env=self.env, timeout=3)
        owner, child = map(int, output.split())
        self.assertTrue(self.locked())
        deadline = time.monotonic() + 2
        while alive(owner) and time.monotonic() < deadline:
            time.sleep(.01)
        self.assertFalse(alive(owner) or alive(child) or self.locked())
        self.assertEqual(b'', self.lease.read_bytes())

    def test_tracking_probe_needs_no_guest_or_lease(self):
        for binary, status in ((self.binary,0),(self.legacy,78)):
            out = subprocess.run([binary, '--probe-tracking'], env={}, capture_output=True, timeout=2)
            self.assertEqual(status, out.returncode)
            self.assertEqual(b'', out.stdout)
        self.assertEqual(b'', self.lease.read_bytes())

    def test_unsupported_kernel_cannot_start_or_poison_an_install(self):
        # 兼容性检查和实际命令都必须在启动客体前失败。重进应用不能触发重启循环。
        for retry in range(2):
            for command in (['/bin/true'], ['/bin/sh','-c','touch started; sleep 1 &']):
                out = subprocess.run([self.legacy, *command], env=self.env, cwd=self.work, capture_output=True, timeout=2)
                self.assertEqual(78, out.returncode)
                self.assertNotIn(b'TANUKI_IDENTITY', out.stderr)
                self.assertIn(b'DOUYA_REAPER unsupported', out.stderr)
                self.assertFalse((self.work / 'started').exists())
                self.assertEqual(b'', self.lease.read_bytes())
                self.assertFalse(self.locked())
        # 能力恢复的下个进程可以使用原锁，不解除或覆盖此前未知任务留下的记录。
        with self.start('/bin/true') as normal:
            self.assertEqual(0, normal.wait(2))
        self.assertEqual(b'', self.lease.read_bytes())
        evidence = bytes(8)+bytes.fromhex('0000000cfffffff3')
        self.lease.write_bytes(evidence)
        out = subprocess.run([self.binary, '--probe-tracking'], env=self.env, capture_output=True, timeout=2)
        self.assertEqual(0, out.returncode)
        self.assertEqual(evidence, self.lease.read_bytes())

    def test_children_file_missing_still_checks_kernel_parentage(self):
        with self.start(sys.executable, '-I', '-c', SESSION, 'exit', binary=self.fallback) as proc:
            child = int(proc.stdout.readline())
            self.assertEqual(37, proc.wait(2))
            self.assertFalse(alive(child))
            self.assertEqual(b'', self.lease.read_bytes())

    def test_shared_ipc_broker_does_not_block_new_sessions(self):
        for binary in (self.binary, self.fallback):
            with self.start(self.loader,binary=binary) as proc:
                broker = int(proc.stdout.readline())
                self.assertEqual(0,proc.wait(2.5))
                self.assertTrue(alive(broker))
                self.assertIn(b'DOUYA_REAPER shared_ipc',proc.stderr.read())
                self.assertEqual(bytes(16)+bytes.fromhex("0000000cfffffff3"),self.lease.read_bytes())
                deadline = time.monotonic() + 3
                while alive(broker) and time.monotonic() < deadline:
                    time.sleep(.02)
                self.assertFalse(alive(broker))

    def test_broker_never_hides_an_unverified_extra_writer(self):
        with self.start(self.loader,'extra',binary=self.hidden) as proc:
            broker = int(proc.stdout.readline())
            self.assertEqual(0,proc.wait(2.5))
            self.assertTrue(alive(broker))
            self.assertEqual(16,self.lease.stat().st_size)
            deadline = time.monotonic() + 3
            while alive(broker) and time.monotonic() < deadline:
                time.sleep(.02)
            self.assertFalse(alive(broker))

    def test_unconfirmed_descendants_leave_marker_instead_of_hanging(self):
        with self.start(sys.executable, '-I', '-c', SESSION, 'exit', binary=self.hidden) as proc:
            child = int(proc.stdout.readline())
            self.assertEqual(37, proc.wait(2))
            self.assertIn(b'DOUYA_REAPER timeout', proc.stderr.read())
            self.assertTrue(alive(child))
            self.assertEqual(bytes(8)+bytes.fromhex("0000000cfffffff3"),self.lease.read_bytes())
            deadline = time.monotonic() + 3
            while alive(child) and time.monotonic() < deadline:
                time.sleep(.02)
            self.assertFalse(alive(child))

    def test_stop_waits_for_the_unverified_descendant_marker(self):
        # 宿主先通知监护进程。主任务忽略 TERM，脱离会话的任务暂时无法被 waitid 确认。
        with self.start(sys.executable, '-I', '-c', SESSION, 'ignore', binary=self.hidden) as proc:
            child = int(proc.stdout.readline())
            proc.terminate()
            self.assertEqual(128 + signal.SIGKILL, proc.wait(2.5))
            self.assertIn(b'DOUYA_REAPER timeout', proc.stderr.read())
            self.assertEqual(bytes(8)+bytes.fromhex("0000000cfffffff3"),self.lease.read_bytes())
            deadline = time.monotonic() + 3
            while alive(child) and time.monotonic() < deadline:
                time.sleep(.02)
            self.assertFalse(alive(child))

    def test_marker_failure_holds_lock_until_unconfirmed_child_exits(self):
        with self.start(sys.executable, '-I', '-c', SESSION, 'exit', binary=self.no_space) as proc:
            child = int(proc.stdout.readline())
            time.sleep(1.45)
            self.assertIsNone(proc.poll())
            with self.lease.open('r+b') as lock:
                with self.assertRaises(BlockingIOError):
                    fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB, 3)
            self.assertEqual(37, proc.wait(4))
            self.assertFalse(alive(child))
            self.assertIn(b'DOUYA_REAPER marker_failed', proc.stderr.read())
            self.assertEqual(0, self.lease.stat().st_size)

    def test_another_runtime_must_finish_before_a_compatibility_client(self):
        # 本机兼容装载器不碰已挂载的同一可写系统。顺序相反也由特权监护者检查。
        with self.lease.open('r+b') as guard:
            for slot in (1, 2, 5, 67):
                with self.subTest(slot=slot):
                    fcntl.lockf(guard, fcntl.LOCK_SH | fcntl.LOCK_NB, 1, slot)
                    try:
                        with self.start('/bin/true') as other:
                            self.assertEqual(71, other.wait(2))
                            self.assertEqual(b'DOUYA_REAPER lease\n', other.stderr.read())
                    finally:
                        fcntl.lockf(guard, fcntl.LOCK_UN, 1, slot)
            with self.start('/bin/true') as allowed:
                self.assertEqual(0, allowed.wait(2))

    def test_exclusive_owner_is_incompatible(self):
        with self.lease.open('r+b') as lock:
            fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB, 3)
            with self.start('/bin/true') as other:
                self.assertEqual(71, other.wait(2))
                self.assertEqual(b'DOUYA_REAPER lease\n', other.stderr.read())

    def test_existing_root_client_keeps_its_pid(self):
        # 仅模拟既有客户端的文件名和握手 PID，不调用系统权限接口。
        client = self.work / 'libdouya-runtime.so'
        client.write_text('#!/bin/sh\nprintf "%s\\n" "$$"\nexit 13\n')
        client.chmod(0o700)
        self.env.pop('DOUYA_GUEST_LEASE')
        with self.start(client) as proc:
            self.assertEqual(proc.pid, int(proc.stdout.readline()))
            self.assertEqual(13, proc.wait(2))
            self.assertIn(f'pid={proc.pid} '.encode(), proc.stderr.read())

    def test_terminal_shell_exit_does_not_wait_for_a_background_tty(self):
        for redirection in ('', ' </dev/null >/dev/null 2>&1'):
            with self.subTest(redirected=bool(redirection)), \
                    self.start(sys.executable, '-I', '-u', '-c', PTY.read_text(), 'SHELL') as proc:
                cmd = f'sleep 4{redirection} & printf "JOB=%s\\n" "$!"; ' \
                      'printf "%01048576d" 3; printf "豆芽\\n"; exit 19\n'
                for frame in [{'type': 'open', 'cols': 84, 'rows': 22}, {'type': 'write', 'data': cmd}]:
                    proc.stdin.write((json.dumps(frame)+'\n').encode())
                proc.stdin.flush()
                rows = []
                start = time.monotonic()
                for line in proc.stdout:
                    row = json.loads(line)
                    if 'ok' in row:
                        self.assertEqual({'ok': False, 'exit': 19}, row)
                        break
                    rows.append(row['data'])
                else:
                    self.fail('缺少终端退出帧')
                self.assertEqual(0, proc.wait(2))
                self.assertLess(time.monotonic() - start, 3)
                text = ''.join(rows)
                self.assertIn('0' * 1048575 + '3豆芽', text)
                self.assertFalse(alive(int(re.search('JOB=([0-9]+)', text).group(1))))
                self.assertEqual(b'', self.lease.read_bytes())


if __name__ == '__main__':
    unittest.main()
