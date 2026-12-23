package com.tanuki.chat

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** 前台分轮通话。识别和朗读不重叠，调用方在离开页面、转入后台或销毁时挂断。 */
class SpeechCall(
    private val activity: Activity,
    private val onText: (String) -> Unit,
    private val emit: (Map<String, Any?>) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val turn = SpeechTurn()
    private var recognizer: SpeechRecognizer? = null
    private var speaker: TextToSpeech? = null
    private var timer: Runnable? = null
    private var utterance: String? = null
    private var sequence = 0L

    /** 在 onText 中捕获。播报与等待之间切换时保持稳定，打断、挂断或下一轮会失效。 */
    val responseId: Long? get() = turn.responseId

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == main.looper) action() else main.post { action() }
    }

    private fun publish() {
        emit(mapOf("voice" to turn.phase.key, "caption" to turn.caption, "muted" to turn.muted))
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

    private fun releaseRecognizer() {
        val old = recognizer ?: return
        recognizer = null
        runCatching { old.cancel() }
        runCatching { old.destroy() }
    }

    private fun end(error: String?) {
        // 先使所有令牌失效，再调用系统释放资源，避免同步回调重入。
        turn.end(error)
        cancelTimer()
        utterance = null
        releaseRecognizer()
        val old = speaker
        speaker = null
        runCatching { old?.stop() }
        runCatching { old?.shutdown() }
        publish()
    }

    private fun canRecord(): Boolean {
        if (activity.isFinishing || activity.isDestroyed) {
            end(null)
            return false
        }
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            end("请在系统设置中允许使用麦克风")
            return false
        }
        return true
    }

    fun start() = onMain {
        if (turn.active || !canRecord()) return@onMain
        turn.start()
        val id = turn.token
        publish()
        try {
            if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
                end("未找到语音识别服务，请在系统设置中安装或启用")
                return@onMain
            }
            schedule(15_000) { end("系统朗读服务连接超时，请重试") }
            speaker = TextToSpeech(activity.applicationContext) { status ->
                // 构造期间也可能收到失败通知，等字段赋值后再检查本次通话。
                main.post {
                    if (turn.token != id) return@post
                    val ok = runCatching {
                        val engine = speaker ?: return@runCatching false
                        status == TextToSpeech.SUCCESS &&
                            engine.setLanguage(Locale.getDefault()) >= TextToSpeech.LANG_AVAILABLE &&
                            engine.setOnUtteranceProgressListener(progress) == TextToSpeech.SUCCESS
                    }.getOrDefault(false)
                    if (!ok) end("无法使用系统朗读服务，请检查默认引擎与当前语言的语音包")
                    else if (turn.ready(id)) prepareListening(0)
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
        val old = turn.token
        turn.mute()
        if (turn.token != old) prepareListening(100) else publish()
    }

    fun interrupt() = onMain {
        val wasSpeaking = turn.phase == SpeechTurn.Phase.SPEAKING
        if (!turn.resume()) return@onMain
        utterance = null
        if (wasSpeaking && runCatching { speaker?.stop() }.getOrNull() != TextToSpeech.SUCCESS) {
            end("朗读服务未能停止，已结束通话")
        } else prepareListening(300)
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
            SpeechStep.Resume -> prepareListening(300)
            is SpeechStep.Read -> {
                val key = "tanuki-${++sequence}"
                utterance = key
                publish()
                schedule(180_000) { end("朗读服务长时间没有响应") }
                val result = runCatching {
                    speaker?.speak(step.text, TextToSpeech.QUEUE_FLUSH, null, key)
                }.getOrNull()
                if (result != TextToSpeech.SUCCESS) end("无法朗读回复，请检查系统朗读服务")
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
                if (ok) speakNext() else end("朗读中断，请检查语音包或网络后重试")
            }
        }
    }

    private fun prepareListening(delay: Long) {
        cancelTimer()
        releaseRecognizer()
        publish()
        val id = turn.token
        if (turn.accepts(id)) schedule(delay) { listen(id) }
    }

    private fun listen(id: Long) {
        if (!turn.accepts(id) || !canRecord()) return
        try {
            val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            val service = SpeechRecognizer.createSpeechRecognizer(activity)
            recognizer = service
            service.setRecognitionListener(Listener(id))
            schedule(60_000) { end("识别服务长时间没有响应，请重试") }
            service.startListening(request)
        } catch (_: RuntimeException) {
            end("无法启动语音识别，请检查麦克风和系统识别服务")
        }
    }

    private inner class Listener(private val id: Long) : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (turn.hearing(id)) publish()
        }

        override fun onBeginningOfSpeech() {
            if (turn.hearing(id)) publish()
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!turn.accepts(id)) return
            val text = partialResults.sentence()
            if (text.isNotBlank() && turn.hearing(id, text)) publish()
        }

        override fun onResults(results: Bundle?) {
            if (!turn.accepts(id) || !canRecord()) return
            val text = turn.finish(id, results.sentence()) ?: return onError(SpeechRecognizer.ERROR_NO_MATCH)
            cancelTimer()
            releaseRecognizer()
            publish()
            if (turn.phase == SpeechTurn.Phase.WAITING) {
                awaitResponse()
                try { onText(text) }
                catch (_: RuntimeException) { end("语音消息未能发送，请重试") }
            }
        }

        override fun onError(error: Int) {
            if (!turn.accepts(id)) return
            val silence = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            val busy = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
            if ((silence || busy) && turn.retry(id)) {
                prepareListening(if (busy) 1200 else 650)
                return
            }
            end(when {
                silence -> "未听清语音，已暂停收音。请靠近麦克风后重试"
                busy -> "语音服务正忙，请稍后重试"
                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "请在系统设置中允许麦克风权限"
                error == SpeechRecognizer.ERROR_AUDIO -> "无法录音，请检查麦克风是否被其他应用占用"
                error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    "语音服务网络不可用，请检查连接后重试"
                error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                    "当前语言的识别服务不可用，请检查系统语音包"
                else -> "语音识别失败，请检查系统识别服务后重试"
            })
        }

        private fun Bundle?.sentence() = this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim().orEmpty()

        override fun onEndOfSpeech() = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
