// SPDX-License-Identifier: GPL-3.0-or-later
#include "runtime_root.h"

// 可执行文件只能来自系统安装的只读 APK 库。命令文本仅含固定选项、已验证的包标识和随机十六进制地址。
// 用户命令、环境、项目名与授权数据一概不进入该字符串。
static pid_t start_su(const char *package,const char *tag) {
    const char *locations[]={"/system/bin/su","/system/xbin/su","/sbin/su","/su/bin/su","/debug_ramdisk/su",NULL};
    char path[PATH_MAX],command[PATH_MAX+172];
    ssize_t n=readlink("/proc/self/exe",path,sizeof(path)-1);
    if (n<=0 || (size_t)n>=sizeof(path)-1 || !permitted_package(package)) return -1;
    path[n]=0;
    if (strncmp(path,"/data/app/",10) || !strrchr(path,'/') ||
        strcmp(strrchr(path,'/'),"/libdouya-runtime.so") ||
        strspn(path,"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789/._+=~-")!=(size_t)n ||
        strlen(tag)!=TAG_BYTES*2 || strspn(tag,"0123456789abcdef")!=TAG_BYTES*2) return -1;
    struct stat st;
    if (lstat(path,&st)<0 || !S_ISREG(st.st_mode) || (st.st_uid!=0 && st.st_uid!=1000) ||
        (st.st_mode&0022) || access(path,W_OK)==0) return -1;
    int k=snprintf(command,sizeof(command),"exec '%s' --manage %s %s",path,package,tag);
    if (k<0 || (size_t)k>=sizeof(command)) return -1;
    const char *su=NULL;
    for (int i=0; locations[i];i++) if (access(locations[i],X_OK)==0) {
        su=locations[i];
        break;
    }
    if (!su) return -1;
    pid_t pid=fork();
    if (pid!=0) return pid;
    if (setsid()<0 || chdir("/")<0) _exit(125);
    int null=open("/dev/null",O_RDWR|O_NOFOLLOW);
    if (null<0) _exit(125);
    for (int i=0;i<3;i++) if (dup2(null,i)<0) _exit(125);
    close_from(3);
    char *const args[]={(char *)su,"-c",command,NULL};
    char *const env[]={"PATH=/system/bin:/system/xbin",NULL};
    execve(su,args,env);
    _exit(126);
}

int main(int argc,char **argv) {
    if (argc==4 && !strcmp(argv[1],"--manage")) return root_host(argv[2],argv[3]);
    return client_request(argc,argv,start_su);
}
