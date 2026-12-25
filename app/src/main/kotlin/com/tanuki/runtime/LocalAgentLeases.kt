package com.tanuki.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 先将原始进程交给运行时，再等身份握手。握手失败仍由同一个所有者负责回收。 */
internal class LocalAgentChild(
    val process: Process,
    val stop: suspend () -> Unit,
    val identify: () -> Unit
)

/**
 * 只在环境锁内检查准入并登记占用。进程启动、握手、读写和停止都不持有该锁。
 * 组件变更也必须在同一把锁内复核计数，避免“刚检查完就启动”的竞态。
 */
internal class LocalAgentLeases(
    private val mutation: Mutex,
    private val scope: CoroutineScope,
    private val onStopFailure: () -> Unit
) {
    // 每次尝试准入都换代，避免确认页打开期间短任务启动又退出后复用旧确认。
    private val requests = java.util.concurrent.atomic.AtomicLong()
    val requestGeneration get() = requests.get()
    private val leases = MutableStateFlow(0)
    val counts = leases.asStateFlow()
    val count get() = leases.value

    fun requireIdle() {
        check(count == 0) { "请先关闭本机 Agent 会话，等待进程退出后再修改环境" }
    }

    suspend fun open(admit: suspend () -> Unit, spawn: suspend () -> LocalAgentChild): AgentPipe {
        requests.incrementAndGet()
        var pending: Pipe? = null
        try {
            return withContext(Dispatchers.IO) {
                mutation.withLock {
                    scope.ensureActive()
                    admit()
                    ensureActive()
                    leases.update { it + 1 }
                }
                val child = try {
                    ensureActive()
                    spawn()
                } catch (error: Throwable) {
                    leases.update { it - 1 }
                    throw error
                }
                val pipe = Pipe(child)
                pending = pipe
                // 取消可立即打断等待授权的握手。管道已登记，退出前仍保留进程租约。
                runInterruptible { child.identify() }
                ensureActive()
                scope.ensureActive()
                pipe
            }
        } catch (error: Throwable) {
            // 包括从 IO 调度回调用方时的取消，调用方尚未取得管道，不能指望它来关闭。
            pending?.close()
            throw error
        }
    }

    private inner class Pipe(private val child: LocalAgentChild) : TrackedLocalPipe {
        override val input get() = child.process.inputStream
        override val output get() = child.process.outputStream
        private val closed = AtomicBoolean()

        // 先登记 finally，再交出管道。自然退出时保留管道剩余字节，交由协议层读完。
        private val watcher = scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                while (child.process.isAlive) delay(250)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    var warned = false
                    while (child.process.isAlive) {
                        try {
                            child.stop()
                        } catch (_: Exception) {
                            if (!warned) {
                                warned = true
                                onStopFailure()
                            }
                        }
                        // 停止失败仍保留租约，后台重试，不能让组件卸载抢在进程退出之前。
                        if (child.process.isAlive) delay(1_000)
                    }
                    leases.update { it - 1 }
                }
            }
        }

        override fun onStopped(callback: () -> Unit) {
            watcher.invokeOnCompletion { callback() }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            // 读写线程可能阻塞在管道上。先停止进程，再关闭流，避免 flush 或流锁卡住调用方。
            watcher.invokeOnCompletion {
                runCatching { output.close() }
                runCatching { input.close() }
                runCatching { child.process.errorStream.close() }
            }
            watcher.cancel()
        }
    }
}
