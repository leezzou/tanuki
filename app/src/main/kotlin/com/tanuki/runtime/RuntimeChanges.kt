package com.tanuki.runtime

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * 管理任务由 mutation 串行。目录替换还须排除存活的进程及旧宿主留下的监护者。
 * 替换目录、处理快照和清理共享缓存时占用整段文件锁。下载、解压、客体探测仍在锁外。
 */
internal class RuntimeChanges(
    private val leases: FilesystemLeases,
    private val root: String,
    private val reap: () -> Unit
) {
    private val generation = MutableStateFlow(0L)
    val workspaceGeneration = generation.asStateFlow()

    /** 只在环境身份或授权变化后失效。普通进程结束、释放租约与文件改动不改变审批范围。 */
    fun invalidateWorkspace() = generation.update { it + 1 }

    @Volatile var recoveryPending = false
        private set

    fun requireReady() {
        check(!recoveryPending) { "组件尚未恢复，请等待旧进程结束后修复运行环境" }
    }

    fun <T> commit(change: () -> T): T {
        reap()
        return leases.transition(root, change)
    }

    /** 调用方已持有 mutation。复制或清理期间允许挂起，禁止嵌套启动客体或再次申请文件锁。 */
    suspend fun <T> withDataFiles(action: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        reap()
        return leases.reserveTransition(root).use {
            requireReady()
            currentCoroutineContext().ensureActive()
            action()
        }
    }

    /** 仅用于已批准的单文件提交。不得在临界区内等待审批、启动进程或执行容量扫描。 */
    fun <T> withProjectEdit(
        owner: Any, mutation: Mutex, transfers: FileTransfers, idle: () -> Boolean, block: () -> T
    ): T {
        check(mutation.holdsLock(owner) && idle()) { "工作区正在使用，请稍后再确认" }
        reap()
        return synchronized(transfers) {
            check(transfers.state.value.isEmpty()) { "请等待文件操作完成" }
            leases.transition(root) {
                requireReady()
                check(mutation.holdsLock(owner) && idle()) { "工作区状态已变化，请稍后再确认" }
                block()
            }
        }
    }

    /** 锁外只检查是否有日志。AtomicFile 读取也可能恢复备份，必须在独占期间执行。 */
    fun recover(pending: () -> Boolean, replay: () -> Unit) {
        recoveryPending = pending()
        if (recoveryPending) finishJournal(pending) { if (pending()) replay() }
    }

    /** 恢复或卸载中断后，只有原日志已消费完毕才放行。拿锁失败则不会执行任何删除动作。 */
    fun finishJournal(pending: () -> Boolean, action: () -> Unit) = commit {
        recoveryPending = true
        try { action() } finally { recoveryPending = pending() }
        requireReady()
    }

    suspend fun replace(
        retain: () -> Unit, install: suspend () -> Unit,
        finish: () -> Unit, rollback: () -> Unit
    ) {
        currentCoroutineContext().ensureActive()
        var started = false
        try {
            commit {
                started = true
                retain()
            }
            install()
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { commit(finish) }
        } catch (failure: Throwable) {
            // 连旧组件都没有碰到的锁冲突，绝不能回滚别人的事务。
            if (started) withContext(NonCancellable) { rollback() }
            throw failure
        }
    }
}
