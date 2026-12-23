package com.tanuki.chat

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** 系统语音服务的边界。通话逻辑只接收主线程上的识别事件与有编号的朗读回调。 */
internal interface SpeechDevices {
    val active: Boolean
    val permitted: Boolean
    val available: Boolean
    val listening: Boolean
    val injected: Boolean
    fun connect(ready: (Boolean) -> Unit)
    fun configure(listener: UtteranceProgressListener): Boolean
    fun speak(text: String, id: String): Boolean
    fun stop(): Boolean
    fun shutdown()
    fun listen(listener: RecognitionListener, inject: Boolean, onLevel: (Int) -> Unit)
    fun release()
}

internal class AndroidSpeechDevices(private val activity: Activity) : SpeechDevices {
    private val main = Handler(Looper.getMainLooper())
    private var speaker: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var pipe: SpeechAudioPipe? = null

    override val active get() = !activity.isFinishing && !activity.isDestroyed
    override val permitted get() = activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    override val available get() = SpeechRecognizer.isRecognitionAvailable(activity)
    override val listening get() = recognizer != null
    override val injected get() = pipe != null

    override fun connect(ready: (Boolean) -> Unit) {
        speaker = TextToSpeech(activity.applicationContext) { ready(it == TextToSpeech.SUCCESS) }
    }

    override fun configure(listener: UtteranceProgressListener): Boolean {
        val engine = speaker ?: return false
        return engine.setLanguage(Locale.getDefault()) >= TextToSpeech.LANG_AVAILABLE &&
            engine.setOnUtteranceProgressListener(listener) == TextToSpeech.SUCCESS
    }

    override fun speak(text: String, id: String) =
        speaker?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS

    override fun stop() = speaker?.stop() == TextToSpeech.SUCCESS

    override fun shutdown() {
        val old = speaker
        speaker = null
        runCatching { old?.stop() }
        runCatching { old?.shutdown() }
    }

    override fun listen(listener: RecognitionListener, inject: Boolean, onLevel: (Int) -> Unit) {
        val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        val service = SpeechRecognizer.createSpeechRecognizer(activity)
        recognizer = service
        if (inject) pipe = SpeechAudioPipe.attach(request)
        service.setRecognitionListener(listener)
        service.startListening(request)
        val context = activity.applicationContext
        pipe?.start(
            { SpeechAudioPipe.microphone(context) },
            { value -> main.post { onLevel(value) } },
            { main.post { listener.onError(SpeechRecognizer.ERROR_AUDIO) } }
        )
    }

    override fun release() {
        val old = recognizer
        recognizer = null
        runCatching { old?.cancel() }
        runCatching { old?.destroy() }
        pipe?.close()
        pipe = null
    }
}
