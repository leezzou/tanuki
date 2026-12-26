package com.tanuki.chat

import com.tanuki.runtime.RemoteHostStatus
import com.tanuki.runtime.RootKernel
import com.tanuki.runtime.RootSession
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.usingPhone
import com.tanuki.tools.TerminalStopSet
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 对话只核对连接、轮次和操作，不把消息、输入、渠道或审批内容放进票据。 */
internal data class StopConversation(
    val marker: String, val modelTicket: String, val running: Boolean, val edit: Int,
    val step: Int?,
)

internal fun stopConversations(threads: Collection<AgentThread>): Map<String, StopConversation>? {
    val active = mutableMapOf<String, StopConversation>()
    for (thread in threads) {
        if (!thread.live && !thread.loading) continue
        if (!thread.live || thread.loading || thread.connection.isEmpty() || thread.checkingAccess ||
            thread.models.blocked || thread.session == null || thread.job?.isActive != true) return null
        // 只结束普通对话。工具可能仍在写项目，不能因为后面又收到一条消息就忽略先前的并行工具。
        if (thread.running && thread.history.any { row ->
            val steps = row["steps"] as? List<*>
            steps?.any { (it as? Map<*, *>)?.get("status") == "RUNNING" } == true
        }) return null
        active[thread.id] = StopConversation(thread.marker, thread.models.ticket, thread.running,
            thread.edit, thread.history.lastOrNull()?.get("seq") as? Int)
    }
    return active
}

internal data class StopTargets(
    val terminals: TerminalStopSet,
    val sessions: Map<String, StopConversation>,
    val selected: String?,
) {
    val total get() = terminals.operations.size + sessions.size
    fun exact(count: Int) = count > 0 && total == count && sessions.size <= 5 && terminals.operations.size <= 6
}

// 远端切回本机、同参数重新授权均会换对象，不能依赖显示名称或结构相等。
internal class StopScope(
    val backend: String, val requested: String?, val page: String, val host: RemoteHostStatus,
    val workspace: Long, val service: Long, val requests: Long, val transfers: Long,
    val grant: RootKernel?, val status: RootSession.Status,
) {
    fun matches(other: StopScope) = backend == other.backend && requested == other.requested && page == other.page &&
        host === other.host && workspace == other.workspace && service == other.service && requests == other.requests &&
        transfers == other.transfers && grant === other.grant && status == other.status
}

internal enum class StopOutcome { CHANGED, UNCONFIRMED, STOPPED }

/**
 * 在主线程发放和消费票据。只在确认后尝试持有环境锁，等待收尾时挂起协程。
 * 活动失焦、其他环境操作和页面重建都令旧世代失效。锁内的最后一次复核可能在 IO 线程。
 */
internal class StopConfirmations(
    private val now: () -> Long = System::nanoTime, private val timeoutMs: Long = 8_000L,
) {
    private class Offer(val generation: Long, val scope: StopScope, val targets: StopTargets, val created: Long) {
        val ticket = UUID.randomUUID().toString()
    }

    private val generation = MutableStateFlow(0L)
    private var pending: Offer? = null

    fun invalidate(): Long {
        pending = null
        return ++generation.value
    }

    // 前台状态只在主线程取样。失焦、重建或其他操作会作废当次请求，IO 线程不再访问 Activity。
    fun activeRequest(epoch: Long?, resumed: Boolean): () -> Boolean =
        { resumed && epoch != null && generation.value == epoch }

    fun discard(ticket: String) {
        if (pending?.ticket == ticket) invalidate()
    }

    fun offer(epoch: Long, scope: StopScope, targets: StopTargets, count: Int): Frame? {
        if (epoch != generation.value || pending != null || !targets.exact(count)) return null
        val offer = Offer(epoch, scope, targets, now())
        pending = offer
        return mapOf("ticket" to offer.ticket, "terminals" to targets.terminals.operations.size,
            "agents" to targets.sessions.size, "running" to targets.sessions.values.count { it.running })
    }

    suspend fun confirm(
        ticket: String, mutation: Mutex, counts: StateFlow<Int>,
        current: suspend () -> StopScope?, active: (StopScope) -> Boolean,
        close: (StopTargets, () -> Boolean) -> Boolean, pause: suspend (StopScope, Any, () -> Boolean) -> Unit,
    ): StopOutcome {
        val offer = pending?.takeIf { it.ticket == ticket } ?: return StopOutcome.CHANGED
        pending = null
        val job = currentCoroutineContext().job
        fun valid() = job.isActive && generation.value == offer.generation && active(offer.scope)
        fun beforeClose() = valid() && now() - offer.created in 0L..60_000_000_000L &&
            offer.targets.exact(counts.value)
        val owner = Any()
        if (!mutation.tryLock(owner)) return StopOutcome.CHANGED
        var closing = false
        return try {
            if (!beforeClose() || current()?.matches(offer.scope) != true || !beforeClose()) return StopOutcome.CHANGED
            closing = true
            if (!close(offer.targets, ::beforeClose)) return StopOutcome.CHANGED
            val idle = withTimeoutOrNull(timeoutMs) {
                combine(counts, generation) { count, epoch -> count == 0 || epoch != offer.generation }.first { it }
            }
            if (idle != true || counts.value != 0 || !valid()) return StopOutcome.UNCONFIRMED
            pause(offer.scope, owner, ::valid)
            StopOutcome.STOPPED
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (closing) StopOutcome.UNCONFIRMED else StopOutcome.CHANGED
        } finally {
            mutation.unlock(owner)
        }
    }
}

internal class RuntimeStopPlan(
    private val runtime: RuntimeManager, private val agents: AgentPool, private val foreground: () -> Boolean
) {
    private val confirmations = StopConfirmations()
    private val owner get() = runtime.backends
    private val changed = mapOf("error" to "占用或页面状态已变化。请重新查看本机任务。")

    fun invalidate() { confirmations.invalidate() }

    private fun active(scope: StopScope): Boolean {
        val status = runtime.state.value.remote
        return status.usingPhone && scope.host === status && scope.page == agents.scopeId &&
            scope.workspace == owner.workspaceGeneration.value && scope.service == runtime.localServiceGeneration &&
            scope.requests == runtime.localAgentGeneration && scope.transfers == runtime.fileTransfers.generation &&
            scope.grant === owner.rootAccess.kernel &&
            scope.status == owner.rootAccess.status && !runtime.localStopBusy &&
            runtime.fileTransfers.state.value.isEmpty() && runtime.extensions.projectTools.state.value.isEmpty() &&
            runtime.extensions.approvals.state.value.isEmpty()
    }

    private suspend fun snapshot(): StopScope? = withContext(Dispatchers.IO) {
        val picker = owner.picker()
        val backend = picker.decision.active ?: return@withContext null
        if (picker.fallback || owner.stopped || !owner.canConfirmStop()) return@withContext null
        StopScope(backend, picker.requested, agents.scopeId, runtime.state.value.remote,
            owner.workspaceGeneration.value, runtime.localServiceGeneration, runtime.localAgentGeneration,
            runtime.fileTransfers.generation, owner.rootAccess.kernel, owner.rootAccess.status).takeIf(::active)
    }

    private fun ready() = foreground() && !agents.remote && agents.setup.active == null && !agents.setup.checking &&
        agents.codexLogin != "pending" && !agents.rounds.active

    private fun targets(): StopTargets? {
        if (!ready()) return null
        val terminals = runtime.terminals.stopSet() ?: return null
        val sessions = stopConversations(agents.threads) ?: return null
        return StopTargets(terminals, sessions, agents.current?.id)
    }

    // 只有普通停止确实被本机交互进程阻挡时才有票据。其他动作不能凭页面传来的数量合成计划。
    suspend fun handle(action: String, args: Map<*, *>): Frame = withContext(Dispatchers.Main.immediate) {
        if (action == "confirmStop" || action == "discardStop") {
            val ticket = args["ticket"] as? String ?: return@withContext changed
            if (args.keys != setOf("id", "action", "ticket") || args["action"] != action) {
                confirmations.discard(ticket)
                return@withContext changed
            }
            if (action == "discardStop") {
                confirmations.discard(ticket)
                return@withContext emptyMap()
            }
            return@withContext confirm(ticket)
        }
        val epoch = if (action == "sample") null else confirmations.invalidate()
        val result = runtime.control.handle(action, args["value"] as? String, args["enabled"] as? Boolean,
            confirmations.activeRequest(epoch, foreground()))
        if (action != "stop" || epoch == null || result["error"] == null || result["occupied"] != true ||
            result["blocker"] !in setOf("TERMINAL", "CLIENTS") || runtime.mutation.isLocked || !ready())
            return@withContext result
        val scope = snapshot() ?: return@withContext result
        val targets = targets() ?: return@withContext result
        if (!active(scope) || runtime.mutation.isLocked) return@withContext result
        val plan = confirmations.offer(epoch, scope, targets, runtime.localAgentCount) ?: return@withContext result
        result + ("stopPlan" to plan)
    }

    private suspend fun confirm(ticket: String): Frame {
        val outcome = confirmations.confirm(ticket, runtime.mutation, runtime.localAgentCounts,
            ::snapshot, ::active, close = { expected, valid ->
                // 与文件任务的 begin 互斥。这里只撤销已核对过的连接，不在同步区里等待回收。
                synchronized(runtime.fileTransfers) {
                    runtime.terminals.closeConfirmed(expected.terminals) {
                        if (!ready() || agents.current?.id != expected.selected ||
                            stopConversations(agents.threads) != expected.sessions || !valid()) return@closeConfirmed false
                        if (expected.sessions.isNotEmpty())
                            agents.closeSessions(expected.sessions.mapValues { it.value.marker }, allRunning = true)
                        true
                    }
                }
            }, pause = { scope, lock, valid ->
                withContext(Dispatchers.IO) {
                    owner.pauseConfirmed(owner.find(scope.backend), lock, valid)
                }
            })
        return when (outcome) {
            StopOutcome.CHANGED -> changed
            StopOutcome.UNCONFIRMED -> mapOf("error" to "无法确认全部进程已退出，未自动重试。请查看运行状态。")
            // 关闭当前聊天会改变页面的会话编号，直接随确认回执返回状态，避免页面再用旧编号发请求。
            StopOutcome.STOPPED -> runtime.control.handle("read", null, null)
        }
    }
}
