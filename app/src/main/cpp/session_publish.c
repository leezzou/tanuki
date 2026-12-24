// 仅在 Ubuntu 的 Node 中加载。使用稳定的 Node-API 和宿主 glibc 已导出的符号，
// 不链接 Android libc，避免在同一个进程混用两种 libc 的文件描述符和错误状态。
#include <stddef.h>
#include <stdint.h>

typedef struct napi_env__ *napi_env;
typedef struct napi_value__ *napi_value;
typedef struct napi_callback_info__ *napi_callback_info;
typedef napi_value (*napi_callback)(napi_env, napi_callback_info);
extern int napi_get_cb_info(napi_env, napi_callback_info, size_t *, napi_value *, napi_value *, void **);
extern int napi_get_value_int32(napi_env, napi_value, int32_t *);
extern int napi_get_value_string_utf8(napi_env, napi_value, char *, size_t, size_t *);
extern int napi_create_int32(napi_env, int32_t, napi_value *);
extern int napi_create_function(napi_env, const char *, size_t, napi_callback, void *, napi_value *);
extern int napi_throw_type_error(napi_env, const char *, const char *);
extern int renameat2(int, const char *, int, const char *, unsigned int);
extern int *__errno_location(void);

#define RENAME_NOREPLACE 1u
#define LEAF_SIZE 128

// 只接受单个叶名。不允许截断、嵌入 NUL、斜线、点目录或父目录。
static int leaf(napi_env env, napi_value value, char *buffer) {
    size_t size;
    if (napi_get_value_string_utf8(env, value, NULL, 0, &size) ||
        size == 0 || size >= LEAF_SIZE) return 0;
    size_t got;
    if (napi_get_value_string_utf8(env, value, buffer, LEAF_SIZE, &got) ||
        got != size || buffer[0] == '.') return 0;
    for (size_t i = 0; i < size; ++i) {
        if (!buffer[i] || buffer[i] == '/') return 0;
    }
    return 1;
}

static napi_value publish(napi_env env, napi_callback_info info) {
    size_t argc = 3;
    napi_value args[3], result;
    char source[LEAF_SIZE], target[LEAF_SIZE];
    int32_t dir;
    if (napi_get_cb_info(env, info, &argc, args, NULL, NULL) || argc != 3 ||
        napi_get_value_int32(env, args[0], &dir) || dir < 0 ||
        !leaf(env, args[1], source) || !leaf(env, args[2], target)) {
        napi_throw_type_error(env, "EINVAL", "会话文件名或目录无效");
        return NULL;
    }
    // 两端共用已打开的同一目录，禁止隐式降级为会覆盖旧记录的 rename。
    int rc = renameat2(dir, source, dir, target, RENAME_NOREPLACE);
    int code = rc == 0 ? 0 : *__errno_location();
    if (napi_create_int32(env, code, &result)) return NULL;
    return result;
}

__attribute__((visibility("default")))
napi_value napi_register_module_v1(napi_env env, napi_value exports) {
    (void)exports;
    napi_value fn;
    if (napi_create_function(env, "publish", 7, publish, NULL, &fn)) return NULL;
    return fn;
}
