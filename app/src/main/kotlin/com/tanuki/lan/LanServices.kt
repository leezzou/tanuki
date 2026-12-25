package com.tanuki.lan

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

/** 只接收显式浏览的两类服务。不同类型可以使用同名实例，丢失事件不可串用。 */
internal enum class LanService(val type: String) {
    SSH(LanDiscoveryTxt.SSH_SERVICE_TYPE),
    REMOTE(LanDiscoveryTxt.SERVICE_TYPE);

    fun matches(raw: String?): Boolean =
        raw?.removePrefix(".")?.removeSuffix(".")?.lowercase(Locale.ROOT)?.removeSuffix(".local") == type

    fun instance(raw: String): String {
        val name = raw.trim().trimEnd('.')
        for (suffix in listOf(".$type.local", ".$type")) {
            if (name.endsWith(suffix, ignoreCase = true)) return name.dropLast(suffix.length).trim()
        }
        return name
    }

    fun key(name: String?): String? {
        if (name == null || name.length !in 1..255 || name.any { it.isISOControl() }) return null
        val label = instance(name)
        if (label.isBlank() || label.toByteArray().size !in 1..63) return null
        return "$type/" + label.lowercase(Locale.ROOT)
    }
}

/** 从字节构造地址，绝不把广播中的任意主机名交给 DNS。 */
internal object LanAddress {
    fun literal(raw: String?): InetAddress? {
        if (raw.isNullOrEmpty() || raw.length > 41) return null
        val bytes = if (':' in raw) {
            val value = raw.removeSurrounding("[", "]")
            if (value.any { it !in "0123456789abcdefABCDEF:" }) return null
            val sides = value.split("::")
            if (sides.size > 2) return null
            val groups = sides.map { if (it.isEmpty()) emptyList() else it.split(':') }
            val size = groups.sumOf { it.size }
            if (sides.size == 1 && size != 8 || sides.size == 2 && size >= 8) return null
            val words = groups.first() + List(8 - size) { "0" } + groups.getOrElse(1) { emptyList() }
            val bytes = ByteArray(16)
            for ((index, word) in words.withIndex()) {
                if (word.length !in 1..4) return null
                val number = word.toInt(16)
                bytes[2 * index] = (number ushr 8).toByte()
                bytes[2 * index + 1] = number.toByte()
            }
            bytes
        } else {
            val octets = raw.split('.')
            if (octets.size != 4) return null
            val bytes = ByteArray(4)
            for ((index, octet) in octets.withIndex()) {
                if (octet.length !in 1..3 || octet.length > 1 && octet[0] == '0' || octet.any { it !in '0'..'9' }) return null
                val number = octet.toInt()
                if (number > 255) return null
                bytes[index] = number.toByte()
            }
            bytes
        }
        val address = InetAddress.getByAddress(bytes)
        if (bytes.size != address.address.size || !usable(address)) return null
        return address
    }

    fun usable(value: InetAddress): Boolean {
        if (value.isLoopbackAddress || value.isAnyLocalAddress || value.isLinkLocalAddress || value.isMulticastAddress) return false
        return when (value) {
            is Inet4Address -> (value.address[0].toInt() and 255) in 1..223
            is Inet6Address -> !value.isIPv4CompatibleAddress && !value.isSiteLocalAddress
            else -> false
        }
    }
}

/** 仅接受同一 Wi-Fi 直连网段上的地址，排除本机、网络地址和定向广播。 */
internal data class LanSubnet(val address: InetAddress, val prefix: Int) {
    fun contains(peer: InetAddress): Boolean {
        val local = address.address
        val remote = peer.address
        if (local.size != remote.size || prefix !in 1 until local.size * 8 || address == peer) return false
        var zeros = true
        var ones = true
        for (i in local.indices) {
            val network = (255 shl (8 - (prefix - 8 * i).coerceIn(0, 8))) and 255
            val host = 255 xor network
            val octet = remote[i].toInt()
            if ((local[i].toInt() and network) != (octet and network)) return false
            if (octet and host != 0) zeros = false
            if (octet and host != host) ones = false
        }
        return peer !is Inet4Address || prefix == 31 || !zeros && !ones
    }

    companion object {
        fun select(links: Set<LanSubnet>, candidates: List<InetAddress>): String? = candidates
            .filter { peer -> LanAddress.usable(peer) && links.none { it.address == peer } && links.any { it.contains(peer) } }
            .minByOrNull { if (it is Inet4Address) 0 else 1 }
            ?.let { InetAddress.getByAddress(it.address).hostAddress }
    }
}

/**
 * 两个发现监听共用一个解析队列。按广播分别保存快照，展示时按端点去重，
 * 其中一个广播丢失或过期不会连带撤下同端点的另一条在线记录。
 */
internal class LanDirectory<T> {
    private val known = linkedMapOf<String, T>()
    private val records = linkedMapOf<String, LanDiscoveredHost>()
    private val queue = LanResolveQueue<T>()
    private var active = false

    fun start() {
        active = true
        queue.start()
    }

    fun stop(keepResults: Boolean = false) {
        active = false
        known.clear()
        queue.stop()
        if (!keepResults) records.clear()
    }

    fun found(key: String, value: T) {
        if (!active || key !in known && known.size >= 64) return
        known[key] = value
        queue.offer(key, value)
    }

    fun lost(key: String, now: Long) {
        known.remove(key)
        queue.remove(key)
        records[key]?.takeIf { it.online }?.let { records[key] = it.copy(online = false, lastSeenMillis = now) }
    }

    /** 只重试当前监听仍在广播的服务，不构造其他主机或端口。 */
    fun retry(now: Long) {
        for ((name, value) in known) {
            val old = records[name]
            if (old == null || !old.online || now - old.lastSeenMillis >= 10_000L) queue.offer(name, value)
        }
    }

    fun next() = queue.next()

    fun complete(request: LanResolveQueue.Request<T>, row: LanDiscoveredHost?, now: Long): Boolean {
        if (!queue.complete(request) || row == null || !row.connectable) return false
        records[request.name] = row.copy(online = true, lastSeenMillis = now)
        if (records.size > 128) {
            val stale = records.keys.firstOrNull { it !in known }
            if (stale != null) records.remove(stale)
        }
        return true
    }

    fun snapshot(now: Long): List<LanDiscoveredHost> {
        records.entries.removeAll { now - it.value.lastSeenMillis > LanDiscoveryList.OFFLINE_TTL_MILLIS }
        return LanDiscoveryList.finishScan(records.values.toList(), now)
    }
}
