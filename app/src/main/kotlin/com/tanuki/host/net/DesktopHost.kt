// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import com.tanuki.host.Host
import com.tanuki.host.HostKey
import java.io.Closeable
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.*
import org.json.JSONObject

/** 一个配对身份拥有自己的会话表和连接。所有状态提交都在调用方的串行作用域内完成。 */
internal class DesktopHost(
    parent: CoroutineScope,
    device: HostCredential,
    private val wire: HostWire,
    private val isCurrent: (DesktopHost) -> Boolean,
    private val changed: () -> Unit,
    private val observer: DesktopObserver = DesktopObserver.None,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : Host, Closeable {
    @Volatile var device = device
        private set
    private var relocating = false
    override val key = HostKey.desktop(device.hostId, device.deviceId)
    override val kind = "desktop"
    override val name get() = device.label
    override fun connected() = phase == "online"
    override fun selected() = isCurrent(this)
    override fun toString() = "DesktopHost(phase=$phase)"

    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
    private val jobs = mutableSetOf<String>()
    private val errors = mutableMapOf<String, String>()
    private val uncertain = mutableMapOf<String, String>()
    private val drafts = mutableMapOf<String, String>()
    private var draftUnits = 0
    private var transport: Job? = null
    private var events: Job? = null
    private var timeline: DesktopTimeline? = null
    private var capture = 0L
    private var foreground = ""
    private var serial = 0L
    private var poll = 0L
    private var nonce = randomId()
    val ticket get() = nonce
    // 只在新的有效连接上换代，选择另一个会话不影响后台结果补读。
    internal var teamReadConnection = ""
        private set
    private var terminalPermit: PtyPermit? = null

    fun openTerminal(ticket: String): DesktopPty {
        val epoch = generation
        val endpoint = device
        val permit = terminalPermit ?: throw HostFailure("stale")
        fun current() = scope.isActive && connected() && selected() && generation == epoch &&
            permit === terminalPermit && ticket == nonce && endpoint === device && permit.belongsTo(endpoint)
        hostCheck(current(),"stale")
        return DesktopPty(endpoint.cwd,endpoint.workspaceId,::current) { operation ->
            hostCheck(current(),"stale")
            wire.request(endpoint,permit.bind(operation)).also { coroutineContext.ensureActive() }
        }
    }
    private var refreshing = false
    private var memory = 0L
    private var uptime = 0L
    private var generation = 0L
    val connectionEpoch get() = generation
    var fileLimits: DesktopFileLimits? = null
        private set
    private var directory = linkedMapOf<String, DesktopSession>()
    val sessions get() = directory.values.toList()
    val current get() = directory[foreground]
    val anchor = randomId()
    // 原链路曾恢复或被用户暂停后，即使又离线，也不能复用此前选中的公告。
    @Volatile var offlineVisit = Any()
        private set
    var connectMs: Long? = null
        private set
    var phase = "paused"
        private set(value) {
            if (field == "offline" && value != "offline" && !relocating) offlineVisit = Any()
            if (value != "online") connectMs = null
            field = value
        }
    var problem = ""
        private set
    var agents = emptyList<DesktopAgent>()
        private set

    private val care = DesktopCare(scope,device,::request,{ agents },{ agents = it },{
        directory.values.filter { row ->
            !row.active && row.approval == null && (row.status != "idle" || row.closed) &&
                row.id !in jobs && row.id !in uncertain && drafts[row.id].isNullOrEmpty() && !teamBusy(row)
        }
    }, ::committedMove, ::reload, changed)

    private fun committedMove(item: DesktopSession, remove: Boolean) {
        serial++
        poll++
        if (remove) {
            directory.remove(item.id)
            errors.remove(item.id)
            releaseHidden()
        } else {
            val old = directory[item.id]
            validHost(old == null || old.agent == item.agent && old.seq >= item.seq)
            if (old == null) {
                directory[item.id] = item
                observer.update(this,null,item)
            }
        }
        changed()
    }

    private fun releaseHidden() {
        if (foreground.isNotEmpty() && current == null) {
            foreground = ""
            events?.cancel()
            events = null
            timeline = null
            identity()
        }
    }

    private fun randomId() = UUID.randomUUID().toString()
    private fun identity() {
        nonce = randomId()
        capture++
    }

    // 不保存连接密码或电脑上的原生会话号。切回时只显示同一配对、同一会话的本地草稿。
    private fun draft(key: String, text: String) {
        require(text.length <= 65536)
        val next = draftUnits - drafts[key].orEmpty().length + text.length
        require(next <= 1024 * 1024)
        draftUnits = next
        if (text.isEmpty()) drafts.remove(key) else drafts[key] = text
    }

    private suspend fun request(request: HostCall): JSONObject =
        wire.request(device, request).also { coroutineContext.ensureActive() }

    /** 文件窗口不持有凭据。操作必须命中打开窗口时的配对和当前工作区。 */
    suspend fun fileCall(call: HostCall): JSONObject {
        val (epoch, endpoint) = withContext(scope.coroutineContext.minusKey(Job)) {
            require(call.method.startsWith("files.") && call.params.opt("workspaceId") == device.workspaceId &&
                call.agentId.isEmpty() && call.taskId.isEmpty() && call.sessionId.isEmpty())
            val permission = if (call.method.startsWith("files.upload.")) "files.write" else "files.read"
            if (permission !in device.permissions) throw HostFailure("forbidden")
            if (!scope.isActive || !connected()) throw HostFailure("offline")
            generation to device
        }
        val result = wire.request(endpoint,call)
        coroutineContext.ensureActive()
        withContext(scope.coroutineContext.minusKey(Job)) {
            if (generation != epoch || !scope.isActive || !connected()) throw HostFailure("stale")
        }
        return result
    }

    // 文件入口只借用原连接。即使配对标识相同，离线重连也要重新选择。
    fun openFiles(args: Map<*, *>? = null): DesktopFileSelection {
        check(scope.isActive && connected() && fileLimits != null && "files.read" in device.permissions)
        if (args != null) {
            check(selected() && args["op"] == "files" && args["id"] == key.id &&
                args["ticket"] == nonce && args["session"] == current?.id.orEmpty())
        }
        return DesktopFileSelection(this)
    }

    /** 先在新路由完成原证书和原工作区校验，再以单次写入切换。任务和草稿仍属于同一台电脑。 */
    suspend fun relocate(
        address: DesktopAddress,
        reconnectAfter: () -> Boolean,
        nearby: NearbyPermit? = null,
        owner: () -> Boolean = { true },
        persist: suspend () -> Unit,
    ) {
        val previous = device
        val candidate = previous.atAddress(address)
        hostCheck(!relocating && previous.endpoint != address.text,"stale")
        hostCheck(jobs.isEmpty() && !care.pendingAction,"busy")
        val info = if (nearby == null) wire.request(candidate, HostCall("host.info")) else {
            val transport = wire as? NearbyWire ?: throw HostFailure("unsupported")
            val epoch = generation
            hostCheck(phase == "offline" && address === nearby.address, "stale")
            nearby.verify()
            val result = withTimeoutOrNull(4_000L) { transport.verifyNearby(candidate, nearby) }
                ?: throw HostFailure("offline")
            hostCheck(phase == "offline" && generation == epoch, "stale")
            nearby.verify()
            result
        }
        candidate.checkInfo(info)
        coroutineContext.ensureActive()
        hostCheck(scope.isActive && !relocating && device === previous && owner(),"stale")
        // 探测期间仍可使用旧连接，提交前再次检查，不能丢掉发送、审批或归档的回执。
        hostCheck(jobs.isEmpty() && !care.pendingAction,"busy")
        relocating = true
        try {
            if (phase == "paused") {
                generation++
                identity()
            } else pause()
            // 加密快照和内存中的地址必须同时提交。写入后即使页面已关闭也不回滚授权。
            withContext(NonCancellable) {
                persist()
                device = candidate
            }
        } finally {
            relocating = false
            if (scope.isActive && reconnectAfter()) resume()
        }
    }

    fun resume() {
        if (relocating || !scope.isActive || transport?.isActive == true && connected()) return
        reconnect()
    }

    private fun reconnect() {
        care.reset()
        transport?.cancel()
        events?.cancel()
        events = null
        val epoch = ++generation
        phase = "connecting"
        problem = ""
        identity()
        changed()
        transport = scope.launch {
            var wait = 1_500L
            while (isActive && generation == epoch) {
                try {
                    // 仅计量经证书和授权范围核验的这次请求，排除助手版本检查和会话长轮询。
                    val started = monotonicMs()
                    val info = request(HostCall("host.info"))
                    device.checkInfo(info)
                    val verifiedMs = (monotonicMs() - started).coerceAtLeast(0L)
                    val tools = device.inventory(request(HostCall("host.agents")),info.canInstall(device))
                    val first = fetch(null)
                    if (generation != epoch) break
                    fileLimits = if ("files.read" in device.permissions) {
                        val limits = info.optJSONObject("fileLimits") ?: throw HostFailure("protocol")
                        DesktopFileLimits(limits.number("maxFile"), limits.number("maxChunk", 262144).toInt(),
                            limits.number("maxPage", 4096).toInt(), limits.flag("sameVolume"))
                    } else null
                    terminalPermit = PtyPermit.from(device,info)
                    memory = info.number("memoryBytes")
                    uptime = info.number("uptimeSeconds")
                    agents = tools
                    val connectedBefore = connected()
                    phase = "online"
                    connectMs = verifiedMs
                    problem = ""
                    if (!connectedBefore) {
                        teamReadConnection = randomId()
                        identity()
                    }
                    care.prepare(info)
                    apply(first)
                    wait = 1_500L
                    var cursor: String? = first.cursor
                    while (isActive && generation == epoch) {
                        val before = serial
                        val reload = poll
                        val next = fetch(cursor)
                        if (before != serial || reload != poll) {
                            cursor = null
                            continue
                        }
                        if (next.cursor != cursor) apply(next)
                        cursor = next.cursor
                        // 限制高速输出时目录刷新频率，正文另外按事件序号合并。
                        delay(if (directory.values.any { it.active }) 140L else 300L)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (generation != epoch) break
                    val retry = fail(e)
                    if (!retry) break
                    delay(wait)
                    wait = (wait * 2).coerceAtMost(30_000L)
                }
            }
        }
    }

    private fun fail(cause: Exception): Boolean {
        care.reset()
        val code = (cause as? HostFailure)?.code ?: "protocol"
        val retry = code in setOf("offline", "unavailable", "busy", "capacity", "internal", "cancelled")
        phase = if (retry) "offline" else "blocked"
        problem = desktopProblem(code)
        events?.cancel()
        events = null
        if (!retry) {
            directory.clear()
            timeline = null
            agents = emptyList()
            errors.clear()
        }
        identity()
        changed()
        return retry
    }

    fun pause() {
        if (phase == "paused") return
        care.reset()
        generation++
        transport?.cancel()
        transport = null
        events?.cancel()
        events = null
        phase = "paused"
        problem = ""
        identity()
        changed()
    }

    private suspend fun fetch(cursor: String?): SessionIndex {
        val args = JSONObject()
        if (cursor != null) args.put("cursor", cursor).put("waitMs", 15000)
        val result = request(HostCall("sessions.list", args))
        return withContext(Dispatchers.Default) { device.index(result) }
    }

    private fun apply(index: SessionIndex) {
        val next = index.sessions.associateByTo(linkedMapOf()) { it.id }
        validHost(directory.values.all { old ->
            val row = next[old.id]
            if (row == null) care.acceptsRemoval(old) else row.agent == old.agent && row.seq >= old.seq && row.floor >= old.floor &&
                (!old.closed || row.closed)
        })
        // 目录长轮询可能比另一次刷新先带回新状态。使更早发起的刷新失效，
        // 避免把旧回执误判为电脑回滚了会话序号。
        serial++
        val before = directory
        directory = next
        care.reconciled(directory.values)
        releaseHidden()
        for (row in index.sessions) {
            confirm(row)
            if (row != before[row.id]) observer.update(this, before[row.id], row)
        }
        changed()
        syncEvents()
    }

    private fun confirm(row: DesktopSession) {
        if (row.task.isNotEmpty() && uncertain[row.id] == row.task) {
            uncertain.remove(row.id)
            errors.remove(row.id)
            draft(row.id, "")
        }
    }

    fun focus(session: String?, create: Boolean) {
        require(!create || session == null)
        if (session != null) require(session in directory)
        foreground = when {
            session != null -> session
            create -> ""
            current != null -> foreground
            else -> directory.values.firstOrNull { !it.closed }?.id.orEmpty()
        }
        if (timeline?.sessionId != foreground) {
            events?.cancel()
            events = null
            timeline = null
        }
        identity()
        changed()
        syncEvents()
    }

    fun leave() {
        events?.cancel()
        events = null
        timeline = null
        identity()
    }

    private fun syncEvents() {
        val row = current ?: return
        if (!connected() || !selected()) return
        if (timeline?.sessionId != row.id || (timeline?.seq ?: 0L) < row.floor) {
            events?.cancel()
            events = null
            timeline = DesktopTimeline(row.id, row.floor)
        }
        val page = timeline ?: return
        if (events?.isActive == true || page.seq >= row.seq) return
        val epoch = generation
        events = scope.launch {
            try {
                do {
                    val position = page.seq
                    val result = request(HostCall("session.events", JSONObject().put("limit", 256),
                        row.agent, row.id, seq = position))
                    val batch = withContext(Dispatchers.Default) { device.batch(row, position, result) }
                    if (timeline !== page || !selected() || epoch != generation) break
                    page.accept(batch)
                    changed()
                    if (!batch.more && (current?.seq ?: 0L) <= page.seq) break
                    delay(24)
                } while (isActive)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (timeline !== page || epoch != generation) return@launch
                if (e is HostFailure && e.code == "stale") {
                    // 正在读取的页恰好被电脑裁剪。只刷新目录，绝不重提用户任务。
                    timeline = null
                    reload()
                } else if (e is HostFailure && e.code == "offline") {
                    reconnect()
                } else {
                    transport?.cancel()
                    if (fail(e)) reconnect()
                }
            } finally {
                if (events === coroutineContext.job) events = null
            }
        }
    }
    fun hasUnread(session: DesktopSession) = observer.unread(this,session)

    fun markRead(session: String, seq: Long) {
        val row = current ?: return
        if (!selected() || !connected() || row.id != session || seq != row.seq ||
            seq != timeline?.seq || timeline?.showingLatest != true || seq == 0L || !observer.unread(this, row)) return
        observer.read(this, row)
        changed()
    }

    private fun reload() {
        if (!connected() || refreshing) return
        val epoch = generation
        val started = serial
        refreshing = true
        poll++
        scope.launch {
            try {
                val next = fetch(null)
                if (epoch == generation && started == serial && connected()) {
                    poll++
                    apply(next)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (epoch == generation && started == serial && connected()) {
                    transport?.cancel()
                    if (fail(e)) reconnect()
                }
            } finally { refreshing = false }
        }
    }

    // 记录各会话最近一次协作投递。重连后核对原任务号，不自动重发。
    private class TeamAttempt(val turn: String, val checkpoint: Long) {
        var failed = false
        var cancelFailed = false
        var reviewed = false
        var cancelling = false
        var sending: Job? = null
    }
    private val collaboration = mutableMapOf<String,TeamAttempt>()
    var teamBusy: (DesktopSession) -> Boolean = { false }

    fun freeForTeam(row: DesktopSession) =
        connected() && directory[row.id] == row && !row.active && !row.ended && !row.closed &&
            row.id !in jobs && row.id !in uncertain && drafts[row.id].isNullOrEmpty() &&
            !care.writing(row.id) && agents.any { it.id == row.agent && it.available }

    fun reserved(row: DesktopSession) = row.active || row.id in jobs || row.id in uncertain || care.writing(row.id)
    fun currentTurn(row: DesktopSession) = uncertain[row.id] ?: row.task.ifEmpty { "idle-" + row.seq }

    fun teamSend(row: DesktopSession, turn: String, text: String) {
        check(freeForTeam(row) && turn != row.task)
        require(text.isNotBlank() && text.length <= 64000 && text.toByteArray().size <= 65536)
        val data = JSONObject().put("text",text).put("expectedSeq",row.seq)
        val call = HostCall("task.send",data,row.agent,row.id,turn)
        val attempt = TeamAttempt(turn,row.seq)
        collaboration[row.id] = attempt
        attempt.sending = submit(call,row,team = true)
    }

    fun teamStatus(id: String, turn: String): String {
        val attempt = collaboration[id]?.takeIf { it.turn == turn } ?: return "unconfirmed"
        val row = directory[id]
        if (row?.task == turn) {
            if ((row.active || row.status == "completed") && !connected()) return "unconfirmed"
            if (row.active && row.status != "cancelling" && attempt.cancelFailed) return "cancelFailed"
            return row.status
        }
        if (attempt.failed) return "failed"
        if (id in jobs && uncertain[id] == turn && connected()) return "running"
        return "unconfirmed"
    }

    /** 仅当用户在原会话核对了未确认的投递，且没有新任务时，才允许另行确认解除占用。 */
    fun reviewedTeamTurn(row: DesktopSession): String {
        val attempt = collaboration[row.id] ?: return ""
        return if (attempt.reviewed && row.seq == attempt.checkpoint && row.task != attempt.turn &&
            freeForTeam(row)) attempt.turn else ""
    }

    suspend fun teamCancel(id: String, turn: String) {
        val attempt = checkNotNull(collaboration[id])
        check(connected() && attempt.turn == turn)
        if (attempt.cancelling) return
        attempt.cancelling = true
        try {
            // 退出成员时发送请求可能还在路上。等待原请求结束，再核对电脑确认的任务号；
            // 不重发原消息，也不能把取消发给上一个回合或后来顶替它的任务。
            attempt.sending?.join()
            val row = checkNotNull(directory[id])
            check(connected() && collaboration[id] === attempt && row.task == turn)
            if (!row.active || row.status == "cancelling") return
            check(id !in jobs)
            attempt.cancelFailed = false
            submit(HostCall("task.cancel",agentId=row.agent,sessionId=id,taskId=turn),row,team = true).join()
        } finally {
            attempt.cancelling = false
        }
    }

    /** 从投递前的真实序号开始读取。保持界面、已读游标和用户草稿不变。 */
    suspend fun teamAnswer(id: String, turn: String): String? {
        val row = checkNotNull(directory[id])
        val attempt = checkNotNull(collaboration[id])
        check(row.task == turn && row.status == "completed" && attempt.turn == turn)
        if (!connected()) throw java.io.IOException()
        if (attempt.checkpoint < row.floor) return null
        val epoch = generation
        val connection = teamReadConnection
        var offset = attempt.checkpoint
        val answer = TeamAnswer(turn)
        while (offset < row.seq) {
            val position = offset
            val result = try {
                request(HostCall("session.events",JSONObject().put("limit",256),
                    row.agent,row.id,seq=position))
            } catch (error: HostFailure) {
                if (epoch != generation || connection != teamReadConnection || !connected() ||
                    error.code in setOf("offline","unavailable","busy","capacity","internal","cancelled"))
                    throw java.io.IOException()
                throw error
            }
            if (epoch != generation || connection != teamReadConnection || !connected()) throw java.io.IOException()
            val batch = withContext(Dispatchers.Default) { device.batch(row,position,result) }
            if (epoch != generation || connection != teamReadConnection || !connected()) throw java.io.IOException()
            check(directory[id]?.task == turn &&
                collaboration[id] === attempt && batch.events.isNotEmpty())
            for (event in batch.events) {
                if (event.seq > row.seq) break
                answer.accept(event)
                offset = event.seq
            }
            check(offset > position && offset - attempt.checkpoint <= 4096)
        }
        return answer.text()
    }

    private fun submit(call: HostCall, session: DesktopSession?, team: Boolean = false): Job {
        val owner = call.sessionId
        check(owner !in jobs && scope.isActive && connected())
        if (team) {
            check(session != null && directory[owner] == session &&
                call.method in setOf("task.send","task.cancel") && collaboration[owner]?.turn == call.taskId)
        } else check(selected())
        val captured = capture
        val epoch = generation
        jobs += owner
        errors.remove(owner)
        if (call.method == "task.send") uncertain[owner] = call.taskId
        changed()
        return scope.launch {
            try {
                val row = device.session(request(call))
                validHost(call.agentId == row.agent && (session == null || session.id == row.id))
                if (call.taskId.isNotEmpty()) validHost(call.taskId == row.task)
                confirm(row)
                if (epoch != generation || !connected()) return@launch
                // 长轮询与投递回执可能乱序抵达。较旧的回执不能覆盖已完成的任务。
                serial++
                val old = directory[row.id]
                if (old == null || row.seq > old.seq ||
                    row.seq == old.seq && !old.closed && (row.closed || row.status == "cancelling" && old.active)) {
                    directory[row.id] = row
                    observer.update(this@DesktopHost, old, row)
                }
                if (session == null && selected() && capture == captured) focus(row.id, false)
                else syncEvents()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val code = (e as? HostFailure)?.code ?: "protocol"
                val unknown = code in setOf("offline", "cancelled", "internal", "protocol", "unavailable")
                if (team) collaboration[owner]?.takeIf { it.turn == call.taskId }?.let {
                    if (call.method == "task.cancel") it.cancelFailed = true
                    else if (!unknown) it.failed = true
                }
                if (unknown && call.method == "task.send") {
                    if (uncertain[owner] == call.taskId) errors[owner] = "unconfirmed"
                } else {
                    uncertain.remove(owner)
                    errors[owner] = code
                }
            } finally {
                jobs.remove(owner)
                changed()
                if (generation == epoch) reload()
            }
        }
    }

    private fun target(args: Map<*, *>): DesktopSession {
        val row = checkNotNull(current)
        check(args["session"] == row.id && args["task"] == row.task && args["agent"] == row.agent)
        return row
    }

    fun act(args: Map<*, *>) {
        check(!relocating && scope.isActive && selected() && args["ticket"] == nonce)
        val op = args["op"]
        if (op == "resume") {
            resume()
            return
        }
        if (op == "refresh") {
            reconnect()
            return
        }
        check(connected())
        if (op == "care") {
            care.act(args)
            return
        }
        if (op == "new") {
            focus(null, true)
            return
        }
        if (op == "select") {
            focus(requireNotNull(args["target"] as? String), false)
            return
        }
        if (op == "create") {
            check(foreground.isEmpty())
            val agent = agents.single { it.id == args["program"] && it.available }
            submit(HostCall("session.create", JSONObject().put("workspaceId", device.workspaceId), agent.id), null)
            return
        }
        val row = checkNotNull(current)
        check(!care.writing(row.id) || op == "read")
        val page = checkNotNull(timeline)
        check(row.id == args["session"] && row.id == page.sessionId)
        if (op == "send" || op == "approve" || op == "deny" || op == "close" || op == "discardDraft") {
            check(page.showingLatest && page.seq == row.seq && (args["seq"] as? Number)?.toLong() == row.seq)
        }
        when (op) {
            "read" -> markRead(row.id, (args["seq"] as Number).toLong())
            "older" -> { page.older((args["first"] as Number).toLong()); changed() }
            "newest" -> { page.newest(); changed() }
            "draft" -> if (row.id !in jobs && row.id !in uncertain && !row.ended) draft(row.id, args["text"] as String)
            "discardDraft" -> {
                target(args)
                val previous = checkNotNull(drafts[row.id])
                check(row.ended && !row.active && row.id !in jobs && row.id !in uncertain && args["text"] == previous)
                draft(row.id,"")
                identity()
                changed()
            }
            "acknowledge" -> {
                check(row.id !in jobs && errors[row.id] == "unconfirmed")
                errors.remove(row.id)
                val missing = uncertain.remove(row.id)
                collaboration[row.id]?.takeIf { it.turn == missing }?.reviewed = true
                identity()
                changed()
            }
            "send" -> {
                target(args)
                check(!teamBusy(row)) { "协作正在使用这个工作区" }
                val text = args["text"] as String
                require(text.isNotBlank() && text.length <= 65536 && text.toByteArray().size <= 65536)
                check(!row.active && !row.ended && row.id !in uncertain && row.id !in jobs &&
                    (args["seq"] as Number).toLong() == row.seq && row.seq == page.seq)
                draft(row.id, text)
                val data = JSONObject().put("text", text).put("expectedSeq", row.seq)
                submit(HostCall("task.send", data, row.agent, row.id, randomId()), row)
            }
            "cancel" -> {
                target(args)
                check(row.active && row.status != "cancelling")
                submit(HostCall("task.cancel", agentId = row.agent, sessionId = row.id, taskId = row.task), row)
            }
            "approve", "deny" -> {
                target(args)
                val approval = checkNotNull(row.approval)
                check(args["approval"] == approval.id && page.seq == row.seq)
                val answer = JSONObject().put("approvalId", approval.id).put("decision", if (op == "approve") "allow" else "deny")
                submit(HostCall("approval.respond", answer, row.agent, row.id, row.task), row)
            }
            "close" -> {
                target(args)
                check(!row.closed && !row.active && row.id !in uncertain && !teamBusy(row))
                submit(HostCall("session.close", agentId = row.agent, sessionId = row.id), row)
            }
            else -> error("无效的电脑操作")
        }
    }

    fun groups(): List<DesktopFrame> = agents.map { agent ->
        agent.frame() + ("sessions" to directory.values.filter { it.agent == agent.id }
            .sortedByDescending { it.updated }.map { it.row(device.cwd, observer.unread(this, it)) })
    }

    fun header(): DesktopFrame = mapOf(
        "id" to key.id, "anchor" to anchor, "name" to name, "kind" to kind, "current" to selected(),
        "online" to connected(), "phase" to phase, "platform" to device.platform, "connectMs" to connectMs,
        "running" to sessions.count { it.active }, "attention" to sessions.count { it.approval != null },
        "unread" to sessions.count { observer.unread(this, it) },
        "agents" to if (connected()) groups() else emptyList<DesktopFrame>(),
    )

    fun panel(): DesktopFrame {
        val row = current
        val page = timeline
        val error = errors[foreground]
        return mapOf(
            "id" to key.id, "ticket" to nonce, "name" to name, "platform" to device.platform, "cwd" to device.cwd,
            "terminal" to (terminalPermit != null && connected()),
            "terminalCode" to if (connected()) device.deviceId.take(8) else "",
            "terminalTemporary" to (terminalPermit?.temporary == true && connected()),
            "phase" to phase, "problem" to problem, "connectMs" to connectMs, "tools" to agents.map { it.frame() },
            "care" to care.panel(), "memory" to memory, "uptime" to uptime, "permissions" to device.permissions,
            "busy" to (foreground in jobs), "error" to error?.let(::desktopProblem).orEmpty(),
            "uncertain" to (error == "unconfirmed"), "draft" to drafts[foreground].orEmpty(),
            "session" to row?.id.orEmpty(), "agent" to row?.agent.orEmpty(), "task" to row?.task.orEmpty(),
            "title" to row?.title.orEmpty(), "status" to row?.status.orEmpty(), "model" to row?.model.orEmpty(),
            "active" to (row?.active == true), "ended" to (row?.ended == true), "closed" to (row?.closed == true),
            "seq" to (row?.seq ?: 0L), "approval" to (row?.approval?.frame() ?: emptyMap<String, Any>()),
            "loaded" to (row != null && page?.seq == row.seq),
            "messages" to (page?.frame() ?: emptyMap<String, Any>()),
        )
    }

    override fun close() {
        pause()
        scope.cancel()
        drafts.clear()
        jobs.clear()
        directory.clear()
        timeline = null
    }
}

internal class DesktopFileSelection(val host: DesktopHost) {
    private val epoch = host.connectionEpoch
    private val ticket = host.ticket
    val valid get() = host.connected() && host.ticket == ticket && host.connectionEpoch == epoch
}

internal interface DesktopObserver {
    fun update(host: DesktopHost, old: DesktopSession?, row: DesktopSession) = Unit
    fun unread(host: DesktopHost, row: DesktopSession): Boolean = false
    fun read(host: DesktopHost, row: DesktopSession) = Unit

    object None : DesktopObserver
}
