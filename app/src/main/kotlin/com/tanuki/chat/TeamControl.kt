// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** 每次都从宿主重新取绑定。投递只做同步检查和登记，后续交由原会话的执行器处理。 */
internal class TeamPort(
    val peer: TeamPeer,
    val dispatch: (turn: String, text: String) -> Unit,
    val status: (turn: String) -> String,
    // 空串表示确认没有正文，null 表示缺页等原因导致答复不完整，临时断线抛出 IOException。
    val answer: suspend (turn: String) -> String?,
    val cancel: suspend (turn: String) -> Unit,
    val desktopTask: String = "",
    val reviewedTurn: String = "",
    val readConnection: String = "",
)

private fun Map<*,*>.key(name: String): String = (this[name] as String).also { require(it.isNotBlank()) }
private fun Map<*,*>.rows(name: String, limit: Int): List<Map<*,*>> {
    val rows = this[name] as List<*>
    require(rows.size <= limit)
    return rows.map { it as Map<*,*> }
}

private fun Map<*,*>.teamRequest(): TeamRequest {
    val people = rows("picks",5).map { entry ->
        val sources = if ("sources" in entry) (entry["sources"] as List<*>).also {
            require(it.size <= 4)
        }.map { it as String } else emptyList()
        val options = if ("options" in entry) entry.rows("options",4).map {
            TeamOption(it.key("target"),it.key("assignment"))
        } else emptyList()
        TeamPick(entry.key("id"),entry["role"] as? String ?: "none",
            entry["assignment"] as? String ?: "",sources,options)
    }
    val phase = key("phase")
    if (phase == "summary") require(people.size == 1 && people.single().sources.isNotEmpty())
    return TeamRequest(key("goal"),people,phase)
}

/**
 * 只在 HostManager 所属线程修改。任务状态来自原会话。等待/断开不能触发重新投递。
 * 同一批先领取后投递，不使用用户当前选中的窗口，切换页面也不会取消成员。
 */
internal class TeamControl(
    private val scope: CoroutineScope,
    private val ports: () -> List<TeamPort>,
    private val changed: () -> Unit,
) {
    private class Ticket(val run: String, var peer: TeamPeer, val turn: String) {
        var reading = false
        var state = "running"
        var failedRead: String? = null
    }
    private val pending = linkedMapOf<String,Ticket>()
    private val plan = TeamPlan({ ports().map { it.peer } })
    private var preview: TeamPreview? = null
    private var expire: Job? = null
    private var scheduled = false
    val active get() = plan.active
    val revision get() = plan.revision
    fun checkpoint() = plan.checkpoint()
    fun occupied(peer: TeamPeer) = plan.occupied(peer)

    fun frame(): Map<String, Any> {
        val rows = ports().map { port ->
            val peer = port.peer
            peer.frame() + mapOf("ready" to peer.available, "busy" to peer.busy)
        }
        return plan.frame() + buildMap {
            put("peers",rows)
            put("releasable",pending.values.filter { it.releasable() }.map { it.run })
            put("retryableReads",pending.values.filter { it.readableAgain() }.map { it.run })
            preview?.let { put("preview",it.frame()) }
        }
    }

    private fun clearPreview() {
        expire?.cancel()
        expire = null
        preview = null
        plan.discardPreview()
    }

    private fun show(next: TeamPreview) {
        expire?.cancel()
        preview = next
        expire = scope.launch {
            delay(180_000)
            if (preview === next) {
                clearPreview()
                changed()
            }
        }
    }

    private fun port(id: String) = ports().single { it.peer.id == id }
    private fun Ticket.live(current: List<TeamPort> = ports()): TeamPort? = current.singleOrNull {
        it.peer.id == peer.id && it.peer.lease == peer.lease && it.peer.host == peer.host &&
            it.peer.agent == peer.agent && it.peer.session == peer.session
    }

    private fun Ticket.readableAgain(): Boolean {
        if (reading || failedRead == null) return false
        val owner = live() ?: return false
        return owner.peer.turn == turn && owner.peer.sameBinding(peer) && owner.status(turn) == "completed"
    }

    // 暂时断网不能解除占用。仍在配对时，只有原会话明确核对过未送达的同一回合才可手动核实。
    private fun Ticket.releasable(): Boolean {
        if (reading || state !in setOf("unconfirmed","cancelFailed")) return false
        val current = ports()
        val owner = live(current)
        if (owner != null && (owner.reviewedTurn != turn || !owner.peer.sameBinding(peer))) return false
        return current.none { it.peer.host == peer.host && it.peer.agent == peer.agent &&
            it.peer.session == peer.session && it.peer.busy }
    }

    suspend fun action(args: Map<*,*>, locate: suspend (TeamPeer) -> Unit) {
        scope.coroutineContext.ensureActive()
        val op = args.key("op")
        if (op == "confirm" || op == "discard") check(preview?.token == args.key("token"))
        else check((args["revision"] as? Number)?.toLong() == plan.revision)
        try {
            when (op) {
                "preview" -> {
                    clearPreview()
                    show(plan.preview(args.teamRequest()))
                }
                "followup" -> {
                    clearPreview()
                    show(plan.previewFollowup(args.key("runId")))
                }
                "discard" -> clearPreview()
                "confirm" -> {
                    val claims = try {
                        val pairs = args.rows("independent",10).map { TeamPair(it.key("first"),it.key("second")) }
                        require(pairs.distinct().size == pairs.size)
                        plan.confirm(args.key("token"),pairs.toSet())
                    } finally { clearPreview() }
                    for (claim in claims) launch(claim)
                    refresh()
                }
                "locate" -> locate(port(args.key("id")).peer)
                "read" -> {
                    val ticket = checkNotNull(pending[args.key("runId")])
                    check(ticket.peer.id == args.key("id") && ticket.readableAgain())
                    complete(ticket,checkNotNull(ticket.live()))
                }
                "stop" -> {
                    clearPreview()
                    plan.stop().forEach(::cancel)
                }
                "leave" -> {
                    clearPreview()
                    plan.leave(args.key("id"))?.let(::cancel)
                }
                "release" -> {
                    val ticket = checkNotNull(pending[args.key("runId")])
                    check(ticket.peer.id == args.key("id") && args["verified"] == true && ticket.releasable())
                    clearPreview()
                    plan.release(ticket.run,ticket.peer,ticket.turn)
                    pending.remove(ticket.run)
                }
                "reset" -> {
                    clearPreview()
                    check(pending.isEmpty())
                    plan.reset()
                }
                else -> error("不支持的协作操作")
            }
        } finally { changed() }
    }

    private fun launch(claim: String) {
        val job = plan.take(claim) ?: return
        try {
            val dest = port(job.peer.id)
            check(dest.peer == job.peer && dest.peer.available)
            val turn = UUID.randomUUID().toString()
            check(plan.accepted(job.runId,turn))
            pending[claim] = Ticket(claim,job.peer,turn)
            dest.dispatch(turn,job.prompt)
        } catch (e: Exception) {
            scope.coroutineContext.ensureActive()
            // 同步拒绝没有提交给执行器。异步网络故障由绑定的会话报告，不能在这里重试。
            pending.remove(claim)
            plan.finish(claim,"error")
        }
    }

    private fun cancel(stop: TeamStop) {
        val target = pending[stop.runId] ?: return
        if (target.turn != stop.turn || target.peer != stop.peer) return
        scope.launch {
            try {
                val port = checkNotNull(target.live())
                val state = port.status(target.turn)
                when (state) {
                    "running","waiting","cancelFailed" -> {
                        // 只有成员退出或整轮停止才会进入这里。再次失败也需要刷新可重试状态。
                        target.state = "cancelling"
                        port.cancel(target.turn)
                    }
                    "completed" -> {
                        // 已完成但尚在补读时退出，不再读取或分享这份结果。
                        if (pending.remove(target.run) === target) {
                            plan.finish(target.run,"cancelled")
                            changed()
                        }
                    }
                    "cancelled","cancelling","failed","interrupted" -> Unit
                    else -> error("任务尚未确认")
                }
            } catch (_: Exception) {
                scope.coroutineContext.ensureActive()
                if (pending[target.run] === target) {
                    plan.finish(target.run,"cancelFailed")
                    target.state = "cancelFailed"
                    changed()
                }
            } finally { refresh() }
        }
    }

    private fun Ticket.observeModel(owner: TeamPort) {
        if (!peer.followsDesktopModel || owner.peer.followsDesktopModel || owner.desktopTask != turn) return
        when (owner.status(turn)) {
            "running", "waiting", "completed" ->
                plan.resolveDesktopModel(run,owner.peer,owner.desktopTask)?.let { peer = it }
        }
    }

    // 合并同一主线程事件里的多次局部变更。没有活动任务时不轮询。
    fun refresh() {
        if (pending.isEmpty()) return
        val before = plan.revision
        // 只在等电脑首次报告时先核对一次。连续两次通知若合并后才读取，会误认后到的模型。
        if (pending.values.any { it.peer.followsDesktopModel }) {
            val current = ports()
            for (ticket in pending.values) {
                if (ticket.peer.followsDesktopModel) ticket.live(current)?.let { ticket.observeModel(it) }
            }
        }
        if (scheduled) return
        scheduled = true
        scope.launch {
            yield()
            scheduled = false
            for (ticket in pending.values.toList()) {
                if (ticket.reading) continue
                val owner = ticket.live()
                val state = owner?.status?.invoke(ticket.turn) ?: "unconfirmed"
                if (owner != null) ticket.observeModel(owner)
                // 同一连接上的刷新不会反复读取。恢复连接时即使错过离线帧也能补读。
                if (state == "unconfirmed") ticket.failedRead = null
                if (state == "completed" && ticket.failedRead != null &&
                    ticket.failedRead == owner?.readConnection && ticket.readableAgain()) continue
                if (ticket.state == state) continue
                ticket.state = state
                when (state) {
                    "waiting", "running", "cancelling" -> plan.waiting(ticket.run,state == "waiting")
                    "completed" -> complete(ticket,checkNotNull(owner))
                    "cancelFailed" -> plan.finish(ticket.run,state)
                    "failed","interrupted","cancelled","error" -> {
                        pending.remove(ticket.run)
                        plan.finish(ticket.run,state)
                    }
                    else -> plan.finish(ticket.run,"unconfirmed")
                }
            }
            if (plan.revision != before) changed()
        }
    }

    private fun complete(ticket: Ticket, owner: TeamPort) {
        ticket.reading = true
        ticket.failedRead = null
        val readable = owner.peer.turn == ticket.turn && owner.peer.sameBinding(ticket.peer)
        scope.launch {
            val text = try {
                if (readable) owner.answer(ticket.turn) else ""
            } catch (error: Exception) {
                scope.coroutineContext.ensureActive()
                if (error is java.io.IOException) {
                    deferRead(ticket,owner)
                    return@launch
                }
                null
            }
            if (pending[ticket.run] !== ticket) return@launch
            val current = ticket.live()
            if (current != null && current.peer.turn == ticket.turn && current.status(ticket.turn) == "unconfirmed") {
                deferRead(ticket,owner)
                return@launch
            }
            pending.remove(ticket.run)
            // 补读期间也可能首次收到模型。重新核对同一回合，并只与固定后的绑定比较。
            val completed = current != null && current.peer.turn == ticket.turn &&
                current.status(ticket.turn) == "completed"
            if (completed) ticket.observeModel(current)
            val valid = completed && current.peer.sameBinding(ticket.peer)
            if (valid && text == null) plan.finish(ticket.run,"missing")
            else plan.finish(ticket.run,"completed",if (valid) text.orEmpty() else "")
            changed()
        }
    }

    private fun deferRead(ticket: Ticket, owner: TeamPort) {
        if (pending[ticket.run] !== ticket) return
        ticket.reading = false
        ticket.state = "unconfirmed"
        ticket.failedRead = owner.readConnection
        plan.finish(ticket.run,"unconfirmed")
        changed()
        refresh()
    }
}
