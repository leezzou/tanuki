// SPDX-License-Identifier: GPL-3.0-or-later
// 只链接进测试工具，绝不打入 APK。仅在已获授权的隔离夹具中由 UID 0 启动，模拟用户同意。
// 生产代码仍建立自己的随机地址、核验双方 UID、拒绝外部目录和不安全挂载。
#include "runtime_root.h"
#include <grp.h>

static int link_fd;
static const char package[]="com.tanuki.modern.rewrite.workspacecheck";

static pid_t fake_grant(const char *app,const char *tag) {
    if (strcmp(app,package) || send(link_fd,tag,2*TAG_BYTES,MSG_NOSIGNAL)!=(ssize_t)(2*TAG_BYTES)) return -1;
    return getppid();
}

int main(int argc,char **argv) {
    if (argc<3 || strcmp(argv[1],package) || getuid()!=0) return 99;
    struct stat st;
    if (lstat("/data/user/0/com.tanuki.modern.rewrite.workspacecheck/files",&st)<0 ||
        !S_ISDIR(st.st_mode) || st.st_uid<10000 || st.st_uid>=20000) return 98;
    int pair[2];
    if (socketpair(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0,pair)<0) return 97;
    pid_t child=fork();
    if (child<0) return 96;
    if (!child) {
        close(pair[0]);
        link_fd=pair[1];
        uid_t uid=st.st_uid;
        if (setgroups(0,NULL) || setgid(uid) || setuid(uid)) return 95;
        if (argc>=4 && !strcmp(argv[2],"prepare")) {
            // 只以应用身份创建挂载占位符。
            struct paths p={0};
            if (resolve_base(&p,package,uid)<0) return 94;
            int fd=physical_directory(p.base_fd,"runtime/ubuntu",uid);
            if (fd<0 || (mkdirat(fd,"data",0700)!=0 && errno!=EEXIST)) return 93;
            return 0;
        }
        if (strcmp(argv[2],"probe")) {
            int lock=open("/data/user/0/com.tanuki.modern.rewrite.workspacecheck/files/.runtime.lock",
                O_WRONLY|O_CLOEXEC|O_CREAT|O_NOFOLLOW|O_NONBLOCK,0600);
            if (lock<0) return 91;
            close(lock);
        }
        int result=client_request(argc,argv,fake_grant);
        fflush(NULL);
        _exit(result);
    }
    close(pair[1]);
    char tag[2*TAG_BYTES+1]={0};
    if (recv(pair[0],tag,2*TAG_BYTES,0)!=(ssize_t)(2*TAG_BYTES)) return wait_child(child);
    close(pair[0]);
    pid_t helper=fork();
    if (helper<0) return 92;
    if (!helper) {
        int rc=root_host(package,tag);
        _exit(rc);
    }
    int client=wait_child(child);
    int manager=wait_child(helper);
    return client ? client : manager;
}
