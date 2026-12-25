/*
 * Droidspaces v6 - High-performance Container Runtime
 * Copyright (C) 2026 ravindu644 （完整署名见 THIRD_PARTY_NOTICES）
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * 2026-12-25 豆芽维护者修改。基于 KDJCPM/Droidspaces-OSS 2ac9f5a。
 * 适配 src/boot.c 的自绑定、根迁移和 src/mount.c 的 devpts 配置。
 * 只绑定经描述符验证的应用子目录。所有临时目标均建在私有 tmpfs 中。
 */
#include "runtime_root.h"
#include <sys/vfs.h>
#include <linux/magic.h>

#define LOCKED (MS_NOSUID|MS_NODEV|MS_NOEXEC)
#define SAFE (MS_NOSUID|MS_NODEV)
#define STAGE "/mnt/douya"

static int bind_to(int src, const char *destination, unsigned long flags) {
    char source[64];
    snprintf(source,sizeof(source),"/proc/self/fd/%d",src);
    if (mount(source,destination,NULL,MS_BIND,NULL)<0) return -1;
    return mount(NULL,destination,NULL,MS_BIND|MS_REMOUNT|flags,NULL);
}

static int bind_app(struct paths *p, int root, const char *source, const char *dest, unsigned long flags) {
    int src=physical_directory(p->base_fd,source,p->uid);
    int dst=physical_directory(root,dest,p->uid);
    int mounted=-1,rc=-1;
    char from[64],target[64];
    struct stat expected,actual;
    if (src<0 || dst<0) goto done;
    snprintf(from,sizeof(from),"/proc/self/fd/%d",src);
    snprintf(target,sizeof(target),"/proc/self/fd/%d",dst);
    if (mount(from,target,NULL,MS_BIND,NULL)!=0) goto done;
    // 重新穿过挂载点，确认看到的就是上一步锁定的目录，再设置只读等挂载属性。
    mounted=physical_directory(root,dest,p->uid);
    if (mounted<0 || fstat(src,&expected)!=0 || fstat(mounted,&actual)!=0 ||
        expected.st_dev!=actual.st_dev || expected.st_ino!=actual.st_ino) goto done;
    snprintf(target,sizeof(target),"/proc/self/fd/%d",mounted);
    rc=mount(NULL,target,NULL,MS_BIND|MS_REMOUNT|SAFE|flags,NULL);
done:
    if (mounted>=0) close(mounted);
    if (src>=0) close(src);
    if (dst>=0) close(dst);
    return rc;
}

static int mount_private(int root, uid_t uid, const char *dir, const char *fs, const char *opts, unsigned flags) {
    char target[64];
    int fd = physical_directory(root,dir,uid);
    if (fd<0) return -1;
    snprintf(target,sizeof(target),"/proc/self/fd/%d",fd);
    int r = mount(fs,target,fs,flags,opts);
    close(fd);
    return r;
}

// 此处生成的目录只会存在于当前进程的私有内存文件系统。
static int mount_temp(int root, const struct paths *p, const char *dir, unsigned flags) {
    return mount_private(root,p->uid,dir,"tmpfs","mode=0755,size=2m,nr_inodes=1024",flags);
}

// 私有临时挂载点也要再次确认。后续的 mkdir 与 symlink 按已锁定的工作目录执行，
// 不会因其他进程同时重命名 Ubuntu 内的目录而写到宿主机。
static int enter_private(int root, const char *dir, long type) {
    int fd=openat(root,dir,O_PATH|O_NOFOLLOW|O_DIRECTORY|O_CLOEXEC);
    if (fd<0) return -1;
    struct stat st;
    struct statfs info;
    int rc=(fstat(fd,&st)==0 && st.st_uid==0 && fstatfs(fd,&info)==0 &&
            (long)info.f_type==type && fchdir(fd)==0) ? 0 : -1;
    close(fd);
    return rc;
}

static int attach_fixed_file(const char *src, const char *dst, bool device) {
    int host = open(src,O_PATH|O_NOFOLLOW|O_CLOEXEC);
    if (host<0) return -1;
    struct stat st;
    if (fstat(host,&st)<0 || (device ? !S_ISCHR(st.st_mode) : !S_ISREG(st.st_mode))) {
        close(host);
        return -1;
    }
    int fd = open(dst,O_CREAT|O_EXCL|O_CLOEXEC|O_NOFOLLOW|O_WRONLY,0600);
    if (fd<0) { close(host); return -1; }
    close(fd);
    int rc = bind_to(host,dst,device ? MS_NOSUID|MS_NOEXEC : LOCKED|MS_RDONLY);
    close(host);
    return rc;
}

static int devices(int root, const struct paths *p) {
    if (mount_temp(root,p,"dev",LOCKED)<0 || enter_private(root,"dev",TMPFS_MAGIC)<0) return -1;
    const char *nodes[]={"null","zero","random","urandom","tty",NULL};
    for (int i=0; nodes[i]; i++) {
        char src[48],dst[80];
        snprintf(src,sizeof(src),"/dev/%s",nodes[i]);
        snprintf(dst,sizeof(dst),"%s",nodes[i]);
        if (attach_fixed_file(src,dst,true)<0) return -1;
    }
    if (mkdir("pts",0755)<0 || mkdir("shm",0755)<0 ||
        mount("devpts","pts","devpts",MS_NOSUID|MS_NOEXEC,
              "newinstance,ptmxmode=0666,mode=0620,gid=5")<0 ||
        symlink("pts/ptmx","ptmx")<0 ||
        symlink("/proc/self/fd","fd")<0 ||
        symlink("/proc/self/fd/0","stdin")<0 ||
        symlink("/proc/self/fd/1","stdout")<0 ||
        symlink("/proc/self/fd/2","stderr")<0) return -1;
    int shm = physical_directory(p->base_fd,"shared-memory",p->uid);
    if (shm<0) return -1;
    int r = bind_to(shm,"shm",LOCKED);
    close(shm);
    return r;
}

// 只在私有 tmpfs 内生成客体账户，不访问 Android 或 Ubuntu 的密码与账号数据。
static int guest_account(int etc, const char *name, const char *contents) {
    char file[96],destination[64];
    snprintf(file,sizeof(file),"/mnt/douya-%s",name);
    int out=open(file,O_CREAT|O_WRONLY|O_EXCL|O_CLOEXEC|O_NOFOLLOW,*contents ? 0644 : 0000);
    if (out<0) return -1;
    size_t size=strlen(contents);
    ssize_t n=write(out,contents,size);
    close(out);
    if (n!=(ssize_t)size) return -1;
    int target=openat(etc,name,O_PATH|O_CLOEXEC|O_NOFOLLOW);
    if (target<0) return !*contents && errno==ENOENT ? 0 : -1;
    struct stat st;
    snprintf(destination,sizeof(destination),"/proc/self/fd/%d",target);
    int rc=fstat(target,&st)==0 && S_ISREG(st.st_mode) ?
        mount(file,destination,NULL,MS_BIND,NULL) : -1;
    close(target);
    return rc;
}

static int identity(int root, uid_t uid) {
    char passwd[324],group[216];
    snprintf(passwd,sizeof(passwd),"root:x:0:0:root:/root:/bin/false\n"
        "tanuki:x:%u:%u:Douya:/home/tanuki:/bin/bash\n"
        "nobody:x:65534:65534:nobody:/nonexistent:/bin/false\n",uid,uid);
    snprintf(group,sizeof(group),"root:x:0:\ninet:x:3003:tanuki\ntanuki:x:%u:\nnogroup:x:65534:\n",uid);
    int etc=physical_directory(root,"etc",uid);
    if (etc<0) return -1;
    int rc=guest_account(etc,"passwd",passwd)==0 && guest_account(etc,"group",group)==0 ? 0 : -1;
    // 解包后的发行版文件属于应用 UID。在每次挂载中屏蔽密码表及旧副本，不读取或改写底层文件。
    const char *masked[]={"shadow","shadow-","gshadow","gshadow-","passwd-","group-",NULL};
    for (int i=0; rc==0 && masked[i]; i++) rc=guest_account(etc,masked[i],"");
    close(etc);
    return rc;
}

static int proc_files(int root, const struct paths *p, bool own_pid) {
    if (own_pid) {
        // 只有新 PID 命名空间中的 PID 1 才能挂载 proc。不会沿用 Android 的进程列表。
        if (getpid()!=1 || mount_private(root,p->uid,"proc","proc","hidepid=2",LOCKED|MS_RDONLY)<0)
            return -1;
        if (enter_private(root,"proc",PROC_SUPER_MAGIC)<0) return -1;
        int empty=open("/mnt/masked",O_WRONLY|O_CLOEXEC|O_NOFOLLOW|O_EXCL|O_CREAT,0000);
        if (empty<0) return -1;
        close(empty);
        const char *mask[]={"sys","sysrq-trigger","irq","bus","fs","acpi","scsi","asound","kcore",
            "keys","key-users","kallsyms","modules","kmsg","timer_list","config.gz","bootconfig",
            "cmdline","iomem","ioports","interrupts","devices",NULL};
        for (int i=0; mask[i]; i++) {
            char path[144];
            snprintf(path,sizeof(path),"%s",mask[i]);
            struct stat st;
            if (lstat(path,&st)<0) {
                if (errno==ENOENT) continue;
                return -1;
            }
            if (S_ISDIR(st.st_mode)) {
                if (mount("tmpfs",path,"tmpfs",LOCKED|MS_RDONLY,"size=4k,mode=000")<0) return -1;
            } else if (S_ISREG(st.st_mode)) {
                int src = open("/mnt/masked",O_PATH|O_CLOEXEC|O_NOFOLLOW);
                if (src<0) return -1;
                int rc = bind_to(src,path,LOCKED|MS_RDONLY);
                close(src);
                if (rc<0) return -1;
            } else return -1;
        }
    } else {
        // 未通过独立 PID 和私有 proc 实测时，绝不把 /proc/*/root 或宿主套接字带进来。
        if (mount_temp(root,p,"proc",LOCKED)<0 || enter_private(root,"proc",TMPFS_MAGIC)<0) return -1;
        const char *facts[]={"cpuinfo","meminfo","stat","uptime","loadavg",NULL};
        for (int i=0; facts[i]; i++) {
            char src[48],dst[80];
            snprintf(src,sizeof(src),"/proc/%s",facts[i]);
            snprintf(dst,sizeof(dst),"%s",facts[i]);
            if (attach_fixed_file(src,dst,false)<0) return -1;
        }
    }
    return 0;
}

static int link_store(int root, struct paths *p) {
    if (mount_temp(root,p,"data",LOCKED)<0 || enter_private(root,"data",TMPFS_MAGIC)<0) return -1;
    char alias[320];
    int length = snprintf(alias,sizeof(alias),"%s/link-store",p->base+strlen("/data/"));
    if (length<0 || (size_t)length>=sizeof(alias)) return -1;
    for (char *s=alias; *s; s++) {
        if (*s=='/') {
            *s=0;
            if (mkdir(alias,0755)<0) return -1;
            *s='/';
        }
    }
    if (mkdir(alias,0755)<0) return -1;
    int src = physical_directory(p->base_fd,"link-store",p->uid);
    if (src<0) return -1;
    int rc = bind_to(src,alias,SAFE|MS_RDONLY);
    close(src);
    return rc;
}

int prepare_filesystem(struct paths *p, const struct request *req) {
    bool container = req->mode == DROIDSPACES;
    // /mnt 是宿主提供的固定系统目录，先由未共享的临时挂载覆盖，再创建目标。
    if (mount("tmpfs","/mnt","tmpfs",LOCKED,"mode=0700,size=128k")<0 || mkdir(STAGE,0700)<0) return 31;
    int source = physical_directory(p->base_fd,"runtime/ubuntu",p->uid);
    if (source<0 || bind_to(source,STAGE,SAFE|MS_RDONLY)<0) return 32;
    close(source);
    int root = open(STAGE,O_PATH|O_NOFOLLOW|O_DIRECTORY|O_CLOEXEC);
    if (root<0) return 33;
    struct mapping { const char *src,*dst; unsigned flags; uint32_t needs; };
    const struct mapping list[] = {
        {"userdata/home","home/tanuki",0,0},
        {req->flags & DSH ? "userdata/dsh" : "runtime/cli-data","dsh-data",0,0},
        {"workspaces","workspaces",0,0}, {"guest-tmp","tmp",0,0},
        {"engines","opt/engines",MS_RDONLY,0}, {"runtime/node","opt/node",MS_RDONLY,0},
        {"runtime/pnpm","opt/pnpm",MS_RDONLY,0}, {"runtime/node-cache","opt/node-cache",0,0},
        {"downloads/npm","opt/download-cache",MS_RDONLY,0},
        {"browser-tools","opt/tanuki",MS_RDONLY,BROWSER}, {"phone-tools","opt/tanuki-phone",MS_RDONLY,PHONE},
        {"dsh-startup-tools","opt/tanuki-startup",MS_RDONLY,STARTUP}
    };
    for (size_t n=0; n<sizeof(list)/sizeof(list[0]); n++) {
        if (list[n].needs && !(req->flags & list[n].needs)) continue;
        if (bind_app(p,root,list[n].src,list[n].dst,list[n].flags)<0) return 40+(int)n;
    }
    if (req->project[0]) {
        char project[NAME_MAX+16];
        snprintf(project,sizeof(project),"workspaces/%s",req->project);
        if (bind_app(p,root,project,"mnt/project",0)<0) return 55;
    }
    if (identity(root,p->uid)<0) return 54;
    if (devices(root,p)<0) return 56;
    if (link_store(root,p)<0) return 57;
    if (mount_temp(root,p,"sys",LOCKED|MS_RDONLY)<0 || mount_temp(root,p,"run",LOCKED)<0) return 58;
    if (proc_files(root,p,private_pid(req))<0) return 59;
    if (fchdir(root)<0) return 60;
    close(root);
    close(p->base_fd);
    p->base_fd=-1;
    if (container) {
        // pivot_root(".", ".") 后旧根只在当前目录上层，立刻分离，无需写入 Ubuntu。
        if (syscall(__NR_pivot_root,".",".")<0) return 6100+errno;
        if (umount2(".",MNT_DETACH)<0) return 6200+errno;
    } else if (chroot(".")<0) return 62;
    if (chdir("/")<0) return 63;
    return 0;
}
