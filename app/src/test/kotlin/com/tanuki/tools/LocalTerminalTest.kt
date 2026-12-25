package com.tanuki.tools

import com.tanuki.runtime.AgentPipe
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.consumeEach
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalTerminalTest {
    private class Pipe : AgentPipe {
        val sent = PipedOutputStream()
        override val input = PipedInputStream(sent, 65536)
        override val output = ByteArrayOutputStream()
        var closed = false
        override fun close() { closed = true; sent.close(); input.close() }
        fun send(data: String) {
            sent.write((data + "\n").toByteArray())
            sent.flush()
        }
    }

    @Test fun attachRetainsOutputAndRevokesThePreviousInputStream() = runBlocking {
        val pipe = Pipe()
        val tabs = LocalTerminals(this) { pipe }
        val tab = tabs.create(80,24)
        val first = tab.attach()
        assertEquals("snapshot", first.receive()["type"])
        tab.write(first, "hello")
        tab.resize(first,100,38)
        pipe.send("""{"data":"一🌱"}""")
        assertEquals("一🌱", withTimeout(3000) { first.receive()["data"] })
        val second = tab.attach()
        val frame = second.receive()
        assertEquals("一🌱", frame["screen"])
        assertTrue(first.receiveCatching().isClosed)
        assertThrows(IllegalStateException::class.java) { tab.write(first, "old") }
        tab.rename("项目")
        assertEquals("项目",tabs.list().single()["title"])
        assertEquals(100, tab.info()["cols"])
        withTimeout(3000) { while (pipe.output.toString("UTF-8").count { it == '\n' } < 3) delay(5) }
        assertEquals(listOf("open", "write", "resize"), pipe.output.toString("UTF-8")
            .lines().filter { it.isNotBlank() }.map { JSONObject(it).getString("type") })
        pipe.send("""{"ok":true}""")
        val events = mutableListOf<Map<String,Any?>>()
        withTimeout(3000) { second.consumeEach { events += it } }
        assertEquals("state",events.last()["type"])
        assertEquals(false,events.last()["writable"])
        assertEquals("exited",tab.info()["state"])
        tabs.close(tab.id)
        assertTrue(tabs.list().isEmpty())
        assertTrue(pipe.closed)
    }

    @Test fun limitsInputAndRetainedScreenAndDoesNotReuseClosedTickets() = runBlocking {
        val pipe = Pipe()
        val tabs = LocalTerminals(this) { pipe }
        val tab = tabs.create(77,22)
        val view = tab.attach()
        view.receive()
        assertThrows(IllegalArgumentException::class.java) { tab.write(view, "界".repeat(4096)) }
        assertThrows(IllegalArgumentException::class.java) { tab.rename("a\nb") }
        repeat(10) { pipe.send(JSONObject().put("data","🌱".repeat(4500)).toString()) }
        pipe.send("""{"ok":false}""")
        withTimeout(5000) { view.consumeEach { } }
        val saved = tab.attach().receive()["screen"] as String
        assertTrue(saved.length <= 65536)
        assertTrue(saved.endsWith("🌱"))
        assertFalse(saved.first().isLowSurrogate())
        tabs.close(tab.id)
        assertThrows(IllegalStateException::class.java) { tabs.find(tab.id) }
        Unit
    }
}
