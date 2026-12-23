package com.tanuki.chat

import android.content.Intent
import androidx.activity.ComponentActivity
import com.tanuki.device.PhoneControlActivity
import com.tanuki.runtime.AgentProgram
import com.tanuki.ui.*
import com.tanuki.web.DshAttachmentKind
import com.tanuki.web.DshMessageRole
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
    val speech = SpeechCall(activity, ::onText, emit)
    private var turn: Job? = null
    private var target: String? = null
    private fun selected() = agents.current?.id ?: dsh.state.value.selectedId

    fun request() { target = selected() }
    fun grant(allowed: Boolean) {
        if (target == null || target != selected()) return
        if (allowed) speech.start() else speech.fail("请允许麦克风权限后重试")
    }
    fun hangup() {
        target = null
        turn?.cancel()
        turn = null
        speech.hangup()
    }
    suspend fun interrupt() {
        val waiting = turn?.isActive == true && target == selected()
        turn?.cancel()
        turn = null
        speech.interrupt()
        if (waiting) agents.current?.let { agents.cancel(it) } ?: dsh.stop()
    }

    private fun onText(text: String) {
        val response = speech.responseId ?: return
        val id = target ?: return
        if (id != selected()) return hangup()
        val agent = agents.current
        turn = scope.launch {
            try {
                val answer = withTimeoutOrNull(180_000L) {
                    if (agent == null) {
                        val state = dsh.state.value
                        val before = state.messages.maxOfOrNull { it.seq } ?: 0
                        if (state.running || state.sending) return@withTimeoutOrNull null
                        if (selected() != id || target != id || !dsh.sendVoice(id, text)) return@withTimeoutOrNull null
                        var fresh = state.streamingText.isEmpty()
                        val done = dsh.state.first { frame ->
                            if (frame.streamingText != state.streamingText) fresh = true
                            if (fresh && frame.selectedId == id && frame.running && target == id) {
                                speech.stream(response, frame.streamingText)
                            }
                            frame.selectedId != id || frame.sendError != null || (!frame.running && !frame.sending &&
                                frame.messages.any { it.seq > before && it.role == DshMessageRole.ASSISTANT })
                        }
                        done.messages.lastOrNull { it.seq > before && it.role == DshMessageRole.ASSISTANT }?.text
                    } else {
                        val before = agent.response
                        agents.send(agent, text, clearDraft = false)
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
    private val official: () -> Unit,
    private val start: () -> Unit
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
            "hosts" -> hosts()
            "browser" -> browser()
            "link" -> {
                val url = str("url")
                val uri = URI(url)
                require(uri.scheme in setOf("https", "http") && uri.host != null && uri.userInfo == null)
                link(url)
            }
            "official" -> if (!sshOnly) official()
            "start" -> if (!online && !sshOnly) start()
            "call" -> { require(id.isNotBlank()); voice.request(); requestVoice() }
            "hangup" -> voice.hangup()
            "mute" -> voice.speech.mute()
            "interrupt" -> voice.interrupt()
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
            "permission" -> agents.answer(requireNotNull(agent), str("request"), call.argument<String>("option"))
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
                if (thread != null) { thread.title = title; agents.changed() }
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
                agent != null && !agent.live && !agent.loading -> {
                    // 重新连接会创建新的 ACP 上下文。仅清除从未建立、无消息也无草稿的占位。
                    if (agent.history.isEmpty() && agent.draft.isEmpty()) agents.remove(agent)
                    agents.start(agent.program, agent.draft)
                }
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
