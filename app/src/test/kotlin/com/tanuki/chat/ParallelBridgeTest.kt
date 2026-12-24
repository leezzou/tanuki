package com.tanuki.chat

import com.tanuki.agents.CliSession
import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

/** 双管道覆盖真实 CLI 消息编解码和协作事件衔接，仅使用合成数据。 */
class ParallelBridgeTest {
    private class Pipe(val thread: AgentThread) : AgentPipe {
        override val input = PipedInputStream(65536)
        private val bridge = PipedOutputStream(input)
        val commands = Channel<JSONObject>(Channel.UNLIMITED)
        val events = Channel<Frame>(Channel.UNLIMITED)
        override val output = object : ByteArrayOutputStream() {
            override fun flush() {
                commands.trySend(JSONObject(toString("UTF-8")))
                reset()
            }
        }
        val cli = CliSession(thread.program, this, false) { events.trySend(it) }

        suspend fun deliver(message: String, rounds: ParallelRounds) {
            bridge.write((message + "\n").toByteArray())
            bridge.flush()
            thread.receive(events.receive(), rounds) { }
        }

        override fun close() {
            bridge.close()
            input.close()
        }
    }

    @Test fun onlyFinalBodyEntersTheConsentedSummary() = runBlocking {
        withTimeout(8000) {
            val a = Pipe(AgentThread(AgentProgram.CODEX, "a"))
            val b = Pipe(AgentThread(AgentProgram.QWEN, "b"))
            val pipes = mapOf("a" to a, "b" to b)
            val jobs = pipes.values.map { launch(Dispatchers.IO) { runCatching { it.cli.run() } } }
            val rounds = ParallelRounds({ true }, { id ->
                pipes.getValue(id).thread.run {
                    ParallelPeer(id, connection, attempt, program.title, title, "", live && !running)
                }
            }, { id, text ->
                val pipe = pipes.getValue(id)
                pipe.thread.begin(text)
                launch(start = CoroutineStart.UNDISPATCHED) { pipe.cli.prompt(text) }
            }, { fail("意外停止") })
            try {
                for ((id, p) in pipes) {
                    p.thread.connection = "连接-$id"
                    assertEquals("init", p.commands.receive().getString("type"))
                    p.deliver("""{"type":"ready"}""", rounds)
                    p.thread.begin("先前问题")
                    p.thread.update(mapOf("type" to "chunk", "text" to "旧回复"))
                    p.thread.update(mapOf("type" to "done"))
                    p.thread.draft = "保留草稿"
                }
                rounds.start(rounds.token, listOf("a", "b"), "评审", "independent", emptyMap(),
                    pipes.mapValues { it.value.thread.marker }, "a", true)
                assertEquals("评审", a.commands.receive().getString("text"))
                assertEquals("评审", b.commands.receive().getString("text"))
                a.deliver("""{"type":"text","text":"初稿不发"}""", rounds)
                a.deliver("""{"type":"tool","callId":"step","name":"试运行","status":"running"}""", rounds)
                assertTrue(rounds.frames.toString().contains("tool=true"))
                a.deliver("""{"type":"text","text":"正式答复甲"}""", rounds)
                a.deliver("""{"type":"done"}""", rounds)
                assertTrue(a.commands.tryReceive().isFailure)
                b.deliver("""{"type":"text","text":"正式答复乙"}""", rounds)
                b.deliver("""{"type":"done"}""", rounds)
                val summary = a.commands.receive().getString("text")
                assertTrue("正式答复甲" in summary && "正式答复乙" in summary)
                assertFalse("初稿不发" in summary || "试运行" in summary || "旧回复" in summary || "先前问题" in summary)
                a.deliver("""{"type":"text","text":"汇总结果"}""", rounds)
                a.deliver("""{"type":"done"}""", rounds)
                assertFalse(rounds.active)
                assertTrue(rounds.frames.toString().contains("汇总结果"))
                assertEquals("保留草稿", a.thread.draft)
                assertTrue(a.thread.history.any { it["text"] == "初稿不发" })
                assertTrue(b.commands.tryReceive().isFailure)
            } finally {
                pipes.values.forEach { it.cli.close() }
                jobs.forEach { it.cancelAndJoin() }
            }
        }
    }

    @Test fun archivedPreviewCanFallBackToPreviousReplyButLiveAnswersCannot() {
        val thread = AgentThread(AgentProgram.QWEN)
        thread.update(mapOf("type" to "ready"))
        thread.begin("已完成的问题")
        thread.update(mapOf("type" to "chunk", "text" to "已完成的回复"))
        thread.update(mapOf("type" to "done"))
        thread.begin("中断的问题")
        assertNull(thread.preview)
        thread.live = false
        thread.running = false
        assertEquals("已完成的回复", thread.preview)
        assertEquals("", thread.latest)
    }
}
