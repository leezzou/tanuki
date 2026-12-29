package com.tanuki.chat

import android.Manifest
import com.tanuki.host.net.DesktopFiles
import com.tanuki.host.net.DesktopFileSelection
import com.tanuki.host.net.DesktopNetwork
import com.tanuki.host.net.PairedDesktop
import com.tanuki.relay.DesktopRecoverySheet
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.tanuki.tools.ToolsBridge
import com.tanuki.ui.*
import com.tanuki.ui.design.TanukiDesign
import com.tanuki.web.DshAttachmentKind
import com.tanuki.runtime.usingPhone
import com.tanuki.web.DshTransport
import io.flutter.embedding.android.FlutterSurfaceView
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.platform.PlatformPlugin
import kotlinx.coroutines.*

// 账号页可能先完成本机写入，再因目录或 DSH 同步失败返回。模型列表也补查异步登录和其他窗口的写入。
private val channelActions = setOf(
    "hubBindAgent", "hubGrantModel", "hubAccess", "hubSave", "hubDelete", "hubApplyDsh", "hubRemoveDsh",
    "hubProfiles", "hubLaunchOptions", "hubCatalog", "hubSavedModels", "hubSelectModel",
)

internal suspend fun <T> withChannelRefresh(
    method: String, refresh: suspend () -> Unit, action: suspend () -> T
): T {
    if (method !in channelActions && !method.startsWith("hubDeepSeek") &&
        !method.startsWith("hubPlan") && !method.startsWith("hubAccount")) return action()
    return try { action() } finally { refresh() }
}

/** Flutter 仅挂在对话页。主机变化时销毁旧通道，附件与录音不能跨越该边界。 */
@Composable
internal fun ChatSurface(
    activity: ComponentActivity, transport: DshTransport, controller: DshNativeController,
    composer: DshComposerController, approval: DshApprovalController, agents: AgentPool,
    modifier: Modifier, host: String, online: Boolean, sshOnly: Boolean, installed: Boolean, busy: Boolean, agentReady: Boolean,
    onBrowser: () -> Unit, onLink: (String) -> Unit, onHosts: () -> Unit,
    onStart: () -> Unit, onNavigate: (String) -> Unit = {},
    hub: WorkspaceHub? = null, overview: Frame = emptyMap(), forwardIme: Boolean = false,
    retained: WorkbenchEngine? = null,
    hostView: HostView? = null,
    beforeBrowser: suspend () -> Unit = {},
    onHubCommand: (String) -> Unit = {}
) = WorkbenchViewport(activity, agents, transport, retained, modifier, hostView) { holder ->
    val engine = holder.engine
    val channel = holder.channel
    val scope = rememberCoroutineScope()
    val s by controller.state.collectAsState()
    val c by composer.state.collectAsState()
    val approvals by approval.state.collectAsState()
    val questions by approval.questions.state.collectAsState()
    val extensions = (activity.application as com.tanuki.TanukiApp).runtime.extensions
    val localCards by extensions.approvals.state.collectAsState()
    val edits by extensions.projectTools.state.collectAsState()
    val version by agents.changes.collectAsState()
    val directoryRevision = hostView?.revision?.collectAsState()?.value
    val taskBoard = hostView?.taskBoard?.collectAsState()?.value.orEmpty()
    DisposableEffect(hostView, controller, approval, online, sshOnly) {
        val subscription = if (hostView != null && online && !sshOnly)
            hostView.attachDsh(DshTasks(hostView,controller,approval)) else null
        onDispose { subscription?.close() }
    }
    val teamBoard = remember(hostView,directoryRevision) {
        if (agents.relayOnly) emptyMap() else hostView?.teamFrame().orEmpty()
    }
    val devices = remember(hostView, directoryRevision) { hostView?.rows().orEmpty() }
    val desktop = remember(hostView, directoryRevision) { hostView?.desktop?.panel().orEmpty() }
    var project by remember(hostView) { mutableStateOf<DesktopFileSelection?>(null) }
    project?.let { selection -> DesktopFiles(selection) { project = null } }
    var recovery by remember(hostView) { mutableStateOf<Pair<DesktopNetwork, PairedDesktop>?>(null) }
    recovery?.let { (network, previous) ->
        if (hostView?.desktop?.anchor == previous.anchor && network.current === hostView.desktop) {
            DesktopRecoverySheet(network, previous, { recovery = null })
        } else LaunchedEffect(previous) { recovery = null }
    }
    val opening = hostView?.composer?.takeIf { desktop.isEmpty() && devices.any { it["current"] == true && it["busy"] == false } }.orEmpty()
    val thread = remember(version) { agents.current }
    val id = thread?.id ?: s.selectedId.orEmpty()
    val connected by rememberUpdatedState(online)
    // 重连、切到别的助手以及离开后再打开同一编号，都不能让旧选模请求解锁新页面。
    fun modelSession(): (String) -> Boolean {
        val generation = controller.selectionGeneration
        return { expected ->
            connected && agents.current == null && controller.selectionGeneration == generation &&
                controller.state.value.selectedId == expected
        }
    }
    // 首帧可能先收到历史和草稿。每次切换会话独立等待模型，旧请求完成不解锁新会话。
    val localSession = thread == null && hub != null && online && id.isNotEmpty() && !agents.remote && !agents.relayOnly
    var checkingModel by remember(hub, s.selectedId, online, thread == null, localSession) {
        mutableStateOf(localSession)
    }
    LaunchedEffect(hub, s.selectedId, online, thread == null, localSession) {
        try {
            if (thread == null) hub?.refreshModel(s.selectedId.takeIf { online }, online, modelSession())
        } finally {
            checkingModel = false
        }
    }
    // 初次进入、重连或前台等待结束时补读仍可回答的问题。不开第二条事件流。
    LaunchedEffect(online, s.selectedId, s.running, thread == null, approvals.ready, questions.revision) {
        val selected = s.selectedId
        if (online && approvals.ready && thread == null && selected != null) {
            kotlinx.coroutines.delay(350)
            approval.questions.refresh(selected, transport::call)
        }
    }
    val ready = holder.ready
    var showApproval by remember(id) { mutableStateOf(false) }
    var voiceState by remember { mutableStateOf<Frame>(emptyMap()) }
    val currentHub by rememberUpdatedState(hub)
    val voice = remember {
        VoiceBinding(activity, scope, controller, agents, { session ->
            currentHub?.authorizeMessage(session, modelSession()) != false
        }) { voiceState = it }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), voice::grant)
    val reader = remember { MessageReader(activity) }
    val replies = remember { ReplyController(activity, agents, controller, transport) }
    DisposableEffect(id, desktop["id"]) { onDispose { reader.stop(); voice.hangup() } }

    var pending by remember { mutableStateOf<Pair<DshComposerSessionToken, DshAttachmentKind>?>(null) }
    fun read(uris: List<Uri>?) {
        val (token, kind) = pending ?: return
        pending = null
        if (uris?.isEmpty() == true || !composer.isCurrentSession(token)) return
        val budget = composer.state.value.readBudget(kind)
        scope.launch {
            try {
                val input = withContext(Dispatchers.IO) {
                    if (uris == null) DshAttachmentReader.readClipboard(activity, budget)
                    else DshAttachmentReader.readUris(activity, uris, kind, budget)
                }
                if (!composer.isCurrentSession(token) || agents.current != null) return@launch
                if (input.items.isNotEmpty()) {
                    if (kind == DshAttachmentKind.IMAGE) composer.addImages(input.items, token)
                    else composer.addFiles(input.items, token)
                }
                if (input.errors.isNotEmpty()) composer.showError(input.errors.joinToString("；"))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (composer.isCurrentSession(token)) composer.showError("无法读取所选附件")
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { read(it) }
    val actions by rememberUpdatedState(ChatActions(
        activity, controller, composer, agents, voice, online, sshOnly, { showApproval = true },
        attach = { kind, clipboard ->
            val token = composer.captureSessionToken()
            require(token.sessionId == controller.state.value.selectedId && token.sessionId != null)
            pending = token to kind
            if (clipboard) read(null) else picker.launch(arrayOf(if (kind == DshAttachmentKind.IMAGE) "image/*" else "*/*"))
        },
        requestVoice = {
            if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                voice.grant(true)
            } else permission.launch(Manifest.permission.RECORD_AUDIO)
        },
        onBrowser, onLink, onHosts, onStart, onNavigate
    ))

    val awaitBrowser by rememberUpdatedState(beforeBrowser)
    val hubCommand by rememberUpdatedState(onHubCommand)
    val delta = remember { ChatDeltas() }
    val dark = MaterialTheme.colorScheme.surface.luminance() < .5f
    val appearance by rememberAppearancePreferenceStore().state.collectAsState()
    val appearanceFrame = remember(appearance) { appearance.frame() }
    val history = remember(s.selectedId, s.messages, s.tools, questions.settled) {
        chatHistory(s, questions.settled)
    }
    val awaiting = remember(approvals.pending) { approvals.pending.map { it.request.sessionId }.toSet() }
    LaunchedEffect(composer, c.sessionId, awaiting) {
        c.sessionId?.let { composer.setAwaitingApproval(it, it in awaiting) }
    }
    val visibleQuestions = remember(questions.pending, id, thread == null, online, s.tools) {
        if (!online || thread != null) emptyList()
        else questions.pending.filter { it.request.session == id }.take(4).map { item ->
            val step = item.request.call?.let { call ->
                s.tools.lastOrNull { it.name == "ask_user_question" && it.callId == call }?.callSeq
            }
            if (step == null) item.view() else item.view() + ("step" to step)
        }
    }
    val sessions = remember(s.sessions, version, awaiting, questions.pending) {
        val questionsBySession = questions.pending.groupBy { it.request.session }
        orderedThreads(agents.threads).map {
            mapOf("id" to it.id, "title" to it.title, "hasDraft" to it.draft.isNotBlank(),
                "draftHint" to it.draftHint, "name" to it.program.title, "cwd" to it.workspace.ifBlank { it.program.title },
                "program" to it.program.name,
                "connection" to it.marker, "model" to it.activeModel, "error" to it.error,
                "external" to true, "live" to it.live, "preview" to it.preview,
                "running" to it.running, "pending" to it.models.blocked, "archived" to it.archived, "loading" to it.loading)
        } + s.sessions.map {
            val requests = questionsBySession[it.id].orEmpty()
            val requiresPermission = it.id in awaiting || requests.any { row ->
                row.request.items.any { item -> item.intent == "approval" }
            }
            mapOf("id" to it.id, "title" to it.displayTitle, "cwd" to it.cwd, "running" to it.running,
                "needsAnswer" to (!requiresPermission && requests.isNotEmpty()),
                "pending" to (requiresPermission || requests.isNotEmpty()))
        }
    }
    val model = if (thread == null) hub?.modelFrame(s.selectedId, checkingModel).orEmpty() else emptyMap()
    val limits by (activity.application as com.tanuki.TanukiApp).planAccounts.broker.limits.collectAsState()
    val planId = thread?.channel?.takeIf { it.plan }?.id
        ?: (model["currentProvider"] as? String)?.removePrefix("douya-")
    val frame = (thread?.frame() ?: dshFrame(s, c, approvals, history)) + voiceState + overview + appearanceFrame +
        model + mapOf(
        "team" to teamBoard, "tasks" to taskBoard, "hosts" to devices, "hostCompose" to opening, "desktop" to desktop,
        "planLimited" to (!agents.remote && planId != null && planId in limits),
        "localToolRequest" to if (agents.remote) null else thread?.id?.let { localCards[it] },
        // 不向对话、历史、日志或归档同步原文。只有用户在本机会话点开时才能单独读取。
        "projectEdit" to thread?.takeIf { !agents.remote && it.live && !it.loading }
            ?.let { session -> edits[session.id]?.takeIf { it.program == session.program.name } }
            ?.let { mapOf("id" to it.id, "project" to it.project, "path" to it.path) },
        "questions" to visibleQuestions,
        "effectiveReduceMotion" to TanukiDesign.tokens.reducedMotion,
        "readingSeq" to reader.readingSeq, "customTheme" to true, "dark" to dark, "host" to host, "sessions" to sessions,
        "remote" to agents.remote, "relayOnly" to agents.relayOnly, "codexDeviceCode" to agents.codexDeviceCode, "codexLogin" to agents.codexLogin,
        "codexInUse" to agents.codexInUse,
        "parallelRevision" to agents.rounds.revision, "parallelToken" to agents.rounds.token, "parallelRounds" to agents.rounds.frames,
        "agentReady" to agentReady, "agentBusy" to (busy && !agents.remote), "agentSetup" to agents.setup.frames(),
        "agentRuntimeIssue" to (if (agents.remote) "" else agents.setup.runtimeIssue?.name.orEmpty()),
        "agentMaintenanceBlocked" to (if (agents.remote) "" else agents.setup.maintenanceBlocked?.name.orEmpty()),
        "agentScope" to agents.scopeId, "checkingUpdates" to agents.setup.onlineCheck, "checkingAgents" to agents.setup.checking,
        "online" to online, "sshOnly" to sshOnly, "installed" to installed, "busy" to busy
    )
    // 在组合阶段订阅握手状态。仅在 SideEffect 中读取会漏发静止会话的第一帧。
    if (ready) SideEffect {
        val first = delta.initial
        val changes = delta.next(frame)
        if (changes.isNotEmpty()) channel.invokeMethod(if (first) "snapshot" else "state", changes)
        if (opening.isNotEmpty() && changes["hostCompose"] == opening) hostView?.composed()
    }
    // 输入法动画只改变 Flutter 内部可用高度。原生表面不随输入法逐帧申请新的缓冲区。
    // 单独传像素，不重新投影历史、草稿或协作状态。系统已负责缩窗的独立 Activity 不重复扣减。
    if (ready && forwardIme) {
        val keyboard = WindowInsets.ime
        val system = WindowInsets.navigationBars
        val density = LocalDensity.current
        LaunchedEffect(channel, keyboard, system, density) {
            snapshotFlow { (keyboard.getBottom(density) - system.getBottom(density)).coerceAtLeast(0) }
                .collect { channel.invokeMethod("keyboardPixels", it) }
        }
    }
    val terminalOwner by rememberUpdatedState(hostView)
    DisposableEffect(engine) {
        val lifecycleState = activity.lifecycle.currentStateFlow
        val grantWindow = ModelGrantWindow(
            { lifecycleState.value == Lifecycle.State.RESUMED }, { controller.selectionGeneration }
        )
        val connection = holder.acquire()
        val tools = if (agents.relayOnly) null else ToolsBridge(
            activity, engine.dartExecutor.binaryMessenger, transport, agents::sshTerminalOwner,
            grantTeam = { session, child, submit ->
                currentHub?.submitTeam(session, child, modelSession(), submit) == true
            }
        )
        tools?.desktopTarget = { terminalOwner?.desktop }
        val login = if (!agents.remote) CliLoginTerminal((activity.application as com.tanuki.TanukiApp).runtime,
            engine.dartExecutor.binaryMessenger) else null
        channel.setMethodCallHandler { call, result ->
            // 在收到确认时绑定当前窗口，不能等到协程真正开始执行时重新取归属。
            val grantCurrent = if (call.method == "hubGrantModel" || call.method == "hubChannelUsage" ||
                call.method == "hubModelSpec" || call.method == "hubSetModelSpec")
                grantWindow.capture(agents.browserWindow()) else null
            if (call.method == "ready") {
                holder.ready = true
                result.success(null)
            } else scope.launch {
                try {
                    if (agents.relayOnly) require(relayChatAction(call.method))
                    check(hostView?.current() != false)
                    // 立即告知用户并保留输入。异步准备后，真正投递仍由同一入口复核。
                    if (agents.current == null && call.method in setOf("send", "retryReply", "forkReply"))
                        hostView?.dshGate?.checkAvailable()
                    if (hostView?.desktop != null) {
                        // 客户端仍可能收到旧对话的异步操作。不能在电脑面板里借用上一页的渠道或权限。
                        check(call.method in setOf("team", "tasks", "desktop", "hostPick", "hostDisconnect", "hosts", "settings", "appUpdate", "link"))
                    }
                    if (call.method == "team") {
                        checkNotNull(hostView).teamAction(call.arguments as Map<*,*>)
                        result.success(null)
                    } else if (call.method == "tasks") {
                        checkNotNull(hostView).taskAction(activity,call.arguments as Map<*,*>)
                        result.success(null)
                    } else if (call.method == "desktop") {
                        val view = checkNotNull(hostView)
                        val args = call.arguments as Map<*, *>
                        if (args["op"] == "files") {
                            check(project == null && recovery == null)
                            project = checkNotNull(view.desktop).openFiles(args)
                        } else if (args["op"] == "recover") {
                            check(project == null && recovery == null)
                            val network = checkNotNull((activity.application as com.tanuki.TanukiApp).runtime.hosts.desktops)
                            check(network.current === view.desktop)
                            recovery = network to network.recoveryTarget(args)
                        } else view.desktopAction(args)
                        result.success(null)
                    } else if (call.method == "hostPick" || call.method == "hostDisconnect") {
                        val view = checkNotNull(hostView)
                        val show = view.dispatch(call.method == "hostDisconnect", requireNotNull(call.argument("token")),
                            call.argument("session"), call.argument<Boolean>("newChat") == true)
                        if (show && view.current()) onHosts()
                        result.success(null)
                    } else if (call.method == "questionReply") {
                        val selected = requireNotNull(call.argument<String>("id"))
                        approval.questions.reply(
                            selected, requireNotNull(call.argument<String>("key")),
                            requireNotNull(call.argument<List<*>>("answers")),
                            requireNotNull(call.argument<Boolean>("decline")),
                            requireNotNull(call.argument<Boolean>("confirmed")), transport::call,
                        ) {
                            connected && agents.current == null && controller.state.value.selectedId == selected &&
                                activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                        }
                        result.success(true)
                    } else if (call.method in setOf("send","retryReply","forkReply") &&
                        hub?.authorizeMessage(call.argument("id"), modelSession()) == false) {
                        result.error("channel_unavailable","请检查当前渠道，重新选择本轮模型",null)
                    } else if (call.method == "forkReply" || call.method == "retryReply" || call.method == "shareReply") {
                        result.success(replies.handle(call, connected))
                    } else if (call.method == "voiceChannels") {
                        result.success(voice.channels(requireNotNull(call.argument<String>("id"))))
                    } else if (call.method == "readAloud" || call.method == "stopReading") {
                        val current = agents.current
                        val snapshot = controller.state.value
                        require(call.argument<String>("id") == (current?.id ?: snapshot.selectedId))
                        if (call.method == "stopReading") reader.stop() else {
                            check(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                            val seq = requireNotNull(call.argument<Int>("seq"))
                            // 从当前会话回读回复，避免朗读已切换窗口或旧会话的内容。
                            val message = (current?.history ?: chatHistory(snapshot)).first {
                                it["seq"] == seq && it["user"] != true && it["text"] is String
                            }
                            voice.hangup()
                            reader.start(seq, message["text"] as String)
                        }
                        result.success(null)
                    } else if (call.method.startsWith("hub")) {
                        val selected = controller.state.value.selectedId
                        require(call.argument<String>("id") == (agents.current?.id ?: selected.orEmpty()))
                        val response = withChannelRefresh(call.method, agents::refreshChannels) {
                            checkNotNull(hub).handle(call, selected.takeIf { connected }, hubCommand, modelSession(),
                                grantCurrent = grantCurrent, permissionAvailable = {
                                val active = controller.state.value
                                connected && agents.current == null && active.selectedId == selected &&
                                    !active.running && !active.sending && !active.stopping && !active.loading
                            })
                        }
                        result.success(response)
                    } else {
                        if (call.method == "call") reader.stop()
                        val finishGuide = call.method == "agent" && call.argument<Boolean>("finishGuide") == true
                        if (finishGuide) require(!agents.remote && (activity.application as com.tanuki.TanukiApp).runtime.state.value.remote.usingPhone)
                        // 冷启动只等待准备，不暂存或重放链接。会话和地址仍由分发器在等待后验证。
                        if (call.method == "link" || call.method == "browser") awaitBrowser()
                        check(hostView?.current() != false)
                        actions.dispatch(call)
                        // 会话在此处已切换，新编号下一帧才抵达 Flutter。只在创建成功后原子退出引导。
                        if (finishGuide) hubCommand("hubDone")
                        result.success(null)
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: DshSubmissionConflict) {
                    result.error("chat", e.message, null)
                } catch (_: DshSelectionChanged) {
                    result.error("channel_changed", "渠道已变更，请重新选择模型", null)
                } catch (e: CliStartRequired) {
                    result.error("confirm_cli_channel", "请确认本次新对话使用的渠道", e.prompt)
                } catch (_: CliServiceUnavailable) {
                    result.error("cli_local_account", DSH_SIGN_IN_NEEDED, null)
                } catch (_: CliSelectionChanged) {
                    result.error("channel_changed", "无法确认原渠道，请重新选择助手和模型", null)
                } catch (e: ModelCatalogHttpError) {
                    result.error("chat", e.message, null)
                } catch (_: Exception) {
                    val message = when (call.method) {
                        "team" -> "协作成员、授权或工作区已变化，请重新选择并预览"
                        "tasks" -> "任务状态已变化，请返回任务中心重新选择"
                        "desktop", "hostPick", "hostDisconnect" -> "设备状态已变化，请重新选择"
                        "loginCodex" -> if (agents.codexInUse) "请先结束本机 Codex 会话并保留历史，再登录" else "请等待安装或授权结束后重试"
                        "send" -> "消息未发出，请检查连接和输入长度"
                        "trustGemini" -> "本次请求已失效，请检查 Gemini 会话或等待协作结束"
                        "recoverContext" -> "无法新建对话，请检查当前渠道和会话数量"
                        "shareReply" -> "无法分享这条回答，请尝试复制"
                        "forkReply" -> "无法创建分支，请检查连接、对话长度和空闲会话名额"
                        "retryReply" -> "未能重发，请检查这条消息和对话状态"
                        "checkAgent", "installAgent" -> "请先完成检测，安装前关闭同名 Agent"
                        "agentUpdates", "updateAgent" -> "版本或主机已变化，请重新检查更新"
                        "archiveAgent", "archiveAgents", "closeAgent" -> "会话已变化，请重新确认"
                        "agent", "create" -> "无法新建，请检查环境或关闭闲置的 Agent 会话"
                        "link" -> "无法在浏览器中打开这个链接"
                        "hubPermissions" -> "暂时无法读取权限，请检查主机连接和会话状态"
                        "hubSelectPermission" -> "权限状态有变化或主机未确认，请重新查看"
                        "questionReply" -> "提问状态已变化或未收到确认，请查看当前会话"
                        "hubModels", "hubSavedModels" -> "无法获取模型，请检查地址、协议和密钥"
                        "hubSave" -> "保存失败，请检查名称和模型 ID。更换地址或供应商需重新输入密钥"
                        "hubModelSpec", "hubSetModelSpec" -> "本机模型设置不可用，请重新打开模型详情"
                        "hubChannelUsage" -> "无法读取本机用量，请刷新渠道后重试"
                        "hubGrantModel" -> "未能分配模型，请刷新账号并核对原渠道和可用模型"
                        "hubDelete", "hubAccess" -> "渠道已变化或无法保存，请重新核对渠道"
                        "hubRemoveDsh" -> "未移除渠道，请核对当前配置和本机 DSH 连接"
                        "hubApplyDsh" -> "未能同步，请打开本机 DSH 对话并检查渠道设置"
                        else -> "操作未完成，请检查当前会话与连接"
                    }
                    result.error("chat", message, null)
                }
            }
        }
        if (!engine.dartExecutor.isExecutingDart) {
            engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
        } else if (!holder.ready) {
            // 冷启动首帧前被通知导航打断时，重新对齐已经启动的 Dart 通道。
            channel.invokeMethod("rebind", null, object : MethodChannel.Result {
                override fun success(result: Any?) { if (result == true) holder.ready = true }
                override fun error(code: String, message: String?, details: Any?) = Unit
                override fun notImplemented() = Unit
            })
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> { engine.lifecycleChannel.appIsResumed(); voice.resume() }
                Lifecycle.Event.ON_PAUSE -> {
                    grantWindow.invalidate()
                    hub?.dismissRecovery()
                    voice.pause()
                    engine.lifecycleChannel.appIsInactive()
                }
                Lifecycle.Event.ON_STOP -> {
                    reader.stop()
                    voice.hangup()
                    engine.lifecycleChannel.appIsPaused()
                }
                else -> Unit
            }
        }
        activity.lifecycle.addObserver(observer)
        val back = object : OnBackPressedCallback(true) {
            private var disposed = false
            fun release() { disposed = true; remove() }
            private fun parent() {
                if (disposed) return
                isEnabled = false
                try {
                    activity.onBackPressedDispatcher.onBackPressed()
                } finally {
                    isEnabled = true
                }
            }
            override fun handleOnBackPressed() {
                // 回调在首帧之前就会安装，按键到达时再读取当前握手结果。
                if (!holder.ready) return parent()
                channel.invokeMethod("back", null, object : MethodChannel.Result {
                    override fun success(result: Any?) { if (result != true) parent() }
                    override fun error(code: String, message: String?, details: Any?) = parent()
                    override fun notImplemented() = parent()
                })
            }
        }
        activity.onBackPressedDispatcher.addCallback(activity, back)
        onDispose {
            grantWindow.invalidate()
            back.release()
            hub?.dismissRecovery()
            activity.lifecycle.removeObserver(observer)
            channel.setMethodCallHandler(null)
            login?.close()
            tools?.close()
            connection.close()
        }
    }
    if (showApproval) DshApprovalSheet(
        true, { showApproval = false }, approvals, s.selectedId, approval::answer, approval::retry,
        approval::clearRemembered, s.selectedSession?.displayTitle, approval::forgetRemembered, approval::dismissNotice
    )
}

/**
 * 工作台的画面绑定 Flutter 引擎，工具、语音和消息绑定到具体连接。
 * 本机服务就绪时仅更换连接，保持 SurfaceView 与输入法窗口不变。
 * 切换主机仍换用独立引擎，离开原生聊天页时立即分离视图。
 */
@Composable
private fun WorkbenchViewport(
    activity: ComponentActivity,
    agents: AgentPool,
    transport: DshTransport,
    retained: WorkbenchEngine?,
    modifier: Modifier,
    hostView: HostView?,
    bind: @Composable (WorkbenchEngine) -> Unit,
) {
    val holder = retained ?: rememberWorkbenchEngine(activity, agents, transport)
    WorkbenchFrame(activity, holder, modifier)
    // 连接失败返回本机时引擎可以复用。旧页面的监听和协程必须一起释放，避免操作落在过期的主机身份上。
    key(holder, transport, agents, hostView) { bind(holder) }
}

/** 画面与协议分离。电脑会话复用绘制和输入栈，保留各自的引擎及原生通道。 */
@Composable
internal fun WorkbenchFrame(activity: ComponentActivity, holder: WorkbenchEngine, modifier: Modifier) {
    val engine = holder.engine
    // 主机切换使用独立的绘制表面，同一主机的本机服务重连仍复用原视图。
    key(holder) {
        val view = remember(activity) { FlutterView(activity, FlutterSurfaceView(activity)) }
        AndroidView(factory = { view }, modifier = modifier)
        DisposableEffect(engine, view) {
            val binding = holder.acquire()
            val platform = PlatformPlugin(activity, engine.platformChannel)
            view.attachToFlutterEngine(engine)
            onDispose {
                if (holder.ready) holder.channel.invokeMethod("covered", null)
                platform.destroy()
                engine.lifecycleChannel.appIsInactive()
                engine.lifecycleChannel.appIsPaused()
                view.detachFromFlutterEngine()
                binding.close()
            }
        }
    }
}
