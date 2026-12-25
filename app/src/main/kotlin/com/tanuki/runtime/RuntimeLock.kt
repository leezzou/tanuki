package com.tanuki.runtime

import java.io.Closeable
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*

/**
 * 应用进程持有逻辑租约，特权监护者另持一份同位置的共享锁，直至其收养的进程完全退出。
 * 锁定文件在所有客体映射外。使用整段独占锁保护切换，用不同字节区分后端。
 */
internal object RuntimeLock {
    private const val SLOTS = 3L
    fun acquire(root: String, id: String?): Closeable {
        val base = requireNotNull(File(root).parentFile?.parentFile)
        val path = File(base, ".runtime.lock").toPath()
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
            return file
        } catch (e: Throwable) {
            file.close()
            throw e
        }
    }
}
