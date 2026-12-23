package com.tanuki.chat

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener

/** 前台全双工通话。收音和朗读有各自的生命周期与超时，调用方在离开页面、后台或销毁时挂断。 */
class SpeechCall internal constructor(
    private val devices: SpeechDevices,
    private val onText: (String) -> Unit,
    private val onBargeIn: (Long) -> Unit,
    private val emit: (Map<String, Any?>) -> Unit
) {
    constructor(
        activity: Activity, onText: (String) -> Unit, onBargeIn: (Long) -> Unit, emit: (Map<String, Any?>) -> Unit
    ) : this(AndroidSpeechDevices(activity), onText, onBargeIn, emit)

    private val main = Handler(Looper.getMainLooper())
    private val turn = SpeechTurn()
    private val input = turn.input
    private var injectAudio = true
    private var inputTimer: Runnable? = null
    private var timer: Runnable? = null
    private var utterance: String? = null
    private var sequence = 0L

    /** 在 onText 中捕获。播报与等待之间切换时保持稳定，打断、挂断或下一轮会失效。 */
    val responseId: Long? get() = turn.responseId

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == main.looper) action() else main.post { action() }
    }

    private fun publish() {
        emit(mapOf(
            "voice" to turn.phase.key, "caption" to turn.caption, "muted" to turn.muted,
            "hearing" to input.hearing, "partial" to if (input.hearing) input.partial else "",
            "duplex" to (turn.active && input.duplex), "micLevel" to input.micLevel
        ))
    }

    private fun cancelTimer() {
        timer?.let { main.removeCallbacks(it) }
        timer = null
    }

    private fun schedule(delay: Long, action: () -> Unit) {
        cancelTimer()
        val id = turn.token
        timer = object : Runnable {
            override fun run() {
                if (timer !== this || turn.token != id) return
                timer = null
                action()
            }
        }.also { main.postDelayed(it, delay) }
    }

    private fun cancelInputTimer() {
        inputTimer?.let { main.removeCallbacks(it) }
        inputTimer = null
    }

    private fun scheduleInput(delay: Long, action: () -> Unit) {
        cancelInputTimer()
        inputTimer = object : Runnable {
            override fun run() {
                if (inputTimer !== this) return
                inputTimer = null
                if (input.allowed) action()
            }
        }.also { main.postDelayed(it, delay) }
    }

    private fun releaseRecognizer() {
        input.close()
        cancelInputTimer()
        devices.release()
    }

    private fun end(error: String?) {
        // 先使所有令牌失效，再调用系统释放资源，避免同步回调重入。
        turn.end(error)
        cancelTimer()
        utterance = null
        releaseRecognizer()
        devices.shutdown()
        publish()
    }

    private fun canRecord(): Boolean {
        if (!devices.active) {
            end(null)
            return false
        }
        if (!devices.permitted) {
            end("请在系统设置中允许使用麦克风")
            return false
        }
        return true
    }

    fun start() = onMain {
        if (turn.active || !canRecord()) return@onMain
        turn.start()
        injectAudio = true
        val id = turn.token
        publish()
        try {
            if (!devices.available) {
                end("未找到语音识别服务，请在系统设置中安装或启用")
                return@onMain
            }
            schedule(15_000) { end("系统朗读服务连接超时，请重试") }
            devices.connect { connected ->
                // 构造期间也可能收到失败通知，等字段赋值后再检查本次通话。
                main.post {
                    if (turn.token != id) return@post
                    val ok = connected && runCatching { devices.configure(progress) }.getOrDefault(false)
                    if (!ok) end("无法使用系统朗读服务，请检查默认引擎与当前语言的语音包")
                    else if (turn.ready(id)) resumeListening()
                }
            }
        } catch (_: RuntimeException) {
            end("无法连接系统语音服务，请检查设备设置")
        }
    }

    fun hangup() = onMain { end(null) }

    fun fail(message: String) = onMain { end(message.ifBlank { "语音通话已中断，请重试" }) }

    fun fail(id: Long, message: String) = onMain {
        if (turn.responseId == id) end(message.ifBlank { "语音通话已中断，请重试" })
    }

    fun mute() = onMain {
        if (!turn.active) return@onMain
        turn.mute()
        if (turn.phase == SpeechTurn.Phase.CONNECTING) publish()
        else if (turn.responseId == null) resumeListening()
        else syncInput()
    }

    fun interrupt() = onMain {
        if (turn.resume() && stopPlaying()) resumeListening()
    }

    private fun stopPlaying(): Boolean {
        cancelTimer()
        if (utterance == null) return true
        utterance = null
        input.stopped(SystemClock.elapsedRealtime())
        if (runCatching { devices.stop() }.getOrDefault(false)) return true
        end("朗读服务未能停止，已结束通话")
        return false
    }

    /** 每次传本轮当前助手消息的全量快照。空串表示流重置，不触发重新收音。 */
    fun stream(id: Long, text: String) = onMain { offer(id, text, final = false) }

    /** 历史中的最终助手消息决定最后一段，保留只传终稿的调用方式。 */
    fun reply(id: Long, text: String) = onMain { offer(id, text, final = true) }

    fun reply(text: String) = onMain { turn.responseId?.let { offer(it, text, final = true) } }

    private fun offer(id: Long, text: String, final: Boolean) {
        if (!turn.offer(id, text, final) || utterance != null) return
        speakNext()
    }

    private fun awaitResponse() {
        schedule(180_000) { end("长时间未收到新的回复，请检查对话") }
    }

    private fun speakNext() {
        val previous = turn.phase
        val step = turn.advance(minOf(TextToSpeech.getMaxSpeechInputLength(), 320))
        when (step) {
            SpeechStep.Inactive -> return
            SpeechStep.Waiting -> {
                if (previous != turn.phase) publish()
                awaitResponse()
            }
            SpeechStep.Empty -> end("没有收到可朗读的回复")
            SpeechStep.Resume -> resumeListening()
            is SpeechStep.Read -> {
                val key = "tanuki-${++sequence}"
                utterance = key
                input.playing(step.text, SystemClock.elapsedRealtime())
                publish()
                schedule(180_000) { end("朗读服务长时间没有响应") }
                if (!runCatching { devices.speak(step.text, key) }.getOrDefault(false)) {
                    end("无法朗读回复，请检查系统朗读服务")
                }
            }
        }
    }

    // TTS 在工作线程回调。逐段核对 ID，忽略停止后才到达的上一段完成或错误通知。
    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit
        override fun onDone(utteranceId: String?) = completed(utteranceId, true)
        override fun onError(utteranceId: String?) = completed(utteranceId, false)
        override fun onError(utteranceId: String?, errorCode: Int) = completed(utteranceId, false)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = completed(utteranceId, false)
        private fun completed(key: String?, ok: Boolean) {
            main.post {
                if (key == null || key != utterance || turn.phase != SpeechTurn.Phase.SPEAKING) return@post
                utterance = null
                input.stopped(SystemClock.elapsedRealtime())
                if (ok) speakNext() else end("朗读中断，请检查语音包或网络后重试")
            }
        }
    }

    private fun resumeListening() {
        cancelTimer()
        if (input.allowed) schedule(120_000) { end("长时间没有收到语音，已停止收音") }
        syncInput(if (input.duplex) 0 else 300)
    }

    private fun syncInput(delay: Long = 0) {
        if (!input.allowed) releaseRecognizer()
        else if (!devices.listening && inputTimer == null) scheduleInput(delay) { listen() }
        publish()
    }

    private fun listen() {
        if (!input.allowed || !canRecord()) return
        val id = input.open()
        try {
            val listener = Listener(id)
            scheduleInput(15_000) { listener.onError(SpeechRecognizer.ERROR_CLIENT) }
            devices.listen(listener, injectAudio, listener::level)
        } catch (_: RuntimeException) {
            if (devices.injected) fallbackFromPipe() else end("无法启动语音识别，请检查麦克风和系统识别服务")
        }
    }

    // 部分服务没有实现音频源或长会话选项，交还系统服务自行采音，逐句重启识别。
    private fun fallbackFromPipe() {
        injectAudio = false
        releaseRecognizer()
        syncInput(300)
    }

    private inner class Listener(private val id: Long) : RecognitionListener {
        private var segmented = false

        private fun ready() {
            if (!input.ready(id)) return
            cancelInputTimer()
            publish()
        }

        override fun onReadyForSpeech(params: Bundle?) = ready()
        override fun onBeginningOfSpeech() = ready()

        override fun onPartialResults(partialResults: Bundle?) {
            process(partialResults, final = false, completed = false)
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            segmented = true
            process(segmentResults, final = true, completed = false)
        }

        override fun onEndOfSegmentedSession() {
            if (!input.accepts(id)) return
            if (!segmented && devices.injected) return fallbackFromPipe()
            releaseRecognizer()
            syncInput(100)
        }

        override fun onResults(results: Bundle?) {
            // 个别服务另发分段的合并终稿。同一内容不可重复发送。
            if (segmented) onEndOfSegmentedSession()
            else process(results, final = true, completed = true)
        }

        private fun process(results: Bundle?, final: Boolean, completed: Boolean) {
            if (!input.accepts(id) || !canRecord()) return
            cancelInputTimer()
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (completed && text.isBlank()) return onError(SpeechRecognizer.ERROR_NO_MATCH)
            val heard = input.receive(id, text, final, SystemClock.elapsedRealtime())
            if (completed || !input.allowed) releaseRecognizer()
            if (heard?.interrupted != null) {
                if (!stopPlaying()) return
                try { onBargeIn(heard.interrupted) }
                catch (_: RuntimeException) { return end("无法打断之前的回答，请检查对话") }
                if (!turn.active) return
                if (!final) return resumeListening()
            }
            val sentence = heard?.sentence
            if (sentence != null && turn.responseId != null) {
                awaitResponse()
                syncInput(80)
                try { onText(sentence) }
                catch (_: RuntimeException) { end("语音消息未能发送，请重试") }
            } else syncInput(150)
        }

        override fun onError(error: Int) {
            if (!input.accepts(id)) return
            val silence = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            val conflict = error == SpeechRecognizer.ERROR_AUDIO || error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
            if (devices.injected && (conflict || silence)) return fallbackFromPipe()
            val retry = conflict && input.retry(id)
            releaseRecognizer()
            if (silence) {
                // 空闲收音总时间由单独的超时控制。等待或朗读期间的安静不应中断回答。
                syncInput(600)
                return
            }
            if (retry) {
                syncInput(1_200)
                return
            }
            if (conflict && turn.responseId != null) {
                // 系统独占音频时本通电话退回交替收音，保留正在生成或播放的内容。
                publish()
                return
            }
            end(when (error) {
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "语音服务正忙，请稍后重试"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "请在系统设置中允许麦克风权限"
                SpeechRecognizer.ERROR_AUDIO -> "无法录音，请检查麦克风是否被其他应用占用"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    "语音服务网络不可用，请检查连接后重试"
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                    "当前语言的识别服务不可用，请检查系统语音包"
                else -> "语音识别失败，请检查系统识别服务后重试"
            })
        }

        override fun onEndOfSpeech() {
            if (!input.accepts(id) || devices.injected || segmented) return
            input.paused(id)
            scheduleInput(15_000) { onError(SpeechRecognizer.ERROR_CLIENT) }
            publish()
        }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        fun level(value: Int) {
            if (input.level(id, value, SystemClock.elapsedRealtime())) publish()
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (!devices.injected) level(SpeechLevel.system(rmsdB))
        }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
