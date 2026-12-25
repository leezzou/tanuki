// SPDX-License-Identifier: GPL-3.0-or-later
#include "runtime_root.h"

bool permitted_package(const char *package) {
    return !strcmp(package,"com.tanuki.modern") ||
           !strcmp(package,"com.tanuki.modern.workspacecheck") ||
           !strcmp(package,"com.tanuki.modern.rewrite.workspacecheck");
}

// 系统管理的用户目录以下逐级锁定 inode。调用方不能传入宿主路径。
int physical_directory(int fd, const char *path, uid_t owner) {
    char relative[PATH_MAX];
    if (!path || !path[0] || path[0] == '/' || strlen(path) >= sizeof(relative)) return -1;
    strcpy(relative,path);
    int at = fcntl(fd,F_DUPFD_CLOEXEC,3);
    if (at < 0) return -1;
    char *tail = relative;
    char *component;
    while ((component = strsep(&tail,"/")) != NULL) {
        if (!component[0] || !strcmp(component,".") || !strcmp(component,"..")) {
            close(at); errno=EINVAL; return -1;
        }
        int next = openat(at,component,O_PATH|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
        close(at);
        if (next < 0) return -1;
        struct stat st;
        if (fstat(next,&st)<0 || !S_ISDIR(st.st_mode) || st.st_uid != owner) {
            close(next); errno=EPERM; return -1;
        }
        at = next;
    }
    return at;
}

int resolve_base(struct paths *p, const char *package, uid_t uid) {
    if (!permitted_package(package) || (uid%100000U) < 10000 || (uid%100000U) >= 20000)
        return -1;
    char parent[80];
    snprintf(parent,sizeof(parent),"/data/user/%u",uid/100000U);
    snprintf(p->base,sizeof(p->base),"%s/%s/files",parent,package);
    int fd = open(parent,O_PATH|O_DIRECTORY|O_CLOEXEC);
    if (fd<0) return -1;
    struct stat anchor;
    if (fstat(fd,&anchor)<0 || (anchor.st_uid!=0 && anchor.st_uid!=1000)) {
        close(fd);
        return -1;
    }
    int pkg = physical_directory(fd,package,uid);
    close(fd);
    if (pkg<0) return -1;
    p->base_fd = physical_directory(pkg,"files",uid);
    close(pkg);
    if (p->base_fd < 0) return -1;
    snprintf(p->package,sizeof(p->package),"%s",package);
    p->uid = uid;
    return 0;
}

bool valid_request(const struct request *req) {
    if (req->mode == PROBE)
        return !req->flags && !req->length && !req->project[0] && !req->nenv && !req->argc;
    if (req->mode!=CHROOT && req->mode!=DROIDSPACES) return false;
    if (req->flags & ~(DSH|BROWSER|PHONE|STARTUP|OFFLINE|CHROOT_PID)) return false;
    if ((req->flags & CHROOT_PID) && req->mode != CHROOT) return false;
    if ((req->flags & (BROWSER|PHONE|STARTUP)) && !(req->flags & DSH)) return false;
    size_t n = strnlen(req->project,sizeof(req->project));
    if (n>150 || !strcmp(req->project,".") || !strcmp(req->project,"..")) return false;
    for (size_t i=0; i<n; ++i) {
        unsigned char c = (unsigned char)req->project[i];
        if (c<32 || c==127 || c=='/' || c=='\\' || c==':') return false;
    }
    return req->argc>0 && req->argc<=MAX_PARTS && req->nenv<=MAX_PARTS &&
        req->length>0 && req->length<=MAX_COMMAND;
}
