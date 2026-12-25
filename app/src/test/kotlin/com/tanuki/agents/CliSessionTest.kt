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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CliSessionTest {
    private class Harness(
        remote: Boolean, program: AgentProgram = AgentProgram.CODEX,
        authorize: (suspend () -> JSONObject)? = null
    ) : AgentPipe {
        val client = Channel<JSONObject>(Channel.UNLIMITED)
        val events = Channel<Map<String, Any?>>(Channel.UNLIMITED)
        override val input = PipedInputStream(65536)
        private val writer = PipedOutputStream(input)
        var beforeFlush: (() -> Unit)? = null
        override val output = object : ByteArrayOutputStream() {
            override fun flush() {
                beforeFlush?.invoke()
                client.trySend(JSONObject(toString("UTF-8")))
                reset()
            }
        }
        val cli = CliSession(program, this, remote, authorize) { events.trySend(it) }
        fun send(frame: String) {
            writer.write((frame + "\n").toByteArray())
            writer.flush()
        }
        override fun close() { writer.close(); input.close() }
    }

    @Test fun channelGrantIsOncePerTurnAndNeverContainsCredentials() = runBlocking {
        withTimeout(5_000) {
            var enabled=true
            val h=Harness(false, AgentProgram.QWEN) {
                check(enabled)
                JSONObject().put("provider","openai").put("apiKey","synthetic-only")
            }
            val worker=launch(Dispatchers.IO) { runCatching { h.cli.run(JSONObject().put("managed",true)) } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                for (allow in listOf(true,false,true)) {
                    enabled=allow
                    h.cli.prompt("测试")
                    h.client.receive()
                    repeat(2) {
                        h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                        val access=h.client.receive()
                        assertEquals(!allow,access.isNull("route"))
                    }
                    if (allow) {
                        h.send("""{"type":"done"}""")
                        assertEquals(mapOf("type" to "authorized"),h.events.receive())
                        assertEquals("done",h.events.receive()["type"])
                    } else {
                        h.send("""{"type":"error","reason":"channel"}""")
                        assertEquals("channel",h.events.receive()["reason"])
                    }
                    assertTrue(h.events.tryReceive().isFailure)
                }
            } finally { h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun onlyPhoneGeminiMayRequestTemporaryTrust() = runBlocking {
        withTimeout(5000) {
            for ((remote, program) in listOf(false to AgentProgram.GEMINI,
                true to AgentProgram.GEMINI, false to AgentProgram.CODEX)) {
                val h = Harness(remote, program)
                val reader = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("本轮")
                    assertFalse(h.client.receive().has("trustWorkspace"))
                    h.send("""{"type":"error","reason":"workspaceTrust","message":"private"}""")
                    val event = h.events.receive()
                    val allowed = !remote && program == AgentProgram.GEMINI
                    assertEquals(allowed, event["reason"] == "workspaceTrust")
                    assertFalse(event.toString().contains("private"))
                    assertEquals(allowed, runCatching { h.cli.prompt("本轮", true) }.isSuccess)
                    if (allowed) assertTrue(h.client.receive().getBoolean("trustWorkspace"))
                    else assertTrue(h.client.tryReceive().isFailure)
                } finally { h.cli.close(); reader.cancelAndJoin() }
            }
        }
    }

    @Test fun immediateStopQueuesBehindThePromptBeingWritten() = runBlocking {
        withTimeout(5000) {
            val h = Harness(false)
            val resume = CountDownLatch(1)
            val worker = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                h.beforeFlush = { check(resume.await(3, TimeUnit.SECONDS)) }
                val send = launch(start = CoroutineStart.UNDISPATCHED) { h.cli.prompt("本轮") }
                val stop = launch(start = CoroutineStart.UNDISPATCHED) { h.cli.cancel() }
                assertFalse(stop.isCompleted)
                resume.countDown()
                joinAll(send, stop)
                assertEquals("prompt", h.client.receive().getString("type"))
                assertEquals("cancel", h.client.receive().getString("type"))
                h.send("""{"type":"done","reason":"cancelled"}""")
                assertEquals("cancelled", h.events.receive()["reason"])
                h.cli.cancel()
                h.cli.prompt("下一轮")
                assertEquals("下一轮", h.client.receive().getString("text"))
            } finally { resume.countDown(); h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun serializesTurnsAndCancels() = runBlocking {
        withTimeout(5000) {
            val h = Harness(false)
            val worker = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
            try {
                assertEquals("init", h.client.receive().getString("type"))
                h.send("""{"type":"ready"}""")
                assertEquals("ready", h.events.receive()["type"])
                h.cli.prompt("你好\n世界")
                assertEquals("你好\n世界", h.client.receive().getString("text"))
                assertTrue(runCatching { h.cli.prompt("并发") }.isFailure)
                h.send("""{"type":"text","text":"合成"}""")
                assertEquals("合成", h.events.receive()["text"])
                h.cli.cancel()
                assertEquals("cancel", h.client.receive().getString("type"))
                h.send("""{"type":"done","reason":"cancelled"}""")
                assertEquals("cancelled", h.events.receive()["reason"])
                h.cli.prompt("继续")
                h.send("""{"type":"error","message":"private-test"}""")
                assertFalse(h.events.receive().toString().contains("private-test"))
            } finally { h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun sshNeverReceivesLocalCredentials() = runBlocking {
        val h = Harness(true)
        assertTrue(runCatching { h.cli.run(JSONObject().put("apiKey", "fixture")) }.isFailure)
        assertTrue(h.client.tryReceive().isFailure)
        h.close()
    }

    @Test fun rejectsMalformedOrUnboundedEvents() = runBlocking {
        for (bad in listOf("X".repeat(1024 * 1024 + 1), "[".repeat(128), """{"type":"ready"}{}""", """{"type":"error","message":"secret"}""")) {
            val pipe = object : AgentPipe {
                override val input = ByteArrayInputStream((bad + "\n").toByteArray())
                override val output = ByteArrayOutputStream()
                override fun close() = Unit
            }
            val failure = runCatching { CliSession(AgentProgram.CLAUDE, pipe, true) { fail() }.run() }.exceptionOrNull()
            assertTrue(failure is CliSession.Failure)
            assertFalse(failure!!.message!!.contains("secret"))
        }
    }
}
