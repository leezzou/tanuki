package com.tanuki.chat

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RealtimeRunnerTest {
    private class MemorySocket(private val handshake: CountDownLatch? = null) : RealtimeLink {
        val inbox = LinkedBlockingQueue<String>()
        val sent = LinkedBlockingQueue<String>()
        @Volatile var opened = false
        @Volatile var closed = false
        val closes = AtomicInteger()
        override fun open(credentials: RealtimeCredentials) {
            opened = true
            check(handshake?.await(4, TimeUnit.SECONDS) != false)
        }
        override fun send(text: String) {
            val frame = JSONObject(text)
            val type = frame.getString("type")
            if (type == "session.update") inbox.add(frame.put("type", "session.updated").toString())
            sent.add(type)
        }
        override fun ping() = Unit
        override fun receive(): String = inbox.take().ifEmpty { throw EOFException() }
        override fun close() {
            closes.incrementAndGet()
            closed = true
            handshake?.countDown()
            inbox.offer("")
        }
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

    private val channel = mapOf(
        "name" to "语音测试", "provider" to "openai", "apiKey" to "synthetic-a",
        "model" to "text", "models" to listOf("text"), "agents" to emptyList<String>(),
        "visible" to emptyList<String>()
    )

    private fun selection(store: AccountProfiles): RealtimeSelection {
        val option = checkNotNull(realtimeOption(store.list().single()))
        return RealtimeSelection.read(option + ("model" to "voice"))
    }

    @Test fun 麦克风授权迟到或旧选择重连不能使用新密钥() = runBlocking {
        val store = AccountProfiles(InMemoryPlanVault())
        val id = store.save(channel)
        val stale = selection(store)
        withContext(agentStorageIo) {
            store.save(channel + mapOf("id" to id, "apiKey" to "synthetic-b"))
        }
        repeat(2) {
            val change = runCatching {
                ActiveModelRequests.voice(store, stale) { fail("不允许连接") }
            }.exceptionOrNull()
            assertTrue(change is VoiceChannelChanged)
        }
        val fresh = selection(store)
        ActiveModelRequests.voice(store, fresh) { assertEquals("synthetic-b", it.key) }
        withContext(agentStorageIo) {
            store.changeAccess(id, mapOf("enabled" to false))
            store.changeAccess(id, mapOf("enabled" to true))
        }
        assertTrue(runCatching {
            ActiveModelRequests.voice(store, fresh) { fail("暂停后不能重用旧选择") }
        }.exceptionOrNull() is VoiceChannelChanged)
    }

    @Test fun 握手阻塞时删除渠道也要立刻断开且不录音() = runBlocking {
        val store = AccountProfiles(InMemoryPlanVault())
        val id = store.save(channel)
        val pick = selection(store)
        val link = MemorySocket(CountDownLatch(1))
        val device = SilentDevice()
        val call = async {
            runCatching {
                ActiveModelRequests.voice(store, pick) {
                    RealtimeRunner(link, device, { isActive }, {}).run(it)
                }
            }.exceptionOrNull()
        }
        awaitUntil { link.opened }
        withContext(agentStorageIo) { store.remove(id) }
        assertTrue(withTimeout(2000) { call.await() } is VoiceChannelChanged)
        assertEquals(1, link.closes.get())
        assertTrue(device.closed && !device.opened && link.sent.isEmpty())
    }

    @Test fun 扬声器初始化时撤权先断网且迟到的初始化不能开启麦克风() = runBlocking {
        val store = AccountProfiles(InMemoryPlanVault())
        val id = store.save(channel)
        val pick = selection(store)
        val link = MemorySocket()
        val device = SilentDevice()
        val resume = CountDownLatch(1)
        val audio = object : RealtimeDevice by device {
            override fun start() {
                device.start()
                check(resume.await(4, TimeUnit.SECONDS))
            }
        }
        link.inbox.add("""{"type":"session.created"}""")
        val call = async {
            runCatching {
                ActiveModelRequests.voice(store, pick) {
                    RealtimeRunner(link, audio, { isActive }, {}).run(it)
                }
            }.exceptionOrNull()
        }
        try {
            awaitUntil { device.opened }
            withContext(agentStorageIo) { store.changeAccess(id, mapOf("enabled" to false)) }
            withTimeout(2000) { awaitUntil { link.closed } }
        } finally { resume.countDown() }
        assertTrue(withTimeout(2000) { call.await() } is VoiceChannelChanged)
        assertEquals(0, device.reads.get())
        assertTrue(device.closed && !device.hearing)
        assertEquals(1, link.closes.get())
    }

    @Test fun 已接通的语音仅随本渠道撤权且不按助手范围挂断() = runBlocking {
        for (change in listOf("暂停", "删除", "换密钥", "换地址", "换编号")) {
            val store = AccountProfiles(InMemoryPlanVault())
            val id = store.save(channel)
            if (change == "换编号") {
                store.linked(id, true)
                store.linked(id, false)
            }
            val pick = selection(store)
            val link = MemorySocket()
            val device = SilentDevice()
            link.inbox.add("""{"type":"session.created"}""")
            val call = async {
                runCatching {
                    ActiveModelRequests.voice(store, pick) {
                        RealtimeRunner(link, device, { isActive }, {}).run(it)
                    }
                }.exceptionOrNull()
            }
            awaitUntil { "input_audio_buffer.append" in link.sent }
            withContext(agentStorageIo) {
                val other = AccountProfiles(InMemoryPlanVault())
                other.remove(other.save(channel))
                store.changeAccess(id, mapOf("visible" to listOf("CODEX")))
            }
            val reads = device.reads.get()
            awaitUntil { device.reads.get() > reads }
            assertFalse(link.closed)
            withContext(agentStorageIo) {
                when (change) {
                    "暂停" -> store.changeAccess(id, mapOf("enabled" to false))
                    "删除" -> store.remove(id)
                    "换密钥" -> store.save(channel + mapOf("id" to id, "apiKey" to "synthetic-b"))
                    else -> {
                        val next = store.save(channel + mapOf("id" to id, "baseUrl" to "https://new.example/v1"))
                        assertEquals(change == "换编号", id != next)
                    }
                }
            }
            assertTrue(change, withTimeout(2000) { call.await() } is VoiceChannelChanged)
            assertTrue(device.closed && !device.hearing && link.closed)
            assertEquals(1, link.closes.get())
        }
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
