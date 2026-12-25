// Linux 下独立执行。只创建临时测试目录，不要求 Android、Root 或真实项目。
// cc -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" scripts/test-custom-cli-files.c -o /tmp/douya-script-test
#include "../app/src/main/cpp/project_files.c"
#include <assert.h>
#include <stdlib.h>

// 仅模拟 JNI 二进制数组调用，路径检查、固定描述符、列表与读取均执行正式实现。
struct bytes { jsize length; char data[70000]; };
static struct bytes key, response;

static jsize length(JNIEnv *env, jarray value) {
    (void)env;
    assert((void *)value == &key);
    return key.length;
}
static void get(JNIEnv *env, jbyteArray value, jsize start, jsize n, jbyte *data) {
    (void)env;
    assert((void *)value == &key && start == 0 && n == key.length);
    memcpy(data, key.data, (size_t)n);
}
static void set(JNIEnv *env, jbyteArray value, jsize start, jsize n, const jbyte *data) {
    (void)env;
    assert((void *)value == &response && start == 0 && n == response.length);
    memcpy(response.data, data, (size_t)n);
}
static jbyteArray new_array(JNIEnv *env, jsize n) {
    (void)env;
    assert(n >= 0 && (size_t)n < sizeof(response.data));
    response.length = n;
    return (jbyteArray)&response;
}
static jboolean exception(JNIEnv *env) {
    (void)env;
    return false;
}
#ifdef __ANDROID__
static const struct JNINativeInterface calls = {
#else
static const struct JNINativeInterface_ calls = {
#endif
    .GetArrayLength = length, .GetByteArrayRegion = get, .SetByteArrayRegion = set,
    .NewByteArray = new_array, .ExceptionCheck = exception
};
static JNIEnv jni = &calls;

static jbyteArray leaf(const char *name) {
    key.length = (jsize)strlen(name);
    memcpy(key.data, name, (size_t)key.length);
    return (jbyteArray)&key;
}
static jbyteArray preview(int root, const char *name) {
    return Java_com_tanuki_agents_ProjectFiles_userScriptRead(&jni, NULL, root, leaf(name));
}
int main(void) {
    char dir[] = "./douya-preview-XXXXXX";
    assert(mkdtemp(dir));
    int root = open(dir, directory_flags);
    assert(root >= 0);
    int fd = openat(root, "app.py", O_RDWR | O_CREAT | O_EXCL, 0600);
    assert(fd >= 0 && !preview(root, "app.py"));
    char content[65537];
    memset(content, 'a', sizeof(content));
    assert(write(fd, content, 65536) == 65536);
    assert(preview(root, "app.py") && response.length == 48 + 65536);
    assert(!memcmp(response.data + 48, content, 65536));
    char stamp[48];
    memcpy(stamp, response.data, 48);
    assert(preview(root, "app.py") && !memcmp(response.data, stamp, 48));

    // 工具接口保持 16 KiB 上限，预览接口不授予任何写权限。
    assert(Java_com_tanuki_agents_ProjectFiles_child(&jni, NULL, root, leaf("app.py"), 1) == -1);
    assert(Java_com_tanuki_agents_ProjectFiles_list(&jni, NULL, root) && response.length == 1);
    assert(Java_com_tanuki_agents_ProjectFiles_userScriptList(&jni, NULL, root));
    assert(response.length == 9 && response.data[1] == 2 && !strcmp(response.data + 2, "app.py"));
    assert(write(fd, content, 1) == 1 && !preview(root, "app.py"));
    assert(!ftruncate(fd, 16384) && preview(root, "app.py"));
    int pin = Java_com_tanuki_agents_ProjectFiles_child(&jni, NULL, root, leaf("app.py"), 1);
    assert(pin >= 0 && Java_com_tanuki_agents_ProjectFiles_read(&jni, NULL, pin));
    assert(response.length == 16384 && !memcmp(response.data, content, 16384));
    close(pin);

    assert(!symlinkat("app.py", root, "sym.py") && !preview(root, "sym.py"));
    assert(!linkat(root, "app.py", root, "link.py", 0));
    assert(!preview(root, "link.py") && !preview(root, "app.py"));
    assert(!unlinkat(root, "link.py", 0) && preview(root, "app.py"));
    assert(!mkdirat(root, "folder", 0700) && !preview(root, "folder"));
    assert(!preview(root, "./app.py") && !preview(root, "../app.py") && !preview(root, ".hidden"));
    assert(!mkfifoat(root, "fifo.py", 0600) && !preview(root, "fifo.py"));

    assert(!unlinkat(root, "app.py", 0));
    int replacement = openat(root, "app.py", O_RDWR | O_CREAT | O_EXCL, 0600);
    assert(replacement >= 0 && write(replacement, content, 65536) == 65536);
    assert(preview(root, "app.py") && memcmp(response.data, stamp, 48));
    close(fd);
    close(replacement);
    assert(!unlinkat(root, "app.py", 0) && !unlinkat(root, "sym.py", 0));
    assert(!unlinkat(root, "fifo.py", 0) && !unlinkat(root, "folder", AT_REMOVEDIR));
    close(root);
    assert(!rmdir(dir));
    puts("OK: custom preview 64 KiB, tool 16 KiB, links, FIFO, bounds, replacement");
    return 0;
}
