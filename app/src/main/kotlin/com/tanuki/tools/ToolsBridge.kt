package com.tanuki.tools

import android.app.Activity
import com.tanuki.TanukiApp
import com.tanuki.runtime.RecoveryMode
import com.tanuki.runtime.ServiceState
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
class ToolsBridge(activity: Activity, messenger: BinaryMessenger, private val transport: DshTransport) {
    private val runtime = (activity.application as TanukiApp).runtime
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
    private var display: TerminalDisplay? = null
    private var owner: String? = null
    private var attachment: String? = null

    init {
        events.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) { sink = events }
            override fun onCancel(arguments: Any?) { sink = null; detach() }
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

    private suspend fun handle(call: MethodCall): Any? {
        fun str(name: String) = requireNotNull(call.argument<String>(name))
        fun size(name: String) = requireNotNull(call.argument<Int>(name))
        val page = str("page")
        if (call.method == "dispose") {
            pages.remove(page)
            localPages.remove(page)
            if (owner == page) detach()
            return null
        }
        val session = str("session")
        require(page.length in 1..96 && DshComposerProtocol.validSessionId(session))
        if (call.argument<Boolean>("local") == true) return localCommand(call, page)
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
            "prompt" -> api.prompt(session, call.argument("child"), str("delivery"), str("text").trim())
            "interrupt" -> api.interrupt(session, str("child"))
            else -> throw IllegalArgumentException()
        }
        return if (value is Unit) null else value
    }

    private suspend fun localCommand(call: MethodCall, page: String): Any? {
        fun str(key: String) = requireNotNull(call.argument<String>(key))
        fun size(key: String) = requireNotNull(call.argument<Int>(key))
        fun localHost() = runtime.state.value.remote.usingPhone && page !in pages
        if (!localHost()) throw Unavailable()
        if (call.method == "terminals") localPages.add(page)
        if (page !in localPages) throw Unavailable()
        val tabs = runtime.terminals
        val result: Any? = when (call.method) {
            "terminals" -> tabs.list()
            "create" -> {
                val tab = try { tabs.create(size("cols"), size("rows")) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (tabs.list().size >= 6) throw LocalFailure("最多打开 6 个本机终端，请先关闭不用的标签。")
                    if (runtime.backends.stopped) throw LocalFailure("请在运行环境中先启动本机环境。")
                    throw LocalFailure("无法启动终端，请在运行环境中检查 Ubuntu 和 Python。")
                }
                if (!localHost() || page !in localPages) {
                    tabs.close(tab.id)
                    throw Unavailable()
                }
                tab.info()
            }
            "rename" -> tabs.find(str("id")).rename(str("title").trim())
            "close" -> {
                val id = str("id")
                if (local?.id == id) detach()
                tabs.close(id)
            }
            "attach" -> {
                check(sink != null)
                val ticket = str("attachment")
                val tab = tabs.find(str("id"))
                detach()
                val stream = tab.attach()
                val window = TerminalDisplay()
                display = window
                local = tab
                feed = stream
                owner = page
                attachment = ticket
                reader = scope.launch {
                    var exited = false
                    try {
                        for (frame in stream) {
                            if (feed !== stream || !localHost() || page !in localPages) break
                            if (!window.send(frame) { sink?.success(it + ("attachment" to ticket)) }) break
                            if (frame["writable"] == false) exited = true
                            yield()
                        }
                    } finally {
                        stream.cancel()
                        if (feed === stream) {
                            feed = null
                            display = null
                            // 以实际送达的终态为准，不能把传输中断误判为已经完成。
                            if (!exited) sink?.success(mapOf("type" to "disconnected", "attachment" to ticket))
                        }
                    }
                }
                Unit
            }
            "displayConsumed" -> {
                // 迟到的回执不能替新连接放行，即使两者都从第一批开始。
                if (owner == page && str("attachment") == attachment)
                    display?.consumed(requireNotNull(call.argument<Number>("displaySequence")).toLong())
                Unit
            }
            "write", "resize" -> {
                check(owner == page && str("attachment") == attachment)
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
        attachment = null
        owner = null
        link = null
        local = null
        feed?.cancel()
        feed = null
        display = null
        reader?.cancel()
        reader = null
    }

    fun close() {
        detach()
        pages.clear()
        localPages.clear()
        scope.cancel()
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
        sink = null
    }

    private class Unavailable : Exception()
    private class LocalFailure(val reason: String) : Exception()

    private fun message(error: Exception) = when (error) {
        is LocalFailure -> error.reason
        is Unavailable -> "当前服务不可用或主机已切换。请确认助手正常运行，重新打开此页。"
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
