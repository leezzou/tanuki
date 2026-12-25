// SPDX-License-Identifier: GPL-3.0-or-later
#include "runtime_root.h"

#include <stddef.h>
#include <sys/un.h>

int local_socket(char *tag, bool server) {
    struct sockaddr_un a={.sun_family=AF_UNIX};
    static const char alphabet[]="0123456789abcdef";
    if (server) {
        unsigned char nonce[TAG_BYTES];
        int random=open("/dev/urandom",O_RDONLY|O_CLOEXEC);
        if (random<0) return -1;
        ssize_t n=read(random,nonce,sizeof(nonce));
        close(random);
        if (n!=(ssize_t)sizeof(nonce)) return -1;
        for (size_t i=0;i<sizeof(nonce);i++) {
            tag[2*i]=alphabet[nonce[i]>>4];
            tag[2*i+1]=alphabet[nonce[i]&15];
        }
        tag[2*TAG_BYTES]=0;
    }
    if (strlen(tag)!=2*TAG_BYTES || strspn(tag,alphabet)!=2*TAG_BYTES) return -1;
    memcpy(a.sun_path+1,tag,2*TAG_BYTES);
    socklen_t size=(socklen_t)(offsetof(struct sockaddr_un,sun_path)+1+2*TAG_BYTES);
    int fd=socket(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0);
    if (fd<0) return -1;
    if (server ? (bind(fd,(struct sockaddr*)&a,size)<0 || listen(fd,1)<0) :
                 connect(fd,(struct sockaddr*)&a,size)<0) {
        close(fd); return -1;
    }
    return fd;
}

int peer_uid(int fd,uid_t *uid) {
    struct ucred cred;
    socklen_t n=sizeof(cred);
    if (getsockopt(fd,SOL_SOCKET,SO_PEERCRED,&cred,&n)<0 || n!=sizeof(cred) || cred.pid<=1) return -1;
    *uid=cred.uid;
    return 0;
}

int submit(int control, struct request *req, int input) {
    struct iovec iov={.iov_base=req,.iov_len=sizeof(*req)};
    struct msghdr msg={.msg_iov=&iov,.msg_iovlen=1};
    int fds[FD_COUNT]={0,1,2,input};
    union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(sizeof(fds))]; } data={0};
    if (req->mode!=PROBE) {
        msg.msg_control=data.bytes;
        msg.msg_controllen=sizeof(data.bytes);
        struct cmsghdr *h=CMSG_FIRSTHDR(&msg);
        if (!h) return -1;
        h->cmsg_level=SOL_SOCKET;
        h->cmsg_type=SCM_RIGHTS;
        h->cmsg_len=CMSG_LEN(sizeof(fds));
        memcpy(CMSG_DATA(h),fds,sizeof(fds));
    }
    return sendmsg(control,&msg,MSG_NOSIGNAL)==(ssize_t)sizeof(*req)?0:-1;
}

// 只收固定大小的配置和管道。描述符永远不会提供给提权命令解释器。
static int receive(int control,struct request *req,int fds[FD_COUNT]) {
    struct iovec iov={.iov_base=req,.iov_len=sizeof(*req)};
    union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(FD_COUNT*sizeof(int))]; } data={0};
    struct msghdr msg={.msg_iov=&iov,.msg_iovlen=1,.msg_control=data.bytes,.msg_controllen=sizeof(data.bytes)};
    struct pollfd watch={.fd=control,.events=POLLIN};
    if (poll(&watch,1,5000)!=1 || !(watch.revents&POLLIN)) return -1;
    ssize_t n=recvmsg(control,&msg,MSG_CMSG_CLOEXEC);
    if (n!=(ssize_t)sizeof(*req) || (msg.msg_flags&(MSG_TRUNC|MSG_CTRUNC)) || !valid_request(req))
        return -1;
    struct cmsghdr *h=CMSG_FIRSTHDR(&msg);
    if (req->mode==PROBE) return h?-1:0;
    if (!h || h->cmsg_type!=SCM_RIGHTS || h->cmsg_level!=SOL_SOCKET ||
        h->cmsg_len!=CMSG_LEN(FD_COUNT*sizeof(int)) || CMSG_NXTHDR(&msg,h)) return -1;
    memcpy(fds,CMSG_DATA(h),FD_COUNT*sizeof(int));
    for (int i=0;i<FD_COUNT;i++) {
        struct stat st;
        if (fds[i]<3 || fstat(fds[i],&st)!=0 || !S_ISFIFO(st.st_mode)) return -1;
    }
    return 0;
}

int root_host(const char *package,char *tag) {
    if (getuid()!=0 || geteuid()!=0) return 126;
    clearenv();
    if (chdir("/")<0 || prctl(PR_SET_NO_NEW_PRIVS,1,0,0,0)<0) return 126;
    close_from(3);
    int control=local_socket(tag,false);
    struct paths p={.base_fd=-1};
    struct request req;
    uid_t uid=0;
    int fds[FD_COUNT]={-1,-1,-1,-1};
    if (control<0 || peer_uid(control,&uid)<0 || resolve_base(&p,package,uid)<0 ||
        receive(control,&req,fds)!=0) {
        if (control>=0) send_event(control,REJECTED,1);
        return 126;
    }
    if (req.mode==PROBE) {
        int flags=probe_kernel(uid);
        send_event(control,CHECKED,flags);
        return flags?0:126;
    }
    int rc=supervise(control,&p,&req,fds);
    if (rc) send_event(control,FAILED,rc);
    close(control);
    return rc?125:0;
}
