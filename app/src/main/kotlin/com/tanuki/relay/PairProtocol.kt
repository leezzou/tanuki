package com.tanuki.relay

import com.southernstorm.noise.protocol.Noise
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class PairProblem(
    message: String,
    val retry: Boolean = false,
    val code: String = "",
    val waitMs: Long = 3_000
) : Exception(message)

internal fun pairRequire(condition: Boolean, message: String = "配对信息无效，请重新扫码") {
    if (!condition) throw PairProblem(message)
}

internal fun JSONObject.text(name: String): String =
    opt(name) as? String ?: throw PairProblem("服务器返回的信息不完整")

internal fun JSONObject.number(name: String): Long {
    val n = opt(name)
    pairRequire(n is Long || n is Int)
    return (n as Number).toLong().also { pairRequire(it in 1..9_007_199_254_740_991L) }
}

internal fun JSONObject.objectAt(name: String): JSONObject =
    optJSONObject(name) ?: throw PairProblem("服务器返回的信息不完整")

internal fun JSONObject.fields(vararg allowed: String) {
    pairRequire(keys().asSequence().all { it in allowed })
}

internal class PairIdentity(val privateKey: ByteArray, val publicKey: ByteArray)

/** 使用 Noise-Java 的标准 25519 和系统 JCA。整个 v1 证明只需要一个 HKDF 输出块。 */
internal object PairCrypto {
    fun encode(raw: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)

    fun decode(text: String): ByteArray {
        pairRequire(text.length == 43)
        val bytes = try { Base64.getUrlDecoder().decode(text) } catch (_: IllegalArgumentException) {
            throw PairProblem("配对密钥格式无效")
        }
        pairRequire(bytes.size == 32 && encode(bytes) == text)
        return bytes
    }

    fun generate(): PairIdentity {
        val state = Noise.createDH("25519")
        try {
            state.generateKeyPair()
            return PairIdentity(ByteArray(32).also { state.getPrivateKey(it, 0) },
                ByteArray(32).also { state.getPublicKey(it, 0) })
        } finally {
            state.destroy()
        }
    }

    private fun shared(privateKey: ByteArray?, publicKey: ByteArray): ByteArray {
        pairRequire(publicKey.size == 32 && (privateKey == null || privateKey.size == 32))
        val local = Noise.createDH("25519")
        val peer = Noise.createDH("25519")
        try {
            if (privateKey == null) local.generateKeyPair() else local.setPrivateKey(privateKey, 0)
            peer.setPublicKey(publicKey, 0)
            val output = ByteArray(32)
            local.calculate(output, 0, peer)
            pairRequire(!MessageDigest.isEqual(output, ByteArray(32)), "设备公钥无效")
            return output
        } finally {
            local.destroy()
            peer.destroy()
        }
    }

    fun publicKey(value: String) = decode(value).also { shared(null, it).fill(0) }

    fun fingerprint(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun mac(key: ByteArray, input: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(input)
        }

    fun proofKey(privateKey: ByteArray, serverKey: ByteArray, sessionId: String): ByteArray {
        val shared = shared(privateKey, serverKey)
        val prk = try { mac(sessionId.toByteArray(), shared) } finally { shared.fill(0) }
        return try { mac(prk, "dsh-pairing-v1/mobile\u0001".toByteArray()) } finally { prk.fill(0) }
    }

    fun proof(key: ByteArray, path: String, body: String): String =
        encode(mac(key, "POST\n$path\n${fingerprint(body.toByteArray())}".toByteArray()))
}

private val uuid = Regex("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[1-8][a-fA-F0-9]{3}-[89abAB][a-fA-F0-9]{3}-[a-fA-F0-9]{12}")
private val ulid = Regex("[0-9A-HJKMNP-TV-Za-hjkmnp-tv-z]{26}")
private val invisible = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")

internal fun pairOrigin(raw: String): String {
    val uri = try { URI(raw) } catch (_: Exception) { throw PairProblem("服务器地址无效") }
    val host = uri.host ?: throw PairProblem("服务器地址无效")
    val port = uri.port
    pairRequire(host.length in 1..253 && host.all { it.code in 33..126 } && '%' !in host &&
        !host.endsWith('.') && (port == -1 || port in 1..65535), "服务器地址无效")
    val suffix = if (port == -1 || port == 443) "" else ":$port"
    val origin = "https://${host.lowercase()}$suffix"
    pairRequire(origin == raw, "请使用不带路径的 HTTPS 服务器地址")
    return origin
}

internal class PairPeer(val id: String, val name: String, val key: String) {
    val fingerprint: String get() = PairCrypto.fingerprint(PairCrypto.decode(key))
    fun matches(other: PairPeer): Boolean = id == other.id && key == other.key

    companion object {
        fun read(value: JSONObject, role: String): PairPeer {
            value.fields("deviceId", "name", "role", "platform", "identityKey", "clientVersion", "harnessVersion")
            val id = value.text("deviceId")
            val name = value.text("name")
            val key = value.text("identityKey")
            pairRequire(value.text("role") == role && (uuid.matches(id) || ulid.matches(id)))
            pairRequire(name.isNotBlank() && name.toByteArray().size <= 128 && !invisible.containsMatchIn(name))
            pairRequire(value.text("platform").matches(Regex("[a-z0-9][a-z0-9._-]{0,63}")))
            for (field in listOf("clientVersion", "harnessVersion")) {
                if (!value.isNull(field)) pairRequire(value.text(field).toByteArray().size in 1..64)
            }
            PairCrypto.publicKey(key)
            return PairPeer(id, name, key)
        }
    }
}

internal class PairCode private constructor(val origin: String, val ticket: String, val legacy: PairSession?) {
    companion object {
        fun read(raw: String, now: Long): PairCode {
            pairRequire(raw.length in 1..2048 && raw.toByteArray().size <= 2048)
            if (raw.startsWith('{')) {
                val data = PairJson.parse(raw, 2048)
                pairRequire(data.text("type") == "dsh.remote.pairing")
                val origin = pairOrigin(data.text("serverUrl"))
                data.remove("type")
                data.remove("serverUrl")
                val ticket = data.text("scanSecret")
                val session = PairSession.read(data, origin, ticket, now)
                return PairCode(origin, ticket, session)
            }
            val match = Regex("(https://[^/?#]+)/pair#v1\\.([A-Za-z0-9_-]{43})").matchEntire(raw)
                ?: throw PairProblem("请扫描 DSH Remote 的设备配对码")
            val (origin, ticket) = match.destructured
            PairCrypto.decode(ticket)
            return PairCode(pairOrigin(origin), ticket, null)
        }
    }
}

internal class PairSession private constructor(
    val origin: String,
    val id: String,
    val ticket: String,
    val host: PairPeer,
    val serverKey: ByteArray,
    val expires: Long
) {
    val recoverUntil get() = expires + 300_000L
    fun checkExpiry(now: Long) = pairRequire(now < expires, "二维码已过期，请在电脑上刷新")
    companion object {
        fun read(obj: JSONObject, origin: String, ticket: String, now: Long): PairSession {
            obj.fields("v", "sessionId", "expiresAt", "serverPublicKey", "scanSecret", "host")
            val id = obj.text("sessionId")
            pairRequire(obj.number("v") == 1L && uuid.matches(id) && obj.text("scanSecret") == ticket)
            PairCrypto.decode(ticket)
            val expires = obj.number("expiresAt")
            pairRequire(expires <= now + 180_000L, "二维码时间异常，请核对手机时间")
            return PairSession(pairOrigin(origin), id, ticket, PairPeer.read(obj.objectAt("host"), "host"),
                PairCrypto.publicKey(obj.text("serverPublicKey")), expires).also { it.checkExpiry(now) }
        }
    }
}

internal class PairAttempt(
    val session: PairSession,
    val deviceId: String,
    val publicKey: String,
    val revision: String,
    val proofKey: ByteArray
) {
    @Volatile var closed = false
    // 冻结领取的 UTF-8 原文。网络中断后重发相同文本，不能换身份或改字段顺序。
    val body = JSONObject().put("scanSecret", session.ticket).put("device", JSONObject()
        .put("deviceId", deviceId).put("name", "豆芽").put("role", "client")
        .put("platform", "android").put("identityKey", publicKey)).toString()

    fun checkMobile(obj: JSONObject) {
        val mobile = PairPeer.read(obj, "client")
        pairRequire(mobile.id == deviceId && mobile.key == publicKey, "手机身份不一致，已取消配对")
    }

    fun close() {
        closed = true
        proofKey.fill(0)
    }
}

internal class PairStatus(val state: String, val connectedId: String? = null)
