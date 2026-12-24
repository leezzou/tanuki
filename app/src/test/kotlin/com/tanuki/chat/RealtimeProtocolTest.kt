package com.tanuki.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

/** 全部为内存里的静默字节。没有设备、麦克风、账号或网络依赖。 */
class RealtimeProtocolTest {
    private val sent = mutableListOf<JSONObject>()
    private val sink = object : RealtimeOutput {
        var flushed = 0
        var accepted = 0
        var heard = 0
        override val playedFrames get() = heard
        override fun write(chunk: ByteArray, offset: Int, length: Int): Int {
            val count = minOf(960, length)
            accepted += count
            return count
        }
        override fun flush() { flushed++; heard = 0 }
    }
    private val call = RealtimeProtocol(sink) { sent.add(it) }
    private fun event(type: String) = JSONObject().put("type", type)
    private fun start() {
        assertFalse(call.ready)
        call.event(event("session.created"))
        val setup = sent.single()
        assertEquals("session.update", setup.getString("type"))
        val session = setup.getJSONObject("session")
        assertEquals("realtime", session.getString("type"))
        val input = session.getJSONObject("audio").getJSONObject("input")
        assertTrue(input.getJSONObject("turn_detection").getBoolean("interrupt_response"))
        assertEquals(24000, input.getJSONObject("format").getInt("rate"))
        assertFalse(call.ready)
        call.event(event("session.updated").put("session", session))
        assertTrue(call.ready)
        sent.clear()
    }
    private fun response(id: String) {
        call.event(event("response.created").put("response", JSONObject().put("id", id)))
    }
    private fun audio(id: String, count: Int = 4800) = event("response.output_audio.delta").put("response_id", id)
        .put("item_id", "message-$id").put("content_index", 0)
        .put("delta", Base64.getEncoder().encodeToString(ByteArray(count)))
    private fun done(id: String) {
        call.event(event("response.done").put("response", JSONObject().put("id", id).put("status", "completed")))
    }

    @Test fun noAudioBeforeVerifiedConfiguration() {
        assertThrows(Exception::class.java) { call.input(ByteArray(960)) }
        assertTrue(sent.isEmpty())
        call.event(event("session.created"))
        val session = sent.single().getJSONObject("session")
        session.getJSONObject("audio").getJSONObject("output").getJSONObject("format").put("rate", 16000)
        assertThrows(Exception::class.java) { call.event(event("session.updated").put("session", session)) }
        assertFalse(call.ready)
    }

    @Test fun captureWhilePlayingAndServerInterruptionUsesOnlyHeardFrames() {
        start()
        response("a")
        call.event(audio("a"))
        call.tick()
        sink.heard = 240
        call.input(ByteArray(960))
        assertEquals("input_audio_buffer.append", sent.single().getString("type"))
        assertEquals("speaking", call.phase)
        call.event(event("input_audio_buffer.speech_started"))
        assertEquals(1, sink.flushed)
        assertEquals("listening", call.phase)
        assertEquals("conversation.item.truncate", sent.last().getString("type"))
        assertEquals(10, sent.last().getInt("audio_end_ms"))
        assertEquals(2, sent.size)
        val before = sink.accepted
        call.event(audio("a"))
        done("a")
        call.tick()
        assertEquals(before, sink.accepted)
        call.event(event("input_audio_buffer.speech_stopped"))
        assertEquals("waiting", call.phase)
        response("b")
        call.event(audio("b"))
        call.tick()
        assertTrue(sink.accepted > before)
    }

    @Test fun manualCancelTruncatesAndIgnoresLatePackets() {
        start()
        response("a")
        call.event(audio("a"))
        call.interrupt()
        assertEquals(listOf("response.cancel", "conversation.item.truncate"), sent.map { it.getString("type") })
        assertEquals("a", sent[0].getString("response_id"))
        assertEquals(0, sent[1].getInt("audio_end_ms"))
        call.event(audio("a"))
        call.interrupt()
        call.tick()
        assertEquals(2, sent.size)
        assertEquals(0, sink.accepted)
    }

    @Test fun interruptionAfterGenerationStillTrimsBufferedPlayback() {
        start()
        response("first")
        call.event(audio("first"))
        done("first")
        call.tick()
        assertEquals("speaking", call.phase)
        call.interrupt()
        assertEquals("conversation.item.truncate", sent.single().getString("type"))
        assertEquals("message-first", sent.single().getString("item_id"))
    }

    @Test fun muteClearsInputWithoutDroppingOutput() {
        start()
        response("a")
        call.event(audio("a", 960))
        call.mute(true)
        call.input(ByteArray(960))
        call.tick()
        assertEquals("input_audio_buffer.clear", sent.single().getString("type"))
        assertEquals(960, sink.accepted)
        assertEquals("speaking", call.phase)
        done("a")
        sink.heard = 480
        call.tick()
        assertEquals("muted", call.phase)
        call.mute(false)
        call.input(ByteArray(960))
        assertEquals(2, sent.size)
    }

    @Test fun earlyInterruptCancelsPendingTurnOnly() {
        start()
        call.event(event("input_audio_buffer.speech_stopped"))
        call.interrupt()
        response("cancelled")
        assertEquals("response.cancel", sent.single().getString("type"))
        call.event(audio("cancelled"))
        done("cancelled")
        call.tick()
        assertEquals(0, sink.accepted)
        assertEquals("listening", call.phase)
    }

    @Test fun invalidAudioAndServerErrorsAreNotReportedAsContent() {
        start()
        response("a")
        assertThrows(Exception::class.java) { call.event(audio("a", 3)) }
        val err = assertThrows(Exception::class.java) { call.event(event("error").put("message", "sensitive-example")) }
        assertFalse(err.toString().contains("sensitive-example"))
    }
}
