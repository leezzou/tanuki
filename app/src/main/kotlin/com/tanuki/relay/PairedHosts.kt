package com.tanuki.relay

import android.content.Context
import com.tanuki.runtime.AndroidKeystoreVault
import com.tanuki.runtime.KeyValueStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal class RelayCredentials(
    val origin: String,
    val deviceId: String,
    val privateKey: ByteArray,
    val publicKey: ByteArray,
    val hostId: String,
    val hostKey: ByteArray,
    val hostName: String,
    val accessToken: String
)

internal class PairEntry(val id: String, val origin: String, val host: PairPeer, val expired: Boolean)

internal interface PairDisk {
    fun read(): String?
    fun write(text: String)
}

/** 单份、原子替换的加密快照，独立于 Web、SSH 和模型账号。不备份，解密失败不能当成空库。 */
internal class PairKeyStore(context: Context) : PairDisk {
    private val file by lazy { File(context.noBackupFilesDir, "relay-pairs.v1") }
    private val vault = AndroidKeystoreVault(object : KeyValueStore {
        override fun getString(key: String): String {
            check(file.length() in 1..4_194_304L)
            return file.readText()
        }

        override fun putString(key: String, value: String) {
            check(value.length <= 4_194_304)
            val temp = File.createTempFile("pair-", ".tmp", file.parentFile)
            try {
                temp.outputStream().use { stream -> stream.write(value.toByteArray()); stream.fd.sync() }
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        }

        override fun remove(key: String) = error("不能单独删除凭据字段")
        override fun clear() = error("不能清空全部账号")
    }, "douya.dsh-remote.devices.v1")

    override fun read(): String? {
        if (!file.exists()) return null
        return vault.get("pairs") ?: throw PairProblem("无法读取设备凭据，请检查系统密钥库")
    }

    override fun write(text: String) = vault.put("pairs", text)
}

internal class PairedHosts(
    private val disk: PairDisk,
    private val api: PairServer,
    private val now: () -> Long = System::currentTimeMillis
) {
    constructor(context: Context) : this(PairKeyStore(context.applicationContext), PairHttps)

    companion object {
        private val lock = Mutex()
        private val refreshLock = Mutex()
        private val forgotten = MutableSharedFlow<String>(extraBufferCapacity = 64)
        val invalidations = forgotten.asSharedFlow()
    }

    private fun read(): JSONObject = disk.read()?.let { PairJson.parse(it, 3_000_000) } ?: JSONObject()

    private suspend fun save(root: JSONObject) {
        currentCoroutineContext().ensureActive()
        try {
            disk.write(root.toString())
        } catch (_: Exception) {
            throw PairProblem("凭据保存失败，请检查手机空间和系统密钥库", retry = true)
        }
    }

    private fun locate(root: JSONObject, id: String): JSONObject? =
        root.keys().asSequence().map { root.objectAt(it) }.firstOrNull { it.objectAt("hosts").has(id) }

    private fun JSONObject.assertCurrent(attempt: PairAttempt) {
        pairRequire(!attempt.closed && text("deviceId") == attempt.deviceId &&
            text("revision") == attempt.revision && text("publicKey") == attempt.publicKey,
            "配对状态已变化，请重新扫码")
    }

    suspend fun list(): List<PairEntry> = withContext(Dispatchers.IO) {
        lock.withLock {
            val root = read()
            root.keys().asSequence().flatMap { origin ->
                val account = root.objectAt(origin)
                val items = account.objectAt("hosts")
                val expires = account.optJSONObject("tokens")?.number("refreshTokenExpiresAt") ?: 0
                items.keys().asSequence().map { id ->
                    PairEntry(id, origin, PairPeer.read(items.objectAt(id), "host"), expires <= now())
                }
            }.toList().sortedBy { it.host.name }
        }
    }

    suspend fun resolve(code: PairCode): PairSession {
        code.legacy?.checkExpiry(now())
        val providers = api.call(code.origin, "/api/v1/auth/oauth/providers", null, null)
        val caps = providers.optJSONObject("capabilities")
        pairRequire(caps?.opt("devicePairing") == "dsh-pairing-v1" &&
            (code.legacy != null || caps.opt("devicePairingQr") == "fragment-ticket-v1"),
            "该服务器不支持此配对方式")
        if (code.legacy != null) return code.legacy
        val resolved = api.call(code.origin, "/api/v1/device-pairing/resolve",
            JSONObject().put("ticket", code.ticket).toString(), null)
        return PairSession.read(resolved, code.origin, code.ticket, now())
    }

    private fun newAccount(origin: String): JSONObject {
        val identity = PairCrypto.generate()
        val random = UUID.randomUUID()
        val id = UUID((now() shl 16) or 0x7000L or (random.mostSignificantBits and 0xfffL), random.leastSignificantBits)
        return try {
            JSONObject().put("origin", origin).put("deviceId", id.toString()).put("hosts", JSONObject())
                .put("publicKey", PairCrypto.encode(identity.publicKey)).put("privateKey", PairCrypto.encode(identity.privateKey))
        } finally {
            identity.privateKey.fill(0)
        }
    }

    /** 仅在用户核对完整主机身份后调用。先保存设备身份，再签发固定领取请求。 */
    suspend fun begin(session: PairSession): PairAttempt = withContext(Dispatchers.IO) {
        lock.withLock {
            session.checkExpiry(now())
            val root = read()
            val account = root.optJSONObject(session.origin) ?: newAccount(session.origin)
            val id = account.text("deviceId")
            val key = account.text("publicKey")
            pairRequire(!id.equals(session.host.id, true) && key != session.host.key)
            val peers = account.objectAt("hosts")
            peers.keys().forEach { index ->
                val peer = PairPeer.read(peers.objectAt(index), "host")
                if (peer.id.equals(session.host.id, true)) pairRequire(peer.matches(session.host),
                    "已保存的电脑指纹不同，请先核实电脑身份")
            }
            val revision = UUID.randomUUID().toString()
            account.put("revision", revision)
            root.put(session.origin, account)
            save(root)
            val secret = PairCrypto.decode(account.text("privateKey"))
            val proof = try {
                PairCrypto.proofKey(secret, session.serverKey, session.id)
            } finally { secret.fill(0) }
            PairAttempt(session, id, key, revision, proof)
        }
    }

    private suspend fun signed(attempt: PairAttempt, op: String): JSONObject {
        val session = attempt.session
        val path = "/api/v1/device-pairing/sessions/${session.id}/$op"
        val body = if (op == "claim") attempt.body else "{}"
        val proof = withContext(Dispatchers.IO) {
            lock.withLock {
                val account = read().objectAt(session.origin)
                account.assertCurrent(attempt)
                pairRequire(now() < session.recoverUntil, "配对码已过期，请重新扫码")
                PairCrypto.proof(attempt.proofKey, path, body)
            }
        }
        return api.call(session.origin, path, body, proof).also {
            currentCoroutineContext().ensureActive()
            pairRequire(!attempt.closed)
        }
    }

    suspend fun claim(attempt: PairAttempt): String {
        attempt.session.checkExpiry(now())
        val result = signed(attempt, "claim")
        result.fields("state", "verificationCode", "expiresAt")
        val code = result.text("verificationCode")
        pairRequire(result.text("state") == "claimed" && result.number("expiresAt") == attempt.session.expires &&
            code.matches(Regex("[0-9]{8}")))
        return code
    }

    // 先让本地代次立即失效，再尽力通知服务端。迟到的完成消息不能写入凭据。
    fun cancellation(attempt: PairAttempt): suspend () -> Unit {
        val path = "/api/v1/device-pairing/sessions/${attempt.session.id}/mobile/cancel"
        val proof = PairCrypto.proof(attempt.proofKey, path, "{}")
        val origin = attempt.session.origin
        attempt.close()
        return { api.call(origin, path, "{}", proof) }
    }

    suspend fun status(attempt: PairAttempt): PairStatus = withContext(Dispatchers.IO) {
        val value = signed(attempt, "mobile/status")
        val session = attempt.session
        pairRequire(value.number("v") == 1L && value.text("sessionId") == session.id &&
            value.number("expiresAt") == session.expires && value.number("recoverUntil") == session.recoverUntil &&
            now() < session.recoverUntil)
        pairRequire(PairPeer.read(value.objectAt("host"), "host").matches(session.host), "电脑身份发生变化，已停止配对")
        if (value.has("serverPublicKey")) pairRequire(value.text("serverPublicKey") == PairCrypto.encode(session.serverKey))
        attempt.checkMobile(value.objectAt("mobile"))
        val state = value.text("state")
        when (state) {
            "claimed", "approved" -> {
                session.checkExpiry(now())
                pairRequire(value.isNull("credentials"))
                PairStatus(state)
            }
            "completed" -> {
                val id = store(attempt, value.objectAt("credentials"), value.objectAt("host"))
                attempt.close()
                PairStatus(state, id)
            }
            "failed" -> throw PairProblem(when (value.opt("failureReason")) {
                "verification_failed" -> "验证码错误，请刷新电脑上的二维码"
                "PAIRING_ACCOUNT_CONFLICT" -> "电脑和手机属于不同账号，无法配对"
                else -> "配对未通过，请在电脑上检查授权"
            })
            else -> throw PairProblem("配对已结束，请重新扫码")
        }
    }

    private fun validateTokens(tokens: JSONObject) {
        tokens.fields("accessToken", "accessTokenExpiresAt", "refreshToken", "refreshTokenExpiresAt")
        for (name in listOf("accessToken", "refreshToken")) {
            val value = tokens.text(name)
            pairRequire(value.toByteArray().size in 16..8192 && value.all { it.code in 33..126 })
            tokens.number(name + "ExpiresAt")
        }
        pairRequire(tokens.text("accessToken") != tokens.text("refreshToken") &&
            tokens.number("refreshTokenExpiresAt") > now(), "授权已过期，请重新配对")
    }

    private suspend fun store(attempt: PairAttempt, result: JSONObject, host: JSONObject): String = lock.withLock {
        attempt.checkMobile(result.objectAt("device"))
        val owner = result.text("account")
        val kind = result.text("accountKind")
        pairRequire(owner.isNotBlank() && owner.length <= 512 && kind in listOf("standard", "device_only"))
        pairRequire(result.opt("inboundOnly") == false && result.opt("pairingRestricted") is Boolean,
            "当前设备不允许主动连接电脑")
        val tokens = result.objectAt("tokens")
        validateTokens(tokens)
        val root = read()
        val account = root.objectAt(attempt.session.origin)
        account.assertCurrent(attempt)
        pairRequire(!account.has("account") || (account.text("account") == owner && account.text("kind") == kind),
            "该服务器已绑定其他账号，已保留原有凭据")
        val peers = account.objectAt("hosts")
        val id = peers.keys().asSequence().firstOrNull { peers.objectAt(it).text("deviceId") == attempt.session.host.id }
            ?: UUID.randomUUID().toString()
        peers.put(id, host)
        account.put("account", owner).put("kind", kind).put("tokens", tokens)
            .put("revision", UUID.randomUUID().toString())
        pairRequire(!attempt.closed)
        save(root)
        id
    }

    suspend fun forget(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val root = read()
            val account = locate(root, id) ?: return@withLock
            val hosts = account.objectAt("hosts")
            hosts.remove(id)
            if (hosts.length() == 0) root.remove(account.text("origin"))
            else account.put("revision", UUID.randomUUID().toString())
            save(root)
            forgotten.emit(id)
        }
    }

    suspend fun isCurrent(id: String, credentials: RelayCredentials): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            val account = locate(read(), id) ?: return@withLock false
            val tokens = account.optJSONObject("tokens") ?: return@withLock false
            val peer = account.objectAt("hosts").objectAt(id)
            account.text("origin") == credentials.origin && account.text("deviceId") == credentials.deviceId &&
                account.text("publicKey") == PairCrypto.encode(credentials.publicKey) &&
                peer.text("deviceId") == credentials.hostId && peer.text("identityKey") == PairCrypto.encode(credentials.hostKey) &&
                tokens.text("accessToken") == credentials.accessToken &&
                tokens.number("accessTokenExpiresAt") > now() && tokens.number("refreshTokenExpiresAt") > now()
        }
    }

    suspend fun credentials(id: String, refresh: Boolean = false): RelayCredentials = withContext(Dispatchers.IO) {
        refreshLock.withLock {
            // 若恢复到已过期的直接后继，先原子保存，再使用它进行一次正常轮换。
            repeat(3) { round ->
                val account = lock.withLock {
                    locate(read(), id) ?: throw PairProblem("找不到已配对的电脑")
                }
                val origin = pairOrigin(account.text("origin"))
                val tokens = account.optJSONObject("tokens") ?: throw PairProblem("设备授权已失效，请重新配对")
                if (tokens.number("refreshTokenExpiresAt") <= now()) {
                    replace(account, id, null)
                    throw PairProblem("授权已过期，请重新配对")
                }
                if (!(refresh && round == 0) && tokens.number("accessTokenExpiresAt") > now()) {
                    val host = account.objectAt("hosts").objectAt(id)
                    val result = RelayCredentials(origin, account.text("deviceId"), PairCrypto.decode(account.text("privateKey")),
                        PairCrypto.decode(account.text("publicKey")), host.text("deviceId"),
                        PairCrypto.decode(host.text("identityKey")), host.text("name"), tokens.text("accessToken"))
                    pairRequire(isCurrent(id, result), "凭据已变化，请重新连接")
                    return@withLock result
                }
                if (round == 2) throw PairProblem("凭据续期失败，请稍后重试", retry = true)
                val body = JSONObject().put("deviceId", account.text("deviceId"))
                    .put("refreshToken", tokens.text("refreshToken")).toString()
                val next = try {
                    api.call(origin, "/api/v1/auth/refresh", body, null)
                } catch (problem: PairProblem) {
                    if (problem.code in listOf("AUTH_INVALID", "DEVICE_REVOKED", "DEVICE_NOT_FOUND")) {
                        replace(account, id, null)
                    }
                    throw problem
                }
                validateTokens(next)
                pairRequire(next.text("refreshToken") != tokens.text("refreshToken"))
                replace(account, id, next)
            }
            throw PairProblem("无法更新设备授权")
        }
    }

    private suspend fun replace(before: JSONObject, id: String, next: JSONObject?) = lock.withLock {
        val root = read()
        val account = locate(root, id) ?: throw PairProblem("这台电脑已被忘记")
        pairRequire(account.text("revision") == before.text("revision"), "凭据已变化，请重新连接")
        account.put("revision", UUID.randomUUID().toString())
        if (next == null) account.remove("tokens") else account.put("tokens", next)
        save(root)
        if (next == null) account.objectAt("hosts").keys().forEach { forgotten.emit(it) }
    }
}
