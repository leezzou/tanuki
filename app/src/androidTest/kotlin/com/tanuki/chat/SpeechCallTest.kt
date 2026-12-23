package com.tanuki.chat

import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.UtteranceProgressListener
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 真实的主线程、定时器和通话控制器，识别与播报用进程内事件，不申请麦克风、不调用网络。 */
@SdkSuppress(minSdkVersion = 33)
class SpeechCallTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val devices = SyntheticDevices()
    private val sent = mutableListOf<String>()
    private val stopped = mutableListOf<Long>()
    private var frame = emptyMap<String, Any?>()
    private val call = SpeechCall(devices, { sent.add(it) }, { stopped.add(it) }) { frame = it }

    private fun ui(block: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync { failure = runCatching(block).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun await(condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 5_000
        var ready = false
        while (SystemClock.elapsedRealtime() < end) {
            ui { ready = condition() }
            if (ready) return
            SystemClock.sleep(20)
        }
        fail("等待通话状态超时")
    }

    private fun words(text: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
    }

    @Before fun start() {
        ui { call.start() }
        await { devices.listening && frame["hearing"] == true }
    }

    @After fun close() = ui { call.hangup() }

    private fun play(): Long {
        devices.mic!!.onSegmentResults(words("第一个问题"))
        val id = requireNotNull(call.responseId)
        call.stream(id, "明天有小雨。")
        assertEquals("speaking", frame["voice"])
        assertEquals(true, frame["hearing"])
        assertEquals(true, frame["duplex"])
        return id
    }

    @Test fun simultaneousAudioEchoAndSpokenInterruptionKeepTheSameMic() {
        ui {
            val mic = devices.mic!!
            val id = play()
            val first = devices.key!!
            mic.onPartialResults(words("明天"))
            mic.onSegmentResults(words("明天有小雨"))
            assertEquals(id, call.responseId)
            assertEquals(listOf("第一个问题"), sent)
            assertTrue(stopped.isEmpty())
            mic.onPartialResults(words("等一下"))
            assertSame(mic, devices.mic)
            assertEquals(listOf(id), stopped)
            assertNull(devices.key)
            assertEquals("等一下", frame["partial"])
            assertEquals("listening", frame["voice"])
            assertEquals(1, sent.size)
            call.reply(id, "旧的回答")
            devices.tts.onError(first, -1)
            mic.onSegmentResults(words("等一下，换个问题"))
            assertEquals(listOf("第一个问题", "等一下，换个问题"), sent)
            val next = requireNotNull(call.responseId)
            assertNotEquals(id, next)
            call.reply(next, "新的回答。")
            devices.tts.onDone(devices.key)
        }
        await { frame["voice"] == "listening" && frame["hearing"] == true }
        ui {
            devices.mic!!.onResults(words("第一个问题等一下换个问题"))
            assertEquals(2, sent.size)
            assertNull(call.responseId)
        }
    }

    @Test fun muteAndHangupImmediatelyReleaseCaptureAndIgnoreLateCallbacks() {
        ui {
            val mic = devices.mic!!
            val level = devices.level!!
            val id = play()
            level(83)
            assertEquals(83, frame["micLevel"])
            call.mute()
            assertFalse(devices.listening)
            assertEquals(0, frame["micLevel"])
            assertEquals(false, frame["hearing"])
            assertEquals(id, call.responseId)
            mic.onSegmentResults(words("陈旧回调"))
            level(90)
            assertEquals(1, sent.size)
            assertEquals(0, frame["micLevel"])
            call.mute()
        }
        await { frame["hearing"] == true }
        ui {
            val mic = devices.mic!!
            val key = devices.key!!
            call.hangup()
            assertFalse(devices.listening)
            assertTrue(devices.closed)
            assertEquals(0, frame["micLevel"])
            mic.onResults(words("挂断后"))
            devices.tts.onDone(key)
        }
        ui {
            assertEquals("", frame["voice"])
            assertEquals(1, sent.size)
        }
    }

    @Test fun unsupportedPipeThenConcurrentAudioErrorsLeavePlaybackRunning() {
        ui {
            play()
            devices.mic!!.onError(SpeechRecognizer.ERROR_AUDIO)
        }
        await { devices.listening && !devices.injected }
        ui {
            devices.mic!!.onRmsChanged(9f)
            assertTrue((frame["micLevel"] as Int) in 1..100)
        }
        repeat(3) {
            await { devices.listening }
            ui { devices.mic!!.onError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY) }
        }
        ui {
            assertFalse(devices.listening)
            assertEquals(false, frame["duplex"])
            assertEquals(0, frame["micLevel"])
            assertEquals("speaking", frame["voice"])
            call.reply(requireNotNull(call.responseId), "明天有小雨。")
            devices.tts.onDone(devices.key)
        }
        await { frame["voice"] == "listening" && frame["hearing"] == true }
    }

    private class SyntheticDevices : SpeechDevices {
        override val active = true
        override val permitted = true
        override val available = true
        override val listening get() = mic != null
        override var injected = false
        var mic: RecognitionListener? = null
        var level: ((Int) -> Unit)? = null
        var key: String? = null
        var closed = false
        lateinit var tts: UtteranceProgressListener

        override fun connect(ready: (Boolean) -> Unit) = ready(true)
        override fun configure(listener: UtteranceProgressListener): Boolean {
            tts = listener
            return true
        }
        override fun speak(text: String, id: String): Boolean {
            key = id
            return true
        }
        override fun stop(): Boolean {
            key = null
            return true
        }
        override fun shutdown() { closed = true }
        override fun listen(listener: RecognitionListener, inject: Boolean, onLevel: (Int) -> Unit) {
            check(!listening)
            mic = listener
            injected = inject
            level = onLevel
            listener.onReadyForSpeech(Bundle())
        }
        override fun release() {
            mic = null
            level = null
            injected = false
        }
    }
}

/** 合成 16 kHz PCM 经真实非阻塞描述符送到进程内读端，验证字节、音量和资源释放。 */
@SdkSuppress(minSdkVersion = 33)
class SpeechAudioPipeTest {
    @Test fun injectedPcmReachesTheRecognitionPipeAndCaptureCloses() {
        val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        val pipe = requireNotNull(SpeechAudioPipe.attach(request))
        val closed = CountDownLatch(1)
        val level = AtomicInteger(-1)
        val pcm = ByteArray(640) { if (it % 2 == 1) 16 else 0 }
        val end = requireNotNull(request.getParcelableExtra(
            RecognizerIntent.EXTRA_AUDIO_SOURCE, ParcelFileDescriptor::class.java
        ))
        try {
            assertEquals(16_000, request.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 0))
            assertEquals(RecognizerIntent.EXTRA_AUDIO_SOURCE, request.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION))
            ParcelFileDescriptor.dup(end.fileDescriptor).use { copy ->
                pipe.start({
                    object : SpeechPcm {
                        private var sent = false
                        override fun read(buffer: ByteArray): Int {
                            if (sent) return 0
                            pcm.copyInto(buffer)
                            sent = true
                            return pcm.size
                        }
                        override fun close() = closed.countDown()
                    }
                }, level::set) { level.set(-2) }
                val poll = StructPollfd().apply {
                    fd = copy.fileDescriptor
                    events = OsConstants.POLLIN.toShort()
                }
                assertEquals(1, Os.poll(arrayOf(poll), 3_000))
                val received = ByteArray(pcm.size)
                assertEquals(pcm.size, Os.read(copy.fileDescriptor, received, 0, received.size))
                assertArrayEquals(pcm, received)
            }
        } finally {
            pipe.close()
        }
        assertTrue(closed.await(3, TimeUnit.SECONDS))
        assertTrue(level.get() in 1..100)
    }
}
