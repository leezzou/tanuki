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
import kotlinx.coroutines.flow.first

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

    // 服务准备会写入基础依赖，此时仍独占环境。进入只读健康检查后，
    // 允许同一运行方式的独立对话登记租约。安装、修复和切换继续等原环境锁。
    private enum class Preparation { IDLE, EXCLUSIVE, HEALTH_CHECK }
    private val preparation = MutableStateFlow(Preparation.IDLE)
    private val registration = Mutex()

    suspend fun <T> prepareService(work: suspend () -> T): T = mutation.withLock(this) {
        preparation.value = Preparation.EXCLUSIVE
        try {
            work()
        } finally {
            preparation.value = Preparation.IDLE
        }
    }

    suspend fun <T> awaitServiceHealth(checkHealth: suspend () -> T): T {
        check(mutation.holdsLock(this) && preparation.value == Preparation.EXCLUSIVE)
        preparation.value = Preparation.HEALTH_CHECK
        try {
            return checkHealth()
        } finally {
            // 先关闭入口，再等在途登记完成，最后由服务决定是否可以切换后端。
            preparation.value = Preparation.EXCLUSIVE
            withContext(NonCancellable) { registration.withLock {} }
        }
    }

    private suspend fun register(independent: Boolean, work: suspend () -> Unit) {
        if (independent && preparation.first { it != Preparation.EXCLUSIVE } == Preparation.HEALTH_CHECK) {
            registration.withLock {
                if (preparation.value == Preparation.HEALTH_CHECK && mutation.holdsLock(this)) {
                    work()
                    return
                }
            }
        }
        mutation.withLock { work() }
    }

    suspend fun open(
        admit: suspend () -> Unit, independent: Boolean = false, spawn: suspend () -> LocalAgentChild
    ): AgentPipe {
        requests.incrementAndGet()
        var pending: Pipe? = null
        try {
            return withContext(Dispatchers.IO) {
                register(independent) {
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
