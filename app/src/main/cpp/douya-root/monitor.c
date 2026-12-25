/*
 * Droidspaces v6 - High-performance Container Runtime
 * Copyright (C) 2026 ravindu644 （完整署名见 THIRD_PARTY_NOTICES）
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * 2026-12-25 豆芽维护者修改。基于 KDJCPM/Droidspaces-OSS 2ac9f5a。
 * 适配 src/monitor.c 的监督模式和 src/cgroup.c 的分组生命周期。
 * 只在已有应用 cgroup v2 下创建临时子组，不开启控制器、不移动宿主进程。
 */
#include "runtime_root.h"
#include <dirent.h>
#include <linux/magic.h>
#include <sys/signalfd.h>
#include <sys/vfs.h>
#include <time.h>

struct subgroup { int parent,dir; char name[56]; };

static void make_group(uid_t uid, struct subgroup *g) {
    g->parent = g->dir = -1;
    char path[108];
    snprintf(path,sizeof(path),"/sys/fs/cgroup/uid_%u",uid);
    int parent = open(path,O_CLOEXEC|O_DIRECTORY|O_NOFOLLOW|O_RDONLY);
    if (parent<0) return;
    struct statfs info;
    snprintf(g->name,sizeof(g->name),"douya-%u",(unsigned)getpid());
    if (fstatfs(parent,&info)<0 || info.f_type!=CGROUP2_SUPER_MAGIC ||
        mkdirat(parent,g->name,0700)!=0) {
        close(parent);
        return;
    }
    g->parent=parent;
    g->dir=openat(parent,g->name,O_CLOEXEC|O_DIRECTORY|O_NOFOLLOW|O_RDONLY);
}

static int control_file(int dir,const char *name,const char *value) {
    int fd=openat(dir,name,O_WRONLY|O_CLOEXEC|O_NOFOLLOW);
    if (fd<0) return -1;
    int rc=write(fd,value,strlen(value))==(ssize_t)strlen(value) ? 0 : -1;
    close(fd);
    return rc;
}

static int release_group(struct subgroup *g) {
    if (g->parent<0) return 0;
    if (g->dir>=0) close(g->dir);
    int rc=unlinkat(g->parent,g->name,AT_REMOVEDIR);
    close(g->parent);
    return rc;
}

static void terminate_adopted(void) {
    DIR *d=opendir("/proc");
    if (!d) return;
    struct dirent *entry;
    while ((entry=readdir(d))) {
        char *end;
        long number=strtol(entry->d_name,&end,10);
        if (number<=1 || number>INT_MAX || *end) continue;
        char path[64],line[1024];
        snprintf(path,sizeof(path),"/proc/%ld/stat",number);
        int fd=open(path,O_RDONLY|O_CLOEXEC|O_NOFOLLOW);
        if (fd<0) continue;
        ssize_t count=read(fd,line,sizeof(line)-1);
        close(fd);
        if (count<=0) continue;
        line[count]=0;
        char *tail=strrchr(line,')');
        int parent=0;
        if (!tail || sscanf(tail,") %*c %d",&parent)!=1 || parent!=getpid()) continue;
        // 当前单线程监护者是唯一的 wait 方，未 wait 的直接子进程 PID 不会被复用。
        (void)kill((pid_t)number,SIGKILL);
    }
    closedir(d);
}

static void reap_children(struct subgroup *g) {
    if (g->dir>=0) (void)control_file(g->dir,"cgroup.kill","1");
    // 不对进程名、宿主进程组或会话做通配操作。只处理当前请求已收养的残留进程。
    for (;;) {
        int status;
        pid_t pid=waitpid(-1,&status,WNOHANG);
        if (pid<0 && errno==ECHILD) break;
        if (pid==0) {
            terminate_adopted();
            (void)poll(NULL,0,12);
        }
    }
}

static int64_t elapsed_ms(void) {
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC,&t)<0) return -1;
    return (int64_t)t.tv_sec*1000 + t.tv_nsec/1000000;
}

static int monitor(int control,int signals,pid_t leader) {
    bool stopping=false;
    int64_t deadline=0;
    for (;;) {
        int status;
        pid_t child=waitpid(-1,&status,WNOHANG);
        if (child==leader) return exit_status(status);
        if (child<0 && errno==ECHILD) return 125;
        // 回收的子进程和信号可能源源不断。每次都检查控制连接，截止时间不受消息数量影响。
        int timeout = child>0 ? 0 : -1;
        if (stopping) {
            int64_t now=elapsed_ms();
            if (now<0 || now>=deadline) {
                (void)kill(leader,SIGKILL);
                return wait_child(leader);
            }
            if (timeout<0) timeout=(int)(deadline-now);
        }
        struct pollfd watch[]={{.fd=stopping?-1:control,.events=POLLIN},{.fd=signals,.events=POLLIN}};
        int n=poll(watch,2,timeout);
        if (n<0 && errno==EINTR) continue;
        bool end=watch[0].revents!=0 || n<0;
        if (watch[1].revents) {
            struct signalfd_siginfo record;
            if (read(signals,&record,sizeof(record))!=(ssize_t)sizeof(record) || record.ssi_signo!=SIGCHLD)
                end=true;
        }
        if (end && !stopping) {
            int64_t now=elapsed_ms();
            deadline=now<0 ? 0 : now+120;
            (void)kill(leader,SIGTERM);
            stopping=true;
        }
    }
}

// 与 Kotlin 的 RuntimeLock 使用同一份、位于映射之外的字节锁。即使宿主进程崩溃，
// 后续实例也必须等待其他后端的孤儿进程和挂载清理完成。0 是免 Root，正数为各特权后端的固定锁位。
static int hold_lease(struct paths *p, int mode) {
    int fd=openat(p->base_fd,".runtime.lock",O_RDONLY|O_NOFOLLOW|O_CLOEXEC|O_NONBLOCK);
    struct stat st;
    if (fd<0 || fstat(fd,&st)<0 || !S_ISREG(st.st_mode) ||
        st.st_uid!=p->uid || st.st_nlink!=1) return -1;
    struct flock lock={.l_type=F_RDLCK,.l_whence=SEEK_SET,.l_start=mode,.l_len=1};
    if (fcntl(fd,F_SETLK,&lock)<0) return -1;
    if (mode <= 0) return -1;
    // 同时检查左侧和右侧到文件末尾。增加后端不需要修改现有装载器的常量。
    for (int side=0;side<2;side++) {
        struct flock other={.l_type=F_WRLCK,.l_whence=SEEK_SET,
            .l_start=side ? (off_t)mode+1 : 0,.l_len=side ? 0 : mode};
        if (fcntl(fd,F_GETLK,&other)<0 || other.l_type!=F_UNLCK) return -1;
    }
    // 宿主失联时独立核对监护标记。只允许空文件或已确认仅剩共享 IPC 的状态。
    if (fstat(fd,&st)<0) return -1;
    if (st.st_size != 0) {
        uint32_t tags[6];
        if (st.st_size != (off_t)sizeof(tags) || pread(fd,tags,sizeof(tags),0) != (ssize_t)sizeof(tags) ||
            tags[0] || tags[1] || tags[2] || tags[3] || tags[4] != ~tags[5]) return -1;
    }
    return fd;
}

int supervise(int control, struct paths *p, struct request *req, int fds[FD_COUNT]) {
    sigset_t mask;
    sigemptyset(&mask);
    sigaddset(&mask,SIGTERM);
    sigaddset(&mask,SIGHUP);
    sigaddset(&mask,SIGINT);
    sigaddset(&mask,SIGCHLD);
    signal(SIGCHLD,SIG_DFL);
    if (prctl(PR_SET_CHILD_SUBREAPER,1,0,0,0)<0 || prctl(PR_SET_DUMPABLE,0,0,0,0)<0 ||
        sigprocmask(SIG_BLOCK,&mask,NULL)<0) return 11;
    int signals=signalfd(-1,&mask,SFD_CLOEXEC);
    if (signals<0) return 12;
    int lease=hold_lease(p,(int)req->mode);
    struct pollfd link={.fd=control,.events=POLLIN};
    if (lease<0 || poll(&link,1,0)!=0) return 17;
    if (isolate_namespaces(req)<0) return 13;
    int lifetime[2];
    if (pipe2(lifetime,O_CLOEXEC|O_NONBLOCK)<0) return 18;
    struct subgroup group;
    make_group(p->uid,&group);
    // 已创建的子组必须能打开并迁入。此时不能按“不支持分组”降级或启动客体。
    int failure=0;
    pid_t leader=-1;
    if (group.parent>=0 && group.dir<0) failure=15;
    else if ((leader=fork())<0) failure=14;
    if (leader==0) {
        close(lifetime[1]);
        close(lease);
        close(signals);
        if (group.parent>=0) close(group.parent);
        if (group.dir>=0) {
            if (control_file(group.dir,"cgroup.procs","0")<0) {
                send_event(control,FAILED,15);
                _exit(125);
            }
            close(group.dir);
        }
        guest_init(control,lifetime[0],p,req,fds);
    }
    close(lifetime[0]);
    for (int i=0; i<FD_COUNT; i++) close(fds[i]);
    close(p->base_fd);
    int rc=leader>0 ? monitor(control,signals,leader) : 125;
    close(lifetime[1]);
    // 启动失败与正常退出都先移除本次子组。存在子进程时必须回收至 ECHILD 才能释放租约。
    if (leader>0) reap_children(&group);
    if (release_group(&group)<0) failure=16;
    close(signals);
    close(lease);
    if (failure) return failure;
    send_event(control,FINISHED,rc);
    return 0;
}
