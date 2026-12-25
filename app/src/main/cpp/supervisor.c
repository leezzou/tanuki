// 豆芽进程监护。仅由本机启动器传参，绝不按进程名、UID 或未确认归属的进程组清理。
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#ifndef __WALL
#define __WALL 0x40000000
#endif

static bool named(const char *path, const char *name) {
    const char *leaf = strrchr(path,'/');
    return leaf && strcmp(leaf + 1,name) == 0;
}

static void identity(pid_t parent) {
    fprintf(stderr, "TANUKI_IDENTITY pid=%d ppid=%d uid=%d euid=%d gid=%d pgid=%d\n",
            getpid(), parent, getuid(), geteuid(), getgid(), getpgrp());
}

// 与宿主的普通后端共享第 0 字节。另持一份进程锁，宿主退出后到最后一个后代退出前仍然有效。
static int acquire(void) {
    const char *path = getenv("DOUYA_GUEST_LEASE");
    if (!path || *path != '/' || !named(path, ".runtime.lock")) return -1;
    int fd = open(path, O_RDWR | O_CLOEXEC | O_NONBLOCK | O_NOFOLLOW);
    struct stat s;
    struct flock lock = { .l_type = F_RDLCK, .l_whence = SEEK_SET, .l_start = 0, .l_len = 1 };
    if (fd < 0 || unsetenv("DOUYA_GUEST_LEASE") || fstat(fd, &s) || !S_ISREG(s.st_mode) ||
        s.st_uid != getuid() || s.st_nlink != 1 || fcntl(fd, F_SETLK, &lock)) return -1;
    // 按实际运行身份与特权监护者双向互斥。宿主崩溃或切换时仍由此进程守住可写系统。
    struct flock other = { .l_type = F_WRLCK, .l_whence = SEEK_SET, .l_start = 1, .l_len = 0 };
    if (fcntl(fd, F_GETLK, &other) < 0 || other.l_type != F_UNLCK) return -1;
    // Java 拿到共享租约之后，另一守护进程仍可能超时。启动前再检查一次持久标记。
    if (fstat(fd, &s) < 0) return -1;
    if (s.st_size == 24) {
        uint32_t strong[2];
        if (pread(fd, strong, sizeof(strong), 8) != (ssize_t)sizeof(strong) || strong[0] || strong[1]) return -1;
    } else if (s.st_size != 0 && s.st_size != 8 && s.st_size != 1) return -1;
    return fd;
}

// 与 RuntimeLock 共用三段启动计数。计数与反码一同记录，残缺写入不会被当作旧任务。
static uint32_t boot_words[2];
static bool prepare_boot(void) {
    const char *text = getenv("DOUYA_GUEST_BOOT");
    char *end = NULL;
    long value = text ? strtol(text,&end,10) : -1;
    if (!text || end == text || *end || value < 0 || value > INT_MAX) value = -1;
    boot_words[0] = htonl((uint32_t)value);
    boot_words[1] = htonl(~(uint32_t)value);
    return unsetenv("DOUYA_GUEST_BOOT") == 0;
}

// 首段保留旧版无跟踪标记。并发结束的共享 IPC 不得冲掉未知后代或强停证据。
enum residue { WRITERS = 1, IPC_ONLY = 2 };
static bool mark_residue(int fd, enum residue state) {
    ssize_t n;
    const off_t position = (off_t)state * (off_t)sizeof(boot_words);
    do { n = pwrite(fd, boot_words, sizeof(boot_words), position); } while (n < 0 && errno == EINTR);
    // 短写也不能放锁。调用方要么等待子进程真正结束，要么在首次执行前失败。
    if (n != (ssize_t)sizeof(boot_words)) return false;
    int rc;
    do { rc = fsync(fd); } while (rc && errno == EINTR);
    return rc == 0;
}

static int64_t now_ms(void) {
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC, &t)) return -1;
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

// tawcroot 在首次 SysV IPC 时创建同一系统根下多个会话共用的代理。只为已确认的本次子进程
// 核对加载器 inode 和固定的代理启动格式；不能凭用户可控的进程名推断它可以安全地继续运行。
static bool shared_broker(pid_t id, const struct stat *loader) {
    if (!loader) return false;
    char path[64];
    struct stat exe;
    snprintf(path, sizeof(path), "/proc/%d/exe", id);
    if (stat(path, &exe) || exe.st_dev != loader->st_dev || exe.st_ino != loader->st_ino) return false;
    static const char prefix[] = "tawcroot-ipc\0--ipc-broker";
    char data[sizeof(prefix) + 12];
    snprintf(path, sizeof(path), "/proc/%d/cmdline", id);
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    ssize_t n = read(fd, data, sizeof(data));
    close(fd);
    if (n <= (ssize_t)sizeof(prefix) + 1 || n >= (ssize_t)sizeof(data) ||
        memcmp(data,prefix,sizeof(prefix)) || data[n-1]) return false;
    for (ssize_t i = (ssize_t)sizeof(prefix); i < n-1; ++i)
        if (data[i] < '0' || data[i] > '9') return false;
    return true;
}

// 当前进程单线程且 SIGCHLD 不忽略，两个 waitpid 之间没有任何回收者。waitid 证明这是
// 仍未被回收的直属子进程（包括内核收养的孤儿）。此后即使它退出，PID 也不会在 kill 前复用。
static void stop_child(pid_t id, int sig, const struct stat *loader) {
    if (id <= 1 || id == getpid()) return;
    siginfo_t status = {0};
    if (!waitid(P_PID, (id_t)id, &status, WEXITED | WNOHANG | WNOWAIT | __WALL) &&
        !status.si_pid && !shared_broker(id,loader))
        (void)kill(id,sig);
}

static void sweep(int sig, const struct stat *loader) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/self/task/%d/children", getpid());
    FILE *list = fopen(path,"r");
    if (list) {
        int id;
        for (int i = 0; i < 2048 && fscanf(list,"%d",&id) == 1; ++i) stop_child(id,sig,loader);
        fclose(list);
        return;
    }
    // 部分 Android 内核未启用 children。只取 /proc 顶层的数字，不读取其他应用的进程信息。
    DIR *dir = opendir("/proc");
    if (!dir) return;
    struct dirent *entry;
    for (int i = 0; i < 8192 && (entry = readdir(dir)); ++i) {
        char *end;
        long id = strtol(entry->d_name,&end,10);
        if (!*end && id > 1 && id <= INT_MAX) stop_child((pid_t)id,sig,loader);
    }
    closedir(dir);
}

// 代理可能还在服务同一系统根的其他终端。只有所有剩余子进程都能确认为这种代理时，
// 才允许其他终端继续进入。无法检查、存在非代理写入者或进程列表不完整时保留强标记。
static bool brokers_only(const struct stat *loader) {
    if (!loader) return false;
    char path[64];
    snprintf(path,sizeof(path),"/proc/self/task/%d/children",getpid());
    FILE *children = fopen(path,"r");
    DIR *proc = children ? NULL : opendir("/proc");
    if (!children && !proc) return false;
    bool found = false, complete = false;
    for (int i = 0; i < 8192; i++) {
        int id;
        if (children) {
            if (fscanf(children,"%d",&id) != 1) {
                complete = feof(children) && !ferror(children);
                break;
            }
        } else {
            errno = 0;
            struct dirent *entry = readdir(proc);
            if (!entry) {
                complete = errno == 0;
                break;
            }
            char *end;
            long n = strtol(entry->d_name,&end,10);
            if (*end || n <= 1 || n > INT_MAX || n == getpid()) continue;
            id = (int)n;
        }
        if (id <= 1 || id == getpid()) break;
        siginfo_t status = {0};
        if (waitid(P_PID,(id_t)id,&status,WEXITED | WNOHANG | WNOWAIT | __WALL)) {
            if (proc && errno == ECHILD) continue;
            break;
        }
        if (status.si_pid || !shared_broker(id,loader)) break;
        found = true;
    }
    if (children) fclose(children);
    if (proc) closedir(proc);
    return complete && found;
}

static int monitor(pid_t leader, int fd, const sigset_t *events, const struct stat *loader) {
    int result = 71;
    int64_t until = -1;
    bool sent = false;
    for (;;) {
        // 退出事件可以持续涌入，限制单批处理量，确保仍能接收宿主关闭信号及检查截止时间。
        int status, batch = 64;
        pid_t id;
        do {
            id = waitpid(-1, &status, WNOHANG | __WALL);
            if (id == leader && id > 0) {
                result = WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
                leader = 0;
            }
        } while (--batch > 0 && (id > 0 || (id < 0 && errno == EINTR)));
        if (id < 0) {
            if (errno == ECHILD) return result;
            break;
        }
        if (leader && until < 0) {
            const struct timespec immediate = {0};
            int sig = id > 0 ? sigtimedwait(events,NULL,&immediate) : sigwaitinfo(events,NULL);
            if (sig == SIGCHLD || (sig < 0 && (errno == EINTR || errno == EAGAIN))) continue;
            if (sig < 0) break;
        }
        // 收到关闭请求，或主任务自然结束后仍有后台作业。按批次回收，避免等待无期限拉长。
        int64_t now = now_ms();
        if (now < 0) break;
        if (until < 0) until = now + 1150;
        if (now >= until) break;
        bool force = until - now <= 800;
        if (leader && (!sent || force)) {
            (void)kill(leader, force ? SIGKILL : SIGTERM);
            sent = true;
        }
        if (!leader || force) sweep(force ? SIGKILL : SIGTERM,loader);
        struct timespec interval = { .tv_nsec = 25000000 };
        (void)sigtimedwait(events, NULL, &interval);
    }
    if (leader) (void)kill(leader, SIGKILL);
    sweep(SIGKILL,loader);
    bool ipc = !leader && brokers_only(loader);
    if (mark_residue(fd, ipc ? IPC_ONLY : WRITERS)) {
        fputs(ipc ? "DOUYA_REAPER shared_ipc\n" : "DOUYA_REAPER timeout\n",stderr);
        return leader ? 128 + SIGKILL : result;
    }
    // 空间不足或持久化失败时不可直接放开共享锁，也不返回虚假的成功。
    fputs("DOUYA_REAPER marker_failed\n",stderr);
    for (;;) {
        int status;
        pid_t id = waitpid(-1,&status,__WALL);
        if (id < 0 && errno == ECHILD) return result;
        if (id == leader && id > 0)
            result = WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
        if (id < 0 && errno != EINTR) {
            const struct timespec pause = { .tv_nsec = 200000000 };
            nanosleep(&pause,NULL);
        }
    }
}

int main(int argc, char **argv) {
    if (argc < 2) return 64;
    pid_t parent = getppid();
    if (setsid() < 0) return 71;

    // 特权客户端必须仍与原身份握手的 PID 相同，由其既有独立监护者持锁和收养。
    if (named(argv[1],"libdouya-runtime.so")) {
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) < 0 || getppid() != parent) return 71;
        identity(parent);
        execv(argv[1],argv+1);
        return 126;
    }
    // 安装前只探测自身，既不启动客体也不写租约。真实启动仍须在 fork 前独立取得跟踪能力。
    // 失败时没有任何客体可残留，不能污染下次安装或让用户反复重启。
    if (prctl(PR_SET_CHILD_SUBREAPER,1,0,0,0) < 0) {
        fputs("DOUYA_REAPER unsupported\n",stderr);
        return 78;
    }
    if (argc == 2 && !strcmp(argv[1],"--probe-tracking")) return 0;
    int fd = acquire();
    if (fd < 0 || !prepare_boot()) { fputs("DOUYA_REAPER lease\n",stderr); return 71; }

    struct stat image;
    struct stat *loader = named(argv[1],"libtawcroot.so") && !stat(argv[1],&image) ? &image : NULL;
    sigset_t events, previous;
    sigemptyset(&events);
    sigaddset(&events,SIGCHLD);
    sigaddset(&events,SIGTERM);
    sigaddset(&events,SIGHUP);
    sigaddset(&events,SIGINT);
    if (sigprocmask(SIG_BLOCK,&events,&previous) || signal(SIGCHLD,SIG_DFL) == SIG_ERR ||
        prctl(PR_SET_PDEATHSIG,SIGTERM) < 0 || getppid() != parent) return 71;
    identity(parent);
    pid_t owner = getpid();
    pid_t child = fork();
    if (child < 0) return 71;
    if (!child) {
        close(fd);
        if (prctl(PR_SET_PDEATHSIG,SIGKILL) < 0 || getppid() != owner ||
            sigprocmask(SIG_SETMASK,&previous,NULL)) _exit(71);
        execv(argv[1],argv+1);
        _exit(126);
    }
    // 主任务关闭读写端后宿主应当立刻获得 EOF，即使监护者仍在等待后台清理。
    close(STDIN_FILENO);
    close(STDOUT_FILENO);
    signal(SIGTERM,SIG_DFL);
    signal(SIGHUP,SIG_DFL);
    signal(SIGINT,SIG_DFL);
    signal(SIGPIPE,SIG_IGN);
    return monitor(child,fd,&events,loader);
}
