// 在 Linux 临时目录编译运行。测试只替换目录 fsync，正式发布函数、文件系统及原子重命名保持不变。
// cc -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" scripts/test-project-publish.c -Wl,--wrap=fsync -o /tmp/test-project-publish
#include "../app/src/main/cpp/project_files.c"
#include <assert.h>
#include <stdlib.h>

static int base, parent, failures, source_syncs, target_syncs;
int __real_fsync(int fd);
int __wrap_fsync(int fd) {
    if (fd == parent) ++target_syncs;
    if (fd == base) ++source_syncs;
    if ((fd == parent && (failures & 1)) || (fd == base && (failures & 2))) {
        errno = EIO;
        return -1;
    }
    return __real_fsync(fd);
}

static int create_file(int fd, const char *name, const char *text) {
    int file = openat(fd, name, O_CREAT | O_EXCL | O_CLOEXEC | O_WRONLY | O_NOFOLLOW, 0600);
    assert(file >= 0 && write(file,text,strlen(text)) == (ssize_t)strlen(text) && !fsync(file));
    return file;
}

int main(void) {
    char root[] = "/tmp/douya-publish-XXXXXX";
    assert(mkdtemp(root));
    base = open(root,directory_flags);
    assert(base >= 0 && !mkdirat(base,"fixture",0700));
    parent = openat(base,"fixture",directory_flags);
    assert(parent >= 0);
    const char *file = "sum.js", *tmp = ".draft";
    for (failures = 0; failures <= 3; ++failures) {
        source_syncs = target_syncs = 0;
        int draft = create_file(base,tmp,"complete");
        assert(publish_noreplace(base,tmp,parent,file,draft) == (failures ? 2 : 1));
        assert(source_syncs == 1 && target_syncs == 1);
        assert(draft_matches(parent,file,draft) && equal_bytes(draft,"complete",8));
        assert(faccessat(base,tmp,F_OK,0) != 0 && errno == ENOENT);

        // 即使上次报告不确定，也不允许后续请求覆盖已经存在的文件。
        int second = create_file(base,tmp,"different");
        assert(publish_noreplace(base,tmp,parent,file,second) == 0);
        assert(source_syncs == 1 && target_syncs == 1);
        assert(draft_matches(parent,file,draft) && equal_bytes(draft,"complete",8));
        assert(draft_matches(base,tmp,second) && equal_bytes(second,"different",9));
        close(draft);
        close(second);
        assert(!unlinkat(parent,file,0) && !unlinkat(base,tmp,0));
    }
    close(parent);
    assert(!unlinkat(base,"fixture",AT_REMOVEDIR));
    close(base);
    assert(!rmdir(root));
    puts("4/4");
    return 0;
}
