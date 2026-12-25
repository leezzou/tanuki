package com.tanuki.storage

import com.tanuki.runtime.Snapshot
import com.tanuki.runtime.operationActive
import java.io.Closeable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 常驻服务和当前文件事务不是安装；门禁只消费真实操作状态与更新任务。 */
internal fun environmentBlocksFileWrites(snapshot: Snapshot, updaterActive: Boolean): Boolean =
    snapshot.operationActive || updaterActive

/** 环境安装只阻止写入；目录和预览不等待安装事务。写入排队前与执行前均复核。 */
internal class WorkspaceIoGate(
    private val mutation: Mutex,
    private val writeLease: (() -> Closeable)? = null,
    private val requireIdle: () -> Unit,
) {
    private val files = Mutex()

    suspend fun <T> withAccess(writing: Boolean, block: suspend () -> T): T {
        if (!writing) return files.withLock { block() }
        requireIdle()
        return mutation.withLock {
            files.withLock {
                requireIdle()
                // 两把协程锁仅覆盖当前宿主。上一个宿主的监护者可能仍在收尾，必须持有
                // 独占文件租约直至提交、删源或回滚完成，不能只在写入前试取一次。
                writeLease?.invoke().use {
                    currentCoroutineContext().ensureActive()
                    block()
                }
            }
        }
    }
}
