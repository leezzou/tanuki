// SPDX-License-Identifier: GPL-3.0-or-later
#include "runtime_root.h"
#include <sys/resource.h>

static volatile sig_atomic_t main_pid;

static void forward(int sig) {
    int saved = errno;
    if (main_pid > 1) (void)kill((pid_t)main_pid,sig);
    errno=saved;
}

void close_from(int low) {
#ifdef __NR_close_range
    if (syscall(__NR_close_range,(unsigned)low,~0U,0)==0) return;
#endif
    struct rlimit lim;
    if (getrlimit(RLIMIT_NOFILE,&lim)<0 || lim.rlim_max>1048576) _exit(126);
    for (int fd=low; fd<(int)lim.rlim_max; fd++) close(fd);
}

// 已切根、降权和关闭外部目录描述符之后才解析参数。客体命令不进入 su 的参数或环境。
static void run_target(const struct request *req, int fds[FD_COUNT]) {
    if (getuid()==0 || geteuid()==0 || prctl(PR_SET_PDEATHSIG,SIGKILL,0,0,0)<0) _exit(126);
    for (int i=0;i<FD_COUNT;i++) {
        if (fds[i]<3) _exit(126);
        int copy = fcntl(fds[i],F_DUPFD_CLOEXEC,8);
        if (copy<0) _exit(126);
        fds[i]=copy;
    }
    for (int i=0;i<FD_COUNT;i++) if (dup2(fds[i],i)<0) _exit(126);
    close_from(FD_COUNT);
    char *payload = malloc((size_t)req->length+1);
    if (!payload) _exit(126);
    size_t at = 0;
    while (at<req->length) {
        ssize_t n=read(3,payload+at,req->length-at);
        if (n<0 && errno==EINTR) continue;
        if (n<=0) _exit(126);
        at+=(size_t)n;
    }
    close(3);
    char *argv[MAX_PARTS+1], *env[MAX_PARTS+1];
    at=0;
    for (unsigned i=0;i<req->nenv+req->argc;i++) {
        if (at>=req->length) _exit(126);
        char *s=payload+at;
        char *end=memchr(s,0,req->length-at);
        if (!end) _exit(126);
        if (i<req->nenv) {
            if (s[0]=='=' || !strchr(s,'=')) _exit(126);
            env[i]=s;
        } else argv[i-req->nenv]=s;
        at=(size_t)(end-payload)+1;
    }
    if (at!=req->length || argv[0][0]!='/') _exit(126);
    env[req->nenv]=NULL;
    argv[req->argc]=NULL;
    if (chdir("/workspaces")<0) _exit(126);
    // 客体只继承三条标准管道。execve 失败时不打印参数、变量或项目名。
    execve(argv[0],argv,env);
    _exit(errno==ENOENT ? 127 : 126);
}

static void fail(int control,int stage) __attribute__((noreturn));
static void fail(int control,int stage) {
    send_event(control,FAILED,stage);
    _exit(125);
}

void guest_init(int control, struct paths *p, const struct request *req, int fds[FD_COUNT]) {
    bool container = req->mode==DROIDSPACES;
    if (prctl(PR_SET_PDEATHSIG,SIGKILL,0,0,0)<0) fail(control,20);
    // 监护者的视图留在原根，以便在异常退出后仅回收亲生和收养的子进程。
    if (unshare(CLONE_NEWNS)<0 || mount(NULL,"/",NULL,MS_REC|MS_PRIVATE,NULL)<0) fail(control,21);
    if (setsid()<0 || (container && getpid()!=1)) fail(control,22);
    umask(022);
    // unshare 后旧描述符的挂载仍属于原命名空间。重新打开并核对同一设备号和 inode。
    struct paths local={.base_fd=-1};
    struct stat before,after;
    if (resolve_base(&local,p->package,p->uid)<0 || fstat(p->base_fd,&before)<0 ||
        fstat(local.base_fd,&after)<0 || before.st_dev!=after.st_dev || before.st_ino!=after.st_ino)
        fail(control,23);
    close(p->base_fd);
    int stage=prepare_filesystem(&local,req);
    if (stage) fail(control,stage);
    if (guest_credentials(p->uid,container)<0) fail(control,64);
    if (prctl(PR_SET_PDEATHSIG,SIGKILL,0,0,0)<0 ||
        prctl(PR_SET_DUMPABLE,0,0,0,0)<0) fail(control,65);
    struct pollfd link={.fd=control,.events=POLLIN};
    if (poll(&link,1,0)!=0) _exit(125);
    sigset_t mask;
    sigemptyset(&mask);
    if (sigprocmask(SIG_SETMASK,&mask,NULL)<0) fail(control,66);
    struct sigaction action={.sa_handler=forward};
    sigemptyset(&action.sa_mask);
    if (sigaction(SIGTERM,&action,NULL)<0 || sigaction(SIGHUP,&action,NULL)<0 ||
        sigaction(SIGINT,&action,NULL)<0) fail(control,67);
    if (!send_event(control,STARTED,0)) _exit(125);
    pid_t child=fork();
    if (child<0) fail(control,68);
    if (child==0) {
        signal(SIGTERM,SIG_DFL);
        signal(SIGHUP,SIG_DFL);
        signal(SIGINT,SIG_DFL);
        signal(SIGPIPE,SIG_DFL);
        run_target(req,fds);
        _exit(126);
    }
    main_pid=child;
    close_from(3);
    for (;;) {
        int status;
        pid_t done=waitpid(-1,&status,0);
        if (done<0 && errno==EINTR) continue;
        if (done<0) _exit(125);
        if (done==child) {
            main_pid=0;
            _exit(exit_status(status));
        }
    }
}
