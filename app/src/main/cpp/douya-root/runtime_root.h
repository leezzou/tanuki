// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

// 每个受控进程一个短生命周期的监护者。没有提权命令解释器，也没有公开监听服务。
enum mode { PROBE=0, CHROOT=1, DROIDSPACES=2 };
enum feature {
    HOST_UID=1, MNT_NS=2, PID_NS=4, IPC_NS=8, UTS_NS=16, NET_NS=32, CGROUP_NS=64,
    PRIVATE_NS=128, FILTER=256, PIVOT=512, CHROOT_OK=1024, CG_V2=2048, CAP_DROP=4096,
    PRIVATE_PROC=8192
};
enum bind_flag { DSH=1, BROWSER=2, PHONE=4, STARTUP=8, OFFLINE=16, CHROOT_PID=32 };
enum reply_type { CHECKED=1, STARTED=2, FINISHED=3, REJECTED=4, FAILED=5 };
enum { MAX_COMMAND=1024*1024, MAX_PARTS=512, HELLO_MS=35000, FD_COUNT=4, TAG_BYTES=16 };
#define RUNTIME_TAG "DOUYA_ROOT_V1"
#define CHECKED_CHROOT (HOST_UID|MNT_NS|PRIVATE_NS|FILTER|CHROOT_OK|CAP_DROP)
#define CHECKED_DROIDSPACES (CHECKED_CHROOT|PID_NS|IPC_NS|UTS_NS|PIVOT|PRIVATE_PROC)
struct request {
    uint32_t mode, flags, length, nenv, argc;
    char project[NAME_MAX+1];
};
static inline bool private_pid(const struct request *req) {
    return req->mode == DROIDSPACES || (req->mode == CHROOT && (req->flags & CHROOT_PID));
}

struct packet { int32_t type, value; };
struct paths {
    uid_t uid;
    char base[192],package[80];
    int base_fd;
};

static inline int exit_status(int status) {
    return WIFEXITED(status) ? WEXITSTATUS(status) :
        (WIFSIGNALED(status) ? 128 + WTERMSIG(status) : 125);
}
static inline int wait_child(pid_t child) {
    int status;
    pid_t r;
    do r = waitpid(child, &status, 0); while (r < 0 && errno == EINTR);
    return (r == child) ? exit_status(status) : 125;
}
static inline bool send_event(int fd, int type, int value) {
    struct packet p = {.type=type, .value=value};
    return send(fd, &p, sizeof(p), MSG_NOSIGNAL) == (ssize_t)sizeof(p);
}

int probe_kernel(uid_t uid);
int isolate_namespaces(const struct request *req);
int prepare_filesystem(struct paths *p, const struct request *req);
int guest_credentials(uid_t uid, bool pid_namespace);
int secure_filter(bool pid_namespace);
bool permitted_package(const char *package);
int resolve_base(struct paths *p, const char *package, uid_t uid);
int physical_directory(int fd, const char *path, uid_t owner);
bool valid_request(const struct request *req);
void close_from(int minfd);
int supervise(int control, struct paths *p, struct request *req, int fds[FD_COUNT]);
void guest_init(int control, int lifetime, struct paths *p, const struct request *req, int fds[FD_COUNT]) __attribute__((noreturn));

int local_socket(char *tag, bool server);
int peer_uid(int fd, uid_t *uid);
int submit(int control, struct request *req, int input);
int root_host(const char *package, char *tag);
typedef pid_t (*authorize_fn)(const char *package, const char *tag);
int client_request(int argc, char **argv, authorize_fn authorize);
