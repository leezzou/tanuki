package com.tanuki.runtime

import java.io.Closeable
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributes

internal class UntrackedRuntimeChildren(residual: Boolean = false) : IllegalStateException(
    if (residual) "仍有后台任务无法确认已退出，请重启手机后重试" else "设备无法确认后台子进程已结束"
)

/**
 * 应用进程持有逻辑租约，原生监护者另持一份同位置的共享锁，直至其收养的进程完全退出。
 * 锁定文件在所有客体映射外。使用整段独占锁保护切换，用不同字节区分后端。
 */
internal object RuntimeLock {
    private const val SLOTS = 3L
    fun path(root: String) = File(requireNotNull(File(root).parentFile?.parentFile), ".runtime.lock")

    /** 仅在已持有独占锁时调用。不能另开同一个文件后关闭，否则会释放本进程的 POSIX 锁。 */
    fun requireTracked(root: String) {
        val attr = try {
            Files.readAttributes(path(root).toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: Exception) { throw UntrackedRuntimeChildren() }
        if (!attr.isRegularFile || attr.size() != 0L) throw UntrackedRuntimeChildren()
    }

    // 与 supervisor.c 共用两段独立的启动计数和反码。写第一段永远不会覆盖第二段。
    private const val STAMP = 8L
    private fun hasWriters(size: Long) = size != 0L && size != STAMP && size != 1L
    private fun writeBoot(file: FileChannel, at: Long, boot: Int) {
        val bytes = java.nio.ByteBuffer.allocate(8).putInt(boot).putInt(boot.inv())
        bytes.flip()
        check(file.write(bytes, at) == 8) { "无法记录未结束的后台任务" }
        file.force(true)
    }

    /** 必须用本次租约的描述符，不能另开再关闭同一路径。 */
    fun markUntracked(guard: Closeable, boot: Int) = writeBoot(guard as FileChannel, STAMP, boot)

    /** 标记与系统启动计数一起持久化。重开应用、旧偏好或残缺的写入不能解除保护。 */
    fun reconcile(root: String, currentBoot: Int) {
        if (currentBoot < 0 || !Files.exists(path(root).toPath(), NOFOLLOW_LINKS)) return
        open(root, null, recovering = true).use { file ->
            val size = file.size()
            if (size == 0L) return
            val offset = if (hasWriters(size)) STAMP else 0L
            val bytes = java.nio.ByteBuffer.allocate(8)
            val valid = size == offset + STAMP && file.read(bytes,offset) == 8 &&
                bytes.getInt(0) >= 0 && bytes.getInt(0).inv() == bytes.getInt(4)
            if (!valid) {
                // 本次仅补全无法读取的标记。必须等到下一次可确认的设备重启。
                writeBoot(file,offset,currentBoot)
            } else if (currentBoot > bytes.getInt(0)) {
                file.truncate(0)
                file.force(true)
            }
        }
    }

    fun acquire(root: String, id: String?): Closeable = open(root, id, recovering = false)

    private fun open(root: String, id: String?, recovering: Boolean): FileChannel {
        val path = path(root).toPath()
        check(!Files.exists(path, NOFOLLOW_LINKS) || Files.isRegularFile(path, NOFOLLOW_LINKS)) { "环境锁路径异常" }
        val file = FileChannel.open(path, READ, WRITE, CREATE, NOFOLLOW_LINKS)
        val slot = when (id) {
            RootLaunch.COMPAT -> 1L
            RootLaunch.CONTAINER -> 2L
            null -> null
            else -> 0L
        }
        try {
            if (slot == null) {
                checkNotNull(file.tryLock(0L, SLOTS, false)) { "请等待上个运行环境结束" }
            } else {
                val lock = checkNotNull(file.tryLock(slot, 1L, true)) { "正在切换运行方式" }
                check(lock.isShared) { "设备不支持共享文件锁" }
                for (other in 0L until SLOTS) {
                    if (other != slot) checkNotNull(file.tryLock(other, 1L, false)) { "请等待其他运行环境结束" }.release()
                }
            }
            if (!recovering && hasWriters(file.size())) throw UntrackedRuntimeChildren(residual = true)
            return file
        } catch (e: Throwable) {
            file.close()
            throw e
        }
    }
}
