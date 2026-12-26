package com.tanuki.runtime

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal open class AgentBusy(message: String = "请等待当前操作完成或关闭对应的 Agent 会话") : IllegalStateException(message)

/** 只表示本机维护尚未启动。现有会话和安装事实均不受影响。 */
internal class AgentMaintenanceBusy : AgentBusy("本机环境正在使用，请先结束本机终端、助手会话和服务") {
    companion object { const val CODE = "maintenanceBusy" }
}

/** 只有本机准入层可以产生这类回执。不能根据远端错误文字推断手机环境状态。 */
internal enum class AgentRuntimeIssue(val notice: String) {
    STOPPED("本机环境已停止，请在「设置 → 运行环境」中启动。"),
    SELECTION(LAUNCH_SELECTION_REQUIRED),
    PROJECT(PROJECT_SELECTION_REQUIRED)
}

internal class AgentRuntimeBlocked(val issue: AgentRuntimeIssue) : AgentBusy(issue.notice)

/** 只用于互斥。连接、通道、审批和历史仍按各自的身份区分。 */
internal data class SshMaintenanceOwner(private val fingerprint: String, private val login: String) {
    init { require(fingerprint.isNotBlank() && login.isNotBlank()) }
    override fun toString() = "SshMaintenanceOwner"
}

/** 同一个应用进程的所有窗口共用。首次安装和登录独占对应程序，已校验的分版本更新可与对话共存。 */
internal class AgentAccess(private val owner: ((Int) -> SshMaintenanceOwner)? = null) {
    private inner class Use(val host: Int?, val program: AgentProgram, val install: Boolean?) {
        val maintenance = host?.let { owner?.invoke(it) }
        fun shares(other: Use) = other.host == host || maintenance != null && maintenance == other.maintenance
        val exiting = AtomicBoolean()
        val released = CompletableDeferred<Unit>()
    }
    private val uses = mutableSetOf<Use>()

    // 安装器只在全新目录准备版本，按轮次切换链接。仍独占同一主机的维护通道。
    suspend fun update(host: Int?, program: AgentProgram, create: suspend () -> AgentPipe): AgentPipe {
        require(program != AgentProgram.CUSTOM)
        return open(host, program, false, create)
    }

    private suspend fun acquire(use: Use) {
        val host = use.host
        val program = use.program
        val install = use.install
        fun admit(wait: Boolean): Use? = synchronized(uses) {
            val conflict = uses.firstOrNull { other ->
                use.shares(other) && ((install != null && other.install != null) ||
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
    }

    private fun release(use: Use) {
        synchronized(uses) { uses.remove(use) }
        use.released.complete(Unit)
    }

    // 脚本副本的变更与启动共用一把门锁。已关闭而未退出的本机进程仍持有租约。
    suspend fun <T> changeCustom(change: suspend () -> T): T {
        val use = Use(null, AgentProgram.CUSTOM, true)
        acquire(use)
        try { return change() } finally { release(use) }
    }

    suspend fun open(host: Int?, program: AgentProgram, install: Boolean?, create: suspend () -> AgentPipe): AgentPipe {
        val use = Use(host, program, install)
        acquire(use)
        fun release() = release(use)
        val pipe = try { create() } catch (e: Throwable) {
            release()
            // 仅在实际申请同一后端的兼容装载器、与在用的特权挂载冲突时提示。
            // 单凭已授权、存在终端或错误文案不能判断互斥，普通更新仍能与对话并存。
            if (host == null && e is RuntimeWriterConflict) {
                if (install != null && e.maintenanceBlockedByWork) throw AgentMaintenanceBusy()
                if (install == null && e.launchBlockedByMaintenance) throw AgentBusy(LOCAL_MAINTENANCE_NOTICE)
            }
            throw e
        }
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
