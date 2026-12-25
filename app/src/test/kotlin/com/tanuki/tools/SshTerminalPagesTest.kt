package com.tanuki.tools

import com.tanuki.runtime.SshPty
import com.tanuki.runtime.finalStatus
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SshTerminalPagesTest {
    private class Pty : SshPty {
        val closed = AtomicBoolean()
        val sent = PipedOutputStream()
        override val input = PipedInputStream(sent, 65536)
        @Volatile var beforeWrite: () -> Unit = {}
        @Volatile var beforeResize: () -> Unit = {}
        @Volatile var lastSize: Pair<Int, Int>? = null
        override val output = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                beforeWrite()
                super.write(b, off, len)
            }
        }
        @Volatile override var exitCode: Int? = 17
        @Volatile var delayed = false
        val draining = AtomicBoolean()
        override val awaitingExit: Boolean get() {
            draining.set(true)
            return delayed
        }
        override fun resize(cols: Int, rows: Int) { beforeResize(); lastSize = cols to rows }
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            sent.close()
            input.close()
        }
        fun text() = output.toString("UTF-8")
    }

    private class Env(scope: CoroutineScope) {
        @Volatile var host: Int? = 7
        @Volatile var token = "scope"
        val opened = mutableListOf<Pty>()
        val sizes = mutableListOf<Pair<Int, Int>>()
        val ended = mutableListOf<Pair<String,Boolean>>()
        var during: suspend () -> Unit = {}
        val pages = SshTerminalPages(scope, { if (it == token) host else null },
            { id, cols, rows, current ->
                check(id == host && current())
                sizes.add(cols to rows)
                Pty().also { opened += it; during() }
            }, { page, lost -> ended += page.id to lost })
        fun bind(id: String = "first") = pages.bind(id, token, true)
    }

    private suspend fun until(done: () -> Boolean) {
        withTimeout(3000) { while (!done()) delay(3) }
    }

    @Test fun noShellCallUnlessAllSshScopeSessionPageAndModeFieldsAgree() = runBlocking {
        val env = Env(this)
        val pages = env.pages
        try {
            assertNull(pages.requestScope("p", "dsh", null, false, true))
            assertNull(pages.requestScope("p", "local", null, true, true))
            assertEquals("scope", pages.requestScope("p", "ssh", "scope", false, false))
            fun rejected(block: () -> Unit) = assertThrows(SshTerminalUnavailable::class.java) { block() }
            rejected { pages.requestScope("p", "ssh", null, false, false) }
            rejected { pages.requestScope("p", "local", "scope", true, false) }
            rejected { pages.requestScope("p", "dsh", "scope", false, false) }
            rejected { pages.requestScope("p", "ssh", "scope", true, false) }
            rejected { pages.requestScope("p", "ssh", "scope", false, true) }
            rejected { pages.bind("p", "scope", false) }
            rejected { pages.bind("p", "unrelated", true) }
            val page = env.bind("p")
            assertSame(page, pages.bind("p", "scope", false))
            rejected { pages.requestScope("p", "local", null, true, false) }
            rejected { pages.requestScope("p", "dsh", null, false, false) }
            rejected { pages.dispose("p", "other") }
            assertTrue(page.current())
            assertTrue(env.opened.isEmpty())
        } finally { pages.close() }
    }

    @Test fun rawUtf8PromptExitAndControlInputNeverUseLocalJsonFraming() = runBlocking {
        val env = Env(this)
        try {
            val page = env.bind()
            val tab = page.tabs.create(1000,0)
            assertEquals(500 to 1, env.sizes.single())
            assertEquals("SSH", tab.info()["title"])
            assertEquals("", tab.info()["cwd"])
            val pipe = env.opened.single()
            val view = tab.attach()
            assertEquals("snapshot", view.receive()["type"])
            assertEquals("", pipe.text())
            val prompt = "豆芽🌱\u001b[1m> "
            val bytes = prompt.toByteArray()
            pipe.sent.write(bytes,0,7)
            pipe.sent.flush()
            delay(20)
            pipe.sent.write(bytes,7,bytes.size-7)
            pipe.sent.flush()
            var actual = ""
            withTimeout(3000) {
                while (actual.length < prompt.length) actual += view.receive()["data"] as String
            }
            assertEquals(prompt, actual)
            val keys = "\u001b[A\r\u0003你好🌱"
            tab.write(view, keys)
            tab.resize(view, 132, 52)
            until { pipe.lastSize == 132 to 52 && pipe.text() == keys }
            pipe.sent.close()
            val exit = withTimeout(3000) { view.receive() }
            assertEquals("state", exit["type"])
            assertEquals(false, exit["writable"])
            assertEquals(17, tab.info()["exitCode"])
            assertThrows(IllegalStateException::class.java) { tab.write(view, "stale") }
            assertEquals(keys, pipe.text())
        } finally { env.pages.close() }
    }

    @Test fun eofFlushesTheTailBeforeDelayedExitAndBlocksFurtherInput() = runBlocking {
        val env = Env(this)
        try {
            val tab = env.bind().tabs.create(80,24)
            val view = tab.attach()
            val pipe = env.opened.single()
            view.receive()
            pipe.exitCode = null
            pipe.delayed = true
            pipe.sent.write("末尾".toByteArray())
            pipe.sent.close()
            assertEquals("末尾",withTimeout(3000) { view.receive()["data"] })
            until { pipe.draining.get() }
            assertFalse(pipe.closed.get())
            assertThrows(IllegalStateException::class.java) { tab.write(view,"late") }
            val reopened = tab.attach()
            assertEquals(false, reopened.receive()["writable"])
            assertThrows(IllegalStateException::class.java) { tab.write(reopened,"later") }
            pipe.exitCode = 17
            val end = withTimeout(3000) { reopened.receive() }
            assertEquals("state",end["type"])
            assertEquals(17,tab.info()["exitCode"])
            assertEquals("",pipe.text())
        } finally { env.pages.close() }
    }

    @Test fun exitStatusIsOptionalAndAnUnresponsiveChannelIsBounded() = runBlocking {
        val pipe = Pty()
        try {
            pipe.exitCode = null
            assertNull(pipe.finalStatus())
            pipe.delayed = true
            assertNull(withTimeout(2000) { pipe.finalStatus(40) })
            pipe.exitCode = 0
            assertEquals(0,pipe.finalStatus())
        } finally { pipe.close() }
    }

    @Test fun lateQueuedInputAndResizeCannotCrossAttachments() = runBlocking {
        val env = Env(this)
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(2)
        try {
            val tab = env.bind().tabs.create(90,30)
            val pipe = env.opened.single()
            val first = tab.attach()
            first.receive()
            val pause = { entered.countDown(); check(gate.await(5,TimeUnit.SECONDS)) }
            pipe.beforeWrite = pause
            pipe.beforeResize = pause
            tab.write(first,"start")
            tab.resize(first, 95, 35)
            until { entered.count == 0L }
            tab.write(first,"wrong-window")
            tab.resize(first,96,36)
            val second = tab.attach()
            second.receive()
            assertThrows(IllegalStateException::class.java) { tab.write(first,"obsolete") }
            assertThrows(IllegalStateException::class.java) { tab.resize(first,77,22) }
            tab.write(second,"new")
            tab.resize(second,109,48)
            gate.countDown()
            until { pipe.text() == "startnew" && pipe.lastSize == 109 to 48 }
            assertTrue(tab.pauseDisplay(second))
            assertThrows(IllegalStateException::class.java) { tab.write(second,"paused") }
            val resumed = tab.resumeDisplay(second)
            tab.write(resumed,"resumed")
            until { pipe.text() == "startnewresumed" }
        } finally { gate.countDown(); env.pages.close() }
    }

    @Test fun twoPagesDoNotShareEventsWindowsOrInputAndSlowResizesDoNotBlockTyping() = runBlocking {
        val env = Env(this)
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        try {
            val a = env.bind("a")
            val b = env.bind("b")
            val first = a.tabs.create(90,30)
            val second = b.tabs.create(120,48)
            val x = first.attach()
            val y = second.attach()
            val eventA = a.event("same-ticket", x.receive())!!
            val eventB = b.event("same-ticket", y.receive())!!
            assertEquals("a",eventA["page"])
            assertEquals("b",eventB["page"])
            assertEquals("scope",eventB["sshScope"])
            assertThrows(IllegalStateException::class.java) { b.tabs.find(first.id) }
            assertThrows(IllegalStateException::class.java) { first.write(y, "wrong") }
            env.opened[0].beforeResize = { entered.countDown(); check(gate.await(5,TimeUnit.SECONDS)) }
            first.resize(x,96,32)
            until { entered.count == 0L }
            first.write(x, "left")
            second.write(y, "right")
            until { env.opened[0].text() == "left" && env.opened[1].text() == "right" }
            gate.countDown()
            env.pages.dispose("a","scope")
            assertFalse(a.current())
            assertNull(a.event("same-ticket",eventA))
            assertTrue(env.opened[0].closed.get())
            assertTrue(b.current())
            second.write(y, "!")
            until { env.opened[1].text() == "right!" }
            assertEquals(listOf("a" to false),env.ended)
        } finally { gate.countDown(); env.pages.close() }
    }

    @Test fun disconnectOrReauthenticationBlocksOldInputAndOnlyEmitsAnIdentityNotice() = runBlocking {
        val env = Env(this)
        try {
            val page = env.bind()
            val tab = page.tabs.create(90,30)
            val feed = tab.attach()
            val snapshot = feed.receive()
            assertNotNull(page.event("t", snapshot))
            env.host = 9
            assertNull(page.event("t", snapshot))
            assertThrows(IllegalStateException::class.java) { tab.write(feed,"late") }
            assertThrows(SshTerminalUnavailable::class.java) { env.bind() }
            env.pages.prune()
            env.pages.prune()
            assertEquals(listOf("first" to true),env.ended)
            assertTrue(env.opened.single().closed.get())
            assertTrue(page.tabs.list().isEmpty())
            assertEquals(mapOf("type" to "disconnected", "page" to page.id,
                "sshScope" to "scope","attachment" to "t"),page.disconnected("t"))
            env.token = "next"
            val newPage = env.bind()
            assertThrows(SshTerminalUnavailable::class.java) { env.pages.dispose("first","scope") }
            assertTrue(newPage.current())
            env.host = null
            env.pages.prune()
            assertFalse(newPage.current())
            assertThrows(SshTerminalUnavailable::class.java) { env.bind() }
            assertTrue(env.opened.single().text().isEmpty())
        } finally { env.pages.close() }
    }

    @Test fun pageDisposalDuringHandshakeClosesLateChannelAndNeverPublishesIt() = runBlocking {
        val env = Env(this)
        val ready = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        try {
            env.during = { ready.complete(Unit); resume.await() }
            val old = env.bind()
            val opening = async { runCatching { old.tabs.create(88,21) } }
            withTimeout(3000) { ready.await() }
            env.pages.dispose("first", "scope")
            val fresh = env.bind()
            resume.complete(Unit)
            assertTrue(opening.await().isFailure)
            assertTrue(env.opened.single().closed.get())
            assertTrue(old.tabs.list().isEmpty())
            assertTrue(fresh.tabs.list().isEmpty())
            assertTrue(runCatching { old.tabs.create(88,21) }.isFailure)
        } finally { resume.complete(Unit); env.pages.close() }
    }

    @Test fun parallelOpensRespectPerPageLimitAndReleaseEveryChannelOnExit() = runBlocking {
        val env = Env(this)
        try {
            val a = env.bind("left")
            val b = env.bind("right")
            env.during = { yield() }
            val calls = (0..15).map { n ->
                async { runCatching { (if (n%2 == 0) a else b).tabs.create(80 + n,32) } }
            }.awaitAll()
            assertEquals(12,calls.count { it.isSuccess })
            assertEquals(6,a.tabs.list().size)
            assertEquals(6,b.tabs.list().size)
            assertEquals(12,env.opened.size)
            env.pages.close()
            assertTrue(env.opened.all { it.closed.get() })
            assertFalse(a.current())
            assertFalse(b.current())
        } finally { env.pages.close() }
    }
}
