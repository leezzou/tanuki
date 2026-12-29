package com.tanuki.tools

import android.app.Activity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.tanuki.TanukiApp
import com.tanuki.runtime.RecoveryMode
import com.tanuki.runtime.RemoteHostController
import com.tanuki.runtime.RemotePhase
import com.tanuki.runtime.ServiceState
import com.tanuki.runtime.localLaunchNotice
import com.tanuki.runtime.usingPhone
import com.tanuki.web.DshApiException
import com.tanuki.web.DshComposerProtocol
import com.tanuki.web.DshEndpoint
import com.tanuki.web.DshTransport
import com.tanuki.web.DshWebSocketMuxSocket
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext

/** Flutter 只持有显示数据与页面代号。主机变更时，旧页面不能操作新主机上的同名会话。 */
class ToolsBridge private constructor(
    activity: Activity, messenger: BinaryMessenger, private val transport: DshTransport,
    sshTerminalOwner: (String) -> Int?, private val dedicatedSsh: RemoteHostController?,
    private val grantTeam: TeamPromptGrant = { _, _, _ -> false }
) {
    constructor(
        activity: Activity, messenger: BinaryMessenger, transport: DshTransport,
        sshTerminalOwner: (String) -> Int? = { null },
        grantTeam: TeamPromptGrant = { _, _, _ -> false }
    ) : this(activity, messenger, transport, sshTerminalOwner, null, grantTeam)

    internal companion object {
        /** 独立 SSH 宿主只绑定构造时已验证的连接，禁止回落到应用的手机工作区或 DSH。 */
        fun forSshHost(
            activity: Activity, messenger: BinaryMessenger, transport: DshTransport,
            controller: RemoteHostController, pageScope: String
        ): ToolsBridge {
            val original = controller.ui.value.status
            require(pageScope.isNotBlank() && original.phase == RemotePhase.SSH_ONLY)
            val id = requireNotNull(original.agentConnectionId)
            return ToolsBridge(activity, messenger, transport, { candidate ->
                val host = controller.ui.value.status
                id.takeIf {
                    candidate == pageScope && host.phase == RemotePhase.SSH_ONLY && host.agentConnectionId == id &&
                        host.agentScope == original.agentScope && host.fingerprint == original.fingerprint
                }
            }, controller)
        }
    }

    private val runtime = (activity.application as TanukiApp).runtime
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val methods = MethodChannel(messenger, "tanuki/tools")
    private val events = EventChannel(messenger, "tanuki/tools/events")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pages = mutableMapOf<String, Pair<String, DshEndpoint>>()
    private var sink: EventChannel.EventSink? = null
    private var link: TerminalConnection? = null
    private var reader: Job? = null
    private val localPages = mutableSetOf<String>()
    private var local: LocalTerminal? = null
    private var feed: TerminalFeed? = null
    private var pausedDisplay: TerminalFeed? = null
    private var display: TerminalDisplay? = null
    private var owner: String? = null
    private var attachment: String? = null
    private var activeSsh: SshTerminalPages.Page? = null
    private val sshPages = SshTerminalPages(
        scope, sshTerminalOwner, dedicatedSsh?.let { it::openSshPty } ?: runtime::openSshPty
    ) { page, lost ->
        if (activeSsh === page) {
            val ticket = attachment
            detach()
            if (lost && ticket != null) sink?.success(page.disconnected(ticket))
        }
    }

    // 电脑端使用与本机终端相同的渲染通道，控制凭据和窗口生命周期各自维护。
    internal var desktopTarget: () -> com.tanuki.host.net.DesktopHost? = { null }
    private var desktopPage: DesktopPtyPage? = null
    private val desktopLifecycle = object : androidx.lifecycle.DefaultLifecycleObserver {
        override fun onPause(owner: LifecycleOwner) { desktopPage?.suspendDisplay() }
    }

    init {
        lifecycle?.addObserver(desktopLifecycle)
        scope.launch { (dedicatedSsh?.ui ?: runtime.state).collect { sshPages.prune() } }
        events.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) { sink = events }
            override fun onCancel(arguments: Any?) { sink = null; desktopPage?.suspendDisplay(); detach() }
        })
        methods.setMethodCallHandler { call, result ->
            scope.launch {
                try {
                    result.success(handle(call))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 异常原文可能包含 URL、终端命令或任务内容。
                    result.error("tools", message(e), null)
                }
            }
        }
    }

    private fun currentEndpoint(): DshEndpoint? {
        val state = runtime.state.value
        if (!runtime.cookieReady() || (!state.remote.connected &&
                (state.service != ServiceState.RUNNING || state.recovery.mode != RecoveryMode.NORMAL))) return null
        return DshEndpoint(runtime.origin ?: return null, runtime.authenticatedUrl ?: return null)
    }

    private suspend fun desktop(
        page: String, ticket: String, call: MethodCall, args: Map<*,*>,
    ): Any? {
        if (call.method == "dispose") {
            desktopPage?.takeIf { it.id == page && it.ticket == ticket }?.let {
                it.close()
                desktopPage = null
            }
            return null
        }
        val old = desktopPage
        if (call.method == "terminals" && old?.id != page) {
            check(ticket.length in 1..96 && page !in pages && page !in localPages)
            val host = desktopTarget() ?: throw Unavailable()
            val endpoint = host.openTerminal(ticket)
            old?.close()
            desktopPage = DesktopPtyPage(scope,page,ticket,endpoint,{
                desktopTarget() === host && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
            }) { frame -> sink?.success(frame) }
        }
        val active = desktopPage?.takeIf { it.id == page && it.ticket == ticket } ?: throw Unavailable()
        return active.handle(call.method,args)
    }

    private suspend fun handle(call: MethodCall): Any? {
        fun str(name: String) = requireNotNull(call.argument<String>(name))
        fun size(name: String) = requireNotNull(call.argument<Int>(name))
        val page = str("page")
        require(page.length in 1..96)
        val session = str("session")
        val phone = call.argument<Boolean>("local") == true
        val desktopScope = call.argument<String>("desktopScope")
        if (session == "desktop" || desktopScope != null || desktopPage?.id == page) {
            if (session != "desktop" || desktopScope.isNullOrBlank() || phone || dedicatedSsh != null ||
                call.argument<String>("sshScope") != null) throw Unavailable()
            return try { desktop(page,desktopScope,call,call.arguments as Map<*,*>) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { throw LocalFailure(desktopPtyError(e)) }
        }
        if (call.method != "dispose" && desktopTarget() != null) throw Unavailable()
        val sshScope = sshPages.requestScope(page, session, call.argument("sshScope"), phone,
            page in localPages || page in pages)
        if (sshScope != null) {
            if (call.method == "dispose") {
                sshPages.dispose(page, sshScope)
                return null
            }
            val binding = sshPages.bind(page, sshScope, call.method == "terminals")
            return terminalCommand(call, page, binding)
        }
        if (dedicatedSsh != null) throw SshTerminalUnavailable()
        if (call.method == "dispose") {
            pages.remove(page)
            localPages.remove(page)
            if (owner == page) detach()
            return null
        }
        if (runtime.state.value.remote.phase == RemotePhase.SSH_ONLY) throw SshTerminalUnavailable()
        require(DshComposerProtocol.validSessionId(session))
        if (phone) return terminalCommand(call, page, null)
        if (page in localPages) throw Unavailable()
        val endpoint = currentEndpoint() ?: throw Unavailable()
        val binding = session to endpoint
        if (call.method == "terminals" || call.method == "team") pages.putIfAbsent(page, binding)
        if (pages[page] != binding) throw Unavailable()
        val api = ToolsApi { method, args ->
            if (pages[page] != binding || endpoint != currentEndpoint()) throw Unavailable()
            transport.call(method, args).also {
                if (pages[page] != binding || endpoint != currentEndpoint()) throw Unavailable()
            }
        }
        val value: Any? = when (call.method) {
            "terminals" -> api.terminals(session)
            "create" -> api.create(session, size("cols"), size("rows"))
            "rename" -> api.rename(session, str("id"), str("title").trim())
            "close" -> {
                api.close(session, str("id"))
                if (owner == page && link?.id == str("id")) detach()
                Unit
            }
            "attach" -> attach(page, session, terminalId(str("id")), str("attachment"), endpoint)
            "write", "resize" -> {
                check(owner == page && str("attachment") == attachment)
                val active = checkNotNull(link)
                if (call.method == "write") {
                    active.write(str("data"), typed = call.argument<Boolean>("typed") == true)
                } else active.resize(size("cols"), size("rows"))
            }
            "team" -> api.team(session)
            "teamMode" -> api.setTeamMode(session, requireNotNull(call.argument<Boolean>("previous")))
            "history" -> api.history(session, str("child"), str("mode"))
            "prompt" -> api.prompt(session, call.argument("child"), str("delivery"), str("text").trim(), grantTeam)
            "interrupt" -> api.interrupt(session, str("child"))
            else -> throw IllegalArgumentException()
        }
        return if (value is Unit) null else value
    }

    private suspend fun terminalCommand(call: MethodCall, page: String, ssh: SshTerminalPages.Page?): Any? {
        fun str(key: String) = requireNotNull(call.argument<String>(key))
        fun size(key: String) = requireNotNull(call.argument<Int>(key))
        fun current() = ssh?.current() ?: (runtime.state.value.remote.usingPhone && page in localPages)
        fun active(ticket: String) = owner == page && activeSsh === ssh && attachment == ticket && current()
        fun publish(ticket: String, frame: Map<String, Any?>) {
            if (!active(ticket)) return
            if (ssh == null) sink?.success(frame + ("attachment" to ticket))
            else ssh.event(ticket, frame)?.let { sink?.success(it) }
        }
        if (ssh == null) {
            if (!runtime.state.value.remote.usingPhone || page in pages) throw Unavailable()
            if (call.method == "terminals") localPages.add(page)
            if (page !in localPages) throw Unavailable()
        } else if (!ssh.current()) throw SshTerminalUnavailable()
        val tabs = ssh?.tabs ?: runtime.terminals
        val result: Any? = when (call.method) {
            "terminals" -> tabs.list()
            "create" -> {
                val tab = try { tabs.create(size("cols"), size("rows")) }
                catch (e: CancellationException) { throw e }
                catch (error: Exception) {
                    if (ssh != null) {
                        if (!ssh.current()) throw SshTerminalUnavailable()
                        if (tabs.list().size >= 6) throw LocalFailure("最多打开 6 个 SSH 终端，请先关闭不用的标签。")
                        throw LocalFailure("无法打开 SSH 终端，请确认电脑允许交互式登录。")
                    }
                    error.localLaunchNotice?.let { throw LocalFailure(it) }
                    if (tabs.list().size >= 6) throw LocalFailure("最多打开 6 个本机终端，请先关闭不用的标签。")
                    if (runtime.backends.stopped) throw LocalFailure("请在运行环境中先启动本机环境。")
                    throw LocalFailure("无法启动终端，请在运行环境中检查 Ubuntu 和 Python。")
                }
                if (!current()) {
                    tabs.close(tab.id)
                    if (ssh != null) throw SshTerminalUnavailable()
                    throw Unavailable()
                }
                tab.info()
            }
            "rename" -> tabs.find(str("id")).rename(str("title").trim())
            "close" -> {
                val id = str("id")
                if (local?.id == id && activeSsh === ssh && (ssh == null || owner == page)) detach()
                tabs.close(id)
            }
            "attach", "resumeDisplay" -> {
                check(sink != null)
                val ticket = str("attachment")
                require(ticket.length in 1..192)
                val tab = tabs.find(str("id"))
                val stream = if (call.method == "resumeDisplay") {
                    // 仅同一页面在前台可以替换自己因后台超时丢失的显示连接。
                    check(lifecycle?.currentState == Lifecycle.State.RESUMED && active(str("previous")) &&
                        attachment != ticket && tab === local && feed == null)
                    tab.resumeDisplay(checkNotNull(pausedDisplay)).also { detach() }
                } else {
                    detach()
                    tab.attach()
                }
                val window = TerminalDisplay()
                display = window
                local = tab
                feed = stream
                owner = page
                attachment = ticket
                activeSsh = ssh
                reader = scope.launch {
                    var exited = false
                    var paused = false
                    try {
                        for (frame in stream) {
                            if (feed !== stream || !active(ticket)) break
                            if (!window.send(frame) { publish(ticket, it) }) {
                                // Android 进入停止状态时 Flutter 不再产生显示帧。前台超时及主动断开仍需手动重连。
                                paused = lifecycle?.currentState == Lifecycle.State.CREATED &&
                                    active(ticket) && tab.pauseDisplay(stream)
                                break
                            }
                            if (frame["writable"] == false) exited = true
                            yield()
                        }
                    } finally {
                        stream.cancel()
                        if (feed === stream) {
                            if (ssh != null && !paused) tab.pauseDisplay(stream)
                            feed = null
                            display = null
                            // 以实际送达的终态为准，不能把传输中断误判为已经完成。
                            if (paused) pausedDisplay = stream
                            if (!exited) publish(ticket, mapOf("type" to "disconnected", "displayPaused" to paused))
                        }
                    }
                }
                Unit
            }
            "displayConsumed" -> {
                // 迟到的回执不能替新连接放行，即使两者都从第一批开始。
                if (active(str("attachment")))
                    display?.consumed(requireNotNull(call.argument<Number>("displaySequence")).toLong())
                Unit
            }
            "write", "resize" -> {
                check(active(str("attachment")))
                val active = checkNotNull(local)
                val stream = checkNotNull(feed)
                if (call.method == "write") active.write(stream, str("data"))
                else active.resize(stream, size("cols"), size("rows"))
            }
            else -> throw IllegalArgumentException()
        }
        return if (result is Unit) null else result
    }

    private fun attach(page: String, session: String, id: String, ticket: String, endpoint: DshEndpoint) {
        check(sink != null)
        detach()
        owner = page
        attachment = ticket
        val active = TerminalConnection(session, id, DshWebSocketMuxSocket(), { endpoint == currentEndpoint() }) { frame ->
            withContext(Dispatchers.Main.immediate) {
                if (attachment == ticket && owner == page && endpoint == currentEndpoint()) {
                    sink?.success(frame + ("attachment" to ticket))
                }
            }
        }
        link = active
        reader = scope.launch {
            try {
                withContext(Dispatchers.IO) { active.run(endpoint.origin, terminalCookie(endpoint)) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 断开与读取失败都显式请求重连；绝不自动创建或重新输入。
            } finally {
                if (link === active) {
                    link = null
                    sink?.success(mapOf("type" to "disconnected", "attachment" to ticket))
                }
            }
        }
    }

    private fun detach() {
        if (activeSsh != null) feed?.let { local?.pauseDisplay(it) }
        activeSsh = null
        attachment = null
        owner = null
        link = null
        local = null
        pausedDisplay = null
        feed?.cancel()
        feed = null
        display = null
        reader?.cancel()
        reader = null
    }

    fun close() {
        lifecycle?.removeObserver(desktopLifecycle)
        desktopPage?.close()
        desktopPage = null
        desktopTarget = { null }
        detach()
        pages.clear()
        localPages.clear()
        sshPages.close()
        scope.cancel()
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
        sink = null
    }

    private class Unavailable : Exception()
    private class LocalFailure(val reason: String) : Exception()

    private fun message(error: Exception) = when (error) {
        is TeamPromptDenied -> if (error.child)
            "未发送。请回主对话确认模型。若成员渠道不同，请改用「委派任务」。"
            else "无法确认计费渠道，请回到主对话重新选择模型。"
        is LocalFailure -> error.reason
        is SshTerminalUnavailable -> "SSH 连接已断开或电脑已切换，请重新打开终端。"
        is Unavailable -> "当前连接不可用。请返回工作台，确认当前主机后重试。"
        is DshApiException -> when (error.code) {
            "terminal/unavailable" -> "此终端已关闭，请刷新列表。"
            "terminal/limit-reached" -> "此会话已达到终端上限，请先结束不再使用的终端。"
            "subagent/not-resumable", "subagent/unauthorized" -> "此子代理不可续聊，请刷新成员列表。"
            "subagent/parent-unavailable" -> "主会话未运行，请回到对话激活主会话。"
            "TEAM_LEAD_REQUIRED" -> "请在主对话开启或关闭共享任务板。"
            "TEAM_STATE_CORRUPT" -> "任务板暂时不可用，请刷新团队。"
            "session/not-found" -> "会话已不可用，请重新选择。"
            else -> "助手未接受请求，请检查引擎版本和插件状态。"
        }
        is IllegalArgumentException -> "参数无效，请检查后重试。"
        else -> "操作未获确认，请刷新后核对状态。"
    }
}
