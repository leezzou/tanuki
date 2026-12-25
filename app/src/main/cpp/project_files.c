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
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#ifndef RENAME_NOREPLACE
#define RENAME_NOREPLACE 1u
#endif
#include <unistd.h>

#define JNI(ret, name) JNIEXPORT ret JNICALL Java_com_tanuki_agents_ProjectFiles_##name
#define IGNORE_SELF (void)self
enum { TEXT_LIMIT = 16384, LIST_LIMIT = 128, SCAN_LIMIT = 256 };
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

static bool ordinary(const struct stat *s) {
    return owned(s) && S_ISREG(s->st_mode) && s->st_nlink == 1 &&
           s->st_size >= 0 && s->st_size <= TEXT_LIMIT;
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

JNI(jbyteArray, list)(JNIEnv *env, jobject self, jint parent) {
    IGNORE_SELF;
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
            !owned(&info) || !(S_ISDIR(info.st_mode) || ordinary(&info))) continue;
        data[length++] = S_ISDIR(info.st_mode) ? 1 : 2;
        memcpy(data + length, name, count + 1);
        length += count + 1;
        ++found;
    }
    closedir(dir);
    return length ? binary(env, data, (jsize)length) : NULL;
}

// Android 会拒绝应用创建硬链接。临时文件只放在客体看不到的应用私有父目录，
// 以随机名称独占创建；再次核对目录身份和会话授权后，原子移入用户选中的项目。
static bool scratch_name(JNIEnv *env, jbyteArray name, char *out) {
    if (!path_bytes(env, name, out + 1, 64, false)) return false;
    out[0] = '.';
    if (strncmp(out, ".douya-project-", 15) || strlen(out) != 47) return false;
    return strspn(out + 15, "0123456789abcdef") == 32;
}

static bool draft_matches(int base, const char *name, int fd) {
    struct stat parent, s, named;
    return dir_stat(base, &parent) && !fstat(fd, &s) && ordinary(&s) &&
        s.st_dev == parent.st_dev &&
        !fstatat(base, name, &named, AT_SYMLINK_NOFOLLOW) && same(&s, &named);
}

JNI(jint, stage)(JNIEnv *env, jobject self, jint base, jbyteArray scratch, jbyteArray content) {
    IGNORE_SELF;
    char data[TEXT_LIMIT], name[65];
    struct stat root;
    if (!content || !dir_stat(base, &root) || !scratch_name(env, scratch, name)) return -1;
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
    if (n == (size_t)size && !fsync(fd)) return fd;
    if (draft_matches(base, name, fd)) (void)unlinkat(base, name, 0);
    close(fd);
    return -1;
}

JNI(jboolean, publish)(JNIEnv *env, jobject self, jint base, jbyteArray scratch,
                       jint parent, jbyteArray name, jint draft) {
    IGNORE_SELF;
    struct stat root;
    char leaf[NAME_MAX + 1], path[65];
    if (!dir_stat(parent, &root) || !path_bytes(env, name, leaf, sizeof(leaf), false) ||
        !scratch_name(env, scratch, path) || !draft_matches(base, path, draft)) return false;
    // 内核必须支持禁止覆盖的重命名，此处绝不降级到可能替换原文件的 rename。
    if (syscall(SYS_renameat2, base, path, parent, leaf, RENAME_NOREPLACE)) return false;
    (void)fsync(parent);
    (void)fsync(base);
    return true;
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
