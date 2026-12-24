package com.tanuki.relay

import com.tanuki.web.TlsJsonSocket
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID

internal interface ControlWire : AutoCloseable {
    fun open(origin: String)
    fun send(text: String)
    fun receive(): String
    fun heartbeat(millis: Int) = Unit
}

internal class RelaySocket : TlsJsonSocket(), ControlWire {
    override fun heartbeat(millis: Int) = readTimeout(maxOf(45_000, millis * 2 + 10_000))

    override fun open(origin: String) =
        openSecure(URI("wss://" + URI(pairOrigin(origin)).rawAuthority + "/ws/v1/connect"))
}

internal fun verifyPeer(credentials: RelayCredentials, body: JSONObject) {
    pairRequire(body.text("deviceId") == credentials.hostId && body.text("role") == "host" &&
        body.text("membershipId").isNotBlank() && body.text("identityKey") == credentials.hostKey.encoded(),
        "电脑身份已变化，已阻止连接。请先核实电脑再重新扫码")
    pairRequire(body.opt("online") != false, "电脑离线，请先在电脑上启动 DSH Remote")
}

internal fun relayId() = UUID.randomUUID().toString()

internal fun frame(type: String, payload: JSONObject, id: String = relayId()): JSONObject =
    JSONObject().put("v", 1).put("id", id).put("type", type)
        .put("timestamp", System.currentTimeMillis()).put("payload", payload)

internal fun JSONObject.framePayload(): JSONObject {
    require(number("v") == 1L && text("id").length in 1..256 && number("timestamp") > 0L)
    return objectAt("payload")
}

internal fun relayFailure(code: String): PairProblem = PairProblem(when (code) {
    "HOST_OFFLINE", "DEVICE_OFFLINE", "HOST_NOT_CONNECTED" -> "电脑离线，请先启动 DSH Remote"
    "CONNECTION_REPLACED" -> "已在另一处连接这台电脑"
    "CONNECTION_TIMEOUT" -> "等待电脑响应超时"
    "AUTH_INVALID", "DEVICE_REVOKED" -> "设备授权已失效，请重新连接"
    "FEATURE_NOT_SUPPORTED", "METHOD_NOT_FOUND", "CAPABILITY_NOT_SUPPORTED" -> "请更新电脑上的 DSH Remote"
    "RATE_LIMITED" -> "连接过于频繁，请稍后重试"
    else -> "电脑拒绝连接或连接已断开"
})

/** 仅协商单条控制连接内的 relay，拒绝跳转、额外的数据端点或未请求的传输方式。 */
internal class RelayWire(private val socket: ControlWire) : AutoCloseable {
    private var maximumControl = 65536
    private var maximumRelay = 1048576
    private var outgoing = 0L
    private var incoming = -1L
    private var connection = ""
    private var client = ""
    private var host = ""

    private fun write(type: String, payload: JSONObject) {
        val text = frame(type, payload).toString()
        require(text.toByteArray().size <= if (type == "relay") maximumRelay else maximumControl)
        socket.send(text)
    }

    private fun expect(type: String): JSONObject {
        while (true) {
            val raw = socket.receive()
            val value = PairJson.parse(raw, maxOf(maximumRelay, maximumControl))
            val payload = value.framePayload()
            val actual = value.text("type")
            require(raw.toByteArray().size <= if (actual == "relay") maximumRelay else maximumControl)
            when (actual) {
                "ping" -> write("pong", payload)
                "error", "connect.rejected", "connect.closed" -> throw relayFailure(payload.optString("code"))
                type -> return payload
                else -> throw PairProblem("远程连接状态异常，已断开")
            }
        }
    }

    private fun target(): JSONObject = JSONObject().put("connectionId", connection).put("targetDeviceId", host)

    private fun JSONObject.verifyTarget() {
        require(text("connectionId") == connection && text("targetDeviceId") == client)
    }

    fun connect(credentials: RelayCredentials, version: String): RelayNoise {
        client = credentials.deviceId
        host = credentials.hostId
        socket.open(credentials.origin)
        write("hello", JSONObject().put("role", "client").put("deviceId", client)
            .put("accessToken", credentials.accessToken).put("protocols", JSONArray().put(1))
            .put("capabilities", JSONArray().put("transport.relay")).put("clientVersion", version))
        val ack = expect("hello.ack")
        require(ack.number("protocol") == 1L && ack.number("heartbeatIntervalMs") > 0 &&
            ack.text("serverVersion").isNotBlank() && ack.text("connectionSessionId").isNotBlank())
        if (ack.has("capabilities")) {
            val negotiated = ack.getJSONArray("capabilities")
            require(negotiated.length() == 1 && negotiated.opt(0) == "transport.relay")
        }
        socket.heartbeat(ack.number("heartbeatIntervalMs").coerceAtMost(120_000L).toInt())
        maximumControl = ack.number("maxControlFrameBytes").also { require(it <= maximumControl) }.toInt()
        maximumRelay = ack.number("maxRelayFrameBytes").also { require(it <= maximumRelay) }.toInt()
        write("connect.request", JSONObject().put("hostDeviceId", host)
            .put("preferredTransports", JSONArray().put("relay")))
        val accepted = expect("connect.accepted")
        require(!accepted.has("relayEndpoint") && !accepted.has("relayTicket"))
        connection = accepted.text("connectionId")
        val session = RelayNoise(credentials.privateKey, credentials.publicKey,
            credentials.hostKey, relayContext(connection, host, client))
        try {
            write("secure.handshake", target().put("step", 1).put("data", session.start().encoded()))
            val reply = expect("secure.handshake")
            reply.verifyTarget()
            require(reply.number("step") == 2L && session.finish(decodeBytes(reply.text("data"))).isEmpty())
            return session
        } catch (e: Exception) {
            session.close()
            throw e
        }
    }

    fun send(ciphertext: ByteArray) {
        write("relay", target().put("counter", outgoing++).put("ciphertext", ciphertext.encoded()))
    }

    fun receive(): ByteArray {
        val payload = expect("relay")
        payload.verifyTarget()
        val counter = payload.opt("counter")
        require(counter is Long || counter is Int)
        val next = (counter as Number).toLong()
        require(next in incoming + 1..9_007_199_254_740_991L)
        incoming = next
        return decodeBytes(payload.text("ciphertext"))
    }

    override fun close() = socket.close()
}
