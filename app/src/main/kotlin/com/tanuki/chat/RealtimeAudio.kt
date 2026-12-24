package com.tanuki.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler

/** 音频只在内存中流动。录音与播放都采用非阻塞模式，生命周期由同一后台任务管理。 */
internal class RealtimeAudio(private val context: Context) : RealtimeDevice {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    @Volatile private var lost = false
    val hasFocus get() = !lost
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { if (it < 0) lost = true }
        .build()
    private var acquired = false
    private var speaker: AudioTrack? = null
    private var recorder: AudioRecord? = null
    private var echo: AcousticEchoCanceler? = null

    override fun start() {
        val minimum = AudioTrack.getMinBufferSize(REALTIME_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        check(manager?.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        acquired = true
        val format = AudioFormat.Builder().setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(REALTIME_RATE).build()
        speaker = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minimum, REALTIME_FRAME * 5)).build()
        check(speaker?.state == AudioTrack.STATE_INITIALIZED)
    }

    override fun listen(enabled: Boolean) {
        if (!enabled) {
            runCatching { recorder?.stop() }
            runCatching { echo?.release() }
            echo = null
            runCatching { recorder?.release() }
            recorder = null
            return
        }
        check(!lost && recorder == null)
        val mono = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(REALTIME_RATE, mono, pcm)
        check(minimum > 0)
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("请先允许麦克风权限")
        }
        val input = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            REALTIME_RATE, mono, pcm, maxOf(minimum, REALTIME_FRAME * 8))
        recorder = input
        check(input.state == AudioRecord.STATE_INITIALIZED)
        echo = runCatching { AcousticEchoCanceler.create(input.audioSessionId) }.getOrNull()
        runCatching { echo?.setEnabled(true) }
        input.startRecording()
        check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING)
    }

    override fun capture(bytes: ByteArray, offset: Int): Int {
        check(!lost)
        return checkNotNull(recorder).read(bytes, offset, bytes.size - offset, AudioRecord.READ_NON_BLOCKING)
    }

    override val playedFrames get() = checkNotNull(speaker).playbackHeadPosition

    override fun write(chunk: ByteArray, offset: Int, length: Int): Int {
        check(!lost)
        val player = checkNotNull(speaker)
        if (player.playState != AudioTrack.PLAYSTATE_PLAYING) player.play()
        return player.write(chunk, offset, length, AudioTrack.WRITE_NON_BLOCKING)
    }

    override fun flush() {
        val player = checkNotNull(speaker)
        if (player.playState == AudioTrack.PLAYSTATE_PLAYING) player.pause()
        player.flush()
    }

    override fun close() {
        runCatching { flush() }
        listen(false)
        runCatching { speaker?.release() }
        speaker = null
        if (acquired) manager?.abandonAudioFocusRequest(focus)
        acquired = false
    }
}
