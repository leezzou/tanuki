/*
 * Droidspaces v6 - High-performance Container Runtime
 * Copyright (C) 2026 ravindu644 （完整署名见 THIRD_PARTY_NOTICES）
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * 2026-12-25 豆芽维护者修改。基于 KDJCPM/Droidspaces-OSS 2ac9f5a。
 * 适配 src/check.c 的 check_ns、check_pivot_root、src/monitor.c 的命名空间创建和
 * src/boot.c 的私有挂载。所有功能性探测都在一次性子进程执行，禁止改动宿主挂载传播。
 */
#include "runtime_root.h"

#ifndef CLONE_NEWCGROUP
#define CLONE_NEWCGROUP 0x02000000
#endif

static int check_ns(int flag, const char *name) {
    char path[PATH_MAX];
    snprintf(path, sizeof(path), "/proc/self/ns/%s", name);
    if (access(path, F_OK) != 0) return 0;
    pid_t p = fork();
    if (p < 0) return 0;
    if (p == 0) {
        if (unshare(flag) < 0) _exit(1);
        _exit(0);
    }
    return wait_child(p) == 0;
}

static int check_pivot_root(void) {
    // 只探测系统调用是否存在，实际可用性还要经过完整启动检查。
    long result=syscall(__NR_pivot_root,NULL,NULL);
    return result<0 && (errno==EFAULT || errno==EINVAL || errno==ENOENT);
}

static int private_mounts(void) {
    if (unshare(CLONE_NEWNS) < 0) return -1;
    if (mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) < 0) return -1;
    return 0;
}

int isolate_namespaces(const struct request *req) {
    if (req->mode != CHROOT && req->mode != DROIDSPACES) return -1;
    if (private_mounts() != 0) return -1;
    if (req->flags & OFFLINE) {
        if (unshare(CLONE_NEWNET) < 0) return -1;
    }
    if (req->mode == DROIDSPACES) {
        int ns_flags = CLONE_NEWUTS | CLONE_NEWIPC;
        if (unshare(ns_flags) < 0 || sethostname("douya", 5) < 0) return -1;
    }
    if (private_pid(req)) {
        // 由父进程为下一次 fork 建立独立 PID。即使不支持 IPC、UTS 或 pivot_root 也可单独使用。
        if (unshare(CLONE_NEWPID) != 0) return -1;
        (void)unshare(CLONE_NEWCGROUP);
    }
    return 0;
}

// 在一次性子进程的私有挂载树上实测。不能仅凭有 PID 命名空间推定 proc 可用，
// 也不能把 /proc/self/fd 绑定成管理进程的目录。
static bool check_private_proc(void) {
    pid_t probe = fork();
    if (probe<0) return false;
    if (!probe) {
        if (private_mounts()!=0 || unshare(CLONE_NEWPID)!=0) _exit(1);
        pid_t init = fork();
        if (init<0) _exit(1);
        if (init) _exit(wait_child(init)==0 ? 0 : 1);
        if (getpid()!=1 ||
            mount("proc","/mnt","proc",MS_NOSUID|MS_NODEV|MS_NOEXEC|MS_RDONLY,"hidepid=2")<0)
            _exit(1);
        char self[8],alias[64];
        int pipefd[2];
        struct stat original,seen;
        if (readlink("/mnt/self",self,sizeof(self))!=1 || self[0]!='1' ||
            pipe2(pipefd,O_CLOEXEC)<0) _exit(1);
        snprintf(alias,sizeof(alias),"/mnt/self/fd/%d",pipefd[0]);
        if (fstat(pipefd[0],&original)!=0 || stat(alias,&seen)!=0 ||
            original.st_dev!=seen.st_dev || original.st_ino!=seen.st_ino) _exit(1);
        _exit(0);
    }
    return wait_child(probe)==0;
}

static int smoke(unsigned item, uid_t uid) {
    pid_t p = fork();
    if (p < 0) return 0;
    if (p == 0) {
        int rc = -1;
        switch (item) {
        case PRIVATE_NS: rc = private_mounts(); break;
        case CHROOT_OK: rc = chroot("/"); break;
        case FILTER:
            if (prctl(PR_SET_NO_NEW_PRIVS,1,0,0,0) == 0) rc = secure_filter(false);
            break;
        case CAP_DROP: rc = guest_credentials(uid,false); break;
        }
        _exit(rc == 0 ? 0 : 1);
    }
    return wait_child(p) == 0 ? (int)item : 0;
}

int probe_kernel(uid_t uid) {
    if (getuid() != 0 || geteuid() != 0 || uid < 10000) return 0;
    int flags = HOST_UID;
    if (check_ns(CLONE_NEWNS, "mnt")) flags |= MNT_NS;
    if (check_ns(CLONE_NEWPID, "pid")) flags |= PID_NS;
    if (check_ns(CLONE_NEWIPC, "ipc")) flags |= IPC_NS;
    if (check_ns(CLONE_NEWUTS, "uts")) flags |= UTS_NS;
    if (check_ns(CLONE_NEWNET, "net")) flags |= NET_NS;
    if (check_ns(CLONE_NEWCGROUP, "cgroup")) flags |= CGROUP_NS;
    if (check_pivot_root()) flags |= PIVOT;
    if (access("/sys/fs/cgroup/cgroup.controllers", R_OK) == 0) flags |= CG_V2;
    flags |= smoke(PRIVATE_NS,uid) | smoke(CHROOT_OK,uid) | smoke(FILTER,uid) | smoke(CAP_DROP,uid);
    const int required = MNT_NS|PID_NS|PRIVATE_NS;
    if ((flags & required)==required && check_private_proc()) flags |= PRIVATE_PROC;
    return flags;
}
