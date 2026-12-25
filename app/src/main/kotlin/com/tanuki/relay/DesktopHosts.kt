package com.tanuki.relay

import android.content.Context
import com.tanuki.runtime.AndroidKeystoreVault
import com.tanuki.runtime.KeyValueStore
import com.tanuki.runtime.SecretVault
import java.io.Closeable
import java.io.File
import java.net.Proxy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal class DesktopEntry internal constructor(
    val name: String, internal val key: String, addresses: List<String>, internal val nameSpecified: Boolean = true
) {
    val fingerprint = PairCrypto.fingerprint(PairCrypto.decode(key))
    val id = "desktop:$fingerprint"
    val addresses: List<String> = Collections.unmodifiableList(addresses.toList())

    init {
        desktopName(name)
        require(addresses.size in 1..12 && addresses.all { desktopAddress(it) != null })
    }
}

/** 单独的本机密钥、密文文件和设备身份。读取失败绝不按空库处理。 */
internal class DesktopDisk(directory: () -> File, factory: (KeyValueStore) -> SecretVault) : PairDisk {
    constructor(context: Context) : this({ context.noBackupFilesDir },
        { AndroidKeystoreVault(it,"douya.dshgo.desktop.v1") })

    private val file by lazy { File(directory(),"desktop-pairs.v1") }
    private var beforeReplace: (() -> Unit)? = null
    private val vault = factory(object : KeyValueStore {
        override fun getString(key: String): String {
            check(Files.isRegularFile(file.toPath(),NOFOLLOW_LINKS) && file.length() in 1..524288)
            return file.readText()
        }
        override fun putString(key: String, value: String) {
            require(value.length in 1..524288)
            val tmp = File.createTempFile("desktop-",".tmp",file.parentFile)
            try {
                tmp.outputStream().use { it.write(value.toByteArray()); it.fd.sync() }
                beforeReplace?.invoke()
                Files.move(tmp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
        override fun remove(key: String) = error("不能单独清除字段")
        override fun clear() = error("不能清空密钥")
    })

    override fun read(): String? {
        if (Files.notExists(file.toPath(),NOFOLLOW_LINKS)) return null
        return vault.get("devices") ?: throw PairProblem("电脑配对记录无法解密，请检查系统密钥库")
    }
    @Synchronized override fun write(text: String) = vault.put("devices",text)

    /** 加密或同步临时文件可能耗时，直到替换前仍能取消。 */
    @Synchronized fun writeConfirmed(text: String, confirm: () -> Unit) {
        beforeReplace = confirm
        try { write(text) } finally { beforeReplace = null }
    }
}

/** 取消时关闭底层流，不能让协程取消后迟到的结果重新发布或补发请求。 */
internal suspend fun <T> desktopIo(abort: () -> Unit, operation: () -> T): T =
    withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { abort() }
            if (continuation.isActive) {
                try {
                    continuation.resume(operation())
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
        }
    }

internal class DesktopHosts(
    private val disk: PairDisk,
    private val sockets: () -> Socket,
    private val elapsed: () -> Long
) {
    constructor(disk: PairDisk, sockets: () -> Socket = { Socket(Proxy.NO_PROXY) }) :
        this(disk,sockets,{ System.nanoTime() / 1_000_000L })

    private var links: () -> List<com.tanuki.lan.LanSubnet> = { emptyList() }
    constructor(context: Context) : this(DesktopDisk(context.applicationContext),
        { Socket(Proxy.NO_PROXY) }, { android.os.SystemClock.elapsedRealtime() }) {
        val app = context.applicationContext
        links = {
            runCatching {
                val net = app.getSystemService(android.net.ConnectivityManager::class.java)
                net?.getLinkProperties(net.activeNetwork)?.linkAddresses.orEmpty().map {
                    com.tanuki.lan.LanSubnet(it.address, it.prefixLength)
                }
            }.getOrDefault(emptyList())
        }
    }

    companion object {
        private val lock = Mutex()
        // 同一进程可有多个界面打开配对库。两次核对间，即使地址被改回原值也不可复用旧确认。
        private val reviews = mutableMapOf<String,Any>()
        private val changes = MutableSharedFlow<String>(extraBufferCapacity = 32)
        val invalidations = changes.asSharedFlow()
        private val connecting = ConcurrentHashMap<String,Attempt>()
        private val connected = ConcurrentHashMap<String,DesktopConnection>()
    }

    private class Attempt(private val check: () -> Unit = {}) : Closeable {
        private var closed = false
        private var pending: Socket? = null

        @Synchronized fun register(socket: Socket) {
            pairRequire(!closed,"配对操作已取消")
            check()
            pending = socket
        }
        @Synchronized override fun close() {
            closed = true
            runCatching { pending?.close() }
        }
    }

    private fun read(): JSONObject = try {
        disk.read()?.let { PairJson.parse(it,300000) } ?: JSONObject()
    } catch (e: PairProblem) {
        throw e
    } catch (_: Exception) {
        throw PairProblem("无法读取电脑配对记录，请检查系统密钥库")
    }

    private fun write(db: JSONObject, id: String, confirm: (() -> Unit)? = null) {
        try {
            val text = db.toString()
            // 写前执行下一次打开所需的全部大小和结构校验，不让单次保存破坏其它电脑的配对。
            PairJson.parse(text,300000)
            if (confirm != null && disk is DesktopDisk) disk.writeConfirmed(text,confirm)
            else {
                confirm?.invoke()
                disk.write(text)
            }
            reviews.remove(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PairProblem) {
            throw e
        } catch (_: Exception) {
            throw PairProblem("配对记录未能保存，请检查手机空间和系统密钥库")
        }
    }

    private fun entry(db: JSONObject, id: String): DesktopEntry {
        try {
            val device = db.objectAt(id)
            val hosts = device.getJSONArray("addresses")
            return DesktopEntry(device.text("name"),device.text("key"),
                (0 until hosts.length()).map { hosts.get(it) as String }).also { require(it.id == id) }
        } catch (_: Exception) {
            throw PairProblem("电脑配对记录已变化，请返回刷新")
        }
    }

    suspend fun list(): List<DesktopEntry> = withContext(Dispatchers.IO) {
        lock.withLock {
            val db = read()
            db.keys().asSequence().map { entry(db,it) }.sortedBy { it.name }.toList()
        }
    }

    private suspend fun dial(
        attempt: Attempt, target: DesktopEntry, identity: PairIdentity, secret: ByteArray? = null
    ): DesktopTunnel {
        var channel: DesktopTunnel? = null
        try {
            return withTimeoutOrNull(22000) {
                desktopIo(attempt::close) {
                    val local = links()
                    DesktopTunnel.open(target,identity,secret,sockets,attempt::register) { peer ->
                        local.any { it.contains(peer) }
                    }.also {
                        channel = it
                        it.begin()
                    }
                }
            } ?: throw PairProblem("电脑连接超时，请检查局域网后重试")
        } catch (e: Exception) {
            channel?.close()
            throw e
        } finally {
            identity.privateKey.fill(0)
            secret?.fill(0)
        }
    }

    private fun resumeSerial(row: JSONObject) = if (row.has("resume")) row.objectAt("resume").text("serial") else null

    /** 只读取本机配对。相同公钥的二维码只提供地址，口令在展示核对页前销毁。 */
    suspend fun reviewAddress(link: DesktopLink): DesktopPairReview {
        val opened = elapsed()
        return withContext(Dispatchers.IO) {
            lock.withLock {
                val db = read()
                val id = "desktop:" + link.fingerprint
                if (!db.has(id)) {
                    val overlaps = db.keys().asSequence().any { known ->
                        val other = entry(db,known)
                        (link.nameSpecified && other.name == link.name) || other.addresses.any { it in link.addresses }
                    }
                    // 不同网络中的内网地址可能相同，不能用同名或同地址替换旧配对。
                    return@withLock if (overlaps) DesktopPairReview.DifferentComputer else DesktopPairReview.NewComputer
                }
                link.takeSecret().fill(0)
                val saved = entry(db,id)
                pairRequire(saved.key == link.key,"电脑公钥已变化，原配对已保留")
                val candidates = link.addresses.filterNot { it in saved.addresses }
                pairRequire(candidates.isNotEmpty(),"这些地址已保存，请从电脑列表连接")
                val target = DesktopEntry(link.name,saved.key,candidates,link.nameSpecified)
                val row = db.objectAt(id)
                val revision = row.text("revision")
                val client = row.text("client")
                val resume = resumeSerial(row)
                val stamp = reviews.getOrPut(id) { Any() }
                DesktopAddressReview(saved,target,opened,elapsed) { review ->
                    updateAddress(review,stamp,revision,client,resume)
                }
            }
        }
    }

    private suspend fun updateAddress(
        review: DesktopAddressReview, stamp: Any, revision: String, client: String, resume: String?
    ): DesktopEntry = withContext(Dispatchers.IO) {
        val old = review.original
        val id = old.id
        val attempt = Attempt(review::checkCurrent)
        fun checkedRow(db: JSONObject): JSONObject {
            review.checkCurrent()
            val saved = entry(db,id)
            val row = db.objectAt(id)
            pairRequire(reviews[id] === stamp && saved.key == old.key && saved.name == old.name &&
                saved.addresses == old.addresses && row.text("revision") == revision && row.text("client") == client &&
                resumeSerial(row) == resume,
                "配对记录已变化，请重新扫码")
            pairRequire(connected[id]?.usable() != true,"请先断开这台电脑，再更新地址")
            return row
        }
        try {
            val identity = lock.withLock {
                val row = checkedRow(read())
                pairRequire(connecting.putIfAbsent(id,attempt) == null,"正在连接这台电脑")
                val publicKey = PairCrypto.decode(client)
                PairIdentity(PairCrypto.decode(row.text("privateKey")),publicKey)
            }
            // 只用已有身份做官方重连。传入配对口令可能重新授权已被电脑撤销的客户端。
            dial(attempt,review.target,identity).use { channel ->
                pairRequire(!review.target.nameSpecified || review.target.name == channel.name,
                    "电脑名称与配对码不符，原配对已保留")
                pairRequire(channel.address in review.target.addresses,"电脑地址不符，原配对已保留")
                val updated = DesktopEntry(old.name,old.key,listOf(channel.address))
                lock.withLock {
                    val db = read()
                    val row = checkedRow(db)
                    // 不替换配对代次、手机身份和恢复记录，也不保存二维码上未经验证的其他地址。
                    row.put("addresses",JSONArray(updated.addresses))
                    val context = currentCoroutineContext()
                    write(db,id) {
                        context.ensureActive()
                        pairRequire(connecting[id] === attempt && channel.usable(),"电脑连接已断开，原配对已保留")
                        review.beginCommit()
                    }
                }
                updated
            }
        } finally {
            attempt.close()
            connecting.remove(id,attempt)
        }
    }

    /** 只由用户核对名称、地址、公钥之后的确认按钮调用。成功后不保存单次码或任何会话令牌。 */
    suspend fun pair(link: DesktopLink, consent: DesktopPairConsent = DesktopPairConsent()): DesktopEntry =
        consent.once { pairConfirmed(link,consent) }

    private suspend fun pairConfirmed(link: DesktopLink, consent: DesktopPairConsent): DesktopEntry = withContext(Dispatchers.IO) {
        val target = DesktopEntry(link.name,link.key,link.addresses,link.nameSpecified)
        val id = target.id
        val attempt = Attempt()
        val secret = link.takeSecret()
        try {
            lock.withLock {
                val db = read()
                pairRequire(!db.has(id),"这台电脑已配对，请返回列表连接或重新扫码核对新地址")
                pairRequire(db.length() < 64,"电脑配对记录已满，请先移除不再使用的电脑")
                pairRequire(connecting.putIfAbsent(id,attempt) == null,"正在连接这台电脑")
            }
            val identity = PairCrypto.generate()
            try {
                currentCoroutineContext().ensureActive()
                consent.checkCurrent()
                val transient = PairIdentity(identity.privateKey.copyOf(),identity.publicKey)
                dial(attempt,target,transient,secret).use { channel ->
                    val result = DesktopEntry(channel.name,link.key,link.addresses)
                    lock.withLock {
                        val db = read()
                        pairRequire(connecting[id] === attempt && !db.has(id) && db.length() < 64,
                            "配对状态已变化，请重新扫码")
                        currentCoroutineContext().ensureActive()
                        db.put(id,JSONObject().put("key",result.key).put("name",result.name)
                            .put("addresses",JSONArray(result.addresses)).put("revision",UUID.randomUUID().toString())
                            .put("client",identity.publicKey.encoded()).put("privateKey",identity.privateKey.encoded()))
                        val context = currentCoroutineContext()
                        write(db,id) {
                            context.ensureActive()
                            pairRequire(connecting[id] === attempt && channel.usable(),"电脑连接已断开，请重新扫码")
                            consent.beginCommit()
                        }
                    }
                    result
                }
            } finally {
                identity.privateKey.fill(0)
            }
        } finally {
            secret.fill(0)
            attempt.close()
            connecting.remove(id,attempt)
        }
    }

    suspend fun connect(id: String): DesktopConnection {
        val attempt = Attempt()
        var keep = false
        var tunnel: DesktopTunnel? = null
        var active: DesktopConnection? = null
        try {
            val result = withContext(Dispatchers.IO) {
                val (device,target) = lock.withLock {
                    val db = read()
                    val target = entry(db,id)
                    pairRequire(connected[id]?.usable() != true && connecting.putIfAbsent(id,attempt) == null,
                        "正在连接这台电脑")
                    db.objectAt(id) to target
                }
                val publicKey = PairCrypto.decode(device.text("client"))
                val identity = PairIdentity(PairCrypto.decode(device.text("privateKey")),publicKey)
                val channel = dial(attempt,target,identity)
                tunnel = channel
                lock.withLock {
                    pairRequire(connecting[id] === attempt &&
                        read().objectAt(id).text("revision") == device.text("revision"),"电脑配对已更改")
                    currentCoroutineContext().ensureActive()
                    DesktopConnection(channel,id,device.text("revision")) { connected.remove(id,it) }.also {
                        active = it
                        connected[id] = it
                    }
                }
            }
            keep = true
            return result
        } finally {
            connecting.remove(id,attempt)
            if (!keep) {
                active?.close()
                tunnel?.close()
                attempt.close()
            }
        }
    }

    /** 保存的会话归属与配对身份由同一份加密记录原子更新，移除电脑会一并清除。 */
    suspend fun resumeSlot(connection: DesktopConnection): DesktopResumeSlot = withContext(Dispatchers.IO) {
        val id = connection.pairingId
        val revision = connection.pairingRevision
        fun device(db: JSONObject): JSONObject {
            val row = db.objectAt(id)
            pairRequire(row.text("revision") == revision,"电脑配对已更改")
            return row
        }
        val saved = lock.withLock {
            pairRequire(connected[id] === connection && connection.usable(),"电脑连接已更改")
            val row = device(read())
            if (row.has("resume")) row.objectAt("resume") else null
        }
        DesktopResumeSlot(id,revision,saved) { expected, replacement ->
            withContext(Dispatchers.IO) {
                lock.withLock {
                    val db = read()
                    val row = device(db)
                    val stored = resumeSerial(row)
                    val active = connected[id]
                    // 确认结束后电脑会先断开。只有此时允许原连接按原代次清理记录。
                    pairRequire(stored == expected && (active === connection || replacement == null && active == null),
                        "电脑会话已更改，请重新连接")
                    currentCoroutineContext().ensureActive()
                    if (replacement != null) {
                        pairRequire(connection.usable(),"电脑已断开，未保存会话")
                        row.put("resume",replacement)
                    } else row.remove("resume")
                    write(db,id)
                }
            }
        }
    }

    /** 移除本机保存的身份并关闭当前连接。对端设备列表由电脑所有者自行管理。 */
    suspend fun forget(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val db = read()
            if (db.has(id)) {
                db.remove(id)
                write(db,id)
            }
            connecting.remove(id)?.close()
            connected.remove(id)?.close()
            changes.tryEmit(id)
            Unit
        }
    }
}

internal class DesktopConnection internal constructor(
    private val tunnel: DesktopTunnel,
    val pairingId: String = "",
    val pairingRevision: String = "",
    private val onClose: (DesktopConnection) -> Unit
) : Closeable {
    val name get() = tunnel.name
    private val opening = AtomicBoolean()
    internal fun usable() = tunnel.usable()
    suspend fun disconnected(): String = tunnel.disconnected()

    /** 由用户选择查看电脑 Agent 时调用。完整检测可能在电脑上运行版本命令，不应自动触发。 */
    suspend fun probeAgents(full: Boolean = false): List<DesktopAgentStatus> {
        pairRequire(usable() && opening.compareAndSet(false,true),"连接已关闭或正在检查电脑 Agent")
        try {
            return withContext(Dispatchers.IO) {
                val snapshot = DesktopHttp(tunnel).agentSnapshot(full)
                val result = DesktopAgents.read(snapshot,full)
                pairRequire(usable(),"电脑已断开，请重新连接")
                result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PairProblem) {
            throw e
        } catch (_: Exception) {
            throw PairProblem("未能读取电脑上的 Agent，请检查连接后重试")
        } finally {
            opening.set(false)
        }
    }

    /** 用户明确选择电脑、官方程序和目录后调用。本入口不需要手机或电脑上的 DSH。 */
    suspend fun openAgent(
        agent: DesktopAgent, cwd: String, save: suspend (DesktopAgentBookmark) -> Unit = {}
    ): DesktopAgentChat {
        DesktopAgentPolicy.directory(cwd)
        return enterAgent {
            DesktopAgentChat.open(tunnel,agent,cwd,pairingId,pairingRevision,save,::close)
        }
    }

    suspend fun resumeAgent(
        bookmark: DesktopAgentBookmark, save: suspend (DesktopAgentBookmark) -> Unit
    ): DesktopAgentChat {
        bookmark.requirePair(pairingId,pairingRevision)
        return enterAgent { DesktopAgentChat.resume(tunnel,bookmark,save,::close) }
    }

    private suspend fun enterAgent(open: suspend () -> DesktopAgentChat): DesktopAgentChat {
        pairRequire(usable() && opening.compareAndSet(false,true),"连接已变化，请重新连接")
        return try {
            withContext(Dispatchers.IO) { open() }
        } catch (e: CancellationException) {
            close()
            throw e
        } catch (e: PairProblem) {
            close()
            throw e
        } catch (_: Exception) {
            close()
            throw PairProblem("无法确认电脑会话，请在电脑上检查")
        }
    }

    suspend fun openChat(): RelayGateway {
        pairRequire(opening.compareAndSet(false,true) && usable(),"连接已变化，请重新连接")
        return try {
            DesktopChat.open(tunnel)
        } catch (e: CancellationException) {
            close()
            throw e
        } catch (e: PairProblem) {
            close()
            throw e
        } catch (_: Exception) {
            close()
            throw PairProblem("电脑上的 DSH 尚未就绪，请检查电脑后重新连接")
        }
    }

    override fun close() {
        tunnel.close()
        onClose(this)
    }
}
