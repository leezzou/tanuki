package com.tanuki.chat

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.ArrayDeque
import java.util.Base64

/** 单声道 PCM16，每个采样点两个字节。播放游标按实际播出的采样点计，不能使用已提交的字节数。 */
internal interface RealtimeOutput {
    val playedFrames: Int
    fun write(chunk: ByteArray, offset: Int, length: Int): Int
    fun flush()
}

internal const val REALTIME_RATE = 24_000
internal const val REALTIME_FRAME = REALTIME_RATE * 2 / 50

/** 服务端负责 VAD 和自动停止生成。WebSocket 不知道设备播放位置，打断时由这里修剪未播出的上下文。 */
internal class RealtimeProtocol(
    private val speaker: RealtimeOutput,
    private val send: (JSONObject) -> Unit
) {
    private val queue = ArrayDeque<ByteArray>()
    private var queued = 0
    private var head = 0
    private var written = 0
    private var configuring = false
    private var waiting = false
    private var cancelNext = false
    private var response: String? = null
    private var item: String? = null
    var muted = false
        private set
    var ready = false
        private set
    val phase get() = when {
        !ready -> "starting"
        item != null -> "speaking"
        response != null || waiting -> "waiting"
        muted -> "muted"
        else -> "listening"
    }

    private fun message(type: String) = JSONObject().put("type", type)
    private fun format() = message("audio/pcm").put("rate", REALTIME_RATE)

    private fun configure() {
        check(!configuring && !ready)
        configuring = true
        val vad = message("server_vad").put("create_response", true).put("interrupt_response", true)
            .put("prefix_padding_ms", 300).put("silence_duration_ms", 500)
        val audio = JSONObject().put("input", JSONObject().put("format", format()).put("turn_detection", vad))
            .put("output", JSONObject().put("format", format()).put("voice", "marin"))
        val settings = message("realtime").put("audio", audio).put("output_modalities", JSONArray().put("audio"))
            .put("instructions", "请用对方正在使用的语言简洁自然地交流。你在独立的语音通话中，没有连接本机工具或其他会话。")
        send(message("session.update").put("session", settings))
    }

    private fun confirmed(session: JSONObject) {
        check(configuring && !ready)
        check(session.getString("type") == "realtime")
        val audio = session.getJSONObject("audio")
        for (key in listOf("input", "output")) {
            val format = audio.getJSONObject(key).getJSONObject("format")
            check(format.getString("type") == "audio/pcm" && format.getInt("rate") == REALTIME_RATE)
        }
        val detection = audio.getJSONObject("input").getJSONObject("turn_detection")
        check(detection.getString("type") == "server_vad" && detection.getBoolean("create_response") &&
            detection.getBoolean("interrupt_response"))
        check(session.getJSONArray("output_modalities").getString(0) == "audio")
        ready = true
    }

    fun input(buffer: ByteArray) {
        check(ready && buffer.size == REALTIME_FRAME)
        if (!muted) send(message("input_audio_buffer.append").put("audio", Base64.getEncoder().encodeToString(buffer)))
    }

    fun mute(value: Boolean) {
        check(ready)
        if (value == muted) return
        muted = value
        if (muted) send(message("input_audio_buffer.clear"))
    }

    fun event(frame: JSONObject) {
        when (frame.getString("type")) {
            "session.created" -> configure()
            "session.updated" -> confirmed(frame.getJSONObject("session"))
            "error" -> {
                // 取消与生成完成可能同时发生。这一种迟到的取消错误不应中断整个连接。
                if (frame.optJSONObject("error")?.optString("code") != "response_cancel_not_active") {
                    throw IOException("语音服务请求失败")
                }
            }
            "input_audio_buffer.speech_started" -> {
                check(ready)
                interrupt(automatic = true)
                cancelNext = false
            }
            "input_audio_buffer.speech_stopped" -> if (ready && !muted) waiting = true
            "response.created" -> {
                check(ready)
                if (item != null || response != null) interrupt(automatic = true)
                response = frame.getJSONObject("response").getString("id").also { require(it.length in 1..256) }
                waiting = false
                if (cancelNext) {
                    cancelNext = false
                    interrupt()
                }
            }
            "response.output_audio.delta" -> {
                if (response == null || frame.getString("response_id") != response) return
                val id = frame.getString("item_id")
                require(id.length in 1..256 && (item == null || id == item) && frame.getInt("content_index") == 0)
                val bytes = Base64.getDecoder().decode(frame.getString("delta"))
                require(bytes.isNotEmpty() && bytes.size % 2 == 0)
                // 限制超前生成的音频，网络或设备异常时终止，不悄悄丢掉中间音节。
                check(queued + bytes.size <= REALTIME_RATE * 2 * 60)
                item = id
                queue.addLast(bytes)
                queued += bytes.size
            }
            "response.done" -> {
                val result = frame.getJSONObject("response")
                if (response == null || result.getString("id") != response) return
                response = null
                when (result.getString("status")) {
                    "completed", "incomplete" -> Unit
                    "cancelled" -> interrupt(automatic = true)
                    else -> throw IOException("语音生成失败")
                }
            }
        }
    }

    /** 非阻塞写入设备，剩余数据在下一个循环继续。即使服务端生成结束，也要等待设备播完。 */
    fun tick() {
        if (item == null) return
        val chunk = queue.peekFirst()
        if (chunk != null) {
            val size = minOf(REALTIME_FRAME, chunk.size - head)
            val n = speaker.write(chunk, head, size)
            check(n in 0..size && n % 2 == 0)
            head += n
            written += n
            queued -= n
            if (head == chunk.size) {
                queue.removeFirst()
                head = 0
            }
        } else if (response == null && speaker.playedFrames >= written / 2) {
            discard()
        }
    }

    fun interrupt(automatic: Boolean = false) {
        if (!automatic && waiting && response == null) cancelNext = true
        waiting = false
        val generating = response
        response = null
        val interrupted = item
        val heard = if (interrupted == null) 0 else speaker.playedFrames.coerceIn(0, written / 2)
        if (interrupted != null) discard()
        if (!automatic && generating != null) {
            send(message("response.cancel").put("response_id", generating))
        }
        if (interrupted != null) {
            send(message("conversation.item.truncate").put("item_id", interrupted).put("content_index", 0)
                .put("audio_end_ms", heard / (REALTIME_RATE / 1000)))
        }
    }

    private fun discard() {
        speaker.flush()
        queue.clear()
        head = 0
        written = 0
        queued = 0
        item = null
    }
}
