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
    private const val SLOTS = 2147483648L
    fun path(root: String) = File(requireNotNull(File(root).parentFile?.parentFile), ".runtime.lock")

    /** 仅在已持有独占锁时调用。不能另开同一个文件后关闭，否则会释放本进程的 POSIX 锁。 */
    fun requireTracked(root: String) {
        val attr = try {
            Files.readAttributes(path(root).toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: Exception) { throw UntrackedRuntimeChildren() }
        if (!attr.isRegularFile || attr.size() != 0L) throw UntrackedRuntimeChildren()
    }

    // 与两种原生监护者共用。第一段表示内核拒绝收养，第二段表示仍可能有写入，
    // 第三段只用于确认剩下的是共享 IPC。旧版首段无法区分二者，按未知后代处理。
    private const val STAMP = 8
    private enum class Residue { EMPTY, UNSUPPORTED, WRITERS, IPC }
    private data class Mark(val state: Residue, val boot: Int? = null)

    private fun readMark(file: FileChannel): Mark {
        val size = file.size()
        if (size == 0L) return Mark(Residue.EMPTY)
        if (size == 1L) return Mark(Residue.UNSUPPORTED)
        if (size !in 8L..24L || size % STAMP != 0L) return Mark(Residue.WRITERS)
        val bytes = java.nio.ByteBuffer.allocate(size.toInt())
        if (file.read(bytes,0) != bytes.capacity() || file.size() != size) return Mark(Residue.WRITERS)
        val states = arrayOf(Residue.UNSUPPORTED, Residue.WRITERS, Residue.IPC)
        var state = Residue.EMPTY
        var latest = -1
        var unknown = false
        for (index in 0 until bytes.capacity()/STAMP) {
            val count = bytes.getInt(index * STAMP)
            val inverse = bytes.getInt(index * STAMP + 4)
            if (count == 0 && inverse == 0 && index + 1 < bytes.capacity()/STAMP) continue
            if (count.inv() != inverse) return Mark(Residue.WRITERS)
            if (count < 0) unknown = true
            latest = maxOf(latest, count)
            if (state == Residue.EMPTY || states[index] == Residue.WRITERS) state = states[index]
        }
        return Mark(state, latest.takeIf { !unknown && it >= 0 })
    }

    // 只有已知的共享 IPC 可以随普通停机保留。不可重新打开同一文件，关闭新描述符会丢掉已有的进程锁。
    fun stoppable(guard: Closeable): Boolean = try {
        when (readMark(guard as FileChannel).state) {
            Residue.EMPTY, Residue.IPC -> true
            else -> false
        }
    } catch (_: Exception) { false }

    private fun writeBoot(file: FileChannel, at: Long, boot: Int) {
        val bytes = java.nio.ByteBuffer.allocate(STAMP).putInt(boot).putInt(boot.inv())
        bytes.flip()
        check(file.write(bytes, at) == STAMP) { "无法记录未结束的后台任务" }
        file.force(true)
    }

    /** 必须用本次租约的描述符，不能另开再关闭同一路径。 */
    fun markUntracked(guard: Closeable, boot: Int) = writeBoot(guard as FileChannel, STAMP.toLong(), boot)

    /** 重开应用不能替代设备重启。只要有一条更新的记录就继续保留保护。 */
    fun reconcile(root: String, currentBoot: Int) {
        if (currentBoot < 0 || !Files.exists(path(root).toPath(), NOFOLLOW_LINKS)) return
        open(root, null, recovering = true).use { file ->
            val mark = readMark(file)
            if (mark.state == Residue.EMPTY) return
            if (mark.boot == null) {
                // 先写入有效保护再裁掉无效后缀。首次读到残缺记录不能解除保护。
                val end = when (mark.state) {
                    Residue.UNSUPPORTED -> 1
                    Residue.IPC -> 3
                    else -> 2
                }
                if (end == 2) writeBoot(file, 0L, currentBoot)
                writeBoot(file, (end - 1) * STAMP.toLong(), currentBoot)
                file.truncate(end * STAMP.toLong())
                file.force(true)
            } else if (currentBoot > mark.boot) {
                file.truncate(0)
                file.force(true)
            }
        }
    }

    fun acquire(root: String, owner: RuntimeWriter?): Closeable = open(root, owner, recovering = false)

    private fun open(root: String, owner: RuntimeWriter?, recovering: Boolean): FileChannel {
        val path = path(root).toPath()
        check(!Files.exists(path, NOFOLLOW_LINKS) || Files.isRegularFile(path, NOFOLLOW_LINKS)) { "环境锁路径异常" }
        val file = FileChannel.open(path, READ, WRITE, CREATE, NOFOLLOW_LINKS)
        val slot = owner?.supervisor?.slot?.toLong()
        try {
            if (slot == null) {
                checkNotNull(file.tryLock(0L, SLOTS, false)) { "请等待上个运行环境结束" }
            } else {
                val lock = checkNotNull(file.tryLock(slot, 1L, true)) { "正在切换运行方式" }
                check(lock.isShared) { "设备不支持共享文件锁" }
                fun checkRange(start: Long, length: Long) {
                    if (length > 0) checkNotNull(file.tryLock(start, length, false)) { "请等待其他运行环境结束" }.release()
                }
                checkRange(0, slot)
                checkRange(slot+1, SLOTS-slot-1)
            }
            if (!recovering) when (readMark(file).state) {
                Residue.WRITERS -> throw UntrackedRuntimeChildren(residual = true)
                // 不确定的后代可能仍在运行。允许同一类普通会话，禁止停止、切换、改写文件和特权挂载。
                Residue.UNSUPPORTED -> if (slot != 0L) throw UntrackedRuntimeChildren(residual = true)
                else -> Unit
            }
            return file
        } catch (e: Throwable) {
            file.close()
            throw e
        }
    }
}
