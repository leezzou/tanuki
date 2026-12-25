/*
 * Droidspaces v6 - High-performance Container Runtime
 * Copyright (C) 2026 ravindu644 （完整署名见 THIRD_PARTY_NOTICES）
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * 2026-12-25 豆芽维护者修改。基于 KDJCPM/Droidspaces-OSS 2ac9f5a。
 * 适配 src/seccomp.c 的架构检查和内核模块过滤。固定 ARM64，无特权例外。
 */
#include "runtime_root.h"

#include <grp.h>
#include <linux/audit.h>
#include <linux/capability.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>

#define DENY_ERR(nr, code) \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (nr), 0, 1), \
    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (code))
#define DENY(nr) DENY_ERR(__NR_##nr,EPERM)
#define BPF_FIELD(field) BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data,field))
#define FORBID_FLAGS(mask) BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K,(mask),0,1), \
    BPF_STMT(BPF_RET | BPF_K,SECCOMP_RET_ERRNO | EPERM)

int secure_filter(bool pid_namespace) {
    (void)pid_namespace;
    // chroot 和完整容器都禁止重获宿主命名空间，过滤器由全部后代继承。
    struct sock_filter filter[] = {
        BPF_FIELD(arch),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_FIELD(nr),
        DENY(init_module), DENY(finit_module), DENY(delete_module), DENY(kexec_load),
#ifdef __NR_kexec_file_load
        DENY(kexec_file_load),
#endif
        DENY(reboot), DENY(swapon), DENY(swapoff), DENY(quotactl), DENY(acct),
        DENY(mount), DENY(umount2), DENY(chroot), DENY(pivot_root), DENY(mknodat),
        DENY(unshare), DENY(setns), DENY(open_by_handle_at), DENY(name_to_handle_at),
        DENY(bpf), DENY(userfaultfd), DENY(perf_event_open), DENY(fanotify_init),
        DENY(ptrace), DENY(process_vm_readv), DENY(process_vm_writev),
        DENY(keyctl), DENY(add_key), DENY(request_key), DENY(kcmp), DENY(syslog),
        DENY(sethostname), DENY(setdomainname), DENY(clock_settime), DENY(settimeofday),
#ifdef __NR_open_tree
        DENY(open_tree), DENY(move_mount), DENY(fsopen), DENY(fsmount), DENY(fsconfig), DENY(fspick),
#endif
#ifdef __NR_mount_setattr
        DENY(mount_setattr),
#endif
#ifdef __NR_pidfd_getfd
        DENY(pidfd_getfd),
#endif
#ifdef __NR_io_uring_setup
        DENY_ERR(__NR_io_uring_setup,ENOSYS),
#endif
#ifdef __NR_clone3
        // libc 在 ENOSYS 时改用可逐位检查的 clone。
        DENY_ERR(__NR_clone3,ENOSYS),
#endif
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone, 0, 4),
        BPF_FIELD(args[0]),
        FORBID_FLAGS(CLONE_NEWNS|CLONE_NEWUTS|CLONE_NEWIPC|CLONE_NEWUSER|CLONE_NEWPID|
            CLONE_NEWNET|CLONE_NEWCGROUP|CLONE_PARENT|CLONE_PTRACE|CLONE_UNTRACED),
        BPF_FIELD(nr),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_prctl, 0, 4),
        BPF_FIELD(args[0]),
        // 仅允许 Linux 常规 prctl 操作及设置匿名内存名称，屏蔽外部管理协议。
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0x53564d41U, 2, 0),
        BPF_JUMP(BPF_JMP | BPF_JGT | BPF_K, 255, 0, 1),
        BPF_STMT(BPF_RET | BPF_K,SECCOMP_RET_ERRNO | EPERM),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)
    };
    struct sock_fprog prog = {
        .len=(unsigned short)(sizeof(filter)/sizeof(filter[0])), .filter=filter
    };
    return prctl(PR_SET_SECCOMP,SECCOMP_MODE_FILTER,&prog,0,0);
}

// 监护进程建立挂载后，任何可由用户写入的文件都只由普通账户执行。
int guest_credentials(uid_t uid, bool pid_namespace) {
    if (uid % 100000U < 10000 || uid % 100000U >= 20000) { errno = EPERM; return -1; }
    if (prctl(PR_SET_NO_NEW_PRIVS,1,0,0,0) < 0 ||
        prctl(PR_SET_KEEPCAPS,0,0,0,0) < 0) return -1;
    if (prctl(PR_CAP_AMBIENT,PR_CAP_AMBIENT_CLEAR_ALL,0,0,0) < 0 && errno != EINVAL) return -1;
    for (int c = 0; c < 256; c++) {
        int enabled = prctl(PR_CAPBSET_READ,c,0,0,0);
        if (enabled < 0) {
            if (errno == EINVAL) break;
            return -1;
        }
        if (enabled && prctl(PR_CAPBSET_DROP,c,0,0,0) < 0) return -1;
    }
    // 只保留 Android 互联网权限，绝不继承 su、shell 或其他应用的组。
    gid_t inet_group = 3003;
    if (setgroups(1,&inet_group) != 0 || setresgid(uid,uid,uid) != 0 ||
        setresuid(uid,uid,uid) != 0) return -1;
    struct __user_cap_header_struct head = { .version=_LINUX_CAPABILITY_VERSION_3, .pid=0 };
    struct __user_cap_data_struct data[2] = {{0}};
    if (syscall(__NR_capset,&head,data) != 0 || syscall(__NR_capget,&head,data) != 0) return -1;
    for (int j=0; j<2; j++)
        if (data[j].effective || data[j].permitted || data[j].inheritable) return -1;
    if (getuid()!=uid || geteuid()!=uid || getgid()!=uid || getegid()!=uid ||
        prctl(PR_GET_NO_NEW_PRIVS,0,0,0,0) != 1) return -1;
    return secure_filter(pid_namespace);
}
