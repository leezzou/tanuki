package com.tanuki.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicBoolean

/** 上次操作失败不代表本次启动失败。保留磁盘记录，只为仍需处理的故障恢复提示。 */
internal fun restoredRuntimeError(
    environment: EnvironmentState,
    service: ServiceState,
    processLossNote: Boolean,
    previous: () -> String?,
): String = when {
    processLossNote -> "上次正常模式试用期间进程中断，已回到安全模式"
    environment == EnvironmentState.REPAIR || service == ServiceState.FAILED ||
        service == ServiceState.INTERRUPTED -> previous().orEmpty()
    else -> ""
}

/** 先占环境锁再调度恢复；完成信号只在释放锁后发布，所有入口等待同一结果。 */
internal class RuntimeInitialization(
    scope: CoroutineScope,
    mutation: Mutex,
    background: Boolean,
    initialize: suspend () -> Unit,
    onFailure: (Throwable) -> Unit,
) {
    private val completion = CompletableDeferred<Unit>()
    val isComplete: Boolean get() = completion.isCompleted
    val succeeded: Boolean get() = completion.isCompleted && !completion.isCancelled

    init {
        check(mutation.tryLock()) { "运行环境恢复无法获得独占锁" }
        if (!background) {
            // 同步夹具构造完即可使用。磁盘操作仍在 IO 执行，异常按原约定直接抛出。
            try { runBlocking(Dispatchers.IO) { initialize() } }
            finally { mutation.unlock() }
            completion.complete(Unit)
        } else {
            val released = AtomicBoolean(false)
            fun finish(error: Throwable?) {
                if (!released.compareAndSet(false, true)) return
                mutation.unlock()
                if (error == null) completion.complete(Unit) else completion.completeExceptionally(error)
            }
            scope.launch {
                try {
                    initialize()
                    finish(null)
                } catch (cancelled: CancellationException) {
                    // 由完成回调解锁，宿主退出不应记成环境损坏。
                    throw cancelled
                } catch (error: Throwable) {
                    try { onFailure(error) } finally { finish(error) }
                }
            }.invokeOnCompletion { error -> if (error != null) finish(error) }
        }
    }

    suspend fun await() = completion.await()
}
