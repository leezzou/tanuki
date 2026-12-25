package com.tanuki.tools

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TerminalDisplayTest {
    private fun output(size: Int) = mapOf("type" to "output", "data" to "x".repeat(size))

    @Test fun capsPacketsAndUnitsUntilTheSpecificBatchIsConsumed() = runBlocking {
        val display = TerminalDisplay()
        val events = mutableListOf<Map<String,Any?>>()
        val sender = async(start = CoroutineStart.UNDISPATCHED) {
            repeat(4) { assertTrue(display.send(output(16384), events::add)) }
            repeat(8) { assertTrue(display.send(output(1), events::add)) }
            assertTrue(display.send(mapOf("type" to "state"), events::add))
        }
        assertEquals(2, events.size)
        assertEquals(1L, events.last()["displaySequence"])
        display.consumed(2L)
        yield()
        assertEquals(2, events.size)
        display.consumed(1L)
        withTimeout(1000) { while (events.size < 4) yield() }
        assertEquals(2L, events.last()["displaySequence"])
        display.consumed(1L)
        yield()
        assertEquals(4,events.size)
        display.consumed(2L)
        withTimeout(1000) { while (events.size < 12) yield() }
        assertEquals(3L, events.last()["displaySequence"])
        display.consumed(3L)
        withTimeout(1000) { sender.await() }
        assertEquals("state",events.last()["type"])
        assertEquals(3,events.count { "displaySequence" in it })
    }

    @Test fun aStalledOrStaleConsumerCannotReleaseAnotherDisplay() = runBlocking {
        val old = TerminalDisplay(40)
        val next = TerminalDisplay()
        val full = output(16384)
        assertTrue(old.send(full) {})
        assertFalse(old.send(full) {})
        assertTrue(next.send(full) {})
        val blocked = async(start = CoroutineStart.UNDISPATCHED) { next.send(full) {} }
        old.consumed(1)
        yield()
        assertFalse(blocked.isCompleted)
        next.consumed(1)
        assertTrue(withTimeout(1000) { blocked.await() })
    }

    @Test fun oneMiBCompleteAndOrderedWithBoundedSynchronousWork() = runBlocking {
        val screen = TerminalDisplay()
        val bytes = StringBuilder()
        var groups = 0
        var outstanding = 0
        val expected = List(64) { i -> "$i".padEnd(16384,'-') }
        expected.forEach { body ->
            val frame = mapOf("type" to "output", "data" to body)
            assertTrue(screen.send(frame) {
                val text = it["data"] as String
                outstanding += text.length
                assertTrue(outstanding <= 32768)
                bytes.append(text)
                val index = it["displaySequence"] as? Long
                if (index != null) {
                    groups++
                    assertEquals(groups.toLong(),index)
                    outstanding = 0
                    screen.consumed(index)
                }
            })
        }
        assertEquals(32,groups)
        assertTrue(bytes.toString()==expected.joinToString(""))
    }
}
