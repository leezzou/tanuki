package com.tanuki.chat

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RealtimeRunnerTest {
    private class MemorySocket : RealtimeLink {
        val inbox = LinkedBlockingQueue<String>()
        val sent = LinkedBlockingQueue<String>()
        @Volatile var opened = false
        @Volatile var closed = false
        override fun open(credentials: RealtimeCredentials) { opened = true }
        override fun send(text: String) {
            val frame = JSONObject(text)
            val type = frame.getString("type")
            if (type == "session.update") inbox.add(frame.put("type", "session.updated").toString())
            sent.add(type)
        }
        override fun ping() = Unit
        override fun receive(): String = inbox.take().ifEmpty { throw EOFException() }
        override fun close() { closed = true; inbox.offer("") }
    }
    private class SilentDevice : RealtimeDevice {
        @Volatile var opened = false
        @Volatile var closed = false
        @Volatile var hearing = false
        val reads = AtomicInteger()
        override fun start() { opened = true }
        override fun listen(enabled: Boolean) { hearing = enabled }
        override fun capture(bytes: ByteArray, offset: Int): Int {
            check(hearing)
            reads.incrementAndGet()
            return if (reads.get() % 2 == 0) 0 else bytes.size - offset
        }
        override val playedFrames get() = 0
        override fun write(chunk: ByteArray, offset: Int, length: Int) = length
        override fun flush() = Unit
        override fun close() { closed = true; hearing = false }
    }

    private val creds = RealtimeCredentials(URI("wss://synthetic.example/v1/realtime"), "demo", "")
    private suspend fun awaitUntil(condition: () -> Boolean) = withTimeout(4000) {
        while (!condition()) delay(10)
    }

    @Test fun noPermissionNoSocketOrAudio() = runBlocking {
        val link = MemorySocket()
        val device = SilentDevice()
        val runner = RealtimeRunner(link, device, { false }, {})
        val error = runCatching { runner.run(creds) }.exceptionOrNull()
        assertNotNull(error)
        assertFalse(link.opened)
        assertFalse(device.opened)
    }

    @Test fun waitingForServerThenMuteResumeAndHangup() = runBlocking {
        val link = MemorySocket()
        val device = SilentDevice()
        val runner = RealtimeRunner(link, device, { true }, {})
        val job = launch { runner.run(creds) }
        awaitUntil { link.opened }
        assertFalse(device.opened)
        link.inbox.add("""{"type":"session.created"}""")
        awaitUntil { "input_audio_buffer.append" in link.sent }
        runner.toggleMute()
        awaitUntil { "input_audio_buffer.clear" in link.sent }
        assertFalse(device.hearing)
        val reads = device.reads.get()
        delay(60)
        assertEquals(reads, device.reads.get())
        assertEquals("input_audio_buffer.clear", link.sent.last())
        runner.toggleMute()
        awaitUntil { device.reads.get() > reads }
        job.cancelAndJoin()
        assertTrue(device.closed && link.closed)
    }

    @Test fun disconnectReleasesRecorderAndStopsEvenIfNoMorePackets() = runBlocking {
        val link = MemorySocket()
        val device = SilentDevice()
        val runner = RealtimeRunner(link, device, { true }, {})
        link.inbox.add("""{"type":"session.created"}""")
        val job = async { runCatching { runner.run(creds) }.exceptionOrNull() }
        awaitUntil { device.hearing }
        link.inbox.add("")
        assertNotNull(withTimeout(4000) { job.await() })
        assertTrue(device.closed && link.closed)
    }

    @Test fun cancelDuringNegotiationNeverStartsRecording() = runBlocking {
        val link = MemorySocket()
        val device = SilentDevice()
        val runner = RealtimeRunner(link, device, { true }, {})
        val job = launch { runner.run(creds) }
        awaitUntil { link.opened }
        job.cancelAndJoin()
        assertFalse(device.opened)
        assertTrue(link.closed)
    }

    @Test fun revocationEndsBothDirectionsWithoutRetry() = runBlocking {
        val link = MemorySocket()
        val device = SilentDevice()
        val allow = AtomicBoolean(true)
        val runner = RealtimeRunner(link, device, allow::get, {})
        link.inbox.add("""{"type":"session.created"}""")
        val job = async { runCatching { runner.run(creds) }.exceptionOrNull() }
        awaitUntil { device.hearing }
        allow.set(false)
        assertNotNull(withTimeout(4000) { job.await() })
        assertTrue(device.closed && link.closed)
        assertFalse(device.hearing)
    }
}
