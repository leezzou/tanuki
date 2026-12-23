package com.tanuki.chat

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import kotlin.concurrent.thread

internal interface SpeechPcm : Closeable {
    fun start() = Unit
    fun read(buffer: ByteArray): Int
}

/**
 * Android 13 起可向识别服务发送持续的单声道 PCM。音频不落盘。
 * 录音器、写端和回声消除器由同一个线程持有。静音或退出时立即作废，避免跨线程关闭复用的 fd。
 */
internal class SpeechAudioPipe private constructor(
    private val readEnd: ParcelFileDescriptor,
    private val writeEnd: ParcelFileDescriptor
) {
    @Volatile private var closed = false
    private var started = false

    fun start(open: () -> SpeechPcm, onLevel: (Int) -> Unit, onFailure: () -> Unit) {
        if (closed) return
        thread(name = "DouyaSpeech", isDaemon = true) {
            try {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                if (!closed) open().use { capture(it, onLevel) }
            } catch (_: Exception) {
                if (!closed) onFailure()
            } finally {
                runCatching { writeEnd.close() }
            }
        }
        started = true
    }

    fun close() {
        closed = true
        runCatching { readEnd.close() }
        if (!started) runCatching { writeEnd.close() }
    }

    private fun capture(source: SpeechPcm, onLevel: (Int) -> Unit) {
        // 初始化音频设备期间可能已经静音。再核对一次，避免迟到的请求开始录音。
        if (Build.VERSION.SDK_INT < 33 || closed) return
        source.start()
        val fd = writeEnd.fileDescriptor
        Os.fcntlInt(fd, OsConstants.F_SETFL, Os.fcntlInt(fd, OsConstants.F_GETFL, 0) or OsConstants.O_NONBLOCK)
        val frame = ByteArray(FRAME_BYTES)
        var lastWrite = SystemClock.elapsedRealtime()
        var lastLevel = -100L
        var size = 0
        var offset = 0
        while (!closed) {
            // 服务忽略注入参数会使管道写满。限时退回服务自行采音，不能让录音线程卡在 write 上。
            val now = SystemClock.elapsedRealtime()
            check(now - lastWrite < 1_500)
            if (size == offset) {
                size = source.read(frame)
                check(size in 0..frame.size)
                offset = 0
                if (size > 0 && now - lastLevel >= 100) {
                    onLevel(SpeechLevel.pcm(frame, size))
                    lastLevel = now
                }
            }
            if (closed) break
            val sent = if (size == 0) 0 else try {
                Os.write(fd, frame, offset, size - offset)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EAGAIN) throw e
                0
            }
            if (sent == 0) Thread.sleep(10) else {
                offset += sent
                lastWrite = SystemClock.elapsedRealtime()
            }
        }
    }

    companion object {
        private const val RATE = 16_000
        private const val MONO = AudioFormat.CHANNEL_IN_MONO
        private const val PCM = AudioFormat.ENCODING_PCM_16BIT
        private const val FRAME_BYTES = RATE / 50 * 2 // 每帧 20 毫秒

        fun microphone(context: Context): SpeechPcm {
            val minimum = AudioRecord.getMinBufferSize(RATE, MONO, PCM)
            check(minimum > 0)
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("未授予麦克风权限")
            }
            val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, MONO, PCM,
                maxOf(minimum, FRAME_BYTES * 8))
            val aec = runCatching { AcousticEchoCanceler.create(recorder.audioSessionId) }.getOrNull()
            return object : SpeechPcm {
                override fun start() {
                    check(recorder.state == AudioRecord.STATE_INITIALIZED)
                    runCatching { aec?.setEnabled(true) }
                    recorder.startRecording()
                    check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                }

                override fun read(buffer: ByteArray) =
                    recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)

                override fun close() {
                    runCatching { recorder.stop() }
                    runCatching { aec?.release() }
                    recorder.release()
                }
            }
        }

        fun attach(request: Intent): SpeechAudioPipe? {
            if (Build.VERSION.SDK_INT < 33) return null
            val ends = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return null
            request.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, ends[0])
            request.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            request.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, PCM)
            request.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
            request.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            return SpeechAudioPipe(ends[0], ends[1])
        }
    }
}
