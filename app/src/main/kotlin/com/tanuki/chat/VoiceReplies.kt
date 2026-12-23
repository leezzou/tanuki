package com.tanuki.chat

import com.tanuki.ui.DshNativeState
import com.tanuki.web.DshMessageRole
import kotlinx.coroutines.*

/** 官方回执只有受理状态。用官方用户行确定本轮边界，拒绝晚到的历史、占位行和别轮回复。 */
internal class DshVoiceReply(initial: DshNativeState, text: String) {
    private val session = initial.selectedId
    private val prompt = text.trim()
    private val before = maxOf(initial.selectedSession?.asOfSeq ?: -1,
        initial.messages.lastOrNull { !it.pending }?.seq ?: -1)
    private var promptSeq: Int? = null
    private var previousStream = initial.streamingText
    var answer: String? = null
        private set

    fun superseded(frame: DshNativeState): Boolean {
        if (session != frame.selectedId) return true
        if (promptSeq == null) {
            promptSeq = frame.messages.firstOrNull {
                !it.pending && it.seq > before && it.role == DshMessageRole.USER && it.text == prompt
            }?.seq
        }
        val boundary = promptSeq ?: before
        return frame.messages.any { !it.pending && it.seq > boundary && it.role == DshMessageRole.USER }
    }

    fun observe(frame: DshNativeState, stream: (String) -> Unit): Boolean {
        if (frame.sendError != null || superseded(frame)) return true
        val changed = previousStream != frame.streamingText
        previousStream = frame.streamingText
        val seq = promptSeq ?: return false
        if (frame.running && changed) stream(frame.streamingText)
        if (frame.running || frame.sending) return false
        answer = frame.messages.lastOrNull {
            !it.pending && it.seq > seq && it.role == DshMessageRole.ASSISTANT
        }?.text
        return answer != null
    }
}

/** 在主线程上交接语音轮次。听写无需等待停止确认，下一句提交必须等旧请求真正停止。 */
internal class VoiceReplies(private val scope: CoroutineScope) {
    internal class Reply {
        var stop: (suspend () -> Unit)? = null
    }

    private var current: Pair<Long, Reply>? = null
    private var turn: Job? = null
    private var stopping: Deferred<Boolean>? = null

    fun start(id: Long, failed: () -> Unit, send: suspend Reply.() -> Unit) {
        val reply = Reply()
        val previous = stopping
        current = id to reply
        turn = scope.launch {
            try {
                if (previous?.await() == false) failed()
                else reply.send()
            } finally {
                if (current?.second === reply) current = null
            }
        }
    }

    fun interrupt(id: Long) {
        val (owner, reply) = current ?: return
        if (owner != id) return
        current = null
        turn?.cancel()
        turn = null
        // 连续插话时，中间一句可能还在等上一条停止。它没有发过请求，不能再取消一次。
        val stop = reply.stop ?: return
        stopping = scope.async {
            try {
                withTimeoutOrNull(15_000) { stop(); true } ?: false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
        }
    }

    fun detach() {
        current = null
        turn?.cancel()
        turn = null
        stopping = null
    }
}
