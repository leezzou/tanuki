package com.tanuki.chat

import android.content.Intent
import androidx.activity.ComponentActivity
import com.tanuki.device.PhoneControlActivity
import com.tanuki.runtime.AgentProgram
import com.tanuki.ui.*
import com.tanuki.web.DshAttachmentKind
import io.flutter.plugin.common.MethodCall
import java.net.URI
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** 语音只跟随发起时的目标和新的最终消息，迟到的识别结果及旧回复都不再朗读。 */
internal class VoiceBinding(
    activity: ComponentActivity, private val scope: CoroutineScope,
    private val dsh: DshNativeController, private val agents: AgentPool,
    emit: (Frame) -> Unit
) {
    private val replies = VoiceReplies(scope)
    val speech = SpeechCall(activity, ::onText, replies::interrupt) { frame ->
        if (frame["voice"] == "error") replies.detach()
        emit(frame)
    }
    private var target: String? = null
    private fun selected() = agents.current?.id ?: dsh.state.value.selectedId

    fun request() { target = selected() }
    fun grant(allowed: Boolean) {
        if (target == null || target != selected()) return
        if (allowed) speech.start() else speech.fail("请允许麦克风权限后重试")
    }
    fun hangup() {
        target = null
        replies.detach()
        speech.hangup()
    }
    fun interrupt() {
        val response = speech.responseId ?: return
        speech.interrupt()
        replies.interrupt(response)
    }

    private fun onText(text: String) {
        val response = speech.responseId ?: return
        val id = target ?: return
        if (id != selected()) return hangup()
        val agent = agents.current
        fun sameTarget() = selected() == id && target == id && agents.current === agent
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
    private val edit: (Int) -> Unit,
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
        val s = dsh.state.value
        val agent = agents.current
        val id = agent?.id ?: s.selectedId.orEmpty()
        // 切换会话时宿主已结束旧通话，退场中的旧页面不应再打断新会话。
        if (call.method == "hangup" && str("id") != id) return
        require(str("id") == id)
        when (call.method) {
            "phone" -> activity.startActivity(Intent(activity, PhoneControlActivity::class.java))
            "workspace", "files", "openBrowser", "settings", "storage", "maintenance", "notifications",
            "appearance", "appUpdate", "browserPrefs", "diagnostics" -> navigate(call.method)
            "hosts" -> hosts()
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
            "call" -> { require(id.isNotBlank()); voice.request(); requestVoice() }
            "hangup" -> voice.hangup()
            "mute" -> voice.speech.mute()
            "interrupt" -> voice.interrupt()
            "checkAgent", "installAgent" -> agents.prepare(AgentProgram.valueOf(str("program")), call.method == "installAgent")
            "agent" -> {
                val program = str("program")
                if (program == "DSH") {
                    require(!sshOnly)
                    agents.select(null)
                    if (!online) start() else if (s.selectedId == null) dsh.refresh()
                } else agents.start(AgentProgram.valueOf(program))
            }
            "parallel" -> {
                val targets = requireNotNull(call.argument<List<String>>("targets")).distinct()
                val prompt = str("text").trim()
                require(targets.size in 1..5 && prompt.length in 1..64000)
                val threads = targets.map { target -> agents.threads.single { it.id == target } }
                require(threads.all { it.live && !it.running && it.session != null })
                threads.forEach { agents.send(it, prompt, clearDraft = false) }
            }
            "closeAgent" -> agents.remove(agents.threads.single { it.id == str("target") })
            "resumeAgent" -> agents.connect(agents.threads.single { it.id == str("target") })
            "archiveAgent" -> agents.archive(agents.threads.single { it.id == str("target") })
            "select" -> {
                val target = str("target")
                if (agents.threads.any { it.id == target }) agents.select(target)
                else {
                    require(online && s.sessions.any { it.id == target })
                    agents.select(null)
                    dsh.select(target)
                }
            }
            "create" -> if (agent != null) agents.start(agent.program) else if (online) dsh.createSession() else start()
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
                    agent.edit = revision
                    agent.draft = text
                    agents.changed()
                } else {
                    require(id.isNotEmpty() && composer.state.value.sessionId == id)
                    edit(revision)
                    composer.updateText(text, (call.argument<Int>("cursor") ?: text.length).coerceIn(0, text.length))
                }
            }
            "send" -> {
                val text = str("text")
                require(text.length <= com.tanuki.web.DshComposerProtocol.MAX_TEXT_CHARS)
                if (agent != null) agents.send(agent, text)
                else {
                    require(online && id.isNotEmpty() && composer.state.value.sessionId == id)
                    if (text != composer.state.value.text) composer.updateText(text)
                    composer.send(if (call.argument<Boolean>("steer") == true) DshSendMode.STEER else DshSendMode.QUEUE)
                }
            }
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
