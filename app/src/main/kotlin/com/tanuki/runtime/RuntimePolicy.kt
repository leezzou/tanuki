package com.tanuki.runtime

import java.io.Closeable
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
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
    val privileged: Boolean,
    val priority: Int = 0
)

internal fun medianProbe(samples: List<BackendProbe>): BackendProbe {
    val sample = samples.first()
    require(samples.all {
        it.id == sample.id && it.privileged == sample.privileged && it.priority == sample.priority
    })
    samples.firstOrNull { !it.available }?.let { return it }
    val times = samples.mapNotNull { it.elapsedMillis }.sorted()
    return sample.copy(elapsedMillis = times.getOrNull(times.size / 2))
}

internal fun recommendBackend(results: List<BackendProbe>, rootAllowed: Boolean): String? {
    val available = results.filter { it.available && (rootAllowed || !it.privileged) }
    val verified = available.filter { it.elapsedMillis != null }
    val candidates = verified.ifEmpty { available }
    // 只比较已经授权的候选。不同能力层级按注册优先级，同级仍由实测延迟与注册顺序决定。
    val privileged = candidates.filter { it.privileged }
    val priority = privileged.maxOfOrNull { it.priority }
    val tier = if (priority == null) candidates else privileged.filter { it.priority == priority }
    val fastest = tier.mapNotNull { it.elapsedMillis }.minOrNull() ?: return tier.firstOrNull()?.id
    // 计时包含进程调度和管道读取。相差不超过一成时按注册顺序优先使用原生装载器。
    return tier.firstOrNull { it.elapsedMillis != null && it.elapsedMillis <= fastest + fastest / 10 }?.id
}

/** 维护请求需能区分租约冲突与安装或鉴权失败，不能按错误文字猜测。 */
internal class RuntimeWriterConflict(val active: RuntimeWriter, val requested: RuntimeWriter) :
    IllegalStateException("当前文件系统已有其他运行方式占用，请先停止") {
    // 只有同一逻辑后端明确借用普通装载器时，才能判定是安装、更新或登录与使用互斥。
    private fun RuntimeWriter.maintains(guest: RuntimeWriter) =
        id == guest.id && !supervisor.privileged && !compatibilityLoader.isNullOrBlank() &&
            compatibilityLoader != id && guest.supervisor.privileged && guest.compatibilityLoader == null

    val maintenanceBlockedByWork get() = requested.maintains(active)
    val launchBlockedByMaintenance get() = active.maintains(requested)
}

/**
 * 从执行计划创建前占用到进程实际退出。Direct 内部的兼容进程仍归属同一运行方式。
 * 只允许同一实例共享根目录，停机、换后端及移除目录期间拒绝新的写入。
 */
internal class FilesystemLeases(
    private val lock: (String, RuntimeWriter?) -> Closeable = { _, _ -> Closeable {} }
) {
    private class Holder(val owner: RuntimeWriter, var count: Int, val guard: Closeable, var work: Boolean = false)
    private val live = mutableMapOf<String, Holder>()
    private val changing = mutableSetOf<String>()

    @Synchronized
    fun count(root: String): Int = live[root]?.count ?: 0

    /** 会话、助手或终端开始后沿用同一批次，直至最后一份租约释放。探测本身不改变运行方式。 */
    @Synchronized fun activeWork(root: String): RuntimeWriter? = live[root]?.takeIf { it.work }?.owner

    /** 只读当前活跃租约；停机提交时仍重新申请独占租约。 */
    @Synchronized fun inspectLive(root: String, inspect: (Closeable) -> Boolean): Boolean =
        live[root]?.let { inspect(it.guard) } ?: false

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
    fun acquire(root: String, owner: RuntimeWriter, work: Boolean = false): Lease {
        check(root !in changing) { "正在切换运行方式，请稍后重试" }
        val slot = live.getOrPut(root) { Holder(owner, 0, lock(root, owner)) }
        if (slot.owner != owner) throw RuntimeWriterConflict(slot.owner, owner)
        if (work) slot.work = true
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
        reserveTransition(root).use { change() }

    /** 文件操作可能挂起，租约跟随本次写入，关闭描述符后才释放进程内登记。 */
    fun reserveTransition(root: String): Closeable = reserve(root) { lock(root, null) }

    /** 核对启动计数也与所有持有者互斥。此路径由核对逻辑打开文件，不能提前再开同一份锁。 */
    fun <T> exclusive(root: String, change: () -> T): T =
        reserve(root) { Closeable {} }.use { change() }

    private fun reserve(root: String, open: () -> Closeable): Closeable {
        synchronized(this) {
            check(root !in live && changing.add(root)) { "运行环境正在使用，请先关闭进程并等待文件操作结束" }
        }
        fun release() = synchronized(this) { changing.remove(root) }
        val guard = try { open() } catch (failure: Throwable) {
            release()
            throw failure
        }
        return Lease(guard) {
            try { guard.close() } finally { release() }
        }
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


/** 停机时只有当前基础安装事务本身能运行维护命令。不能把持久停机偏好充当临时权限。 */
internal class BaseInstallation {
    private val context = ThreadLocal<Mutex?>()

    // 仅允许初始化和两个明确的安装事务。卸载、助手安装或普通自检不能按操作前缀借权。
    fun ownerFor(label: String): BaseInstallation? = when (label) {
        "initialize", "component-ubuntu", "component-node" -> this
        else -> null
    }

    suspend fun <T> during(mutation: Mutex, block: suspend () -> T): T {
        check(mutation.holdsLock(this)) { "环境维护需要独占操作" }
        return withContext(context.asContextElement(mutation)) { block() }
    }

    fun permits(mutation: Mutex, kind: CommandKind): Boolean =
        kind == CommandKind.MAINTENANCE && context.get() === mutation && mutation.holdsLock(this)
}
