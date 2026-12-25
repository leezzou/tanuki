package com.tanuki.relay

import com.tanuki.web.DshApprovalRequest
import com.tanuki.web.DshApprovalSession
import com.tanuki.web.DshLiveEvent
import com.tanuki.web.DshNativeClient
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 显式设置 DOUYA_TEST_DSHGO_HOST 指向本机可信 DSH Go runtime/agent-host 源码目录。
 * 运行其真实 Gateway，合成两个服务。没有依赖时跳过，不能算作已完成互操作验收。
 */
class DesktopGatewayInteropTest {
    private class Memory : PairDisk {
        var state: String? = null
        override fun read() = state
        override fun write(text: String) { state = text }
    }

    private class Computer(path: String) : Closeable {
        private val script = System.getProperty("desktop.fixture") ?: listOf(
            "scripts/test-desktop-gateway.mjs","../scripts/test-desktop-gateway.mjs"
        ).first { File(it).isFile }
        private val process = ProcessBuilder("node",script,path).apply {
            environment().keys.retainAll(setOf("PATH","TMPDIR","TEMP","TMP","SystemRoot"))
        }.start()
        private val reader = process.inputStream.bufferedReader()
        private val writer = process.outputStream.bufferedWriter()
        fun request(command: String = "state"): JSONObject {
            writer.write(command + "\n")
            writer.flush()
            return PairJson.parse(checkNotNull(reader.readLine()) { "测试网关未响应" })
        }
        // 只在本合成测试中把唯一虚构内网目标映射回当前子进程所在回环端口。
        fun pairCode() = request("pair").text("link").replace("127.0.0.1:", "192.168.20.17:")
        fun hosts(memory: Memory): DesktopHosts = DesktopHosts(memory) {
            object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    val dest = endpoint as InetSocketAddress
                    require(dest.address.hostAddress == "192.168.20.17")
                    super.connect(InetSocketAddress("127.0.0.1",dest.port),timeout)
                }
            }
        }
        override fun close() {
            runCatching { writer.write("stop\n"); writer.flush(); writer.close() }
            if (!process.waitFor(3,TimeUnit.SECONDS)) process.destroyForcibly()
            reader.close()
        }
    }

    private fun computer(): Computer {
        val path = System.getProperty("desktop.upstream") ?: System.getenv("DOUYA_TEST_DSHGO_HOST")
        assumeTrue(!path.isNullOrBlank())
        return Computer(checkNotNull(path))
    }

    @Test fun realPairReconnectNativeChatApprovalsAndNoReplayAfterDisconnect() = runBlocking {
        computer().use { host ->
            val memory = Memory()
            val code = host.pairCode()
            val link = checkNotNull(DesktopLink.parse(code))
            val entry = host.hosts(memory).pair(link)
            assertEquals("Synthetic PC",entry.name)
            assertEquals(1,host.request().getInt("devices"))
            assertEquals(0,host.request().getInt("starts"))
            assertFalse(checkNotNull(memory.state).contains(code.substringAfter("&s=").substringBefore('&')))
            val restarted = host.hosts(memory)
            assertEquals(entry.id,restarted.list().single().id)
            restarted.connect(entry.id).use { connection ->
                val gateway = connection.openChat()
                val client = DshNativeClient(gateway)
                assertEquals("电脑会话",client.sessions().getOrThrow().single().title)
                client.send("s1","fixture").getOrThrow()
                client.cancel("s1").getOrThrow()
                val live = withTimeout(5000) { client.live("s1").first { it !is DshLiveEvent.Connected } }
                assertTrue(live is DshLiveEvent.Snapshot)
                val pending = CompletableDeferred<String>()
                val events = gateway.approvals(object : DshApprovalSession.Listener {
                    override fun onReady() = Unit
                    override fun onApproval(request: DshApprovalRequest) = Unit
                    override fun onCancel(eventId: String) = Unit
                    override fun onUnsupportedWaterfall(eventId: String) { pending.complete(eventId) }
                    override fun onDisconnected(message: String) = Unit
                })
                try {
                    events.connect()
                    val id = withTimeout(5000) { pending.await() }
                    assertEquals("test-event",id)
                    assertEquals(0,host.request().getInt("answers"))
                    events.answerNext(id).getOrThrow()
                } finally {
                    events.close()
                }
                val upload = client.call("fileUploads/upload",JSONObject().put("data","a".repeat(400000))) as JSONObject
                assertEquals(500000,upload.text("received").length)
                assertTrue(runCatching { client.call("gateway/anything",JSONObject()) }.isFailure)
                host.request("drop")
                assertTrue(client.send("s1","fixture").isFailure)
            }
            val connected = restarted.connect(entry.id)
            connected.use {
                val client = DshNativeClient(it.openChat())
                assertEquals("s1",client.sessions().getOrThrow().single().id)
                val counts = host.request()
                for ((field,n) in mapOf("devices" to 1,"starts" to 2,"sent" to 2,"cancelled" to 1,
                    "answers" to 1,"uploads" to 1,"unexpected" to 0)) assertEquals(field,n,counts.getInt(field))
                restarted.forget(entry.id)
                withTimeout(3000) { it.disconnected() }
                assertTrue(restarted.list().isEmpty())
                assertTrue(runCatching { restarted.connect(entry.id) }.isFailure)
            }
        }
    }

    @Test fun pinMismatchConsumedCodeAndComputerWithoutDshNeverOpenAnotherChannel() = runBlocking {
        computer().use { host ->
            val memory = Memory()
            val code = host.pairCode()
            val service = host.hosts(memory)
            val correct = checkNotNull(DesktopLink.parse(code))
            val other = PairCrypto.generate().publicKey.encoded()
            val wrong = checkNotNull(DesktopLink.parse(code.replace(correct.key,other)))
            assertTrue(runCatching { service.pair(wrong) }.isFailure)
            assertEquals(0,host.request().getInt("devices"))
            assertNull(memory.state)
            val entry = service.pair(correct)
            val replay = host.hosts(Memory())
            val failed = runCatching { replay.pair(checkNotNull(DesktopLink.parse(code))) }.exceptionOrNull()
            assertTrue(failed is PairProblem && failed.message.orEmpty().contains("过期"))
            host.request("absent")
            service.connect(entry.id).use {
                assertTrue(runCatching { it.openChat() }.exceptionOrNull() is PairProblem)
            }
            assertEquals(entry.id,service.list().single().id)
            service.connect(entry.id).use { connection ->
                host.request("remove")
                withTimeout(3000) { connection.disconnected() }
            }
            assertEquals(0,host.request().getInt("devices"))
            assertEquals(1,host.request().getInt("starts"))
        }
    }
}
