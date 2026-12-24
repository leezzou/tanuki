package com.tanuki.tools

import com.tanuki.web.DshMuxProtocol
import com.tanuki.web.DshMuxSocket
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只通过内存消息模拟 ACK 延迟和控制权撤销，不启动真实终端。 */
class TerminalControlTest {
    private suspend fun revoke(refused: Boolean) = withTimeout(3000) {
        val inbound = Channel<String>(8)
        val outbound = Channel<JSONObject>(8)
        val events = Channel<Map<String,Any?>>(8)
        val socket = object : DshMuxSocket {
            override suspend fun connect(origin: String, cookie: String) {}
            override suspend fun send(text: String) { outbound.send(JSONObject(text)) }
            override fun incoming() = inbound.receiveAsFlow()
            override fun close() { inbound.close() }
        }
        val client = TerminalConnection("s", "tab", socket, { true }, events::send)
        val job = launch { client.run("http://127.0.0.1:1234", "synthetic") }
        val stream = outbound.receive().getString("streamId")
        val info = JSONObject("""{"id":"tab","state":"running","cols":80,"rows":24}""")
        suspend fun feed(event: JSONObject) { inbound.send(DshMuxProtocol.itemFrame(stream, event)) }
        fun state(allowed: Boolean) = JSONObject().put("type", "state").put("info",info).put("writable",allowed)
        fun ack(id: Int) = JSONObject().put("type", "ack").put("sequence",id)
        feed(state(true).put("type","snapshot").put("sequence",0).put("screen",""))
        assertEquals("snapshot",events.receive()["type"])
        client.write("first")
        assertEquals("first", outbound.receive().getJSONObject("value").getString("data"))
        client.write("stale")
        client.resize(44,14)
        if (refused) {
            feed(ack(1).put("refusal","read-only"))
            assertEquals("refused",events.receive()["type"])
        } else {
            feed(state(false))
            assertEquals(false,events.receive()["writable"])
        }
        assertTrue(runCatching { client.write("denied") }.isFailure)
        feed(state(true))
        assertEquals(true,events.receive()["writable"])
        client.write("fresh")
        if (!refused) feed(ack(1))
        val next = outbound.receive().getJSONObject("value")
        assertEquals("fresh",next.getString("data"))
        assertEquals(2,next.getInt("sequence"))
        feed(ack(2))
        inbound.close()
        job.join()
    }

    @Test fun permissionChangesWhileWaitingForAck() = runBlocking { revoke(false) }
    @Test fun refusalClearsQueueButAllowsFutureGrants() = runBlocking { revoke(true) }
}
