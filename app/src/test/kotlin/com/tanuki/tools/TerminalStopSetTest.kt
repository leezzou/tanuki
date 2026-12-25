package com.tanuki.tools

import com.tanuki.runtime.AgentPipe
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TerminalStopSetTest {
    private class Pipe : AgentPipe {
        private val source = PipedOutputStream()
        override val input = PipedInputStream(source, 4096)
        override val output = ByteArrayOutputStream()
        @Volatile var closed = false
        override fun close() { closed = true; source.close(); input.close() }
    }

    @Test fun inputAttachmentRenameAndReplacementsRejectTheEntireSet() = runBlocking {
        val pipes = mutableListOf<Pipe>()
        val tabs = LocalTerminals(this) { Pipe().also { pipes += it } }
        val first = tabs.create(80,24)
        val second = tabs.create(80,24)
        var feed = second.attach()
        var closures = 0
        suspend fun refuse(change: suspend () -> Unit) {
            val old = checkNotNull(tabs.stopSet())
            change()
            assertFalse(tabs.closeConfirmed(old) { closures++; true })
            assertEquals(0, closures)
            assertFalse(pipes.first().closed)
            assertSame(first,tabs.find(first.id))
        }
        try {
            refuse { second.write(feed,"新输入") }
            refuse { second.resize(feed,100,29) }
            refuse { second.rename("示例") }
            refuse { feed = second.attach() }
            refuse { assertTrue(second.pauseDisplay(feed)) }
            refuse { feed = second.resumeDisplay(feed) }
            refuse { tabs.close(tabs.create(80,24).id) }
            refuse { tabs.close(second.id); tabs.create(80,24) }
            val expected = checkNotNull(tabs.stopSet())
            assertEquals(2, expected.operations.size)
            assertFalse(tabs.closeConfirmed(expected) { false })
            assertEquals(2, tabs.list().size)
            assertTrue(tabs.closeConfirmed(expected) { closures++; true })
            assertEquals(1,closures)
            assertTrue(tabs.list().isEmpty())
            assertTrue(pipes.all { it.closed })
            assertFalse(tabs.closeConfirmed(expected) { fail(); true })
            val later = tabs.create(80,24)
            assertFalse(tabs.closeConfirmed(expected) { fail(); true })
            assertSame(later,tabs.find(later.id))
        } finally { tabs.list().forEach { tabs.close(it["id"] as String) } }
    }

    @Test fun exitedTabsRemainReadableAndCreatingAnotherTabInvalidatesStop() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val first = Pipe()
        var attempt = 0
        val tabs = LocalTerminals(this) {
            when (++attempt) {
                1 -> first
                2 -> Pipe()
                else -> { waiting.await(); Pipe() }
            }
        }
        val saved = tabs.create(80,24)
        val live = tabs.create(80,24)
        try {
            first.close()
            withTimeout(3000L) { while (saved.info()["state"] != "exited") delay(10) }
            val expected = checkNotNull(tabs.stopSet())
            assertEquals(setOf(live.id),expected.operations.keys)
            val creating = async(start = CoroutineStart.UNDISPATCHED) { tabs.create(80,24) }
            assertNull(tabs.stopSet())
            assertFalse(tabs.closeConfirmed(expected) { fail(); true })
            waiting.complete(Unit)
            tabs.close(creating.await().id)
            assertFalse(tabs.closeConfirmed(expected) { fail(); true })
            assertTrue(tabs.closeConfirmed(checkNotNull(tabs.stopSet())) { true })
            assertSame(saved,tabs.find(saved.id))
        } finally {
            waiting.complete(Unit)
            tabs.list().forEach { tabs.close(it["id"] as String) }
        }
    }
}
