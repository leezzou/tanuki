package com.tanuki.relay

import com.southernstorm.noise.protocol.CipherStatePair
import com.southernstorm.noise.protocol.HandshakeState
import com.tanuki.chat.relayChatAction
import com.tanuki.web.DshLiveEvent
import com.tanuki.web.DshNativeClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class RelayChannelTest {
    /** 仅生成内存测试身份。模拟服务器只转交目标匹配的控制帧，另一个 Noise 端点模拟电脑。 */
    private class Peer : ControlWire {
        private val host = PairCrypto.generate()
        private val phone = PairCrypto.generate()
        val credentials = RelayCredentials("https://test.invalid", "phone", phone.privateKey, phone.publicKey,
            "host", host.publicKey, "合成电脑", "synthetic-credential")
        val methods = LinkedBlockingQueue<String>()
        val events = LinkedBlockingQueue<String>()
        var beforeAck = false
        var moved = false
        var wrongTarget = false
        var ignoreCalls = false
        var version = "harness.remote.v3"
        var agentsOnly = false
        var hasDsh: Boolean? = null
        private lateinit var session: CipherStatePair
        private var outgoing = 0L
        private var incoming = 0L
        private val inChunks = RelayChunks()
        private val outChunks = RelayChunks()
        private val inbox = LinkedBlockingQueue<String>()

        override fun open(origin: String) = check(origin == credentials.origin)
        override fun receive(): String = inbox.poll(8, TimeUnit.SECONDS)?.takeIf { it.isNotEmpty() } ?: throw EOFException()
        override fun close() { inbox.offer("") }

        private fun offer(kind: String, value: JSONObject) { inbox.offer(frame(kind, value).toString()) }
        private fun target() = JSONObject().put("connectionId", "connection-1")
            .put("targetDeviceId", if (wrongTarget) "other" else "phone")

        @Synchronized override fun send(text: String) {
            val packet = JSONObject(text)
            val body = packet.framePayload()
            val type = packet.text("type")
            if (type != "hello") check(!text.contains(credentials.accessToken))
            when (type) {
                "hello" -> {
                    check(body.text("accessToken") == credentials.accessToken && body.text("role") == "client")
                    check(body.getJSONArray("capabilities").toString() == """["transport.relay"]""")
                    offer("ping", JSONObject().put("nonce", "hello"))
                    offer("hello.ack", JSONObject().put("protocol", 1).put("serverVersion", "synthetic/1")
                        .put("connectionSessionId", "control-1").put("heartbeatIntervalMs", 15000)
                        .put("maxControlFrameBytes", 65536).put("maxRelayFrameBytes", 1048576)
                        .put("capabilities", body.getJSONArray("capabilities")))
                }
                "pong" -> check(body.text("nonce") == "hello")
                "connect.request" -> {
                    check(body.text("hostDeviceId") == "host")
                    offer("connect.accepted", JSONObject().put("connectionId", "connection-1").apply {
                        if (moved) put("relayEndpoint", "wss://different.invalid").put("relayTicket", "unused")
                    })
                }
                "secure.handshake" -> {
                    check(body.number("step") == 1L && body.text("targetDeviceId") == "host")
                    val responder = HandshakeState("Noise_IK_25519_ChaChaPoly_SHA256", HandshakeState.RESPONDER)
                    responder.localKeyPair.setPrivateKey(host.privateKey, 0)
                    val context = relayContext("connection-1", "host", "phone")
                    responder.setPrologue(context, 0, context.size)
                    responder.start()
                    val first = decodeBytes(body.text("data"))
                    check(responder.readMessage(first, 0, first.size, ByteArray(100), 0) == 0)
                    check(ByteArray(32).also { responder.remotePublicKey.getPublicKey(it, 0) }.contentEquals(phone.publicKey))
                    val answer = ByteArray(256)
                    val size = responder.writeMessage(answer, 0, ByteArray(0), 0, 0)
                    session = responder.split()
                    responder.destroy()
                    offer("secure.handshake", target().put("step", 2).put("data", answer.copyOf(size).encoded()))
                }
                "relay" -> {
                    check(body.text("targetDeviceId") == "host" && body.getLong("counter") == incoming++)
                    val packetBytes = decodeBytes(body.text("ciphertext"))
                    val decoded = ByteArray(packetBytes.size)
                    val count = session.receiver.decryptWithAd(null, packetBytes, 0, decoded, 0, packetBytes.size)
                    val content = inChunks.accept(decoded.copyOf(count)) ?: return
                    val request = JSONObject(String(content))
                    check(request.text("type") == "rpc.request")
                    call(request.text("id"), request.framePayload())
                }
                else -> error("意外的控制帧")
            }
        }

        private fun deliver(packet: JSONObject) {
            for (part in outChunks.split(packet.toString().toByteArray())) {
                val bytes = ByteArray(part.size + session.sender.macLength)
                session.sender.encryptWithAd(null, part, 0, bytes, 0, part.size)
                offer("relay", target().put("counter", outgoing++).put("ciphertext", bytes.encoded()))
            }
        }

        private fun call(id: String, request: JSONObject) {
            val method = request.text("method")
            methods.offer(method)
            if (ignoreCalls) return
            val args = request.objectAt("params")
            val result = when (method) {
                "harness.transport.describe" -> JSONObject().put("capabilities", JSONArray().put(version).apply {
                    if (version.endsWith("v3")) put("remote.session.list.archive-filter.v1")
                    if (agentsOnly) put("dshgo.agents-only.v1")
                }).apply { hasDsh?.let { put("hasDsh",it) } }
                "harness.remote.call" -> {
                    val endpoint = args.text("endpoint")
                    events.offer(endpoint)
                    check(endpoint == "session/list")
                    if (version.endsWith("v3")) check(args.text("archivedFilter") == "active")
                    else check(!args.has("archivedFilter"))
                    args.objectAt("payload").objectAt("args").objectAt("_request")
                    val item = JSONObject().put("sessionId", "s1")
                        .put("projections", JSONObject().put("values", JSONObject().put("title", "电脑上的工作")))
                    JSONObject().put("ok", true).put("value", JSONObject().put("items", JSONArray().put(item)))
                }
                "harness.remote.stream.open" -> {
                    val stream = args.text("streamId")
                    check(args.text("endpoint") == "session/follow")
                    val follow = args.objectAt("payload").objectAt("args").objectAt("request")
                    check(follow.objectAt("address").text("sessionId") == "s1")
                    check(follow.has("assistantStream") == version.endsWith("v3"))
                    fun item(value: JSONObject?) = deliver(frame("event", JSONObject()
                        .put("event", "harness.remote.frame").put("data", JSONObject().put("streamId", stream)
                            .put("hasValue", true).put("value", value))))
                    item(null)
                    item(JSONObject().put("type", "snapshot").put("records", JSONArray()).put("cursor", 0))
                    beforeAck = true
                    JSONObject().put("streamId", stream)
                }
                "harness.remote.stream.close" -> JSONObject()
                "echo" -> args
                else -> error("意外的 RPC")
            }
            deliver(frame("rpc.response", JSONObject().put("requestId", id).put("result", result)))
        }
    }

    @Test fun callsAndEarlyEventsShareOneEncryptedSession() = runBlocking {
        for (format in listOf("harness.remote.v3", "harness.remote.v1")) {
            val wire = Peer().apply { version = format }
            RelayChannel(wire, 3000).use { channel ->
                channel.connect(wire.credentials, "test")
                val gateway = RelayGateway(channel)
                gateway.verify()
                val client = DshNativeClient(gateway)
                assertEquals("电脑上的工作", client.sessions().getOrThrow().single().title)
                val first = withTimeout(5000) { client.live("s1").first { it !is DshLiveEvent.Connected } }
                assertTrue(first is DshLiveEvent.Snapshot)
                assertTrue(wire.beforeAck)
                assertTrue(wire.methods.contains("harness.remote.stream.close"))
                val big = "模拟".repeat(44000)
                assertEquals(big, channel.rpc("echo", JSONObject().put("data", big)).text("data"))
                assertTrue(wire.credentials.privateKey.all { it == 0.toByte() })
            }
        }
    }

    @Test fun closeFailsPendingCallAndCannotReplay() = runBlocking {
        val wire = Peer().apply { ignoreCalls = true }
        val channel = RelayChannel(wire, 3000)
        channel.connect(wire.credentials, "test")
        val result = async(Dispatchers.IO) { runCatching { channel.rpc("echo", JSONObject()) } }
        assertEquals("echo", wire.methods.poll(2, TimeUnit.SECONDS))
        channel.close()
        assertTrue(withTimeout(1500) { result.await() }.isFailure)
        assertTrue(runCatching { channel.rpc("echo", JSONObject()) }.isFailure)
        assertTrue(wire.methods.isEmpty())
    }

    @Test fun refusalOfUnpairedEndpointOrChangedTarget() = runBlocking {
        for (wire in listOf(Peer().apply { moved = true }, Peer().apply { wrongTarget = true })) {
            RelayChannel(wire, 3000).use { channel ->
                assertTrue(runCatching { channel.connect(wire.credentials, "test") }.isFailure)
                assertTrue(wire.methods.isEmpty())
            }
        }
    }

    @Test fun remoteChatCannotReadLocalKeysOrControlPhone() = runBlocking {
        for (action in listOf("hubProfiles", "voiceChannels", "phone", "agent", "loginCodex", "manage",
            "hubApplyDsh", "installAgent", "hubAccountStart", "parallel", "hubEngine", "hubExtList", "start")) {
            assertFalse(action, relayChatAction(action))
        }
        assertTrue(relayChatAction("hubCatalog"))
        val wire = Peer()
        RelayChannel(wire, 3000).use { channel ->
            channel.connect(wire.credentials, "test")
            val gateway = RelayGateway(channel)
            gateway.verify()
            for (name in listOf("credentials/set", "settings/mutate", "workspaceFiles/read", "terminal/write")) {
                assertTrue(runCatching { gateway.result(name, JSONObject()) }.isFailure)
            }
            assertTrue(wire.events.isEmpty())
        }
    }

    @Test fun anAgentsOnlyComputerNeverAppearsAsAWorkingDshChat() = runBlocking {
        for ((flag,capability) in listOf(false to false, null to true, true to true, false to true)) {
            val wire = Peer().apply { hasDsh = flag; agentsOnly = capability }
            RelayChannel(wire, 3000).use { channel ->
                channel.connect(wire.credentials, "test")
                val gateway = RelayGateway(channel)
                val error = runCatching { gateway.verify() }.exceptionOrNull()
                assertTrue(error is PairProblem && error.message.orEmpty().contains("SSH"))
                assertTrue(runCatching { gateway.result("session/list", JSONObject()) }.isFailure)
                assertTrue(wire.events.isEmpty())
            }
        }
    }

    @Test fun authorizedComputerMustOfferTheHarnessGateway() = runBlocking {
        val wire = Peer().apply { version = "agents-only" }
        RelayChannel(wire, 3000).use { channel ->
            channel.connect(wire.credentials, "test")
            val gateway = RelayGateway(channel)
            assertTrue(runCatching { gateway.verify() }.isFailure)
            assertTrue(runCatching { gateway.result("session/list", JSONObject()) }.isFailure)
            assertTrue(wire.events.isEmpty())
        }
    }
}
