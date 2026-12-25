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
    private class Pipe(val thread: AgentThread, authorize: (suspend () -> JSONObject)? = null) : AgentPipe {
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
        val cli = CliSession(thread.program, this, false, authorize) { events.trySend(it) }

        fun send(message: String) {
            bridge.write((message + "\n").toByteArray())
            bridge.flush()
        }

        suspend fun deliver(message: String, rounds: ParallelRounds) {
            send(message)
            thread.receive(events.receive(), rounds) { }
        }

        fun exit() = bridge.close()

        override fun close() {
            bridge.close()
            input.close()
        }
    }

    @Test fun changingCodexModelRestoresOnlyTextAndWaitsForANewPrompt() = runBlocking {
        withTimeout(8000) {
            val thread = AgentThread(AgentProgram.CODEX)
            val rounds = ParallelRounds({ true }, { null }, { _, _ -> fail("不可自动重发") }, {})
            val initial = ChannelBinding("fixture", "test-revision", "flash", thread.program, false)
            val target = initial.copy(model = "pro")
            val grants = mutableListOf<String>()

            suspend fun open(binding: ChannelBinding): Pair<Pipe, JSONObject> {
                val pipe = Pipe(thread) {
                    grants += binding.model
                    JSONObject().put("provider", "openai").put("apiKey", "synthetic-only")
                }
                thread.connection = binding.model
                thread.activeModel = binding.model
                thread.channel = binding
                val config = binding.config()
                thread.restoreCliContext()(config)
                thread.job = launch(Dispatchers.IO) { pipe.cli.run(config) }
                val init = pipe.commands.receive()
                assertEquals("init", init.getString("type"))
                assertEquals(binding.model, init.getString("model"))
                assertFalse(init.has("apiKey"))
                pipe.deliver("""{"type":"ready"}""", rounds)
                return pipe to init
            }

            suspend fun prompt(pipe: Pipe, text: String) {
                thread.models.checkSend(thread.models.ticket)
                thread.stageSend(text)
                thread.dispatchPrompt()
                pipe.cli.prompt(text)
                val request = pipe.commands.receive()
                assertEquals("prompt", request.getString("type"))
                assertEquals(text, request.getString("text"))
                pipe.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                assertEquals("access", pipe.commands.receive().getString("type"))
                pipe.deliver("""{"type":"modelStarted"}""", rounds)
            }

            try {
                val (first, start) = open(initial)
                assertFalse(start.has("history") || start.has("sessionId"))
                prompt(first, "问题一")
                first.deliver("""{"type":"session","id":"old-thread"}""", rounds)
                first.deliver("""{"type":"text","text":"回答一"}""", rounds)
                thread.draft = "未提交"
                val selected = CliSelection.launched(AgentModelChoice(target.id, target.revision, target.model))
                val switch = thread.models.begin(thread.models.ticket, selected, true)
                assertEquals("flash", thread.activeModel)
                first.deliver("""{"type":"done"}""", rounds)
                assertTrue(thread.models.consume(switch))
                assertTrue(first.commands.tryReceive().isFailure)
                thread.endConnection(keepText = true)
                thread.job!!.join()
                thread.models.pin(selected)
                val (second, restored) = open(target)
                assertFalse(restored.has("sessionId"))
                assertEquals(listOf("问题一", "回答一"), restored.getJSONArray("history").objects().map { it.getString("text") })
                assertFalse("未提交" in restored.toString())
                assertTrue(second.commands.tryReceive().isFailure)
                assertEquals(listOf("flash"), grants)
                prompt(second, "问题二")
                second.deliver("""{"type":"text","text":"回答二"}""", rounds)
                second.deliver("""{"type":"done"}""", rounds)
                assertEquals(listOf("flash", "pro"), grants)
                assertEquals(listOf("问题一", "回答一", "问题二", "回答二"), thread.history.map { it["text"] })
                assertEquals("未提交", thread.draft)
            } finally {
                thread.job?.cancelAndJoin()
            }
        }
    }

    @Test fun abruptEofKeepsTheVisibleReplyWithoutSubmittingItAgain() = runBlocking {
        withTimeout(8000) {
            val thread = AgentThread(AgentProgram.CODEX).apply { connection = "first" }
            val pipe = Pipe(thread)
            val rounds = ParallelRounds({ true }, { null }, { _, _ -> fail("不可重发") }, {})
            val worker = async(Dispatchers.IO) { runCatching { pipe.cli.run() }.exceptionOrNull() }
            thread.job = worker
            try {
                assertEquals("init", pipe.commands.receive().getString("type"))
                pipe.deliver("""{"type":"ready"}""", rounds)
                thread.begin("合成任务")
                pipe.cli.prompt("合成任务")
                assertEquals("prompt", pipe.commands.receive().getString("type"))
                pipe.deliver("""{"type":"tool","callId":"one","name":"读取页面","status":"completed"}""", rounds)
                pipe.deliver("""{"type":"tool","callId":"two","name":"提议修改项目文件","status":"running"}""", rounds)
                pipe.deliver("""{"type":"text","text":"已显示的回答片段🌱"}""", rounds)
                thread.draft = "下一条草稿"
                pipe.exit()
                val failure = worker.await()
                assertTrue(failure is CliSession.Failure)
                assertTrue(thread.finishConnection(worker, failure?.message))
                assertFalse(thread.live || thread.running)
                assertEquals("下一条草稿", thread.draft)
                assertEquals(0, thread.response)
                assertTrue(thread.stream.isEmpty())
                val last = thread.history.last()
                assertEquals("已显示的回答片段🌱", last["text"])
                assertEquals(true, last["partial"])
                assertEquals(true, last["interrupted"])
                assertTrue(runCatching { thread.history.retryPrompt(last["seq"] as Int) }.isFailure)
                val steps = thread.history.mapNotNull { (it["steps"] as? List<*>)?.singleOrNull() as? Map<*, *> }
                assertEquals(listOf("SUCCESS", "CANCELLED"), steps.map { it["status"] })
                assertTrue(pipe.commands.tryReceive().isFailure)
                // 显式重新连接时只传背景，不重发任务，不恢复临时工具或审批。
                val next = Pipe(thread)
                val config = JSONObject().put("history", AgentArchive.transcript(thread.history, 30000))
                val resumed = launch(Dispatchers.IO) { runCatching { next.cli.run(config) } }
                thread.job = resumed
                try {
                    val init = next.commands.receive()
                    assertEquals("init", init.getString("type"))
                    assertFalse(init.has("sessionId"))
                    assertFalse(init.toString().contains("提议修改项目文件"))
                    next.deliver("""{"type":"ready"}""", rounds)
                    assertTrue(thread.live && !thread.running)
                    assertTrue(next.commands.tryReceive().isFailure)
                    assertEquals("下一条草稿", thread.draft)
                } finally {
                    next.cli.close()
                    resumed.cancelAndJoin()
                }
            } finally {
                pipe.cli.close()
                worker.cancelAndJoin()
            }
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
