package com.tanuki.tools

import com.tanuki.web.DshMuxProtocol
import com.tanuki.web.DshMuxSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalOutputTest {
    private val info = JSONObject("""{"id":"t1","state":"running","cols":80,"rows":24}""")
    private fun snapshot() = JSONObject().put("type", "snapshot").put("sequence", 0)
        .put("info", info).put("screen", "初始").put("writable", true)
    private fun output(sequence: Int, text: String) = JSONObject().put("type", "output")
        .put("sequence", sequence).put("data", text)

    private suspend fun receive(
        frames: List<JSONObject>, idle: Boolean = false
    ): List<Map<String, Any?>> {
        val result = mutableListOf<Map<String, Any?>>()
        val received = CompletableDeferred<Unit>()
        val socket = object : DshMuxSocket {
            lateinit var stream: String
            override suspend fun connect(origin: String, cookie: String) {}
            override suspend fun send(text: String) { stream = JSONObject(text).getString("streamId") }
            override fun incoming() = flow {
                for (frame in frames) emit(DshMuxProtocol.itemFrame(stream, frame))
                if (idle) withTimeout(2_000) { received.await() }
            }
            override fun close() {}
        }
        TerminalConnection("a", "t1", socket, { true }) {
            result += it
            if (it["type"] == "output") received.complete(Unit)
        }.run("http://127.0.0.1:1234", "synthetic")
        return result
    }

    @Test fun batchesBurstsButFlushesBeforeControlChangesAndEndOfStream() = runBlocking {
        val frames = listOf(snapshot()) + (1..128).map { output(it, "x") } +
            JSONObject().put("type", "state").put("info", info).put("writable", false) +
            output(129, "尾部")
        val events = receive(frames)
        assertEquals(listOf("snapshot", "output", "state", "output"), events.map { it["type"] })
        assertEquals("x".repeat(128), events[1]["data"])
        assertEquals(false, events[2]["writable"])
        assertEquals("尾部", events[3]["data"])
    }

    @Test fun flushesASingleChunkWithoutWaitingForMoreFrames() = runBlocking {
        val events = receive(listOf(snapshot(), output(1, "a")), idle = true)
        assertEquals("a", events.last()["data"])
    }

    @Test fun boundsLargeOutputWithoutSplittingSurrogatePairs() = runBlocking {
        val text = "x".repeat(16383) + "🌱" + "字".repeat(19000)
        val parts = receive(listOf(snapshot(), output(1, text))).drop(1).map { it["data"] as String }
        assertTrue(parts.all { it.length in 1..16384 && !it.last().isHighSurrogate() })
        assertEquals(text, parts.joinToString(""))
    }
}
