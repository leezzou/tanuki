package com.tanuki.update

import java.io.File
import java.nio.file.Files

/** 接受 Android 自身的缓存根别名，只拒绝应用更新子目录重定向。 */
object AppUpdateFiles {
    /** 覆盖更新后只回收与当前安装包逐字节相同的完整副本，断点和仍待安装的包不动。 */
    fun pruneInstalled(cache: File, installed: File): Boolean {
        val parent = directory(cache)
        val target = File(parent, "update.apk")
        if (!target.isFile || Files.isSymbolicLink(target.toPath()) || target.canonicalFile.parentFile != parent ||
            !installed.isFile || installed.length() <= 0 || installed.length() != target.length() ||
            Files.isSameFile(installed.toPath(),target.toPath())) return false
        val before = Files.readAttributes(target.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS)
        if (com.tanuki.download.Downloader.hash(installed) != com.tanuki.download.Downloader.hash(target)) return false
        val after = Files.readAttributes(target.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS)
        return after.isRegularFile && before.fileKey() == after.fileKey() && before.size() == after.size() &&
            before.lastModifiedTime() == after.lastModifiedTime() && directory(cache) == parent && target.delete()
    }

    fun directory(cache: File): File {
        val root = cache.canonicalFile
        val updates = File(root, "application-updates")
        require(!Files.isSymbolicLink(updates.toPath()) && updates.canonicalFile.parentFile == root) {
            "更新缓存目录不能是链接"
        }
        return updates
    }
}
