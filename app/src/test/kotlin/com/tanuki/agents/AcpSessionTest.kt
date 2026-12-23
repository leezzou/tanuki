package com.tanuki.agents

import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class AcpSessionTest {
    private class Harness(remote: Boolean) : AgentPipe {
        val client = Channel<JSONObject>(Channel.UNLIMITED)
        val events = Channel<Map<String, Any?>>(Channel.UNLIMITED)
        override val input = PipedInputStream(65536)
        private val writer = PipedOutputStream(input)
        override val output = object : ByteArrayOutputStream() {
            override fun flush() {
                client.trySend(JSONObject(toString("UTF-8")))
                reset()
            }
        }
        val acp = AcpSession(AgentProgram.CODEX, this, remote) { events.trySend(it) }
        fun send(frame: String) {
            writer.write((frame + "\n").toByteArray())
            writer.flush()
        }
        suspend fun start(cwd: String? = null) {
            if (cwd != null) send(cwd)
            val init = client.receive()
            assertEquals("initialize", init.getString("method"))
            assertEquals(1, init.getJSONObject("params").getInt("protocolVersion"))
            send("""{"jsonrpc":"2.0","id":${init.getInt("id")},"result":{"protocolVersion":1,"agentCapabilities":{}}}""")
            val fresh = client.receive()
            assertEquals("session/new", fresh.getString("method"))
            assertEquals(cwd ?: "/workspaces", fresh.getJSONObject("params").getString("cwd"))
            send("""{"jsonrpc":"2.0","id":${fresh.getInt("id")},"result":{"sessionId":"active"}}""")
            assertEquals("ready", events.receive()["type"])
        }
        suspend fun turn(): Int {
            acp.prompt("合成文本")
            val request = client.receive()
            assertEquals("session/prompt", request.getString("method"))
            assertEquals("active", request.getJSONObject("params").getString("sessionId"))
            return request.getInt("id")
        }
        fun ask(sid: String = "active", id: String = "ask") {
            send("""{"jsonrpc":"2.0","method":"session/request_permission","id":"$id","params":{"sessionId":"$sid","toolCall":{"toolCallId":"t","title":"修改文件"},"options":[{"optionId":"one","name":"允许一次","kind":"allow_once"}]}}""")
        }
        override fun close() {
            writer.close()
            input.close()
        }
    }

    private fun fixture(remote: Boolean = false, block: suspend Harness.() -> Unit) = runBlocking {
        withTimeout(7000) {
            val h = Harness(remote)
            val worker = launch(Dispatchers.IO) { h.acp.run() }
            try {
                h.block()
            } finally {
                h.acp.close()
                worker.join()
            }
        }
    }

    @Test fun remoteStreamCarriesOnlyActiveSessionAndKeepsToolName() = fixture(remote = true) {
        start("/home/示例 工作区")
        val turn = turn()
        assertTrue(runCatching { acp.prompt("并发") }.isFailure)
        send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"other","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"discard"}}}}""")
        send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"active","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"你好"}}}}""")
        assertEquals("你好", events.receive()["text"])
        send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"active","update":{"sessionUpdate":"tool_call","toolCallId":"t","title":"读取","status":"in_progress"}}}""")
        assertEquals("读取", events.receive()["name"])
        send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"active","update":{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"completed","content":[{"type":"content","content":{"type":"text","text":"结果"}}]}}}""")
        val tool = events.receive()
        assertEquals("读取", tool["name"])
        assertEquals("结果", tool["output"])
        send("""{"jsonrpc":"2.0","id":$turn,"result":{"stopReason":"end_turn"}}""")
        assertEquals("end_turn", events.receive()["reason"])
    }

    @Test fun permissionsAreBoundToSessionSingleUseAndExplicitOptions() = fixture {
        start()
        turn()
        ask("another")
        assertTrue(client.receive().has("error"))
        send("""{"jsonrpc":"2.0","method":"fs/read_text_file","id":50,"params":{"sessionId":"active"}}""")
        assertEquals(-32601, client.receive().getJSONObject("error").getInt("code"))
        ask()
        val request = events.receive()["request"] as String
        assertTrue(client.tryReceive().isFailure)
        assertTrue(runCatching { acp.permission(request, "unknown") }.isFailure)
        acp.permission(request, "one")
        val selected = client.receive()
        assertEquals("ask", selected.getString("id"))
        assertEquals("one", selected.getJSONObject("result").getJSONObject("outcome").getString("optionId"))
        assertTrue(runCatching { acp.permission(request, "one") }.isFailure)
        ask(id = "next")
        acp.permission(events.receive()["request"] as String, null)
        assertEquals("cancelled", client.receive().getJSONObject("result").getJSONObject("outcome").getString("outcome"))
    }

    @Test fun cancellationClosesApprovalsAndWaitsForStopReason() = fixture {
        start()
        val turn = turn()
        ask()
        val request = events.receive()["request"] as String
        acp.cancel()
        val replies = listOf(client.receive(), client.receive())
        assertTrue(replies.any { it.optString("method") == "session/cancel" && !it.has("id") })
        assertTrue(replies.any { it.optJSONObject("result")?.optJSONObject("outcome")?.optString("outcome") == "cancelled" })
        assertTrue(runCatching { acp.permission(request, "one") }.isFailure)
        ask(id = "late")
        assertEquals("cancelled", client.receive().getJSONObject("result").getJSONObject("outcome").getString("outcome"))
        assertTrue(events.tryReceive().isFailure)
        send("""{"jsonrpc":"2.0","id":$turn,"result":{"stopReason":"cancelled"}}""")
        assertEquals("cancelled", events.receive()["reason"])
        val second = turn()
        send("""{"jsonrpc":"2.0","id":$second,"error":{"code":-32001,"message":"synthetic-secret"}}""")
        val error = events.receive()
        assertEquals("error", error["type"])
        assertFalse(error.toString().contains("synthetic-secret"))
    }

    @Test fun reusedIntegerApprovalCannotBeAnsweredFromAnEarlierTurn() = fixture {
        start()
        val first = turn()
        val request = """{"jsonrpc":"2.0","method":"session/request_permission","id":5,"params":{"sessionId":"active","toolCall":{"toolCallId":"t","title":"修改"},"options":[{"optionId":"one","name":"拒绝一次","kind":"reject_once"}]}}"""
        send(request.replace("reject_once", "untrusted"))
        assertEquals(-32602, client.receive().getJSONObject("error").getInt("code"))
        send(request)
        val stale = events.receive()["request"] as String
        send("""{"jsonrpc":"2.0","id":$first,"result":{"stopReason":"end_turn"}}""")
        assertEquals("cancelled", client.receive().getJSONObject("result").getJSONObject("outcome").getString("outcome"))
        assertEquals("done", events.receive()["type"])
        turn()
        send(request)
        val fresh = events.receive()["request"] as String
        assertNotEquals(stale, fresh)
        assertTrue(runCatching { acp.permission(stale, "one") }.isFailure)
        acp.permission(fresh, "one")
        val result = client.receive()
        assertEquals(5, result.get("id"))
        assertEquals("one", result.getJSONObject("result").getJSONObject("outcome").getString("optionId"))
    }

    @Test fun startupRejectionsAreBoundedAndSanitized() = runBlocking {
        for ((frame, remote) in listOf(
            "not an absolute path" to true,
            """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":99}}""" to false,
            """{"jsonrpc":"2.0","id":99,"error":{"message":"synthetic-secret"}}""" to false,
            """{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"synthetic-secret"}}""" to false,
            """{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"synthetic-secret"}}""" to false,
            "synthetic-secret" to false,
            "x".repeat(1024 * 1024 + 100) to false,
            "[".repeat(8192) to false
        )) {
            val pipe = object : AgentPipe {
                override val input = ByteArrayInputStream((frame + "\n").toByteArray())
                override val output = ByteArrayOutputStream()
                override fun close() = Unit
            }
            val failure = runCatching { AcpSession(AgentProgram.CLAUDE, pipe, remote) {}.run() }.exceptionOrNull()
            assertTrue(failure is AcpSession.Failure)
            if ("-32000" in frame) assertTrue(failure!!.message!!.contains("需要登录"))
            assertFalse(failure.toString().contains("synthetic-secret"))
        }
    }
}
