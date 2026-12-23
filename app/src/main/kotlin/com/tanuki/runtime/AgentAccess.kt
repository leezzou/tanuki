package com.tanuki.runtime

import java.util.concurrent.atomic.AtomicBoolean

internal class AgentBusy : IllegalStateException("请等待当前操作完成或关闭对应的 Agent 会话")

/** 同一个应用进程的所有窗口共用。检查可与运行共存，安装不能切换正在运行的程序。 */
internal class AgentAccess {
    private class Use(val host: Int?, val program: AgentProgram, val install: Boolean?)
    private val uses = mutableSetOf<Use>()

    suspend fun open(host: Int?, program: AgentProgram, install: Boolean?, create: suspend () -> AgentPipe): AgentPipe {
        val use = Use(host, program, install)
        synchronized(uses) {
            if (uses.any { other ->
                other.host == host && ((install != null && other.install != null) ||
                    (other.program == program && (install == true || other.install == true)))
            }) throw AgentBusy()
            uses.add(use)
        }
        fun release() { synchronized(uses) { uses.remove(use) } }
        val pipe = try { create() } catch (e: Throwable) { release(); throw e }
        // 本机租约直到子进程退出才释放。远端独立管道关闭后不再共用会话。
        if (pipe is TrackedLocalPipe) {
            pipe.onStopped(::release)
            return pipe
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
