package com.tanuki.runtime

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal class AgentBusy(message: String = "请等待当前操作完成或关闭对应的 Agent 会话") : IllegalStateException(message)

/** 同一个应用进程的所有窗口共用。首次安装和登录独占对应程序，已校验的分版本更新可与对话共存。 */
internal class AgentAccess {
    private class Use(val host: Int?, val program: AgentProgram, val install: Boolean?) {
        val exiting = AtomicBoolean()
        val released = CompletableDeferred<Unit>()
    }
    private val uses = mutableSetOf<Use>()

    // 安装器只在全新目录准备版本，按轮次切换链接。仍独占同一主机的维护通道。
    suspend fun update(host: Int?, program: AgentProgram, create: suspend () -> AgentPipe): AgentPipe {
        require(program != AgentProgram.CUSTOM)
        return open(host, program, false, create)
    }

    suspend fun open(host: Int?, program: AgentProgram, install: Boolean?, create: suspend () -> AgentPipe): AgentPipe {
        val use = Use(host, program, install)
        fun admit(wait: Boolean): Use? = synchronized(uses) {
            val conflict = uses.firstOrNull { other ->
                other.host == host && ((install != null && other.install != null) ||
                    (other.program == program && (install == true || other.install == true)))
            }
            if (conflict == null) {
                uses.add(use)
                null
            } else {
                // 检测刚返回时，子进程可能还在退出。只等已关闭的本机维护管道，仍在使用的一律拒绝。
                if (!wait || host != null || conflict.install == null || !conflict.exiting.get()) throw AgentBusy()
                conflict
            }
        }
        admit(true)?.let { previous ->
            withTimeoutOrNull(3_000) { previous.released.await() } ?: throw AgentBusy()
            admit(false)
        }
        fun release() {
            synchronized(uses) { uses.remove(use) }
            use.released.complete(Unit)
        }
        val pipe = try { create() } catch (e: Throwable) { release(); throw e }
        // 本机租约直到子进程退出才释放。远端独立管道关闭后不再共用会话。
        if (pipe is TrackedLocalPipe) {
            pipe.onStopped(::release)
            return object : TrackedLocalPipe by pipe {
                override fun close() {
                    if (use.exiting.compareAndSet(false,true)) pipe.close()
                }
            }
        }
        return object : AgentPipe by pipe {
            private val closed = AtomicBoolean()
            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                try { pipe.close() } finally { release() }
            }
        }
    }
}

internal interface TrackedLocalPipe : AgentPipe {
    fun onStopped(callback: () -> Unit)
}
