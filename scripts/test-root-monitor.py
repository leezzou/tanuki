#!/usr/bin/env python3
"""以合成系统调用驱动生产监护函数，不要求 Linux、Android 或 Root。"""
from pathlib import Path
import subprocess
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[1] / "app/src/main/cpp/douya-root/monitor.c"

# 不引入 Linux 专属头文件。仅替换进程、信号、文件系统与控制连接的边界。
STUBS = r"""
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <unistd.h>

#define CHECK(x) do { if (!(x)) { fprintf(stderr,"case %d: %s\n",scenario,#x); exit(1); } } while (0)
enum { PARENT=3, GROUP, FILE_FD, SIGNALS, LEASE, PIPE_IN, PIPE_OUT, BASE, CONTROL,
       FD_COUNT=4, FINISHED=3, FAILED=5, CGROUP2_SUPER_MAGIC=0x63677270 };
struct statfs { long f_type; };
struct paths { int base_fd; uid_t uid; };
struct request { int mode; };
static int scenario, forked, monitored, removed, entered, waits, adopted, replied, migrated;
static bool made, closed[32];
static bool created(void) { return scenario!=7 && scenario!=8; }
static bool fail_open(void) { return scenario==1 || scenario==2; }
static bool fail_remove(void) { return scenario==2 || scenario==4 || scenario==6; }

static void close_fd(int fd) {
    CHECK(fd>=0 && fd<32 && !closed[fd]);
    if (fd==LEASE && scenario!=9) {
        CHECK(!made || removed==1);
        CHECK(!monitored || waits==3);
    }
    closed[fd]=true;
}
static int mk_group(void) { made=created(); return made ? 0 : -1; }
static int open_fd(int dir,const char *name) {
    if (dir==PARENT) {
        CHECK(made && !closed[PARENT] && !strncmp(name,"douya-",6));
        return fail_open() ? -1 : GROUP;
    }
    CHECK(dir==GROUP && !closed[GROUP]);
    CHECK(!strcmp(name,scenario==9 ? "cgroup.procs" : "cgroup.kill"));
    if (scenario==9) migrated++;
    return FILE_FD;
}
static int rm_group(int dir) {
    CHECK(made && dir==PARENT && !closed[PARENT] && !closed[LEASE]);
    CHECK(!monitored || waits==3);
    CHECK(fail_open() || closed[GROUP]);
    removed++;
    return fail_remove() ? -1 : 0;
}
static int start(void) {
    forked++;
    CHECK(!fail_open());
    if (scenario==3 || scenario==4 || scenario==8) return -1;
    return scenario==9 ? 0 : 99;
}
static int watching(int leader) {
    CHECK(leader==99 && !closed[LEASE] && !closed[PIPE_OUT]);
    monitored++;
    return 42;
}
static int wait_next(void) {
    CHECK(monitored && closed[PIPE_OUT] && !closed[LEASE] && !removed);
    waits++;
    if (waits==1) return 0;
    if (waits==2) return 123;
    CHECK(waits==3);
    errno=ECHILD;
    return -1;
}
static void reply(int type,int code) {
    if (scenario==9) CHECK(type==FAILED && code==15 && migrated==1 && !entered);
    else CHECK(type==FINISHED && code==42 && closed[LEASE] && !fail_remove());
    replied++;
}

#define signal(...) ((void)0)
#define prctl(...) 0
#define sigprocmask(...) 0
#define signalfd(...) SIGNALS
#define hold_lease(p,mode) ((void)(mode),LEASE)
#define poll(fds,...) ((void)(fds),0)
#define isolate_namespaces(...) 0
#define pipe2(fds,flags) ((fds)[0]=PIPE_IN,(fds)[1]=PIPE_OUT,0)
#define open(...) PARENT
#define fstatfs(fd,st) ((st)->f_type=CGROUP2_SUPER_MAGIC,0)
#define mkdirat(...) mk_group()
#define openat(dir,name,...) open_fd(dir,name)
#define close(fd) close_fd(fd)
#define unlinkat(dir,...) rm_group(dir)
#define fork() start()
#define write(fd,bytes,n) ((void)(fd),(void)(bytes),(ssize_t)-1)
#define waitpid(pid,st,opts) ((void)(st),wait_next())
#define terminate_adopted() (adopted++)
#define monitor(control,signals,leader) watching(leader)
#define send_event(fd,type,code) reply(type,code)
#define guest_init(...) do { entered++; return 90; } while(0)
#define _exit(code) return (code)
"""

CASES = r"""
int main(void) {
    // 已建组但无法打开、无法创建进程、普通退出、无可用组、迁入失败。
    // 对前三种分别验证移除子组成功和失败，清理失败优先于原始错误。
    const int codes[]={0,15,16,14,16,0,16,0,14,125};
    for (scenario=1;scenario<=9;scenario++) {
        memset(closed,0,sizeof(closed));
        made=false;
        forked=monitored=removed=entered=waits=adopted=replied=migrated=0;
        struct paths p={.base_fd=BASE,.uid=10001};
        struct request req={.mode=1};
        int fds[FD_COUNT]={21,22,23,24};
        CHECK(supervise(CONTROL,&p,&req,fds)==codes[scenario]);
        CHECK(!entered && !closed[CONTROL]);
        CHECK(forked==!fail_open());
        if (scenario==9) {
            CHECK(migrated==1 && replied==1 && !monitored);
            continue;
        }
        CHECK((bool)made==created() && removed==made);
        CHECK(closed[PIPE_IN] && closed[PIPE_OUT] && closed[BASE]);
        CHECK(closed[SIGNALS] && closed[LEASE] && closed[PARENT]);
        for(int i=0;i<FD_COUNT;i++) CHECK(closed[fds[i]]);
        CHECK(replied==(codes[scenario]==0));
        CHECK(monitored==(scenario==5 || scenario==6 || scenario==7));
        CHECK(adopted==monitored && waits==3*monitored);
    }
    puts("9 cases passed");
    return 0;
}
"""


class RootMonitorTest(unittest.TestCase):
    def test_subgroup_cleanup(self):
        source = SOURCE.read_text(encoding="utf-8")
        group = source[source.index("struct subgroup {"):source.index("static void terminate_adopted(")]
        reap = source[source.index("static void reap_children("):source.index("static int64_t elapsed_ms(")]
        supervise = source[source.index("int supervise("):]
        with tempfile.TemporaryDirectory() as folder:
            exe = Path(folder) / "monitor"
            result = subprocess.run(
                ["cc", "-std=gnu11", "-Wall", "-Wextra", "-Werror", "-x", "c", "-", "-o", exe],
                input="\n".join([STUBS, group, reap, supervise, CASES]),
                capture_output=True, text=True, timeout=20, cwd=folder)
            self.assertEqual(0, result.returncode, result.stderr)
            run = subprocess.run([exe], capture_output=True, text=True, timeout=5, cwd=folder)
            self.assertEqual(0, run.returncode, run.stderr)
            self.assertIn("9 cases passed", run.stdout)


if __name__ == "__main__":
    unittest.main()
