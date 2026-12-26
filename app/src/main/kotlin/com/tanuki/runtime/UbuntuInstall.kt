package com.tanuki.runtime

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

private fun readUbuntuMarker(marker: File): String? {
    if (!Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() !in 1..256) return null
    return try { marker.readText() } catch (_: java.io.IOException) { null }
}

private fun ubuntuIdentity(marker: File) = RuntimeCatalog.ubuntuFromMarker(readUbuntuMarker(marker))

/** 客体目录和安装标记都必须在本次受管目录内。保留原始文本用于比对旧工具和准备回执。 */
internal fun installedUbuntuMarker(root: File): String? {
    if (!Files.isDirectory(root.parentFile.toPath(), NOFOLLOW_LINKS) ||
        !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return null
    return readUbuntuMarker(File(root, ".base-verified"))?.takeIf { RuntimeCatalog.ubuntuFromMarker(it) != null }
}

internal fun pendingUbuntu(root: File) = ubuntuIdentity(File(root, ".base-uncommitted"))

/** 已完成整包校验、解压和启动探针的目录只需补完提交，不再预留第二套解压空间。 */
internal suspend fun resumeUbuntuBase(root: File, free: Long, finishLinks: suspend () -> Unit): Boolean {
    val verified = File(root, ".base-verified")
    check(Files.isDirectory(root.parentFile.toPath(), NOFOLLOW_LINKS) &&
        (Files.notExists(root.toPath(), NOFOLLOW_LINKS) || Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))) {
        "Ubuntu 环境目录无效，已保留原文件"
    }
    if (Files.exists(verified.toPath(), NOFOLLOW_LINKS)) {
        check(ubuntuIdentity(verified) != null) { "Ubuntu 镜像校验记录未知，已保留环境；请使用组件重新安装入口" }
        requireUbuntuSpace(free, verified = true)
        return true
    }
    if (Files.notExists(root.toPath().resolve(".base-uncommitted"), NOFOLLOW_LINKS)) {
        requireUbuntuSpace(free, verified = false)
        return false
    }
    requireUbuntuSpace(free, verified = true)
    commitPendingUbuntu(root, finishLinks)
    return true
}

/** 仅发布 Ubuntu 组件身份。Node、工具和完整准备回执仍由后续独立检查决定。 */
internal suspend fun commitPendingUbuntu(root: File, finishLinks: suspend () -> Unit) {
    currentCoroutineContext().ensureActive()
    val pending = File(root, ".base-uncommitted")
    val verified = root.toPath().resolve(".base-verified")
    val artifact = checkNotNull(ubuntuIdentity(pending)) { "Ubuntu 暂存镜像身份不匹配，已保留文件" }
    finishLinks()
    currentCoroutineContext().ensureActive()
    check(ubuntuIdentity(pending) == artifact && Files.notExists(verified, NOFOLLOW_LINKS)) {
        "Ubuntu 暂存镜像记录已变化，已保留原文件"
    }
    // 同目录原子改名，中断后只能看到待处理或已提交的完整记录。
    Files.move(pending.toPath(), verified, ATOMIC_MOVE)
}
