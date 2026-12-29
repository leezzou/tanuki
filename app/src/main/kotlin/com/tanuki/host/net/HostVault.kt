// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import android.content.Context
import com.tanuki.relay.PairJson
import com.tanuki.relay.desktopText
import com.tanuki.runtime.AndroidKeystoreVault
import com.tanuki.runtime.KeyValueStore
import com.tanuki.runtime.SecretVault
import java.io.DataInputStream
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.Collections
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface HostVault {
    suspend fun read(): List<HostCredential>
    suspend fun write(all: List<HostCredential>)
    suspend fun replaceAddress(expected: HostCredential, address: DesktopAddress)
}

// 只能替换刚刚通过身份核对的原设备的地址，授权内容一律从锁内重读的记录取得。
internal fun List<HostCredential>.withVerifiedAddress(
    expected: HostCredential, address: DesktopAddress,
): List<HostCredential> {
    val old = singleOrNull { it.deviceId == expected.deviceId } ?: throw HostFailure("stale")
    hostCheck(old.sameBinding(expected) && old.endpoint != address.text, "stale")
    return map { if (it === old) old.atAddress(address) else it }
}

private fun privateDirectory(context: Context): () -> File {
    val app = context.applicationContext
    return { app.noBackupFilesDir }
}

/** 所有电脑授权以一个加密快照提交。解密旧档、校验新档或原子替换失败时都保留旧档。 */
internal class EncryptedHostVault(
    directory: () -> File,
    factory: (KeyValueStore) -> SecretVault,
) : HostVault, NearbyVault, DesktopRouteVault {
    constructor(context: Context) : this(
        privateDirectory(context), { AndroidKeystoreVault(it, "douya.host.devices.v1") }
    )

    private val root by lazy(directory)
    private val pending = Ciphertext()
    private val vault by lazy { factory(pending) }
    // 观察快照只保留地址归属和版本，不额外持有明文凭据。写入前仍在文件锁内核对完整授权。
    private data class RouteKey(
        val host: String, val device: String, val endpoint: String, val fingerprint: String,
        val workspace: String, val revision: String, val agents: List<String>, val permissions: List<String>,
    ) {
        constructor(value: HostCredential) : this(value.hostId, value.deviceId, value.endpoint, value.fingerprint,
            value.workspaceId, value.revision, value.agents, value.permissions)
        override fun toString() = "RouteKey"
    }
    private class Snapshot(val devices: List<HostCredential>, val routes: Map<String, List<String>>) {
        val index = devices.associate { RouteKey(it) to routes[it.deviceId].orEmpty() }
    }
    @Volatile private var observed: Map<RouteKey, List<String>>? = null

    override fun savedRoutes(device: HostCredential): List<String> = observed?.get(RouteKey(device)).orEmpty()

    private class Ciphertext : KeyValueStore {
        var value: String? = null

        override fun getString(key: String): String? = value

        override fun putString(key: String, value: String) {
            check(value.length in 1..CIPHER_LIMIT)
            this.value = value
        }

        override fun remove(key: String): Nothing = throw HostFailure("storage")
        override fun clear(): Nothing = throw HostFailure("storage")
    }

    private suspend fun <T> access(block: (File, CoroutineContext) -> T): T = withContext(Dispatchers.IO) {
        gate.withLock {
            try {
                val dir = root.toPath()
                check(Files.isDirectory(dir, NOFOLLOW_LINKS))
                // 文件锁使用独立路径，替换密文文件后仍与其他进程互斥。
                FileChannel.open(dir.resolve("host-devices.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                    channel.lock().use {
                        val context = currentCoroutineContext()
                        context.ensureActive()
                        block(File(root, "host-devices.v1"), context)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: HostFailure) {
                throw HostFailure(if (error.code == "stale" || error.code == "conflict") error.code else "storage")
            } catch (_: Exception) {
                throw HostFailure("storage")
            } finally {
                pending.value = null
            }
        }
    }

    private fun load(file: File): Snapshot {
        val path = file.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) return Snapshot(emptyList(), emptyMap())
        check(Files.isRegularFile(path, NOFOLLOW_LINKS))
        val size = Files.size(path)
        check(size in 1..CIPHER_LIMIT.toLong())
        val bytes = ByteArray(size.toInt())
        DataInputStream(Files.newInputStream(path, READ, NOFOLLOW_LINKS)).use { input ->
            input.readFully(bytes)
            check(input.read() == -1)
        }
        pending.value = desktopText(bytes)
        val open = vault.get("devices") ?: throw HostFailure("storage")
        val document = PairJson.parse(open, 1024 * 1024, 8)
        check(document.length() == 2 && document.hostNumber("version") == 1L)
        val records = document.getJSONArray("hosts")
        check(records.length() <= MAX_HOSTS)
        val devices = List(records.length()) { HostCredential.stored(records.getJSONObject(it)) }
        check(unique(devices))
        val routes = buildMap {
            devices.forEachIndexed { index, device ->
                val entries = readDesktopRoutes(records.getJSONObject(index))
                if (entries.isNotEmpty()) put(device.deviceId, entries)
            }
        }
        return Snapshot(Collections.unmodifiableList(devices), routes)
    }

    override suspend fun read(): List<HostCredential> = access { file, _ ->
        load(file).also { observed = it.index }.devices
    }

    override suspend fun write(all: List<HostCredential>) {
        hostCheck(all.size <= MAX_HOSTS, "capacity")
        val devices = all.toList()
        hostCheck(unique(devices), "conflict")
        commit { before ->
            for (device in devices) {
                val previous = before.firstOrNull { it.hostId == device.hostId || it.deviceId == device.deviceId }
                hostCheck(previous == null || previous.sameBinding(device), "conflict")
            }
            devices
        }
    }

    override suspend fun replaceAddress(expected: HostCredential, address: DesktopAddress) {
        commit { before -> before.withVerifiedAddress(expected, address) }
    }

    override suspend fun rememberAndReplace(expected: HostCredential, address: DesktopAddress) {
        val source = DesktopAddress.parse(expected.endpoint)
        hostCheck(source.canRemember && !source.matchesEndpoint(address.text), "conflict")
        commit(updateRoutes = { saved ->
            val old = saved[expected.deviceId].orEmpty()
            hostCheck(old.size < MAX_SAVED_ROUTES && old.none(source::matchesEndpoint), "conflict")
            saved + (expected.deviceId to Collections.unmodifiableList(listOf(source.text) + old))
        }) { before -> before.withVerifiedAddress(expected, address) }
    }

    override suspend fun forgetRoute(expected: HostCredential, address: DesktopAddress) {
        commit(updateRoutes = { saved ->
            val old = saved[expected.deviceId].orEmpty()
            hostCheck(address.text in old, "stale")
            val rest = old - address.text
            if (rest.isEmpty()) saved - expected.deviceId
            else saved + (expected.deviceId to Collections.unmodifiableList(rest))
        }) { before ->
            hostCheck(before.any(expected::sameBinding), "stale")
            before
        }
    }

    override suspend fun replaceNearby(expected: HostCredential, permit: NearbyPermit) {
        permit.verify()
        hostCheck(expected.endpoint == permit.previous.endpoint && expected.fingerprint == permit.previous.fingerprint, "stale")
        commit(permit) { before -> before.withVerifiedAddress(expected, permit.address) }
    }

    private suspend fun commit(
        nearby: NearbyPermit? = null,
        updateRoutes: (Map<String, List<String>>) -> Map<String, List<String>> = { it },
        transform: (List<HostCredential>) -> List<HostCredential>,
    ) {
        access { file, context ->
            // 先核对原档。密钥失效时绝不能误当首次使用，用空快照覆盖已有电脑。
            val before = load(file)
            // 另一实例可能已新增、移除电脑或更新地址。旧清单不得覆盖后续提交。
            hostCheck(observed == null || observed == before.index, "stale")
            val devices = transform(before.devices)
            // 移除或撤销某台设备时，在同一次原子替换中丢弃其所有地址。
            val routes = updateRoutes(before.routes).filterKeys { id -> devices.any { it.deviceId == id } }
            pending.value = null
            context.ensureActive()
            HostCredential.seal(devices, vault, routes)
            val cipher = pending.value ?: throw HostFailure("storage")
            val temp = File.createTempFile("host-devices-", ".tmp", root)
            try {
                temp.outputStream().use {
                    it.write(cipher.toByteArray())
                    it.fd.sync()
                }
                context.ensureActive()
                // 加密和同步文件可能跨过查找期限。原子替换前再次核对授权和当前网络。
                nearby?.verify()
                Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                observed = Snapshot(devices, routes).index
            } finally {
                temp.delete()
            }
        }
    }

    private companion object {
        val gate = Mutex()
        const val CIPHER_LIMIT = 2 * 1024 * 1024
        const val MAX_HOSTS = 16

        fun unique(all: List<HostCredential>) =
            all.map { it.hostId }.toSet().size == all.size && all.map { it.deviceId }.toSet().size == all.size
    }
}
