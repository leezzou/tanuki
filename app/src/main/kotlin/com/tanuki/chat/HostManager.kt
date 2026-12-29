package com.tanuki.chat

import com.tanuki.tasks.TaskCenter
import com.tanuki.tasks.TaskLane
import com.tanuki.host.AndroidHost
import com.tanuki.host.PipeHost
import com.tanuki.host.HostDirectory
import com.tanuki.host.net.DesktopNetwork
import com.tanuki.host.net.desktopNetwork
import com.tanuki.host.HostKey
import com.tanuki.host.HostPage
import com.tanuki.host.SshHost
import com.tanuki.host.hostKeyOrNull
import com.tanuki.runtime.RemoteHostProfile
import com.tanuki.runtime.RemoteHostStatus
import com.tanuki.runtime.RuntimeManager
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 此处的票据仅定位界面上已展示的连接。发给 Flutter 的列表不包含主机配置或认证信息。 */
internal class HostView(
    private val manager: HostManager,
    val page: HostPage,
    val agents: AgentPool,
    val drafts: com.tanuki.ui.MemoryDshDraftStore,
    private val original: RemoteHostStatus,
) {
    private val tickets = mutableMapOf<HostManager.Target, String>()
    val revision get() = manager.revision
    val taskBoard get() = manager.tasks.state
    val dshGate get() = manager.dshGate
    fun teamFrame() = manager.teamFrame(this)
    suspend fun teamAction(args: Map<*,*>) = manager.teamAction(this,args)

    fun attachDsh(tasks: DshTasks) = manager.attachDsh(tasks)
    suspend fun taskAction(activity: android.app.Activity,args: Map<*,*>) {
        check(current())
        manager.tasks.action(activity,args) { manager.locate(this,it) }
    }
    var composer = ""
        private set

    fun current() = manager.current(page, original)
    val desktop get() = if (current()) manager.desktops?.current else null

    fun desktopAction(args: Map<*, *>) {
        check(current())
        val network = checkNotNull(manager.desktops)
        if (args["op"] == "back") {
            val active = checkNotNull(network.current)
            check(active.key.id == args["id"] && active.ticket == args["ticket"])
            network.leave()
        } else network.action(args)
    }

    fun rows(): List<Frame> {
        if (!current()) return emptyList()
        val shown = manager.devices(page)
        tickets.keys.retainAll(shown.mapTo(mutableSetOf()) { it.first })
        return shown.map { (target, item) ->
            item + ("token" to tickets.getOrPut(target) { UUID.randomUUID().toString() })
        }
    }

    fun requestComposer() {
        composer = UUID.randomUUID().toString()
        manager.changed()
    }

    fun composed() { composer = "" }

    suspend fun dispatch(disconnect: Boolean, token: String, session: String?, create: Boolean): Boolean {
        check(current())
        val target = checkNotNull(tickets.entries.singleOrNull { it.value == token }?.key)
        return manager.dispatch(this, target, disconnect, session, create)
    }
}

/** 仅在用户打开已核对的 SSH 连接时释放电脑服务的前台焦点。掉线、失败和后台重连都不能抢走对话。 */
internal fun com.tanuki.runtime.RemoteHostController.showSelectedSsh(
    page: RemoteHostStatus, leaveDesktop: () -> Unit, open: () -> Unit,
): Boolean {
    if (ui.value.status !== page || !page.sshConnected || !keeps(page)) return false
    leaveDesktop()
    open()
    return true
}

/** 应用持有进程和会话。Activity 只在前台借用对应的池，不挂住视图、登录窗口或麦克风。 */
internal class HostManager(
    private val runtime: RuntimeManager,
    private val remote: com.tanuki.runtime.RemoteHostController = runtime.remoteHost,
    private val access: com.tanuki.runtime.AgentAccess = runtime.agentAccess,
    createDesktops: ((CoroutineScope, () -> Unit) -> DesktopNetwork)? =
        { scope, changed -> desktopNetwork(runtime.context, scope, changed) },
    private val openPool: (PipeHost) -> AgentPool = { AgentPool(runtime, it.key.connectionId, host = it) },
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob(runtime.scope.coroutineContext.job) + Dispatchers.Main.immediate)
    val revision = MutableStateFlow(0L)
    private var active: HostView? = null
    private var choosing = false
    private var center: TaskCenter? = null
    private val team = TeamControl(scope, ::teamPorts, ::changed)
    private val teamHistory = TeamHistory(scope, {
        com.tanuki.runtime.AndroidKeystoreVault(AgentFiles(runtime.context))
    }, ::changed)
    val dshGate = DshSubmissionGate { team.active }
    val desktops = createDesktops?.invoke(scope, ::changed)?.also { network ->
        network.teamBusy = { computer,row -> team.active && team.occupied(computer.teamPeer(row)) }
    }
    val tasks by lazy {
        TaskCenter(runtime.context, scope, ::taskLanes) { enabled -> desktops?.observe(enabled) }.also { hub ->
            center = hub
            desktops?.onRemoved = hub::forget
            scope.launch {
                runtime.extensions.approvals.state.collect {
                    hub.changed()
                    team.refresh()
                }
            }
        }
    }
    private var selectedDsh: DshTasks? = null

    fun attachDsh(items: DshTasks): Closeable {
        selectedDsh = items
        val subscription = items.observe(scope,tasks::changed)
        return Closeable {
            subscription.cancel()
            if (selectedDsh === items) selectedDsh = null
            tasks.changed()
        }
    }
    private val phone = AndroidHost(runtime)
    private var online = emptyMap<HostKey, PipeHost>()
    private val directory = HostDirectory { key -> Seat(online.getValue(key)) }

    private inner class Seat(val host: PipeHost) : Closeable {
        val pool = openPool(host)
        val anchor = UUID.randomUUID().toString()
        val drafts = com.tanuki.ui.MemoryDshDraftStore()
        init {
            pool.teamBusy = { thread -> team.active && team.occupied(member(thread).peer) }
        }
        // 后台输出只在标题、任务状态等侧栏字段变化时刷新，不转发消息正文和草稿。
        private val watch = scope.launch {
            pool.changes.map { headline(pool) }.distinctUntilChanged().collect { changed() }
        }
        override fun close() {
            watch.cancel()
            pool.close()
        }
    }

    internal data class Target(
        val key: HostKey?,
        val profile: RemoteHostProfile? = null,
        val activity: List<String> = emptyList(),
        val desktop: String? = null,
        val focus: String? = null,
    ) {
        override fun toString() = "HostTarget(online=${key != null})"
    }

    private data class Intent(val key: HostKey, val session: String?, val create: Boolean)
    private var pending: Intent? = null

    init {
        scope.launch {
            combine(remote.activeHosts, remote.ui, runtime.state.map { it.remote }.distinctUntilChanged()) { _, _, _ -> Unit }
                .collect {
                    sync()
                    changed()
                }
        }
        scope.coroutineContext.job.invokeOnCompletion { directory.close() }
    }

    private fun sync() {
        val live = linkedMapOf<HostKey, PipeHost>(HostKey.Phone to phone)
        for (status in remote.activeHosts.value + runtime.state.value.remote) {
            val key = status.hostKeyOrNull() ?: continue
            if (key != HostKey.Phone && remote.keeps(status)) live[key] = SshHost(runtime.context, remote, access, status)
        }
        online = live
        directory.reconcile(live.keys)
    }

    fun changed() {
        revision.value++
        center?.changed()
        team.refresh()
        teamHistory.observe(team.revision, team::checkpoint)
    }

    private fun Seat.member(thread: AgentThread): TeamPort {
        val phone = host.key == HostKey.Phone
        val approval = phone && runtime.extensions.approvals.state.value[thread.id]?.get("request") != null
        return pool.teamPort(thread,host.key.id,host.name,anchor,host.connected(),approval)
    }

    private fun teamPorts(): List<TeamPort> = buildList {
        for (key in directory.keys) {
            val seat = directory.require(key)
            for (thread in seat.pool.threads) {
                if (thread.live || thread.running || thread.loading || thread.pulse != null) add(seat.member(thread))
            }
            selectedDsh?.takeIf { it.view.page.key == key }?.rows(seat.host.name,seat.anchor)
                ?.filter { it.pulse?.active == true }?.forEach { add(it.teamBlocker()) }
        }
        desktops?.all?.forEach { host ->
            for (row in host.sessions) if (!row.closed && (!row.ended || row.active)) add(host.teamPort(row))
        }
    }

    // 仅在用户打开协作页后投影回复和预览，普通聊天帧只带入口状态。
    private var teamView: HostView? = null

    // 主机名和当前页面都不能用于寻找旧会话。只有原授权、会话、助手和回合全部匹配才可跳转。
    private fun historyTarget(row: TeamEntry): TeamDestination {
        if (row.generation.isNotEmpty()) return row.resolveDesktop(desktops)
        val key = directory.keys.singleOrNull { it.id == row.host } ?: return TeamDestination("offline")
        val seat = directory.require(key)
        if (!seat.host.connected()) return TeamDestination("offline")
        val thread = seat.pool.threads.singleOrNull { it.id == row.session }
            ?: return TeamDestination("unavailable")
        if (thread.program.name != row.agent) return TeamDestination("unavailable")
        val receipt = thread.teamReceipts[row.turn] ?: return TeamDestination("unconfirmed")
        val status = if (thread.pulse?.id == row.turn) seat.member(thread).status(row.turn) else receipt
        return row.resolve(status, if (key == HostKey.Phone) "这台手机" else "SSH 主机")
    }

    private suspend fun openTeamThread(view: HostView, host: String, session: String, agent: String) {
        val lane = taskLanes().single {
            it.scope.host == host && it.scope.session == session && it.scope.agent == agent && it.online && it.canOpen
        }
        locate(view,lane)
        if (teamView === view) teamView = null
    }
    fun teamFrame(view: HostView): Frame =
        if (view === teamView) team.frame() + teamHistory.frame(::historyTarget) else mapOf("active" to team.active)

    suspend fun teamAction(view: HostView, args: Map<*,*>) {
        check(view.current() && !view.agents.relayOnly)
        when (args["op"]) {
            "openPanel" -> {
                teamHistory.open()
                check(view.current() && !view.agents.relayOnly)
                teamView = view
                changed()
            }
            "locateHistory", "forgetHistory" -> {
                check(view === teamView)
                try {
                    if (args["op"] == "forgetHistory") teamHistory.forget(args)
                    else {
                        val row = teamHistory.destination(args, ::historyTarget)
                        openTeamThread(view,row.host,row.session,row.agent)
                    }
                } finally { changed() }
            }
            "closePanel" -> if (view === teamView) {
                teamView = null
                changed()
            }
            else -> {
                check(view === teamView)
                // 回执尚未到达时会话列表可能仍显示空闲。已启动团队的停止等操作不受影响。
                if (!team.active) dshGate.checkTeamStart()
                team.action(args) { peer ->
                    openTeamThread(view,peer.host,peer.session,peer.agent)
                }
            }
        }
    }

    private fun taskLanes(): List<TaskLane> = buildList {
        val cards = runtime.extensions.approvals.state.value
        for (key in directory.keys) {
            val seat = directory.require(key)
            val host = seat.host
            val label = if (host is SshHost) remote.ui.value.profiles.firstOrNull { host.matches(it) } else null
            val name = label?.let { "${it.name} · ${host.name}" } ?: host.name
            for (thread in seat.pool.threads) {
                val request = if (key == HostKey.Phone) cards[thread.id]?.get("request") as? String else null
                add(thread.task(key.id,seat.anchor,name,host.connected(),request))
            }
            selectedDsh?.takeIf { it.view.page.key == key }?.let { addAll(it.rows(name,seat.anchor)) }
        }
        desktops?.all?.forEach { addAll(it.tasks()) }
    }

    suspend fun locate(view: HostView, lane: TaskLane) {
        check(view.current())
        val address = lane.scope
        val dest = devices(view.page).single { it.first.key?.id == address.host }.first
        val selected = address.session
        val key = checkNotNull(dest.key)
        if (dest.desktop != null) {
            val computer = checkNotNull(desktops).byAnchor(dest.desktop)
            check(computer.connected() && computer.sessions.any { it.id == selected && it.agent == address.agent })
        } else {
            val seat = directory.require(key)
            check(seat.anchor == lane.lease)
            if (address.agent == "DSH") {
                val dsh = checkNotNull(selectedDsh)
                check(dsh.view === view && dsh.controller.state.value.sessions.any { it.id == selected })
                desktops?.leave()
                view.agents.select(null)
                dsh.controller.select(selected)
                return
            }
            check(seat.pool.threads.any { it.id == selected && it.program.name == address.agent })
        }
        check(!dispatch(view,dest,false,selected,false))
    }

    fun saveDrafts() {
        for (key in directory.keys) directory.require(key).pool.flushDrafts()
    }

    fun bind(status: RemoteHostStatus): HostView {
        sync()
        val desired = status.hostKeyOrNull()
        // 连接切换的间隙没有可提交的界面。不能将原电脑上排队的操作发给本机。
        val key = desired?.takeIf { it in online } ?: HostKey.Phone
        val old = active
        if (old != null && old.current() && old.page.key == key) return old
        old?.agents?.leavePage()
        val page = directory.select(key, refresh = true)
        val seat = directory.require(key)
        val next = HostView(this, page, seat.pool, seat.drafts, status)
        teamView = null
        active = next
        applyIntent(next)
        return next
    }

    fun current(page: HostPage, original: RemoteHostStatus): Boolean {
        val current = runtime.state.value.remote
        return current === original && directory.current(page) && current.hostKeyOrNull() == page.key &&
            online[page.key]?.selected() == true
    }

    private fun applyIntent(view: HostView) {
        val pick = pending ?: return
        if (!view.current() || pick.key != view.page.key) return
        pending = null
        val session = pick.session
        if (session != null && view.agents.threads.any { it.id == session }) view.agents.select(session)
        if (pick.create) view.requestComposer()
    }

    private fun AgentThread.needsAttention() = models.blocked || trustMarker.isNotBlank()

    private fun activity(pool: AgentPool): List<String> = buildList {
        for (t in pool.threads) {
            if (t.running || t.loading || t.needsAttention()) add(t.id + ":" + t.marker)
        }
        pool.setup.active?.let { add("setup:${it.name}") }
        if (pool.rounds.active) add("team:${pool.rounds.token}")
    }

    private fun headline(pool: AgentPool): List<Any> = buildList {
        add(activity(pool))
        for (s in pool.threads) {
            add(s.id)
            add(s.title)
            add(s.running)
            add(s.loading)
            add(s.archived)
            add(s.needsAttention())
            add(s.pulse ?: "")
            add(s.activeModel)
            add(s.workspace)
            add(s.channelIssue.isNotEmpty())
            add(s.connection)
        }
    }

    private fun sessions(pool: AgentPool): List<Frame> =
        orderedThreads(pool.threads).groupBy { it.program }.map { (agent, items) ->
            mapOf("id" to agent.name, "name" to agent.title, "sessions" to items.map {
                mapOf("id" to it.id, "title" to it.title.take(180), "running" to (it.running || it.loading),
                    "attention" to it.needsAttention(), "archived" to it.archived, "model" to it.activeModel,
                    "cwd" to it.workspace)
            })
        }

    fun devices(page: HostPage): List<Pair<Target, Frame>> {
        val ui = remote.ui.value
        val busy = choosing || ui.busy || ui.pendingFingerprint != null
        val paired = ui.profiles.toMutableList()
        val desk = desktops?.current
        val focus = desk?.ticket
        val result = mutableListOf<Pair<Target, Frame>>()
        for (key in directory.keys) {
            val (pool, host) = directory.require(key).let { it.pool to it.host }
            val label = if (host !is SshHost) null else paired.firstOrNull { host.matches(it) }
            if (label != null) paired.remove(label)
            val target = Target(key, activity = activity(pool), focus = focus)
            result.add(target to mapOf(
                "id" to key.id, "anchor" to directory.require(key).anchor, "name" to (label?.let { "${it.name} · ${host.name}" } ?: host.name), "kind" to host.kind,
                "current" to (desk == null && key == page.key), "online" to host.connected(), "busy" to busy,
                "running" to pool.threads.count { it.running || it.loading } + if (pool.setup.active != null) 1 else 0,
                "attention" to pool.threads.count { it.needsAttention() },
                "agents" to if (desk == null && key == page.key) emptyList() else sessions(pool),
            ))
        }
        for (computer in desktops?.all.orEmpty()) {
            val owners = computer.sessions.filter { it.active }.map { it.id + ":" + it.task }
            val target = Target(computer.key, activity = owners + computer.phase, desktop = computer.anchor, focus = focus)
            result.add(target to (computer.header() + ("busy" to (busy || desktops?.links?.value?.editing == true))))
        }
        for (profile in paired) {
            result.add(Target(null, profile, focus = focus) to mapOf(
                "id" to "saved:${profile.id}", "name" to profile.name,
                "kind" to if (profile.config.sshOnly) "ssh" else "dsh",
                "current" to false, "online" to false, "busy" to busy,
                "running" to 0, "attention" to 0, "agents" to emptyList<Frame>(),
            ))
        }
        return result
    }

    /** 返回 true 表示需要打开现有的连接页，继续指纹核对或处理错误，不能自动批准。 */
    suspend fun dispatch(
        view: HostView, target: Target, disconnect: Boolean, session: String?, create: Boolean,
    ): Boolean {
        check(view.current() && !choosing && !remote.ui.value.busy && remote.ui.value.pendingFingerprint == null)
        require(session == null || session.isNotBlank() && !create)
        check(devices(view.page).any { it.first == target })
        val key = target.key
        if (target.desktop != null) {
            val network = checkNotNull(desktops)
            val host = network.byAnchor(target.desktop)
            check(!network.links.value.editing && host.key == key)
            if (disconnect) {
                require(session == null && !create && host.connected())
                network.pause(host.anchor)
            } else {
                if (!host.connected()) {
                    require(!create && session == null)
                    network.resume(host.anchor)
                }
                if (network.current == null) view.agents.leavePage()
                network.show(host.anchor, session, create)
            }
            return false
        }
        if (key == null) {
            require(!disconnect && !create && session == null)
            val profile = checkNotNull(target.profile)
            check(profile in remote.ui.value.profiles)
            remote.reviewProfile(profile)
            desktops?.leave()
            return true
        }
        require(!disconnect || key != HostKey.Phone && session == null && !create)
        val dest = directory.require(key)
        check(dest.host.connected() && (session == null || dest.pool.threads.any { it.id == session }))
        choosing = true
        changed()
        // 切换时源页面会被释放。连接提交与目标定位由管理器收尾，绝不在新页面重发一轮消息。
        return scope.async(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (disconnect) {
                    check(remote.disconnectConnected(checkNotNull(key.connectionId)))
                } else {
                    pending = Intent(key, session, create)
                    if (key != view.page.key) {
                        check(remote.selectConnected(view.page.key.connectionId, key.connectionId))
                    }
                    check(runtime.state.value.remote.hostKeyOrNull() == key)
                    desktops?.leave()
                    val shown = active
                    if (shown != null && shown.page.key == key) applyIntent(shown)
                }
                false
            } catch (e: Throwable) {
                pending = null
                throw e
            } finally {
                choosing = false
                changed()
            }
        }.await()
    }

    override fun close() {
        active = null
        pending = null
        desktops?.close()
        scope.cancel()
        directory.close()
    }
}
