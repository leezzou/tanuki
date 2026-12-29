package com.tanuki.chat

import android.content.Intent
import androidx.activity.ComponentActivity
import com.tanuki.device.PhoneControlActivity
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.AgentUpgrade
import com.tanuki.runtime.usingPhone
import com.tanuki.runtime.operationActive
import com.tanuki.ui.*
import com.tanuki.web.DshAttachmentKind
import io.flutter.plugin.common.MethodCall
import java.net.URI
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** 手机每次启动都必须带上当时的选择，包括明确使用未绑定的 CLI。远端不能借用手机渠道。 */
internal class CliSelectionChanged : IllegalArgumentException()

internal fun requestedCliLaunch(call: MethodCall, remote: Boolean, scope: String): CliSelection? {
    val profileFields = listOf("profileId", "revision", "model")
    val sshKeyOnly = remote && AgentProgram.entries.any {
        it.requiresModelChannel && it.name == (call.argument<Any>("program") as? String)
    }
    if (sshKeyOnly || call.hasArgument("sshRevision") || call.hasArgument("sshScope")) {
        if (!sshKeyOnly || scope.isBlank() || (call.argument<Any>("sshScope") as? String) != scope ||
            listOf("apiKey", "baseUrl", "provider", "noAuth", "managed", "sessionId").any(call::hasArgument) ||
            (call.argument<Any>("sshRevision") as? String)?.matches(Regex("[A-F0-9]{32}")) != true)
            throw CliSelectionChanged()
    }
    val personal = call.hasArgument("useDefault")
    if (remote) {
        if (personal || call.hasArgument("scope") || call.hasArgument("startBoundDsh") || profileFields.any(call::hasArgument)) throw CliSelectionChanged()
        return null
    }
    fun value(key: String) = call.argument<Any>(key) as? String
    if (personal && (call.argument<Any>("useDefault") != true || profileFields.any(call::hasArgument)))
        throw CliSelectionChanged()
    return try {
        CliSelection.checked(value("scope"), scope, value("profileId").orEmpty(), value("revision"), value("model"), personal)
    } catch (_: IllegalArgumentException) {
        throw CliSelectionChanged()
    }
}

/** 语音只跟随发起时的目标和新的最终消息，迟到的识别结果及旧回复都不再朗读。 */
internal class VoiceBinding(
    private val activity: ComponentActivity, private val scope: CoroutineScope,
    private val dsh: DshNativeController, private val agents: AgentPool,
    private val authorize: suspend (String) -> Boolean,
    private val emit: (Frame) -> Unit
) {
    private val replies = VoiceReplies(scope)
    private var agentCallActive = false
    val speech = SpeechCall(activity, ::onText, replies::interrupt) { frame ->
        val phase = frame["voice"] as? String
        agentCallActive = !phase.isNullOrEmpty() && phase != "error"
        if (phase == "error") replies.detach()
        emit(frame)
    }
    private var target: String? = null
    private var voiceConnection: String? = null
    private fun selected() = agents.current?.id ?: dsh.state.value.selectedId

    private val direct = RealtimeCall(activity, scope, agents, ::selected, emit)
    private var realtime: RealtimeSelection? = null
    private var permissionPending = false
    private var approved = false

    suspend fun channels(id: String) = direct.options(id)

    fun request(option: Frame?, ask: () -> Unit) {
        check(!permissionPending && !approved && !direct.active && !agentCallActive)
        check(activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
        val pick = option?.let { check(!agents.remote); RealtimeSelection.read(it) }
        target = checkNotNull(selected())
        voiceConnection = agents.current?.connection
        realtime = pick
        permissionPending = true
        if (pick != null) emit(realtimeFrame("starting"))
        try { ask() } catch (_: Exception) {
            permissionPending = false
            hangup()
            speech.fail("无法请求麦克风权限，请检查系统设置")
        }
    }

    fun grant(allowed: Boolean) {
        if (!permissionPending) return
        permissionPending = false
        if (target == null || target != selected()) return
        if (!allowed) {
            realtime = null
            speech.fail("请允许麦克风权限后重试")
            return
        }
        // 系统权限对话框的结果可能早于 ON_RESUME 返回。
        approved = true
        resume()
    }

    fun resume() {
        if (!approved || !activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        approved = false
        val session = target ?: return
        if (session != selected() || voiceConnection != agents.current?.connection) return hangup()
        val pick = realtime
        if (pick != null) direct.start(session, pick) else speech.start()
    }

    fun pause() { if (direct.active) hangup() }
    fun hangup() {
        target = null
        voiceConnection = null
        approved = false
        realtime = null
        direct.hangup()
        replies.detach()
        speech.hangup()
    }
    fun mute() { if (realtime != null) direct.mute() else speech.mute() }
    fun interrupt() {
        if (realtime != null) return direct.interrupt()
        val response = speech.responseId ?: return
        speech.interrupt()
        replies.interrupt(response)
    }

    private fun onText(text: String) {
        val response = speech.responseId ?: return
        val id = target ?: return
        if (id != selected()) return hangup()
        val agent = agents.current
        // 相同会话内也可能更换 CLI 连接，上一模型的语音识别结果不得进入新一轮。
        if (voiceConnection != agent?.connection || agent?.models?.blocked == true) return hangup()
        fun sameTarget() = selected() == id && target == id && agents.current === agent &&
            voiceConnection == agent?.connection
        replies.start(response, { speech.fail(response, "上一轮尚未停止，本句未发送，请检查对话") }) {
            if (!sameTarget() || speech.responseId != response) return@start
            try {
                val answer = withTimeoutOrNull(180_000L) {
                    if (agent == null) {
                        val selection = dsh.selectionGeneration
                        fun sameSession() = sameTarget() && dsh.selectionGeneration == selection
                        // 先等历史加载，避免上次说过的同一句话在本轮被误认成新回显。
                        val state = dsh.state.first { !sameSession() || !it.loading }
                        if (!sameSession() || state.running || state.sending || state.stopping) return@withTimeoutOrNull null
                        // 等待模型校验时仍可打断，切换目标或撤销渠道后不得通过语音继续提交。
                        if (!authorize(id) || !sameSession() || speech.responseId != response) return@withTimeoutOrNull null
                        val reply = DshVoiceReply(state, text)
                        stop = {
                            // 发出请求到服务器确认间也可插话。待原发送结束再取消，避免停止消息先于请求到达。
                            val sent = dsh.state.first { !sameSession() || !it.sending }
                            if (sameSession() && sent.running && !sent.stopping && !reply.superseded(sent)) dsh.stop()
                            dsh.state.first { !sameSession() || (!it.running && !it.sending && !it.stopping) }
                        }
                        if (!dsh.sendVoice(id, text)) return@withTimeoutOrNull null
                        dsh.state.first { frame ->
                            !sameSession() || reply.observe(frame) { speech.stream(response, it) }
                        }
                        reply.answer
                    } else {
                        val before = agent.response
                        val sent = agents.send(agent, text, clearDraft = false)
                        val attempt = agent.attempt
                        stop = {
                            sent.join()
                            if (sameTarget() && agent.running && agent.attempt == attempt) agents.cancel(agent)
                            agents.changes.first { !agent.running || !sameTarget() || agent.attempt != attempt }
                        }
                        agents.changes.first {
                            if (agents.current === agent && agent.running && target == id) {
                                speech.stream(response, agent.stream.toString())
                            }
                            !agent.running || agents.current !== agent
                        }
                        agent.latest.takeIf { agent.response > before && agent.error.isEmpty() }
                    }
                }
                if (id != selected()) hangup()
                else if (answer.isNullOrBlank()) speech.fail(response, "未收到可朗读的回答，请检查对话")
                else speech.reply(response, answer)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { speech.fail(response, "语音消息发送失败，请检查 Agent 状态") }
        }
    }
}

internal class ChatActions(
    private val activity: ComponentActivity,
    private val dsh: DshNativeController,
    private val composer: DshComposerController,
    private val agents: AgentPool,
    private val voice: VoiceBinding,
    private val online: Boolean,
    private val sshOnly: Boolean,
    private val approve: () -> Unit,
    private val attach: (DshAttachmentKind, Boolean) -> Unit,
    private val requestVoice: () -> Unit,
    private val browser: () -> Unit,
    private val link: (String) -> Unit,
    private val hosts: () -> Unit,
    private val start: () -> Unit,
    private val navigate: (String) -> Unit
) {
    suspend fun dispatch(call: MethodCall) {
        fun str(name: String) = requireNotNull(call.argument<String>(name))
        fun customRevision(): String? {
            if (!call.hasArgument("customRevision")) return null
            require(!agents.remote && str("program") == "CUSTOM" && str("scope") == agents.scopeId)
            return str("customRevision").also { require(it.isNotBlank()) }
        }
        fun launchCli(program: AgentProgram, member: Boolean) {
            val selection = requestedCliLaunch(call, agents.remote, agents.scopeId)
            if (program.requiresModelChannel) {
                if (agents.remote) {
                    val revision = call.argument<Any>("sshRevision") as? String
                    if (revision == null || revision != agents.setup.sshRevision(program)) throw CliSelectionChanged()
                } else if (selection?.pick == null) throw CliSelectionChanged()
            }
            val personal = selection?.takeIf { it.pick == null }
            val permission = if (call.hasArgument("startBoundDsh")) {
                val generation = (call.argument<Any>("startBoundDsh") as? String)?.toLongOrNull()
                val picked = selection?.pick
                if (generation == null || generation < 0 || picked == null || picked.id != "account-${ChannelAccess.DEEPSEEK}")
                    throw CliSelectionChanged()
                DshStartPermission(program, picked, generation)
            } else null
            if (member) agents.addMember(program, selection?.pick, personal, customRevision(), permission)
            else agents.start(program, choice = selection?.pick, confirmed = personal,
                customRevision = customRevision(), permission = permission)
        }
        val s = dsh.state.value
        val agent = agents.current
        val id = agent?.id ?: s.selectedId.orEmpty()
        // 切换会话时宿主已结束旧通话，退场中的旧页面不应再打断新会话。
        if (call.method == "hangup" && str("id") != id) return
        require(str("id") == id)
        when (call.method) {
            "phone" -> activity.startActivity(Intent(activity, PhoneControlActivity::class.java))
            "workspace", "files", "openBrowser", "settings", "storage", "backups", "maintenance", "notifications",
            "appearance", "appUpdate", "browserPrefs", "diagnostics" -> navigate(call.method)
            "hosts", "relay" -> hosts()
            "browser" -> browser()
            "link" -> {
                val url = str("url")
                val uri = URI(url)
                require(uri.scheme in setOf("https", "http") && uri.host != null && uri.userInfo == null)
                link(url)
            }
            "loginCodex" -> agents.loginCodex()
            "openCodexDevice" -> {
                check(!agents.remote && agents.codexLogin == "pending" && agents.codexDeviceCode.isNotEmpty())
                val code = agents.codexDeviceCode
                AccountBrowser.open(activity, CODEX_DEVICE_URL, call.argument<Boolean>("external") == true) {
                    !agents.remote && agents.codexLogin == "pending" && agents.codexDeviceCode == code
                }
            }
            "cancelCodexLogin" -> agents.cancelCodexLogin()
            "start" -> if (!online && !sshOnly) start()
            "call" -> { require(id.isNotBlank()); voice.request(call.argument<Frame>("realtime"), requestVoice) }
            "hangup" -> voice.hangup()
            "mute" -> voice.mute()
            "interrupt" -> voice.interrupt()
            "agentInventory" -> {
                if (call.hasArgument("scope") || call.hasArgument("engine")) {
                    val runtime = (activity.application as com.tanuki.TanukiApp).runtime
                    val current = runtime.state.value
                    if (agents.remote || !current.remote.usingPhone || current.operationActive ||
                        agents.scopeId != str("scope") || agents.current != null || agents.setup.frames().isNotEmpty() ||
                        runtime.backends.stopped || !runtime.backends.picker().canInspectPhone(str("engine"))) return
                }
                agents.refreshPrograms()
            }
            "agentUpdates" -> {
                require(str("scope") == agents.scopeId)
                val only = call.argument<String>("program")?.let { AgentProgram.valueOf(it) }
                if (only != null) require(only == agent?.program && only != AgentProgram.CUSTOM)
                agents.refreshPrograms(online = true, only = only)
            }
            "updateAgent" -> agents.upgrade(AgentProgram.valueOf(str("program")),
                AgentUpgrade(str("version"), str("targetVersion")), str("scope"))
            "checkAgent", "installAgent" -> agents.prepare(AgentProgram.valueOf(str("program")), call.method == "installAgent")
            "agent" -> {
                val program = str("program")
                if (program == "DSH") {
                    require(!sshOnly)
                    agents.select(null)
                    if (!online) start() else if (s.selectedId == null) dsh.refresh()
                } else launchCli(AgentProgram.valueOf(program), member = false)
            }
            "parallelAdd" -> launchCli(AgentProgram.valueOf(str("program")), member = true)
            "parallel" -> {
                agents.rounds.start(
                    str("token"), requireNotNull(call.argument<List<String>>("targets")), str("text"), str("mode"),
                    requireNotNull(call.argument<Map<String, String>>("assignments")),
                    requireNotNull(call.argument<Map<String, String>>("connections")),
                    call.argument<String>("summaryBy"), call.argument<Boolean>("shareResults") == true
                )
                agents.changed()
            }
            "parallelStop" -> {
                agents.rounds.stop(str("roundId"))
                agents.changed()
            }
            "closeAgent" -> {
                require(str("scope") == agents.scopeId)
                agents.deleteArchive(str("target"), str("connection"))
            }
            "resumeAgent" -> agents.connect(agents.threads.single { it.id == str("target") })
            "archiveAgent", "archiveAgents" -> {
                require(str("scope") == agents.scopeId)
                val group = call.method == "archiveAgents"
                val targets = if (group) requireNotNull(call.argument<Map<String,String>>("connections"))
                    else mapOf(str("target") to str("connection"))
                agents.closeSessions(targets, allRunning = group)
            }
            "select" -> {
                val target = str("target")
                if (agents.threads.any { it.id == target }) agents.select(target)
                else {
                    require(online && s.sessions.any { it.id == target })
                    agents.select(null)
                    dsh.select(target)
                }
            }
            "create" -> if (agent != null) {
                agents.startIndependent(agent, if (call.hasArgument("review")) str("review") else null)
            } else {
                if (call.hasArgument("review")) throw CliSelectionChanged()
                if (online) dsh.createSession() else start()
            }
            "rename" -> {
                val target = str("target")
                val title = str("title").trim()
                require(title.length in 1..100)
                val thread = agents.threads.find { it.id == target }
                if (thread != null) { thread.title = title; agents.save(thread); agents.changed() }
                else {
                    require(online && s.sessions.any { it.id == target })
                    dsh.renameSession(target, title, fromList = true).getOrThrow()
                }
            }
            "edit" -> {
                val text = str("text")
                require(text.length <= com.tanuki.web.DshComposerProtocol.MAX_TEXT_CHARS)
                val revision = requireNotNull(call.argument<Int>("edit"))
                if (agent != null) {
                    agents.editDraft(agent, revision, text)
                } else {
                    require(id.isNotEmpty() && composer.state.value.sessionId == id)
                    composer.updateText(text, call.argument<Int>("cursor") ?: text.length, inputRevision = revision)
                }
            }
            "send" -> {
                val text = str("text")
                require(text.length <= com.tanuki.web.DshComposerProtocol.MAX_TEXT_CHARS)
                val effort = if (call.hasArgument("reasoningEffort") || call.hasArgument("effortMarker")) {
                    require(agent != null && !agents.remote)
                    agent.effortFor(str("effortMarker"), str("reasoningEffort"))
                } else null
                if (agent != null) {
                    if (!agents.remote) agent.models.checkSend(str("modelTicket"))
                    agents.send(agent, text, effort = effort)
                } else {
                    require(online && id.isNotEmpty() && composer.state.value.sessionId == id)
                    val ids = requireNotNull(call.argument<List<*>>("attachmentIds"))
                    check(ids == composer.state.value.attachments.map { it.id })
                    val mode = if (call.argument<Boolean>("steer") == true) DshSendMode.STEER else DshSendMode.QUEUE
                    composer.submitText(text, requireNotNull(call.argument<Int>("edit")), mode)
                }
            }
            "recoverContext" -> agents.recoverContext(requireNotNull(agent), str("marker"))
            "trustGemini" -> agents.trustGemini(requireNotNull(agent), str("marker"))
            "stop" -> if (agent != null) agents.cancel(agent) else composer.requestStop()
            "refresh" -> when {
                agent != null && !agent.live && !agent.loading -> agents.connect(agent)
                agent != null -> { agent.error = ""; agents.changed() }
                !online -> start()
                id.isEmpty() -> dsh.refresh()
                else -> dsh.openSession(id)
            }
            "viewport" -> if (agent == null) {
                val top = if (call.argument<Boolean>("reading") == true) 1 else s.messages.lastOrNull { !it.pending }?.seq
                dsh.onViewportTop(top)
            }
            else -> {
                require(online && agent == null)
                when (call.method) {
                    "manage" -> activity.startActivity(DshSessionManagerActivity.intent(activity, s.selectedId))
                    "older" -> dsh.loadOlder()
                    "approval" -> approve()
                    "dismiss" -> { composer.clearError(); composer.clearNotice(); dsh.dismissFeedback() }
                    "image", "clipboard" -> attach(DshAttachmentKind.IMAGE, call.method == "clipboard")
                    "file" -> attach(DshAttachmentKind.FILE, false)
                    "retryFile" -> composer.retryAttachment(str("file"))
                    "remove" -> composer.removeAttachment(str("file"))
                    else -> error("未知操作")
                }
            }
        }
    }
}
