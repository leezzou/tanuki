// 豆芽的工作区操作只使用当前应用身份，既不执行命令，也不接收来自模型的绝对路径。
#define _GNU_SOURCE 1
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#ifndef RENAME_NOREPLACE
#define RENAME_NOREPLACE 1u
#endif
#ifndef RENAME_EXCHANGE
#define RENAME_EXCHANGE 2u
#endif
#include <unistd.h>

#define JNI(ret, name) JNIEXPORT ret JNICALL Java_com_tanuki_agents_ProjectFiles_##name
#define IGNORE_SELF (void)self
enum { TEXT_LIMIT = 16384, SCRIPT_LIMIT = 65536, LIST_LIMIT = 128, SCAN_LIMIT = 256 };
static const int directory_flags = O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW;

// 通过字节数组传递标准 UTF-8，避免 JNI 修订版 UTF-8 对路径产生意外转换。
static bool path_bytes(JNIEnv *env, jbyteArray value, char *out, size_t capacity, bool base) {
    if (!value) return false;
    jsize n = (*env)->GetArrayLength(env, value);
    if (n <= 0 || (size_t)n >= capacity) return false;
    (*env)->GetByteArrayRegion(env, value, 0, n, (jbyte *)out);
    if ((*env)->ExceptionCheck(env) || memchr(out, 0, (size_t)n)) return false;
    out[n] = 0;
    if (base) return n > 1 && out[0] == '/';
    return out[0] != '.' && !strchr(out, '/') && !strchr(out, '\\');
}

static jbyteArray binary(JNIEnv *env, const char *data, jsize n) {
    jbyteArray result = (*env)->NewByteArray(env, n);
    if (result && n) (*env)->SetByteArrayRegion(env, result, 0, n, (const jbyte *)data);
    return result;
}

static bool owned(const struct stat *s) {
    return s->st_uid == getuid() && !(s->st_mode & (S_ISUID | S_ISGID));
}

static bool regular_with_limit(const struct stat *s, off_t limit) {
    return owned(s) && S_ISREG(s->st_mode) && s->st_nlink == 1 &&
           s->st_size >= 0 && s->st_size <= limit;
}

static bool ordinary(const struct stat *s) {
    return regular_with_limit(s, TEXT_LIMIT);
}

static bool same(const struct stat *a, const struct stat *b) {
    return a->st_dev == b->st_dev && a->st_ino == b->st_ino;
}

static bool dir_stat(int fd, struct stat *s) {
    return !fstat(fd, s) && owned(s) && S_ISDIR(s->st_mode);
}

JNI(jint, base)(JNIEnv *env, jobject self, jbyteArray absolute) {
    IGNORE_SELF;
    char path[PATH_MAX];
    if (!path_bytes(env, absolute, path, sizeof(path), true)) return -1;
    int fd = open(path, directory_flags);
    if (fd < 0) return -1;
    struct stat info;
    if (dir_stat(fd, &info)) return fd;
    close(fd);
    return -1;
}

JNI(jint, child)(JNIEnv *env, jobject self, jint parent, jbyteArray name, jboolean file) {
    IGNORE_SELF;
    char leaf[NAME_MAX + 1];
    struct stat root, s;
    if (!path_bytes(env, name, leaf, sizeof(leaf), false) || !dir_stat(parent, &root)) return -1;
    // 先用 O_PATH 确认条目类型。打不开的链接、FIFO、套接字和设备均不作为数据源。
    int fd = openat(parent, leaf, file ? (O_PATH | O_NOFOLLOW | O_CLOEXEC) : directory_flags);
    if (fd < 0) return -1;
    if (!fstat(fd, &s) && s.st_dev == root.st_dev &&
        (file ? ordinary(&s) : (owned(&s) && S_ISDIR(s.st_mode)))) return fd;
    close(fd);
    return -1;
}

JNI(jboolean, matches)(JNIEnv *env, jobject self, jint parent, jbyteArray name, jint fd) {
    IGNORE_SELF;
    char path[PATH_MAX];
    bool base = parent == -1;
    struct stat named, pinned;
    if (!path_bytes(env, name, path, base ? sizeof(path) : NAME_MAX + 1, base)) return false;
    return !fstatat(base ? AT_FDCWD : parent, path, &named, AT_SYMLINK_NOFOLLOW) &&
           !fstat(fd, &pinned) && same(&named, &pinned) &&
           (S_ISDIR(pinned.st_mode) ? owned(&pinned) : ordinary(&pinned));
}

JNI(jboolean, absent)(JNIEnv *env, jobject self, jint parent, jbyteArray name) {
    IGNORE_SELF;
    char leaf[NAME_MAX + 1];
    struct stat s;
    return path_bytes(env, name, leaf, sizeof(leaf), false) &&
           fstatat(parent, leaf, &s, AT_SYMLINK_NOFOLLOW) < 0 && errno == ENOENT;
}

JNI(jlongArray, identity)(JNIEnv *env, jobject self, jint fd) {
    IGNORE_SELF;
    struct stat s;
    if (fstat(fd, &s) || !(ordinary(&s) || (S_ISDIR(s.st_mode) && owned(&s)))) return NULL;
    jlong pair[] = { (jlong)s.st_dev, (jlong)s.st_ino };
    jlongArray result = (*env)->NewLongArray(env, 2);
    if (result) (*env)->SetLongArrayRegion(env, result, 0, 2, pair);
    return result;
}

JNI(jlongArray, stamp)(JNIEnv *env, jobject self, jint fd) {
    IGNORE_SELF;
    struct stat s;
    if (fstat(fd, &s) || !ordinary(&s)) return NULL;
    jlong stamp[] = {s.st_size, s.st_mtim.tv_sec, s.st_mtim.tv_nsec, s.st_ctim.tv_sec, s.st_ctim.tv_nsec};
    jlongArray result = (*env)->NewLongArray(env, 5);
    if (result) (*env)->SetLongArrayRegion(env, result, 0, 5, stamp);
    return result;
}

static bool proc_file(int fd, char *path, size_t size) {
    int n = snprintf(path, size, "/proc/self/fd/%d", fd);
    return n > 0 && (size_t)n < size;
}

JNI(jbyteArray, read)(JNIEnv *env, jobject self, jint pinned) {
    IGNORE_SELF;
    char path[48], data[TEXT_LIMIT];
    struct stat before, after;
    if (fstat(pinned, &before) || !ordinary(&before) || !proc_file(pinned, path, sizeof(path))) return NULL;
    // 只重开本进程已固定且确认类型的描述符，不再次按名称打开用户可写的目录项。
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK | O_NOCTTY);
    if (fd < 0) return NULL;
    jbyteArray result = NULL;
    if (fstat(fd, &after) || !same(&before, &after) || !ordinary(&after)) goto done;
    size_t n = 0;
    while (n < (size_t)before.st_size) {
        ssize_t count = read(fd, data + n, (size_t)before.st_size - n);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) goto done;
        n += (size_t)count;
    }
    if (!fstat(fd, &after) && ordinary(&after) && before.st_size == after.st_size)
        result = binary(env, data, (jsize)n);
done:
    close(fd);
    return result;
}

static jbyteArray list_entries(JNIEnv *env, jint parent, off_t limit) {
    struct stat root;
    if (!dir_stat(parent, &root)) return NULL;
    int fd = openat(parent, ".", directory_flags);
    if (fd < 0) return NULL;
    DIR *dir = fdopendir(fd);
    if (!dir) { close(fd); return NULL; }
    char data[1 + LIST_LIMIT * (NAME_MAX + 2)];
    data[0] = 0;
    int found = 0, scanned = 0;
    size_t length = 1;
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(dir);
        if (!entry) {
            if (errno) length = 0;
            break;
        }
        const char *name = entry->d_name;
        if (!strcmp(name, ".") || !strcmp(name, "..")) continue;
        if (++scanned > SCAN_LIMIT || found >= LIST_LIMIT) { data[0] = 1; break; }
        if (*name == '.') continue;
        size_t count = strnlen(name, NAME_MAX + 1);
        if (!count || count > NAME_MAX) continue;
        struct stat info;
        if (fstatat(parent, name, &info, AT_SYMLINK_NOFOLLOW) || info.st_dev != root.st_dev ||
            !owned(&info) || !(S_ISDIR(info.st_mode) || regular_with_limit(&info, limit))) continue;
        data[length++] = S_ISDIR(info.st_mode) ? 1 : 2;
        memcpy(data + length, name, count + 1);
        length += count + 1;
        ++found;
    }
    closedir(dir);
    return length ? binary(env, data, (jsize)length) : NULL;
}

JNI(jbyteArray, list)(JNIEnv *env, jobject self, jint parent) {
    IGNORE_SELF;
    return list_entries(env, parent, TEXT_LIMIT);
}

// 只供用户主动预览本机脚本。工具列表、文件读取和写入继续使用 TEXT_LIMIT。
JNI(jbyteArray, userScriptList)(JNIEnv *env, jobject self, jint parent) {
    IGNORE_SELF;
    return list_entries(env, parent, SCRIPT_LIMIT);
}

static bool script_unchanged(const struct stat *a, const struct stat *b) {
    return same(a, b) && regular_with_limit(b, SCRIPT_LIMIT) && a->st_size == b->st_size &&
           a->st_mtim.tv_sec == b->st_mtim.tv_sec && a->st_mtim.tv_nsec == b->st_mtim.tv_nsec &&
           a->st_ctim.tv_sec == b->st_ctim.tv_sec && a->st_ctim.tv_nsec == b->st_ctim.tv_nsec;
}

JNI(jbyteArray, userScriptRead)(JNIEnv *env, jobject self, jint parent, jbyteArray name) {
    IGNORE_SELF;
    struct stat root, before, after;
    char leaf[NAME_MAX + 1], path[48];
    if (!path_bytes(env, name, leaf, sizeof(leaf), false) || !dir_stat(parent, &root)) return NULL;
    int pin = openat(parent, leaf, O_PATH | O_NOFOLLOW | O_CLOEXEC);
    if (pin < 0) return NULL;
    int fd = -1;
    char *data = NULL;
    jbyteArray result = NULL;
    if (fstat(pin, &before) || !regular_with_limit(&before, SCRIPT_LIMIT) ||
        before.st_dev != root.st_dev || !before.st_size || !proc_file(pin, path, sizeof(path))) goto done;
    fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK | O_NOCTTY);
    if (fd < 0 || fstat(fd, &after) || !script_unchanged(&before, &after)) goto done;
    // 前 48 字节仅用于本机确认时比对，禁止把文件身份或路径传入 CLI。
    const uint64_t stamp[] = {before.st_dev, before.st_ino, before.st_mtim.tv_sec,
        before.st_mtim.tv_nsec, before.st_ctim.tv_sec, before.st_ctim.tv_nsec};
    size_t size = (size_t)before.st_size;
    data = malloc(sizeof(stamp) + size);
    if (!data) goto done;
    memcpy(data, stamp, sizeof(stamp));
    size_t n = 0;
    while (n < size) {
        ssize_t count = read(fd, data + sizeof(stamp) + n, size - n);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) goto done;
        n += (size_t)count;
    }
    if (!fstatat(parent, leaf, &after, AT_SYMLINK_NOFOLLOW) && script_unchanged(&before, &after))
        result = binary(env, data, (jsize)(sizeof(stamp) + size));
done:
    free(data);
    if (fd >= 0) close(fd);
    close(pin);
    return result;
}

// Android 会拒绝应用创建硬链接。临时文件只放在客体看不到的应用私有父目录，
// 以随机名称独占创建；再次核对目录身份和会话授权后，原子移入用户选中的项目。
static bool is_scratch(const char *name) {
    return !strncmp(name, ".douya-project-", 15) && strlen(name) == 47 &&
        strspn(name + 15, "0123456789abcdef") == 32;
}

static bool scratch_name(JNIEnv *env, jbyteArray name, char *out) {
    if (!path_bytes(env, name, out + 1, 64, false)) return false;
    out[0] = '.';
    return is_scratch(out);
}

static bool recovery_name(JNIEnv *env, jbyteArray name, char *out, bool receipt) {
    if (!scratch_name(env, name, out)) return false;
    if (receipt) memcpy(out, ".douya-receipt-", 15);
    return true;
}

static bool draft_matches(int base, const char *name, int fd) {
    struct stat parent, s, named;
    return dir_stat(base, &parent) && !fstat(fd, &s) && ordinary(&s) &&
        s.st_dev == parent.st_dev &&
        !fstatat(base, name, &named, AT_SYMLINK_NOFOLLOW) && same(&s, &named);
}

static int write_private(JNIEnv *env, jint base, jbyteArray scratch, jbyteArray content, bool receipt) {
    char data[TEXT_LIMIT], name[65];
    struct stat root;
    if (!content || !dir_stat(base, &root) || !recovery_name(env, scratch, name, receipt)) return -1;
    jsize size = (*env)->GetArrayLength(env, content);
    if (size < 0 || size > TEXT_LIMIT) return -1;
    (*env)->GetByteArrayRegion(env, content, 0, size, (jbyte *)data);
    if ((*env)->ExceptionCheck(env)) return -1;
    int fd = openat(base, name, O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC | O_WRONLY, 0600);
    if (fd < 0) return -1;
    size_t n = 0;
    while (n < (size_t)size) {
        ssize_t count = write(fd, data + n, (size_t)size - n);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) break;
        n += (size_t)count;
    }
    if (n == (size_t)size && !fsync(fd) && (!receipt || !fsync(base))) return fd;
    if (draft_matches(base, name, fd)) (void)unlinkat(base, name, 0);
    close(fd);
    return -1;
}

JNI(jint, stage)(JNIEnv *env, jobject self, jint base, jbyteArray scratch, jbyteArray content) {
    IGNORE_SELF;
    return write_private(env,base,scratch,content,false);
}

// 在交换前同步单独的加密归属记录。提交时若私有副本仍然存在，记录也必须保留。
JNI(jint, receipt)(JNIEnv *env, jobject self, jint base, jbyteArray scratch, jbyteArray encrypted) {
    IGNORE_SELF;
    return write_private(env,base,scratch,encrypted,true);
}

JNI(void, finishReceipt)(JNIEnv *env, jobject self, jint base, jbyteArray scratch, jint receipt) {
    IGNORE_SELF;
    char path[65], meta[65];
    struct stat stored;
    if (receipt < 0) return;
    if (scratch_name(env,scratch,path) && recovery_name(env,scratch,meta,true) &&
        fstatat(base,path,&stored,AT_SYMLINK_NOFOLLOW) < 0 && errno == ENOENT &&
        draft_matches(base,meta,receipt) && !unlinkat(base,meta,0)) (void)fsync(base);
    close(receipt);
}

// 列表只返回已知格式的随机后缀。普通用户文件、密钥、授权记录都不按任意路径打开。
JNI(jbyteArray, candidates)(JNIEnv *env, jobject self, jint base) {
    IGNORE_SELF;
    struct stat root;
    if (!dir_stat(base,&root)) return NULL;
    int fd = openat(base, ".", directory_flags);
    if (fd < 0) return NULL;
    DIR *dir = fdopendir(fd);
    if (!dir) { close(fd); return NULL; }
    enum { MAX_ITEMS = 64, MAX_ENTRIES = 4096 };
    char data[1 + MAX_ITEMS * 32] = {0};
    int count = 0, scanned = 0;
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(dir);
        if (!entry) {
            if (errno) count = -1;
            break;
        }
        if (++scanned > MAX_ENTRIES) { data[0] = 1; break; }
        const char *name = entry->d_name;
        if (!is_scratch(name)) continue;
        struct stat info;
        if (fstatat(base,name,&info,AT_SYMLINK_NOFOLLOW) || info.st_dev != root.st_dev ||
            !ordinary(&info)) continue;
        if (count == MAX_ITEMS) { data[0] = 1; break; }
        memcpy(data + 1 + count++ * 32,name + 15,32);
    }
    closedir(dir);
    return count < 0 ? NULL : binary(env,data,1 + count * 32);
}

// 仅限上述固定格式的私有残留及同名加密记录。不存在和被链接或特殊文件替换分开处理。
JNI(jint, residual)(JNIEnv *env, jobject self, jint base, jbyteArray scratch, jboolean receipt) {
    IGNORE_SELF;
    struct stat root;
    char name[65];
    if (!dir_stat(base,&root) || !recovery_name(env,scratch,name,receipt)) return -2;
    int fd = openat(base,name,O_PATH | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return errno == ENOENT ? -1 : -2;
    if (draft_matches(base,name,fd)) return fd;
    close(fd);
    return -2;
}

JNI(jboolean, residualMatches)(JNIEnv *env, jobject self, jint base, jbyteArray scratch,
                               jboolean receipt, jint fd) {
    IGNORE_SELF;
    char name[65];
    return recovery_name(env,scratch,name,receipt) && draft_matches(base,name,fd);
}

// 0 表示未发布，1 表示发布并同步完成，2 表示结果不确定。只尝试一次，不删除已移入项目的条目。
static int publish_noreplace(int base, const char *path, int parent, const char *leaf, int draft) {
    // 内核必须支持禁止覆盖的重命名，此处绝不降级到可能替换原文件的 rename。
    if (syscall(SYS_renameat2, base, path, parent, leaf, RENAME_NOREPLACE)) {
        if (errno == EIO || errno == EINTR || errno == ESTALE) return 2;
        return draft_matches(parent, leaf, draft) ? 2 : 0;
    }
    // 任一同步失败都不能宣称成功，但另一个目录仍要尝试同步。
    int target = fsync(parent);
    int source = fsync(base);
    if (target || source || !draft_matches(parent, leaf, draft)) return 2;
    return 1;
}

JNI(jint, publish)(JNIEnv *env, jobject self, jint base, jbyteArray scratch,
                  jint parent, jbyteArray name, jint draft) {
    IGNORE_SELF;
    struct stat root;
    char leaf[NAME_MAX + 1], path[65];
    if (!dir_stat(parent, &root) || !path_bytes(env, name, leaf, sizeof(leaf), false) ||
        !scratch_name(env, scratch, path) || !draft_matches(base, path, draft)) return 0;
    return publish_noreplace(base, path, parent, leaf, draft);
}

// 只读已经固定的文件；对照逐字节原件，不能用时间戳、大小或路径代替。
static bool equal_bytes(int pinned, const char *bytes, size_t size) {
    struct stat s, actual;
    char path[48], block[4096];
    if (fstat(pinned, &s) || !ordinary(&s) || (size_t)s.st_size != size ||
        !proc_file(pinned, path, sizeof(path))) return false;
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK | O_NOCTTY);
    if (fd < 0) return false;
    size_t n = 0;
    while (n < size) {
        size_t left = size - n;
        ssize_t count = read(fd, block, left < sizeof(block) ? left : sizeof(block));
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0 || memcmp(block, bytes + n, (size_t)count)) break;
        n += (size_t)count;
    }
    bool ok = n == size && !fstat(fd, &actual) && ordinary(&actual) && same(&s, &actual) &&
        s.st_size == actual.st_size;
    close(fd);
    return ok;
}

static bool original_matches(int parent, const char *name, int fd, const jlong *stamp, bool exchanged) {
    struct stat s;
    return draft_matches(parent, name, fd) && !fstat(fd, &s) && ordinary(&s) &&
        s.st_size == stamp[0] && s.st_mtim.tv_sec == stamp[1] && s.st_mtim.tv_nsec == stamp[2] &&
        (exchanged || (s.st_ctim.tv_sec == stamp[3] && s.st_ctim.tv_nsec == stamp[4]));
}

JNI(jboolean, prepareEdit)(JNIEnv *env, jobject self, jint base, jbyteArray scratch,
                           jint draft, jint original) {
    IGNORE_SELF;
    char path[65];
    struct stat src, dst;
    // 不借目录写权限绕过只读文件，不改变文件的执行位、所有者和所属组。
    return scratch_name(env, scratch, path) && !fstat(original, &src) && ordinary(&src) &&
        (src.st_mode & 0600) == 0600 && !(src.st_mode & S_ISVTX) &&
        draft_matches(base, path, draft) && !fstat(draft, &dst) && !same(&src, &dst) &&
        src.st_dev == dst.st_dev && src.st_gid == dst.st_gid &&
        !fchmod(draft, src.st_mode & 0777) && !fsync(draft) && !fsync(base);
}

// 仅用于宿主已取得工作区独占权的用户确认。交换本身不是条件更新，不能取代独占检查。
// 返回 0 表示能力不可用，1 表示提交完成，2 表示提交前原件改变，3 表示交换后状态需人工核查。
JNI(jint, exchange)(JNIEnv *env, jobject self, jint base, jbyteArray scratch,
                    jint parent, jbyteArray name, jint draft, jint original,
                    jlongArray version, jbyteArray before, jbyteArray after) {
    IGNORE_SELF;
    char leaf[NAME_MAX + 1], path[65], old_data[TEXT_LIMIT], new_data[TEXT_LIMIT];
    struct stat src, dst;
    jlong stamp[5];
    if (!version || !before || !after || (*env)->GetArrayLength(env, version) != 5 ||
        !path_bytes(env, name, leaf, sizeof(leaf), false) || !scratch_name(env, scratch, path)) return 0;
    jsize old_size = (*env)->GetArrayLength(env, before), new_size = (*env)->GetArrayLength(env, after);
    if (old_size < 0 || old_size > TEXT_LIMIT || new_size < 0 || new_size > TEXT_LIMIT) return 0;
    (*env)->GetLongArrayRegion(env, version, 0, 5, stamp);
    if ((*env)->ExceptionCheck(env)) return 0;
    (*env)->GetByteArrayRegion(env, before, 0, old_size, (jbyte *)old_data);
    if ((*env)->ExceptionCheck(env)) return 0;
    (*env)->GetByteArrayRegion(env, after, 0, new_size, (jbyte *)new_data);
    if ((*env)->ExceptionCheck(env)) return 0;
    if (!original_matches(parent, leaf, original, stamp, false) || fstat(original, &src)) return 2;
    if ((src.st_mode & 0600) != 0600 || (src.st_mode & S_ISVTX) ||
        !draft_matches(base, path, draft) || fstat(draft, &dst) || same(&src, &dst) ||
        src.st_dev != dst.st_dev || src.st_gid != dst.st_gid || src.st_mode != dst.st_mode ||
        !equal_bytes(draft, new_data, (size_t)new_size) || !draft_matches(base, path, draft)) return 0;
    if (!equal_bytes(original, old_data, (size_t)old_size) ||
        !original_matches(parent, leaf, original, stamp, false)) return 2;
    if (syscall(SYS_renameat2, base, path, parent, leaf, RENAME_EXCHANGE)) {
        // 返回错误不代表原子交换没有发生。保留原件、草稿和回执供用户核对。
        int code = errno;
        if (code == EIO || code == EINTR || code == ESTALE || draft_matches(parent, leaf, draft)) return 3;
        return code == ENOENT ? 2 : 0;
    }

    // 交换前后目标名始终存在。先刷两个目录、核查新旧身份和字节，再移除私有旧件。
    // 任何异常均不执行第二次交换，也不按未知文件名清理或自动重试。
    if (fsync(parent) || fsync(base) || !draft_matches(parent, leaf, draft) ||
        !equal_bytes(draft, new_data, (size_t)new_size) ||
        !equal_bytes(original, old_data, (size_t)old_size) ||
        !original_matches(base, path, original, stamp, true))
        return 3;
    return 1;
}

// Kotlin 已再次验证目录链和新文件后，才允许按被固定的原件身份及原字节移除私有旧件。
JNI(jboolean, retire)(JNIEnv *env, jobject self, jint base, jbyteArray scratch,
                      jint original, jbyteArray before) {
    IGNORE_SELF;
    char path[65], data[TEXT_LIMIT];
    if (!before || !scratch_name(env, scratch, path)) return false;
    jsize size = (*env)->GetArrayLength(env, before);
    if (size < 0 || size > TEXT_LIMIT) return false;
    (*env)->GetByteArrayRegion(env, before, 0, size, (jbyte *)data);
    if ((*env)->ExceptionCheck(env)) return false;
    return equal_bytes(original, data, (size_t)size) && draft_matches(base, path, original) &&
        !unlinkat(base, path, 0) && !fsync(base);
}

JNI(void, discard)(JNIEnv *env, jobject self, jint base, jbyteArray scratch, jint fd) {
    IGNORE_SELF;
    char name[65];
    if (scratch_name(env, scratch, name) && draft_matches(base, name, fd))
        (void)unlinkat(base, name, 0);
    if (fd >= 0) close(fd);
}

JNI(void, release)(JNIEnv *env, jobject self, jint fd) {
    (void)env;
    IGNORE_SELF;
    if (fd >= 0) close(fd);
}
