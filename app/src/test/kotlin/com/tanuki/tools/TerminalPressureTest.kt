package com.tanuki.tools

import com.tanuki.runtime.AgentPipe
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 合成管道不启动 shell。保留真实逐行 JSON、合包器、会话队列和末尾状态。 */
class TerminalPressureTest {
    private class Pipe(override val output: ByteArrayOutputStream = ByteArrayOutputStream()) : AgentPipe {
        val source = PipedOutputStream()
        override val input = PipedInputStream(source, 65536)
        override fun close() { source.close(); input.close() }

        fun send(text: String) {
            source.write((JSONObject().put("data", text).toString() + "\n").toByteArray())
            source.flush()
        }

        fun end() {
            source.write("{\"ok\":true}\n".toByteArray())
            source.flush()
        }
    }

    @Test fun aBackgroundDisplayResumesOnlyOnceWithoutSendingInputAgain() = runBlocking {
        val pipe = Pipe()
        val tab = LocalTerminal(this, pipe, 80, 24)
        try {
            val first = tab.attach()
            first.receive()
            tab.write(first, "输入只发送一次")
            withTimeout(1500) { while (pipe.output.toString("UTF-8").count { it == '\n' } < 2) delay(5) }
            val display = TerminalDisplay(50)
            pipe.send("z".repeat(32768))
            assertTrue(display.send(first.receive()) {})
            assertFalse(display.send(first.receive()) {})
            assertTrue(tab.pauseDisplay(first))
            first.cancel()
            assertThrows(IllegalStateException::class.java) { tab.write(first, "旧连接") }
            repeat(5) { pipe.send("$it".repeat(16384)) }
            pipe.send("后台末尾🌱")
            val next = tab.resumeDisplay(first)
            val screen = StringBuilder(next.receive()["screen"] as String)
            withTimeout(2000) {
                while (!screen.endsWith("后台末尾🌱")) screen.append(next.receive()["data"])
            }
            assertTrue(screen.endsWith("4".repeat(16384) + "后台末尾🌱"))
            assertThrows(IllegalStateException::class.java) { tab.resumeDisplay(first) }
            assertThrows(IllegalStateException::class.java) { tab.write(first, "过期") }
            assertEquals(2, pipe.output.toString("UTF-8").count { it == '\n' })
            assertEquals("running", tab.info()["state"])
        } finally { tab.close() }
    }

    @Test fun resumeCannotDisplaceAnotherReaderEvenIfTheReplacementHasLeft() = runBlocking {
        val pipe = Pipe()
        val tab = LocalTerminal(this, pipe, 80, 24)
        try {
            val first = tab.attach()
            assertThrows(IllegalStateException::class.java) { tab.resumeDisplay(first) }
            assertTrue(tab.pauseDisplay(first))
            first.cancel()
            val other = tab.attach()
            assertFalse(tab.pauseDisplay(first))
            assertThrows(IllegalStateException::class.java) { tab.resumeDisplay(first) }
            tab.write(other, "仍可输入")
            assertTrue(tab.pauseDisplay(other))
            other.cancel()
            assertThrows(IllegalStateException::class.java) { tab.resumeDisplay(first) }
            pipe.send("只读的末尾")
            pipe.end()
            withTimeout(2000) { while (tab.info()["state"] != "exited") delay(5) }
            val readonly = tab.resumeDisplay(other)
            val snapshot = readonly.receive()
            assertEquals(false, snapshot["writable"])
            assertEquals("只读的末尾", snapshot["screen"])
            assertTrue(readonly.receiveCatching().isClosed)
            assertThrows(IllegalStateException::class.java) { tab.write(readonly, "已退出") }
            Unit
        } finally { tab.close() }
    }

    @Test fun aFullDisplayKeepsInputAliveAndCancelDoesNotCloseTheShell() = runBlocking {
        val pipe = Pipe()
        val tab = LocalTerminal(this,pipe,80,24)
        try {
            val first = tab.attach()
            first.receive()
            // 本机显示最多提前排两包。计入待交付的一包、测试管道和字符读取缓冲，
            // 未消费时，生产者也不应把整段 256 KiB 文字挤到按键前面。
            val ready = CompletableDeferred<Unit>()
            val pipelined = CompletableDeferred<Unit>()
            val producer = launch(Dispatchers.IO) {
                repeat(64) {
                    pipe.send("a".repeat(16384))
                    if (it == 4) ready.complete(Unit)
                    if (it == 15) pipelined.complete(Unit)
                }
                pipe.send("完成🌱")
            }
            withTimeout(5000) { ready.await() }
            assertNull(withTimeoutOrNull(250) { pipelined.await() })
            assertTrue(producer.isActive)
            val text = "🌱".repeat(1024)
            tab.write(first,text)
            tab.resize(first,96,33)
            withTimeout(1500) { while (pipe.output.toString("UTF-8").count { it == '\n' } < 3) delay(5) }
            first.cancel()
            val next = tab.attach()
            val buffer = StringBuilder(next.receive()["screen"] as String)
            withTimeout(5000) {
                while (!buffer.endsWith("完成🌱")) buffer.append(next.receive()["data"])
                producer.join()
            }
            assertEquals("running",tab.info()["state"])
            assertThrows(IllegalStateException::class.java) { tab.write(first,"stale") }
            tab.write(next,"second")
            withTimeout(1500) { while (pipe.output.toString("UTF-8").count { it == '\n' } < 4) delay(5) }
            val rows = pipe.output.toString("UTF-8").lineSequence().filter(String::isNotBlank).map(::JSONObject).toList()
            assertEquals(listOf("open","write","resize","write"),rows.map { it.getString("type") })
            assertTrue(text == rows[1].getString("data"))
            assertEquals("second",rows.last().getString("data"))
        } finally {
            tab.close()
        }
    }

    @Test fun writeQueueRejectsOverflowWithoutReplayingOrTruncatingAcceptedInput() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocked = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                entered.countDown()
                check(release.await(5,TimeUnit.SECONDS))
                super.write(b,off,len)
            }
        }
        val pipe = Pipe(blocked)
        val tab = LocalTerminal(this,pipe,80,24)
        try {
            val feed = tab.attach()
            feed.receive()
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            val events = List(128) { i -> "输入🌱$i" }
            events.forEach { tab.write(feed,it) }
            assertThrows(IllegalStateException::class.java) { tab.write(feed,"overflow") }
            assertThrows(IllegalStateException::class.java) { tab.resize(feed,100,50) }
            assertEquals(80,tab.info()["cols"])
            release.countDown()
            withTimeout(3000) { while (blocked.toString("UTF-8").count { it == '\n' } < 129) delay(5) }
            val sent = blocked.toString("UTF-8").lines().drop(1).filter(String::isNotBlank)
            assertEquals(events,sent.map { JSONObject(it).getString("data") })
        } finally {
            release.countDown()
            tab.close()
        }
    }

    @Test fun unexpectedEofFlushesTheLastIncompleteBatchAndRejectsFurtherInput() = runBlocking {
        val pipe = Pipe()
        val tab = LocalTerminal(this,pipe,80,24)
        try {
            val feed = tab.attach()
            feed.receive()
            pipe.send("末尾🌱")
            pipe.source.close()
            withTimeout(2000) {
                assertEquals("末尾🌱",feed.receive()["data"])
                val last = feed.receive()
                assertEquals("state",last["type"])
                assertEquals(false,last["writable"])
                assertTrue(feed.receiveCatching().isClosed)
            }
            assertEquals("exited",tab.info()["state"])
            assertNull(tab.info()["exitCode"])
            assertThrows(IllegalStateException::class.java) { tab.write(feed,"late") }
            Unit
        } finally {
            tab.close()
        }
    }

    @Test fun slowDisplayKeepsOneMiBOrderedIncludingExit() = runBlocking {
        val pipe = Pipe()
        val tab = LocalTerminal(this, pipe, 80,24)
        try {
            val feed = tab.attach()
            assertEquals("snapshot",feed.receive()["type"])
            val parts = List(64) { i -> i.toString().padEnd(16384, 'x') }
            val full = CompletableDeferred<Unit>()
            val started = System.nanoTime()
            val producer = launch(Dispatchers.IO) {
                parts.forEachIndexed { i, text ->
                    pipe.send(text)
                    if (i == 4) full.complete(Unit)
                }
                pipe.end()
            }
            withTimeout(5000) { full.await() }
            // 首次绘制稍慢。若生产者只用 trySend，队列满后就丢失显示连接。
            delay(80)
            val received = StringBuilder()
            var state: Map<String, Any?>? = null
            withTimeout(8000) {
                for (frame in feed) when (frame["type"]) {
                    "output" -> {
                        assertNull(state)
                        received.append(frame["data"])
                        delay(2)
                    }
                    "state" -> state = frame
                    else -> fail("非预期帧")
                }
                producer.join()
            }
            val elapsed = (System.nanoTime() - started)/1000000L
            println("DOUYA_TERMINAL slowReadMs=$elapsed chars=${received.length} state=${state != null}")
            assertEquals(1048576,received.length)
            assertTrue(received.toString() == parts.joinToString(""))
            assertEquals(false, state?.get("writable"))
            assertEquals("exited", (state?.get("info") as Map<*, *>)["state"])
        } finally {
            tab.close()
        }
    }

    @Test fun exitOnFullQueueDoesNotLeaveDisplayWritable() = runBlocking {
        val pipe = Pipe()
        val tab = LocalTerminal(this, pipe, 80,24)
        try {
            val feed = tab.attach()
            feed.receive()
            val producer = launch(Dispatchers.IO) {
                repeat(32) { pipe.send("a".repeat(16384)) }
                pipe.end()
            }
            val events = mutableListOf<String>()
            withTimeout(5000) {
                // 保留末两包填满显示队列，退出后再继续取。终态不能抢在文字前面。
                repeat(30) { events += feed.receive()["type"].toString() }
                while(tab.info()["state"]=="running") delay(10)
                assertThrows(IllegalStateException::class.java) { tab.write(feed, "晚到的按键") }
                for(frame in feed) events += frame["type"].toString()
                producer.join()
            }
            assertEquals(32,events.count { it=="output" })
            assertEquals("state",events.last())
        } finally {
            tab.close()
        }
    }
}
