package com.tanuki.runtime

import java.io.Closeable
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** 耗时为相同探测命令的实际结果。基础环境未就绪时只展示初步兼容性。 */
internal data class BackendProbe(
    val id: String,
    val available: Boolean,
    val elapsedMillis: Long?,
    val reason: String = "",
    val privileged: Boolean
)

internal fun medianProbe(samples: List<BackendProbe>): BackendProbe {
    val sample = samples.first()
    require(samples.all { it.id == sample.id && it.privileged == sample.privileged })
    samples.firstOrNull { !it.available }?.let { return it }
    val times = samples.mapNotNull { it.elapsedMillis }.sorted()
    return sample.copy(elapsedMillis = times.getOrNull(times.size / 2))
}

internal fun recommendBackend(results: List<BackendProbe>, rootAllowed: Boolean): String? {
    val available = results.filter { it.available && (rootAllowed || !it.privileged) }
    val verified = available.filter { it.elapsedMillis != null }
    val candidates = verified.ifEmpty { available }
    // 已获授权时优先有完整命名空间的容器，其次为兼容后端。免 Root 同级使用实测延迟。
    for (id in listOf(RootLaunch.CONTAINER, RootLaunch.COMPAT)) {
        if (candidates.any { it.id == id && it.privileged }) return id
    }
    candidates.firstOrNull { it.privileged }?.let { return it.id }
    val fastest = candidates.mapNotNull { it.elapsedMillis }.minOrNull() ?: return candidates.firstOrNull()?.id
    // 计时包含进程调度和管道读取。相差不超过一成时按注册顺序优先使用原生装载器。
    return candidates.firstOrNull { it.elapsedMillis != null && it.elapsedMillis <= fastest + fastest / 10 }?.id
}

/**
 * 从执行计划创建前占用到进程实际退出。Direct 内部的兼容进程仍归属同一运行方式。
 * 只允许同一实例共享根目录，停机、换后端及移除目录期间拒绝新的写入。
 */
internal class FilesystemLeases(
    private val lock: (String, String?) -> Closeable = { _, _ -> Closeable {} }
) {
    private class Holder(val owner: String, var count: Int, val guard: Closeable)
    private val live = mutableMapOf<String, Holder>()
    private val changing = mutableSetOf<String>()

    @Synchronized
    fun count(root: String): Int = live[root]?.count ?: 0

    /** 只有本次持有者可借原来的文件描述符记账。归还租约后不能改动后来者的文件。 */
    class Lease(private val guard: Closeable, private val release: () -> Unit) : Closeable {
        private var closed = false
        @Synchronized fun withGuard(action: (Closeable) -> Unit) {
            if (!closed) action(guard)
        }
        @Synchronized override fun close() {
            if (!closed) {
                closed = true
                release()
            }
        }
    }

    @Synchronized
    fun acquire(root: String, owner: String): Lease {
        check(root !in changing) { "正在切换运行方式，请稍后重试" }
        val slot = live.getOrPut(root) { Holder(owner, 0, lock(root, owner)) }
        check(slot.owner == owner) { "当前文件系统已有其他运行方式占用，请先停止" }
        slot.count++
        return Lease(slot.guard) {
            synchronized(this) {
                check(live[root] === slot && slot.count > 0)
                if (--slot.count == 0) {
                    live.remove(root)
                    slot.guard.close()
                }
            }
        }
    }

    fun <T> transition(root: String, change: () -> T): T =
        exclusive(root) { lock(root, null).use { change() } }

    /** 锁状态核对也使用同一份进程内登记，避免在已有活动描述符时重复打开锁文件。 */
    fun <T> exclusive(root: String, change: () -> T): T {
        synchronized(this) {
            check(root !in live && changing.add(root)) { "运行环境正在使用，请先关闭进程并等待文件操作结束" }
        }
        return try { change() } finally { synchronized(this) { changing.remove(root) } }
    }
}

/** 统计本目录下普通文件的逻辑大小。既不跟随符号链接，也不将链接目标算入。 */
internal fun diskUsage(directory: File, mountPlaceholder: File? = null): Long {
    if (!directory.exists()) return 0
    var bytes = 0L
    // PRoot 在客体根下为外置硬链接存储创建 000 目录。真实存储另外统计，不能重复或跟随挂载点。
    val skip = mountPlaceholder?.toPath()
    Files.walkFileTree(directory.toPath(), object : SimpleFileVisitor<java.nio.file.Path>() {
        override fun preVisitDirectory(dir: java.nio.file.Path, attrs: BasicFileAttributes) =
            if (dir == skip) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

        override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException): FileVisitResult {
            if (file == skip || exc is java.nio.file.NoSuchFileException) return FileVisitResult.CONTINUE
            throw exc
        }

        override fun visitFile(path: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
            if (attrs.isRegularFile) bytes += attrs.size()
            return FileVisitResult.CONTINUE
        }
    })
    return bytes
}
