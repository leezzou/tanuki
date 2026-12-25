// Linux 非特权测试。子进程直接退出，父进程重新检查实际目录；不代表整机断电。
// cc -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" scripts/test-project-recovery.c -Wl,--wrap=fsync -o /tmp/test-project-recovery
#define _GNU_SOURCE 1
#include <unistd.h>
#include <sys/syscall.h>
#include <errno.h>
// 真实交换落盘后只变更返回值，验证助手不会把不确定的提交当作可重试的失败。
static int after_exchange;
static long rename_fixture(long number, int base, const char *src, int folder, const char *dest, unsigned flags) {
    long rc = syscall(number,base,src,folder,dest,flags);
    if (!rc && after_exchange) {
        errno = after_exchange;
        return -1;
    }
    return rc;
}
#define syscall rename_fixture
#include "../app/src/main/cpp/project_files.c"
#undef syscall
#include <assert.h>
#include <stdlib.h>
#include <sys/wait.h>

// 除合成 JNI 数组和定点同步失败外，均走生产文件描述符、交换、同步、识别与清理逻辑。
typedef struct { int size; const void *value; } block;
static jsize get_size(JNIEnv *env,jarray value) { (void)env; return ((block *)value)->size; }
static void get_bytes(JNIEnv *env,jbyteArray value,jsize at,jsize n,jbyte *out) {
    (void)env;
    const block *b = (block *)value;
    assert(at >= 0 && n >= 0 && at + n <= b->size);
    memcpy(out,(const char *)b->value + at,(size_t)n);
}
static void get_longs(JNIEnv *env,jlongArray value,jsize at,jsize n,jlong *out) {
    (void)env;
    const block *b = (block *)value;
    assert(at >= 0 && n >= 0 && at + n <= b->size);
    memcpy(out,(const jlong *)b->value + at,(size_t)n * sizeof(jlong));
}
static jboolean no_error(JNIEnv *env) { (void)env; return false; }
static const struct JNINativeInterface_ fns = {
    .GetArrayLength=get_size,.GetByteArrayRegion=get_bytes,
    .GetLongArrayRegion=get_longs,.ExceptionCheck=no_error,
};
#define CALL(name,...) Java_com_tanuki_agents_ProjectFiles_##name(&env,NULL,__VA_ARGS__)
#define VALUE(x) ((jbyteArray)&(block){sizeof(x)-1,x})
static const char source[] = "sum.js";
static const char scratch[] = "douya-project-00000000000000000000000000000000";
static const char path[] = ".douya-project-00000000000000000000000000000000";
static const char proof[] = ".douya-receipt-00000000000000000000000000000000";
static const char old[] = "original";
static const char next[] = "replacement";
static const char record[] = "synthetic-encrypted-envelope";
static const char foreign[] = "unrelated";
static int failure = -1;
int __real_fsync(int fd);
int __wrap_fsync(int fd) {
    if (fd == failure) { errno = EIO; return -1; }
    return __real_fsync(fd);
}

static void create_fixture(int parent, const char *leaf, const char *body) {
    int fd = openat(parent,leaf,O_CREAT|O_EXCL|O_WRONLY|O_NOFOLLOW,0600);
    assert(fd >= 0 && write(fd,body,strlen(body)) == (ssize_t)strlen(body));
    assert(!fsync(fd) && !close(fd) && !fsync(parent));
}

enum stage { PREPARED, EXCHANGED, COMMITTED_IO, COMMITTED_INTR, COMMITTED_STALE,
             COMMITTED_OTHER, POST_SYNC_FAILURE, PRE_SYNC_FAILURE,
             RECEIPT_COLLISION, DIFFERENT_RECEIPT, NORMAL };
static void child(enum stage step, int base, int folder) {
    JNIEnv env = &fns;
    jbyteArray item = VALUE(source), name = VALUE(scratch);
    jbyteArray before = VALUE(old), after = VALUE(next);
    int draft = CALL(stage,base,name,after);
    assert(draft >= 0);
    int original = openat(folder,source,O_PATH|O_NOFOLLOW|O_CLOEXEC);
    struct stat st;
    assert(original >= 0 && !fstat(original,&st));
    jlong stamp[] = {st.st_size,st.st_mtim.tv_sec,st.st_mtim.tv_nsec,st.st_ctim.tv_sec,st.st_ctim.tv_nsec};
    jlongArray version = (jlongArray)&(block){5,stamp};
    assert(CALL(prepareEdit,base,name,draft,original));
    if (step == PRE_SYNC_FAILURE) failure = base;
    int receipt = CALL(receipt,base,name,VALUE(record));
    if (step == PRE_SYNC_FAILURE || step == RECEIPT_COLLISION) {
        assert(receipt < 0);
        CALL(discard,base,name,draft);
        _exit(0);
    }
    assert(receipt >= 0);
    if (step == PREPARED) _exit(0);
    if (step == POST_SYNC_FAILURE) failure = folder;
    if (step == COMMITTED_IO) after_exchange = EIO;
    if (step == COMMITTED_INTR) after_exchange = EINTR;
    if (step == COMMITTED_STALE) after_exchange = ESTALE;
    if (step == COMMITTED_OTHER) after_exchange = ENOENT;
    int rc = CALL(exchange,base,name,folder,item,draft,original,version,before,after);
    assert(rc == (step == POST_SYNC_FAILURE || after_exchange ? 3 : 1));
    if (step == EXCHANGED) _exit(0);
    if (step == DIFFERENT_RECEIPT) {
        assert(!renameat(base,proof,base,"detached"));
        create_fixture(base,proof,foreign);
    }
    if (rc == 1) assert(CALL(retire,base,name,original,before));
    CALL(discard,base,name,draft);
    CALL(finishReceipt,base,name,receipt);
    _exit(0);
}

static void one(enum stage step) {
    char sandbox[] = "/tmp/synthetic-edit-XXXXXX";
    assert(mkdtemp(sandbox));
    int base = open(sandbox,directory_flags);
    assert(base >= 0 && !mkdirat(base,"project",0700));
    int folder = openat(base,"project",directory_flags);
    assert(folder >= 0);
    create_fixture(folder,source,old);
    if (step == RECEIPT_COLLISION) create_fixture(base,proof,foreign);
    pid_t p = fork();
    assert(p >= 0);
    if (!p) child(step,base,folder);
    int status;
    assert(waitpid(p,&status,0) == p && WIFEXITED(status) && !WEXITSTATUS(status));

    JNIEnv env = &fns;
    int target = openat(folder,source,O_PATH|O_NOFOLLOW);
    int orphan = CALL(residual,base,VALUE(scratch),false);
    int receipt = CALL(residual,base,VALUE(scratch),true);
    const char *wanted = step == PREPARED || step == PRE_SYNC_FAILURE || step == RECEIPT_COLLISION ? old : next;
    assert(target >= 0 && equal_bytes(target,wanted,strlen(wanted)));
    if (step <= POST_SYNC_FAILURE) {
        wanted = step == PREPARED ? next : old;
        assert(orphan >= 0 && equal_bytes(orphan,wanted,strlen(wanted)));
        assert(receipt >= 0 && equal_bytes(receipt,record,strlen(record)));
        assert(CALL(residualMatches,base,VALUE(scratch),false,orphan));
        assert(CALL(residualMatches,base,VALUE(scratch),true,receipt));
    } else {
        assert(orphan == -1);
        if (step == RECEIPT_COLLISION || step == DIFFERENT_RECEIPT)
            assert(receipt >= 0 && equal_bytes(receipt,foreign,strlen(foreign)));
        else assert(receipt == -1);
    }
    if (step == DIFFERENT_RECEIPT) {
        int detached = openat(base,"detached",O_PATH|O_NOFOLLOW);
        assert(detached >= 0 && equal_bytes(detached,record,strlen(record)));
        close(detached);
        assert(!unlinkat(base,"detached",0));
    }
    if (receipt >= 0) { close(receipt); assert(!unlinkat(base,proof,0)); }
    if (orphan >= 0) { close(orphan); assert(!unlinkat(base,path,0)); }
    assert(CALL(residual,base,VALUE("../sum.js"),false) == -2);
    assert(!linkat(folder,source,base,path,0));
    assert(CALL(residual,base,VALUE(scratch),false) == -2);
    assert(!unlinkat(base,path,0));
    assert(!symlinkat("project/sum.js",base,path));
    assert(CALL(residual,base,VALUE(scratch),false) == -2);
    assert(!unlinkat(base,path,0));
    assert(!mkfifoat(base,path,0600));
    assert(CALL(residual,base,VALUE(scratch),false) == -2);
    assert(!unlinkat(base,path,0));
    close(target);
    assert(!unlinkat(folder,source,0));
    close(folder);
    assert(!unlinkat(base,"project",AT_REMOVEDIR));
    close(base);
    assert(!rmdir(sandbox));
}

int main(void) {
    for (int i = PREPARED; i <= NORMAL; ++i) one((enum stage)i);
    puts("11/11");
    return 0;
}
