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
        // 与上游相同，在创建 PID 1 的父进程中准备 PID 和 cgroup 命名空间。
        if (unshare(CLONE_NEWPID) != 0) return -1;
        (void)unshare(CLONE_NEWCGROUP);
    }
    return 0;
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
    return flags | smoke(PRIVATE_NS,uid) | smoke(CHROOT_OK,uid) | smoke(FILTER,uid) | smoke(CAP_DROP,uid);
}
