// SPDX-License-Identifier: GPL-3.0-or-later
#include "runtime_root.h"
#include <time.h>

static volatile sig_atomic_t cancelled;

static void stop(int sig) {
    (void)sig;
    cancelled=1;
}

static int64_t now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC,&ts)<0) _exit(125);
    return (int64_t)ts.tv_sec*1000+ts.tv_nsec/1000000;
}

static int await_connection(int listener,pid_t *su) {
    int64_t end=now_ms()+HELLO_MS;
    while (!cancelled && now_ms()<end) {
        struct pollfd watch={.fd=listener,.events=POLLIN};
        int ready=poll(&watch,1,120);
        if (ready<0 && errno==EINTR) continue;
        if (ready<0 || (ready>0 && !(watch.revents & POLLIN))) return -1;
        if (ready) {
            int fd=accept4(listener,NULL,NULL,SOCK_CLOEXEC);
            if (fd<0) return -1;
            uid_t uid;
            if (!peer_uid(fd,&uid) && uid==0) return fd;
            close(fd);
        }
        if (*su>0) {
            int status;
            pid_t done=waitpid(*su,&status,WNOHANG);
            if (done==*su) {
                *su=0;
                if (exit_status(status)!=0) return -1;
            }
        }
    }
    return -1;
}

static bool decimal(const char *s, uint32_t *out) {
    if (!s || !*s || strlen(s)>6 || strspn(s,"0123456789")!=strlen(s)) return false;
    *out=(uint32_t)strtoul(s,NULL,10);
    return true;
}

static int parse(struct request *req,int argc,char **argv) {
    if (argc==3 && !strcmp(argv[2],"probe")) return 0;
    if (argc<7 || !decimal(argv[2],&req->mode) || !req->mode ||
        !decimal(argv[3],&req->flags) || strlen(argv[4])>NAME_MAX ||
        !decimal(argv[5],&req->nenv) || req->nenv>MAX_PARTS ||
        argc<=6+(int)req->nenv) return -1;
    strcpy(req->project,argv[4]);
    req->argc=(uint32_t)(argc-6)-req->nenv;
    for (int i=6;i<argc;i++) {
        size_t n=strlen(argv[i])+1;
        if (n>MAX_COMMAND-req->length) return -1;
        req->length+=(uint32_t)n;
    }
    return valid_request(req) ? 0 : -1;
}

static int write_payload(int fd, int argc, char **argv) {
    for (int i=6;i<argc;i++) {
        const char *s=argv[i];
        size_t remaining=strlen(s)+1;
        while (remaining) {
            if (cancelled) return -1;
            ssize_t n=write(fd,s,remaining);
            if (n<0 && errno==EINTR) continue;
            if (n<=0) return -1;
            s+=n;
            remaining-=(size_t)n;
        }
    }
    return 0;
}

static int interact(int control,struct request *req,int argc,char **argv) {
    int pipes[2]={-1,-1};
    if (req->mode!=PROBE && pipe2(pipes,O_CLOEXEC)<0) return 125;
    int enable=1;
    if (setsockopt(control,SOL_SOCKET,SO_PASSCRED,&enable,sizeof(enable))<0 ||
        submit(control,req,pipes[0])<0) return 125;
    if (pipes[0]>=0) close(pipes[0]);
    bool stopping=false,started=false;
    for (;;) {
        if (cancelled && !stopping) {
            (void)shutdown(control,SHUT_WR);
            stopping=true;
        }
        struct packet event;
        // 内核在接收端翻译 PID 命名空间。只把这份身份交给资源统计，不据此向宿主进程发信号。
        struct iovec iov={.iov_base=&event,.iov_len=sizeof(event)};
        union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(sizeof(struct ucred))]; } data={0};
        struct msghdr msg={.msg_iov=&iov,.msg_iovlen=1,.msg_control=data.bytes,.msg_controllen=sizeof(data.bytes)};
        ssize_t n=recvmsg(control,&msg,MSG_CMSG_CLOEXEC);
        if (n<0 && errno==EINTR) continue;
        if (n!=(ssize_t)sizeof(event)) {
            if (!cancelled) fprintf(stderr,RUNTIME_TAG " disconnect\n");
            return 125;
        }
        struct cmsghdr *h=CMSG_FIRSTHDR(&msg);
        if (!h || (msg.msg_flags&(MSG_TRUNC|MSG_CTRUNC)) || h->cmsg_level!=SOL_SOCKET ||
            h->cmsg_type!=SCM_CREDENTIALS || h->cmsg_len!=CMSG_LEN(sizeof(struct ucred)) ||
            CMSG_NXTHDR(&msg,h)) return 125;
        struct ucred sender;
        memcpy(&sender,CMSG_DATA(h),sizeof(sender));
        if (sender.pid<=1 || (event.type==STARTED ? sender.uid!=getuid() :
            (sender.uid!=0 && !(event.type==FAILED && sender.uid==getuid())))) return 125;
        switch (event.type) {
        case CHECKED:
            if (req->mode!=PROBE) return 125;
            printf(RUNTIME_TAG " %d\n",event.value);
            return event.value?0:125;
        case STARTED:
            if (started || req->mode==PROBE) return 125;
            started=true;
            fprintf(stderr,RUNTIME_TAG " ready %d\n",sender.pid);
            if (write_payload(pipes[1],argc,argv)!=0) cancelled=1;
            close(pipes[1]);
            break;
        case FINISHED: return started && event.value>=0 && event.value<=255 ? event.value : 125;
        case FAILED:
            fprintf(stderr,RUNTIME_TAG " stage %d\n",event.value);
            break;
        default:
            fprintf(stderr,RUNTIME_TAG " denied\n");
            return 126;
        }
    }
}

int client_request(int argc,char **argv,authorize_fn authorize) {
    struct request req={0};
    if (getuid()==0 || getuid()!=geteuid() || argc<3 || !permitted_package(argv[1]) || parse(&req,argc,argv)<0)
        return 125;
    struct sigaction action={.sa_handler=stop};
    sigemptyset(&action.sa_mask);
    if (sigaction(SIGTERM,&action,NULL)<0 || sigaction(SIGINT,&action,NULL)<0 ||
        sigaction(SIGHUP,&action,NULL)<0) return 125;
    signal(SIGPIPE,SIG_IGN);
    char tag[2*TAG_BYTES+1];
    int listener=local_socket(tag,true);
    if (listener<0) return 125;
    pid_t su=authorize(argv[1],tag);
    int control=su>0 ? await_connection(listener,&su) : -1;
    close(listener);
    if (control<0) {
        if (!cancelled) fprintf(stderr,RUNTIME_TAG " denied\n");
        return 126;
    }
    int status=interact(control,&req,argc,argv);
    close(control);
    if (su>0) {
        // 只等待本次授权客户端，不向宿主进程、su 服务或其他任务广播信号。
        int64_t end=now_ms()+1000;
        while (waitpid(su,NULL,WNOHANG)==0 && now_ms()<end) (void)poll(NULL,0,10);
    }
    return status;
}
