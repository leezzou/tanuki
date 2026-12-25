package com.tanuki.relay

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.tanuki.chat.WorkbenchEngine
import com.tanuki.chat.WorkbenchFrame
import com.tanuki.ui.rememberAppearancePreferenceStore
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.UUID
import kotlinx.coroutines.*

/** 电脑会话没有手机工具通道，也不持有模型渠道、本机助手、手机环境或浏览器。 */
@Composable
internal fun DesktopSurface(
    activity: ComponentActivity, computer: DesktopConnection, slot: DesktopResumeSlot, retry: DesktopRetry,
    onChat: (RelayGateway) -> Unit,
    onBack: () -> Unit, onRetry: () -> Unit
) {
    val holder = remember(activity, computer) { WorkbenchEngine(activity) }
    val engine = holder.engine
    val appearance by rememberAppearancePreferenceStore().state.collectAsState()
    val dark = MaterialTheme.colorScheme.surface.luminance() < .5f
    val channel = remember(engine) { MethodChannel(engine.dartExecutor.binaryMessenger,"douya/desktop") }
    val screen = remember(channel) { DesktopControl(channel,computer,slot,retry,onChat,onBack,onRetry) }
    SideEffect { screen.appearance(appearance.frame() + mapOf("customTheme" to true,"dark" to dark)) }
    WorkbenchFrame(activity,holder,Modifier.fillMaxSize())
    BackHandler { screen.back() }
    DisposableEffect(screen) {
        val binding = holder.acquire()
        screen.start()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> engine.lifecycleChannel.appIsResumed()
                Lifecycle.Event.ON_PAUSE -> engine.lifecycleChannel.appIsInactive()
                Lifecycle.Event.ON_STOP -> engine.lifecycleChannel.appIsPaused()
                else -> Unit
            }
        }
        activity.lifecycle.addObserver(observer)
        engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint(
            FlutterInjector.instance().flutterLoader().findAppBundlePath(),"desktopMain"))
        onDispose {
            activity.lifecycle.removeObserver(observer)
            screen.close()
            binding.close()
            holder.close()
        }
    }
}

/** 每个桌面连接、引擎和窗口共用一个世代。所有状态变更在主线程串行，同步占用再异步等待电脑。 */
private class DesktopControl(
    private val channel: MethodChannel, private val computer: DesktopConnection, private val slot: DesktopResumeSlot,
    private val retry: DesktopRetry, private val onChat: (RelayGateway) -> Unit, private val onBack: () -> Unit, private val onRetry: () -> Unit
) {
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val generation = UUID.randomUUID().toString()
    private var revision = 0L
    private var attached = false
    private var leaving = false
    private var offline = false
    private var opening: String? = null
    private var checking = false
    private var retiring = false
    private var notice: String? = null
    private var theme: Map<String,Any?> = emptyMap()
    private var programs = emptyList<Map<String,Any?>>()
    private var chat: DesktopAgentChat? = null
    private var actions: DesktopAgentActions? = null
    private var beforeSend: DesktopAgentBookmark? = null

    private fun snapshot() = mapOf(
        "serial" to ++revision,"scope" to generation,"host" to computer.name,"appearance" to theme,
        "hostMark" to desktopPublicMark(computer.pairingId),
        "checking" to checking,"opening" to opening,"offline" to offline,"notice" to notice,
        "programs" to programs,"chat" to actions?.snapshot(),
        "previous" to if (actions == null) slot.previous()?.let {
            mapOf("agent" to it.agent.id,"cwd" to it.cwd,"model" to it.model)
        } else null
    )

    private fun changed() {
        if (attached && !leaving && work.isActive) channel.invokeMethod("state", snapshot())
    }

    fun appearance(value: Map<String,Any?>) {
        if (value == theme) return
        theme = value
        changed()
    }

    fun start() {
        channel.setMethodCallHandler(::handle)
        work.launch {
            val reason = computer.disconnected()
            // 打开和结束失败时由发起者展示更具体的错误，不让断线先覆盖它。
            if (!leaving && opening == null && !retiring) {
                offline = true
                if (actions == null) notice = notice ?: reason
                changed()
            }
        }
    }

    fun back() {
        if (!attached || leaving) return onBack()
        channel.invokeMethod("back",null,object : MethodChannel.Result {
            private fun fallback() { if (work.isActive && !leaving) onBack() }
            override fun success(result: Any?) { if (result != true) fallback() }
            override fun error(code: String, message: String?, details: Any?) = fallback()
            override fun notImplemented() = fallback()
        })
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        if (call.method == "attach" && !attached && !leaving) {
            attached = true
            result.success(snapshot())
            // 只有在断开的会话里主动点过重连，才向同一台电脑申请恢复。失败留在选择页。
            val previous = slot.previous()
            if (retry.consumeRequest(previous) && previous != null) work.launch {
                try {
                    open(previous.agent.id,previous.cwd,previous)
                } catch (e: CancellationException) {
                    if (!work.isActive) throw e
                    connectionIssue("电脑响应超时，请检查电脑上的会话")
                } catch (e: Exception) {
                    connectionIssue((e as? PairProblem)?.message ?: "无法继续上次会话，请在电脑上核对")
                }
                changed()
            }
            return
        }
        val data = call.arguments as? Map<*,*>
        if (leaving || !attached || data == null || data["scope"] != generation) {
            result.error("expired","电脑连接已经变化",null)
            return
        }
        val args = data.filterKeys { it != "scope" }
        work.launch {
            try {
                when (call.method) {
                    "disconnect", "retry" -> {
                        val reconnect = call.method == "retry"
                        pairRequire(args.isEmpty() || (reconnect && args["draft"] is String &&
                            (args.size == 1 || (args.size == 2 && args["unconfirmed"] == true))))
                        if (reconnect) {
                            pairRequire(offline)
                            if (chat != null && actions != null) {
                                val previous = slot.previous()
                                if (previous != null) retry.request(previous,args["draft"] as? String,
                                    beforeSend.takeIf { args["unconfirmed"] == true })
                            }
                        } else retry.clear()
                        leaving = true
                        result.success(null)
                        if (call.method == "retry") onRetry() else onBack()
                        return@launch
                    }
                    "probe" -> {
                        pairRequire(args.isEmpty() && idle())
                        checkPrograms()
                    }
                    "forget" -> {
                        pairRequire(args.isEmpty() && idle())
                        checking = true
                        try {
                            slot.clear()
                            retry.clear()
                            notice = null
                        } finally { checking = false }
                    }
                    "resume" -> {
                        pairRequire(args.isEmpty() && idle())
                        val previous = slot.previous() ?: throw PairProblem("上次会话已移除")
                        open(previous.agent.id,previous.cwd,previous)
                    }
                    "open" -> {
                        pairRequire(args.size == 2 && idle(),"请等待当前操作结束")
                        val agent = args["agent"] as? String ?: throw PairProblem("请先选择助手")
                        val cwd = args["cwd"] as? String ?: throw PairProblem("请输入项目目录")
                        open(agent,cwd)
                    }
                    else -> {
                        val task = actions
                        pairRequire(!retiring && !offline && task != null,"电脑会话已关闭")
                        val finish = call.method == "finish"
                        if (finish) retiring = true
                        try {
                            if (call.method == "send") beforeSend = slot.previous()
                            task!!.run(call.method,args)
                            if (finish) {
                                // 电脑确认结束后才删本地会话引用。未收到回执时仍可由用户核对原实例。
                                try { slot.clear() } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { throw PairProblem("电脑会话已结束，请重新连接后移除本机记录") }
                            }
                            if (finish && !leaving) {
                                leaving = true
                                result.success(null)
                                onBack()
                                return@launch
                            }
                        } finally { if (finish) retiring = false }
                    }
                }
                if (work.isActive && !leaving) {
                    changed()
                    result.success(null)
                }
            } catch (cancelled: CancellationException) {
                if (!work.isActive) throw cancelled
                failed(result,"电脑响应超时，请检查电脑上的会话")
            } catch (failure: Exception) {
                failed(result,(failure as? PairProblem)?.message ?: "电脑未确认这次操作，请先检查会话")
            }
        }
    }

    private fun failed(result: MethodChannel.Result, message: String) {
        if (leaving || !work.isActive) return
        connectionIssue(message)
        changed()
        result.error("desktop",message,null)
    }

    private fun connectionIssue(message: String) {
        if (!computer.usable() || chat?.state?.value?.closed == true) offline = true
        if (offline || actions == null) notice = message
    }

    private fun idle() = !offline && !checking && opening == null && actions == null && computer.usable()

    private suspend fun checkPrograms() {
        checking = true
        notice = null
        programs = emptyList()
        changed()
        try {
            // 完整版本检测只在主动点击时运行。没有安装操作或自动转到 DSH 的路径。
            programs = computer.probeAgents(full = true).map {
                mapOf("id" to it.agent.id,"state" to it.state.name,"auth" to it.auth.name,
                    "version" to it.version,"mismatch" to it.versionMismatch)
            }
        } finally { checking = false }
    }

    private suspend fun open(id: String, directory: String, previous: DesktopAgentBookmark? = null) {
        val agent = DesktopAgent.entries.firstOrNull { it.id == id }
        if (id == "dsh") pairRequire(directory.isEmpty())
        else {
            pairRequire(agent != null,"这台电脑不支持所选程序")
            pairRequire(previous != null || slot.previous() == null,"请先继续上次会话，或在电脑上结束后移除本机记录")
            DesktopAgentPolicy.directory(directory)
        }
        opening = id
        notice = null
        changed()
        try {
            if (agent == null) {
                val gateway = computer.openChat()
                if (!leaving && work.isActive) {
                    leaving = true
                    onChat(gateway)
                }
                return
            }
            val next = if (previous == null) computer.openAgent(agent,directory,slot::save)
                else computer.resumeAgent(previous,slot::save)
            if (leaving || !work.isActive) {
                next.close()
                return
            }
            chat = next
            actions = DesktopAgentActions(next,agent)
            if (previous != null) retry.restored(previous,next.restoredMessage())?.let {
                // 只有远端核对全部通过后才填回原来的输入框。后续快照不携带草稿。
                channel.invokeMethod("state",snapshot() + ("restoredDraft" to it))
            }
            work.launch {
                next.state.collect {
                    if (it.closed) offline = true
                    changed()
                }
            }
        } finally { opening = null }
    }

    fun close() {
        leaving = true
        channel.setMethodCallHandler(null)
        work.cancel()
        chat?.close()
    }
}
