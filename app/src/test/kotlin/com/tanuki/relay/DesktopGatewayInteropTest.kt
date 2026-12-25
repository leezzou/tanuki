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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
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

    @Test fun nativeAgentsProbeNeedsNoDshAndDoesNotAttachOrPersistResults() = runBlocking {
        computer().use { host ->
            host.request("absent")
            val memory = Memory()
            val service = host.hosts(memory)
            val entry = service.pair(checkNotNull(DesktopLink.parse(host.pairCode())))
            service.connect(entry.id).use { connection ->
                val saved = memory.state
                val fast = connection.probeAgents()
                assertEquals(listOf(DesktopAgent.CODEX,DesktopAgent.CLAUDE),fast.map { it.agent })
                assertEquals(DesktopAgentState.NEEDS_CHECK,fast.first().state)
                assertTrue(fast.all { it.auth == DesktopAgentAuth.UNKNOWN })
                assertEquals(DesktopAgentState.NEEDS_COMPONENT,fast.last().state)
                val full = connection.probeAgents(full = true)
                assertEquals(DesktopAgentState.READY,full.first().state)
                assertEquals(DesktopAgentAuth.DETECTED,full.first().auth)
                assertEquals("0.177.4",full.first().version)
                assertTrue(full.last().installOffered)
                assertEquals(saved,memory.state)
                val counts = host.request()
                for (key in listOf("fast","full")) assertEquals(key,1,counts.getInt(key))
                for (key in listOf("starts","sent","answers","unexpected")) assertEquals(key,0,counts.getInt(key))
                service.forget(entry.id)
                withTimeout(3000) { connection.disconnected() }
                assertTrue(runCatching { connection.probeAgents() }.exceptionOrNull() is PairProblem)
                assertEquals(1,host.request().getInt("fast"))
            }
        }
    }

    @Test fun probeCancellationDisconnectAndOversizeNeverRetryOrBlockLaterChecks() = runBlocking {
        computer().use { host ->
            val service = host.hosts(Memory())
            val entry = service.pair(checkNotNull(DesktopLink.parse(host.pairCode())))
            suspend fun awaitCount(count: Int) = withTimeout(3000) {
                while (host.request().getInt("full") < count) delay(25)
            }
            service.connect(entry.id).use { connection ->
                host.request("hold")
                val waiting = async { connection.probeAgents(full = true) }
                awaitCount(1)
                val duplicate = runCatching { connection.probeAgents() }
                assertTrue(duplicate.exceptionOrNull() is PairProblem)
                withTimeout(3000) { waiting.cancelAndJoin() }
                assertTrue(waiting.isCancelled)
                assertEquals(0,host.request().getInt("fast"))
                host.request("large")
                val large = runCatching { withTimeout(3000) { connection.probeAgents() } }
                assertTrue(large.exceptionOrNull() is PairProblem)
                assertEquals(DesktopAgentState.NEEDS_CHECK,connection.probeAgents().first().state)
                host.request("hold")
                val pending = async { runCatching { connection.probeAgents(full = true) } }
                awaitCount(2)
                host.request("remove")
                assertTrue(withTimeout(3000) { pending.await() }.exceptionOrNull() is PairProblem)
                withTimeout(3000) { connection.disconnected() }
                val counts = host.request()
                for (key in listOf("fast","full")) assertEquals(key,2,counts.getInt(key))
                for (key in listOf("starts","sent","answers","unexpected")) assertEquals(key,0,counts.getInt(key))
            }
        }
    }

    @Test fun slowDisposalDoesNotLetTheObserverInvalidateAnAcknowledgedClose() = runBlocking {
        computer().use { host ->
            host.request("slow-close")
            val service = host.hosts(Memory())
            val entry = service.pair(checkNotNull(DesktopLink.parse(host.pairCode())))
            service.connect(entry.id).use { connection ->
                connection.openAgent(DesktopAgent.CODEX,"/fixture").use { chat ->
                    withTimeout(20_000) { chat.finish() }
                    assertTrue(chat.state.value.closed)
                }
            }
            val seen = host.request()
            assertEquals(1, seen.getInt("ended"))
            assertEquals(0, seen.getInt("unexpected"))
        }
    }

    @Test fun nativeConversationIsNewAndRevokingNeverReissuesAnyCommand() = runBlocking {
        computer().use { host ->
            host.request("absent")
            val service = host.hosts(Memory())
            val entry = service.pair(checkNotNull(DesktopLink.parse(host.pairCode())))
            service.connect(entry.id).use { connection ->
                connection.openAgent(DesktopAgent.CODEX,"/fixture").use { chat ->
                    chat.send("hello")
                    val state = chat.state.value
                    assertEquals(listOf("hello","answer"),state.messages.map { it.text })
                    assertFalse(state.busy)
                    assertTrue(runCatching { chat.send("/mode") }.exceptionOrNull() is PairProblem)
                    chat.finish()
                    assertTrue(chat.state.value.closed)
                }
            }
            host.request("working")
            service.connect(entry.id).use { connection ->
                connection.openAgent(DesktopAgent.CODEX,"/fixture").use { chat ->
                    chat.send("hello")
                    assertTrue(chat.state.value.canCancel)
                    host.request("remove")
                    withTimeout(3000) { chat.state.first { it.closed } }
                    assertFalse(chat.state.value.canCancel)
                    assertTrue(runCatching { chat.cancel() }.exceptionOrNull() is PairProblem)
                    assertTrue(runCatching { chat.send("hello") }.exceptionOrNull() is PairProblem)
                }
            }
            val counts = host.request()
            for ((field,n) in mapOf("opened" to 2,"submitted" to 2,"ended" to 1,
                "devices" to 0,"starts" to 0,"unexpected" to 0))
                assertEquals(field,n,counts.getInt(field))
        }
    }

    @Test fun existingSessionsUnsafeModesAndChangesSinceOpeningNeverReceiveInput() = runBlocking {
        computer().use { host ->
            val service = host.hosts(Memory())
            val entry = service.pair(checkNotNull(DesktopLink.parse(host.pairCode())))
            for (test in listOf("existing","history","unsafe","unset")) {
                host.request(test)
                service.connect(entry.id).use { connection ->
                    val failure = runCatching { connection.openAgent(DesktopAgent.CODEX,"/fixture") }.exceptionOrNull()
                    assertTrue(test,failure is PairProblem)
                    assertFalse(failure.toString().contains("private"))
                }
                if (test == "existing") assertEquals(0,host.request().getInt("opened"))
                if (test == "history") assertEquals(0,host.request().getInt("ended"))
            }
            host.request("ok")
            service.connect(entry.id).use { connection ->
                connection.openAgent(DesktopAgent.CODEX,"/fixture").use { chat ->
                    host.request("unsafe")
                    assertTrue(runCatching { chat.send("hello") }.exceptionOrNull() is PairProblem)
                    assertTrue(chat.state.value.closed)
                }
            }
            val counts = host.request()
            assertEquals(4,counts.getInt("opened"))
            assertEquals(2,counts.getInt("ended"))
            for (key in listOf("submitted","starts","unexpected")) assertEquals(key,0,counts.getInt(key))
        }
    }

    @Test fun restoreChecksPairInstanceClientsReceiptsAndNeverStartsOrReplays() = runBlocking {
        computer().use { host ->
            val service = host.hosts(Memory())
            val entry = service.pair(checkNotNull(DesktopLink.parse(host.pairCode())))
            var saved: JSONObject? = null
            fun current() = DesktopAgentBookmark.fromJson(checkNotNull(saved))
            suspend fun save(next: DesktopAgentBookmark) {
                // 在真正发送前必须先保存本机生成的消息号。
                if (next.submissions.isNotEmpty()) {
                    assertEquals(next.submissions.lastIndex,host.request().getInt("submitted"))
                }
                saved = PairJson.parse(next.toJson().toString())
            }
            suspend fun detached() = withTimeout(5000) {
                while (host.request().getInt("clients") != 0) delay(30)
            }
            service.connect(entry.id).use { computer ->
                computer.openAgent(DesktopAgent.CODEX,"/fixture",::save).use { chat ->
                    assertTrue(current().submissions.isEmpty())
                    chat.preflight("hello")
                    assertThrows(PairProblem::class.java) { chat.preflight("/private") }
                    chat.send("hello")
                    assertFalse(chat.state.value.busy)
                }
            }
            detached()
            val first = current()
            assertEquals(1,first.submissions.size)
            assertFalse(first.toJson().toString().contains("hello"))
            for (mode in listOf("another","moved","changed","foreign","unsafe","unset","reset")) {
                host.request(mode)
                val before = host.request().getInt("attached")
                service.connect(entry.id).use { connection ->
                    val failure = runCatching { connection.resumeAgent(first,::save) }.exceptionOrNull()
                    assertTrue(mode,failure is PairProblem)
                }
                detached()
                val after = host.request()
                assertEquals(if (mode == "reset") before + 1 else before,after.getInt("attached"))
                assertEquals(1,after.getInt("opened"))
                assertEquals(1,after.getInt("submitted"))
                assertEquals(0,after.getInt("ended"))
            }
            host.request("ok")
            service.connect(entry.id).use { connection ->
                val wrong = DesktopAgentBookmark.fromJson(first.toJson().put("pairingRevision",java.util.UUID.randomUUID().toString()))
                val before = host.request().getInt("fast")
                assertTrue(runCatching { connection.resumeAgent(wrong,::save) }.exceptionOrNull() is PairProblem)
                assertEquals(before,host.request().getInt("fast"))
                connection.resumeAgent(first) { error("synthetic-full") }.use { restored ->
                    assertEquals(listOf("hello","answer"),restored.state.value.messages.map { it.text })
                    assertFalse(restored.state.value.canCancel)
                    assertNull(restored.state.value.pending)
                    assertTrue(runCatching { restored.send("hello") }.exceptionOrNull() is PairProblem)
                    assertTrue(restored.state.value.closed)
                }
            }
            detached()
            assertEquals(1,host.request().getInt("submitted"))
            service.connect(entry.id).use { connection ->
                connection.resumeAgent(current(),::save).use { restored ->
                    restored.send("hello")
                    assertEquals(listOf("hello","answer","hello","answer"),restored.state.value.messages.map { it.text })
                    host.request("another")
                    assertTrue(runCatching { restored.finish() }.exceptionOrNull() is PairProblem)
                    assertTrue(restored.state.value.closed)
                }
            }
            detached()
            host.request("ok")
            service.connect(entry.id).use { connection ->
                connection.resumeAgent(current(),::save).use { restored -> restored.finish() }
            }
            val done = host.request()
            assertEquals(1,done.getInt("opened"))
            assertEquals(2,done.getInt("submitted"))
            assertEquals(1,done.getInt("ended"))
            assertEquals(0,done.getInt("unexpected"))
        }
    }

    @Test fun additionalClientWhileIdleInvalidatesLocalControlWithoutClosingTheirSession() = runBlocking {
        computer().use { host ->
            val service = host.hosts(Memory())
            val entry = service.pair(checkNotNull(DesktopLink.parse(host.pairCode())))
            service.connect(entry.id).use { connection ->
                connection.openAgent(DesktopAgent.CODEX,"/fixture").use { chat ->
                    host.request("another")
                    withTimeout(16000) { chat.state.first { it.closed } }
                    assertTrue(runCatching { chat.finish() }.exceptionOrNull() is PairProblem)
                    assertTrue(runCatching { chat.send("hello") }.exceptionOrNull() is PairProblem)
                }
            }
            val done = host.request()
            assertEquals(0,done.getInt("ended"))
            assertEquals(0,done.getInt("submitted"))
        }
    }

    @Test fun activeSessionStaysOnComputerAndCannotBeReattachedOrEvicted() = runBlocking {
        computer().use { host ->
            val service = host.hosts(Memory())
            val entry = service.pair(checkNotNull(DesktopLink.parse(host.pairCode())))
            var saved: DesktopAgentBookmark? = null
            host.request("working")
            service.connect(entry.id).use { connection ->
                connection.openAgent(DesktopAgent.CODEX,"/fixture") { saved = it }.use { chat ->
                    chat.send("hello")
                    assertTrue(chat.state.value.canCancel)
                }
            }
            service.connect(entry.id).use { connection ->
                val error = runCatching { connection.resumeAgent(checkNotNull(saved)) { fail() } }.exceptionOrNull()
                assertTrue(error is PairProblem && error.message.orEmpty().contains("仍有任务"))
            }
            service.connect(entry.id).use { connection ->
                val error = runCatching { connection.openAgent(DesktopAgent.CODEX,"/fixture") }.exceptionOrNull()
                assertTrue(error is PairProblem)
            }
            val done = host.request()
            assertEquals(1,done.getInt("opened"))
            assertEquals(1,done.getInt("attached"))
            assertEquals(1,done.getInt("submitted"))
            assertEquals(0,done.getInt("ended"))
        }
    }

    @Test fun relinkKeepsOriginalSessionAndCannotReauthorizeAfterDesktopRevokes() = runBlocking {
        computer().use { host ->
            val memory = Memory()
            val service = host.hosts(memory)
            val paired = service.pair(checkNotNull(DesktopLink.parse(host.pairCode())))
            // 只让已保存地址过时。扫码地址仍映射到本进程的真实网关，旧地址不会被转发。
            fun move() {
                val db = PairJson.parse(checkNotNull(memory.state))
                db.objectAt(paired.id).put("addresses",JSONArray().put("192.168.20.18:4200"))
                memory.state = db.toString()
            }
            suspend fun detached() = withTimeout(5000) {
                while (host.request().getInt("clients") != 0) delay(30)
            }
            val original = service.connect(paired.id).use { connection ->
                val slot = service.resumeSlot(connection)
                connection.openAgent(DesktopAgent.CODEX,"/fixture",slot::save).use { chat ->
                    chat.send("hello")
                    checkNotNull(slot.previous())
                }
            }
            detached()
            move()
            val hint = host.pairCode()
            val update = service.reviewAddress(checkNotNull(DesktopLink.parse(hint))) as DesktopAddressReview
            val refreshed = update.confirm()
            assertEquals(paired.id,refreshed.id)
            assertEquals(paired.addresses,refreshed.addresses)
            assertEquals(1,host.request().getInt("devices"))
            service.connect(paired.id).use { connection ->
                val slot = service.resumeSlot(connection)
                val retained = checkNotNull(slot.previous())
                assertTrue(original.sameOwner(retained) && original.submissions == retained.submissions)
                connection.resumeAgent(retained,slot::save).use { restored ->
                    assertEquals(listOf("hello","answer"),restored.state.value.messages.map { it.text })
                }
            }
            detached()
            val state = host.request()
            assertEquals(1,state.getInt("opened"))
            assertEquals(1,state.getInt("submitted"))
            assertEquals(0,state.getInt("starts"))

            // 电脑在核对页打开后撤销本机。即使新码仍有效，旧身份应收到 unknown，不能转为新配对。
            move()
            val before = memory.state
            val fresh = host.pairCode()
            assertTrue(fresh == hint)
            val blocked = service.reviewAddress(checkNotNull(DesktopLink.parse(fresh))) as DesktopAddressReview
            assertEquals(0,host.request("remove").getInt("devices"))
            val failure = runCatching { blocked.confirm() }.exceptionOrNull()
            assertTrue(failure is PairProblem && failure.message.orEmpty().contains("不再授权"))
            assertTrue(before == memory.state)
            assertEquals(0,host.request().getInt("devices"))
            assertTrue(host.pairCode() == fresh)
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
