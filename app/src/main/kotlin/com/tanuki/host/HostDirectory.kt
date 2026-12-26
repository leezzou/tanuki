package com.tanuki.host

import java.io.Closeable
import java.security.MessageDigest

/** 归档沿用已发布的身份格式。连接代次只在本进程内使用，绝不拿它跨重连寻找旧管道。 */
internal class HostKey private constructor(
    val archive: String,
    val connectionId: Int?,
) {
    val id: String by lazy {
        if (archive == "phone") "phone" else MessageDigest.getInstance("SHA-256")
            .digest(archive.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
    override fun equals(other: Any?) =
        other is HostKey && other.connectionId == connectionId && other.archive == archive
    override fun hashCode() = 31 * archive.hashCode() + (connectionId ?: 0)
    override fun toString() = "HostKey(connection=$connectionId)"

    companion object {
        val Phone = HostKey("phone", null)

        fun desktop(host: String, device: String): HostKey {
            require(host.isNotBlank() && device.isNotBlank())
            return HostKey("desktop:$host:$device", null)
        }

        fun ssh(connection: Int, scope: String, fingerprint: String): HostKey {
            require(connection > 0 && scope.isNotBlank() && fingerprint.isNotBlank())
            return HostKey("ssh:$scope:$fingerprint", connection)
        }
    }
}

/** 每次离开设备就丢弃页面身份。切回同一个连接也不再接受旧页面的确认。 */
internal class HostPage(val key: HostKey)

/** 由主线程串行更新。只有真实掉线、替换连接或显式退出才关闭对应的会话池。 */
internal class HostDirectory<T : Closeable>(private val create: (HostKey) -> T) : Closeable {
    private val entries = linkedMapOf<HostKey, T>()
    var selected: HostPage? = null
        private set
    val keys get() = entries.keys.toList()
    private var closed = false

    fun reconcile(online: Collection<HostKey>) {
        check(!closed)
        require(online.map { it.connectionId }.distinct().size == online.size)
        require(online.map { it.archive }.distinct().size == online.size)
        if (selected?.key !in online) selected = null
        for (key in entries.keys.toList()) {
            if (key !in online) entries.remove(key)?.close()
        }
        for (key in online) entries.getOrPut(key) { create(key) }
    }

    fun require(key: HostKey): T = checkNotNull(entries[key]) { "设备已断开，请重新连接" }

    fun select(key: HostKey, refresh: Boolean = false): HostPage {
        require(key)
        selected?.takeIf { it.key == key && !refresh }?.let { return it }
        return HostPage(key).also { selected = it }
    }

    fun current(page: HostPage): Boolean = page === selected && entries.containsKey(page.key)

    override fun close() {
        if (closed) return
        closed = true
        selected = null
        val owners = entries.values.toList()
        entries.clear()
        owners.forEach { it.close() }
    }
}
