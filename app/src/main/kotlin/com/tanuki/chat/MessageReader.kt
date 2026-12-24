package com.tanuki.chat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 只朗读用户点选的回复。与通话分开，不申请麦克风权限，不启动识别。 */
internal class MessageReader(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var generation = 0L
    var readingSeq by mutableStateOf<Int?>(null)
        private set

    fun stop() {
        generation++
        readingSeq = null
        main.removeCallbacksAndMessages(null)
        engine?.let { service ->
            runCatching { service.stop() }
            runCatching { service.shutdown() }
        }
        engine = null
    }

    private fun fail(version: Long) {
        if (version != generation) return
        stop()
        Toast.makeText(app, "无法朗读，请检查系统文字转语音引擎和语音包", Toast.LENGTH_LONG).show()
    }

    fun start(seq: Int, text: String) {
        require(text.isNotBlank())
        stop()
        val version = generation
        readingSeq = seq
        val parts = readingParts(text, TextToSpeech.getMaxSpeechInputLength())
        var index = 0
        fun next() {
            if (generation != version) return
            if (index >= parts.size) return stop()
            val status = runCatching {
                engine?.speak(parts[index], TextToSpeech.QUEUE_ADD, null, "reply-$version-$index")
            }.getOrNull()
            if (status != TextToSpeech.SUCCESS) fail(version)
        }
        val timeout = Runnable { fail(version) }
        main.postDelayed(timeout, 15_000L)
        try {
            engine = TextToSpeech(app) { status ->
                main.post {
                    if (version != generation) return@post
                    main.removeCallbacks(timeout)
                    val service = engine
                    if (status != TextToSpeech.SUCCESS || service == null) {
                        fail(version)
                        return@post
                    }
                    val registered = runCatching { service.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) {
                            main.post {
                                if (version == generation && utteranceId == "reply-$version-$index") {
                                    index++
                                    next()
                                }
                            }
                        }
                        override fun onStop(utteranceId: String?, interrupted: Boolean) {
                            main.post {
                                if (version == generation && utteranceId == "reply-$version-$index") stop()
                            }
                        }
                        @Deprecated("旧引擎仍会通过此回调报告失败")
                        override fun onError(utteranceId: String?) { main.post { fail(version) } }
                        override fun onError(utteranceId: String?, errorCode: Int) { main.post { fail(version) } }
                    }) }.getOrNull()
                    if (registered == TextToSpeech.SUCCESS) next() else fail(version)
                }
            }
        } catch (_: RuntimeException) { fail(version) }
    }
}

/** 依次提交小段，优先停在句尾，避免切断表情的 UTF-16 代理对。 */
internal fun readingParts(text: String, limit: Int): List<String> = buildList {
    require(limit >= 2)
    var start = 0
    while (start < text.length) {
        var end = minOf(text.length, start + limit)
        if (end < text.length) {
            val boundary = (end - 1 downTo start + limit / 2).firstOrNull { text[it] in "。！？.!?\n" }
            if (boundary != null) end = boundary + 1
            if (text[end - 1].isHighSurrogate()) end--
        }
        add(text.substring(start, end))
        start = end
    }
}
