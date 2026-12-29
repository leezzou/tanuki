// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import com.tanuki.lan.LanAddress
import com.tanuki.lan.LanSubnet
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** 与电脑端的单一 RFC 1918 网卡范围一致。只处理系统已经给出的数字地址。 */
internal class NearbySubnet private constructor(private val subnet: LanSubnet) {
    fun contains(peer: InetAddress) = peer is Inet4Address && LanAddress.usable(peer) && subnet.contains(peer)

    companion object {
        fun create(local: InetAddress, prefix: Int): NearbySubnet? {
            if (local !is Inet4Address || !LanAddress.usable(local)) return null
            val first = local.address[0].toInt() and 255
            val second = local.address[1].toInt() and 255
            val minimum = when {
                first == 10 -> 8
                first == 172 && second in 16..31 -> 12
                first == 192 && second == 168 -> 16
                else -> return null
            }
            if (prefix !in minimum..30) return null
            val hostMask = (1 shl (32 - prefix)) - 1
            val host = local.address.fold(0) { acc, byte -> (acc shl 8) or (byte.toInt() and 255) } and hostMask
            if (host == 0 || host == hostMask) return null
            return NearbySubnet(LanSubnet(local, prefix))
        }
    }
}

internal class NearbyChoice(val code: String, val address: DesktopAddress, internal val target: String?) {
    override fun toString() = "NearbyChoice"
}

internal enum class NearbyEnd { TIMEOUT, CHANGED, CONFLICT, UNAVAILABLE, CLOSED }

internal class NearbyState(
    val seconds: Int = 0,
    val candidates: List<NearbyChoice> = emptyList(),
    val selected: NearbyChoice? = null,
    val pending: Boolean = false,
    val end: NearbyEnd? = null,
)

/** 只有本次明确确认的一个结果才能提交，传输线程和写盘线程也必须复核。 */
internal class NearbyPermit(
    val previous: PairedDesktop, val address: DesktopAddress,
    private val valid: () -> Boolean, private val bindSocket: (Socket) -> Unit,
) {
    private val used = AtomicBoolean()
    fun claim() {
        hostCheck(used.compareAndSet(false, true), "stale")
        verify()
    }
    fun verify() = hostCheck(used.get() && runCatching { valid() }.getOrDefault(false), "stale")
    fun bind(socket: Socket) {
        verify()
        bindSocket(socket)
        verify()
    }
    override fun toString() = "NearbyPermit"
}

/** 不支持指定网络或不支持原子提交前再校验的实现不能走附近找回。 */
internal interface NearbyWire {
    suspend fun verifyNearby(device: HostCredential, permit: NearbyPermit): JSONObject
}

internal interface NearbyVault {
    suspend fun replaceNearby(expected: HostCredential, permit: NearbyPermit)
}

/** 一次用户操作只创建一个实例。事件串行交付，跨线程只读本次授权的有效性。 */
internal class DesktopNearbySession(
    private val previous: PairedDesktop,
    private val subnet: NearbySubnet,
    private val now: () -> Long,
    private val sameNetwork: () -> Boolean,
    private val excluded: (InetAddress) -> Boolean,
    private val bind: (Socket) -> Unit,
) {
    companion object {
        const val TYPE = "_douya-host._tcp"
        const val DURATION = 12_000L
        private val namePattern = Regex("Douya-[0-9]{6}")
        private val targetPattern = Regex("dy-[a-f0-9]{20}")
        fun matches(type: String?): Boolean = type != null && type.length in 1..40 &&
            type.removePrefix(".").removeSuffix(".").removeSuffix(".local") == TYPE
    }

    private val active = AtomicBoolean(true)
    private val deadline = now() + DURATION
    private val instances = linkedMapOf<String, NearbyChoice?>()
    private var selected: NearbyChoice? = null
    private var issued = false
    private val view = MutableStateFlow(NearbyState(seconds = (DURATION / 1000).toInt()))
    val state = view.asStateFlow()
    val open get() = active.get()

    private fun publish() {
        if (!open) return
        val remaining = (deadline - now()).coerceAtLeast(0L)
        val seconds = ((remaining + 999L) / 1000).toInt()
        view.value = NearbyState(seconds, instances.values.filterNotNull(), selected, instances.containsValue(null))
    }

    fun close(end: NearbyEnd = NearbyEnd.CLOSED): Boolean {
        if (active.getAndSet(false)) {
            instances.clear()
            selected = null
            view.value = NearbyState(end = end)
        }
        return false
    }

    fun tick(): Boolean {
        if (!open) return false
        if (now() >= deadline) return close(NearbyEnd.TIMEOUT)
        if (!runCatching { sameNetwork() }.getOrDefault(false)) return close(NearbyEnd.CHANGED)
        publish()
        return true
    }

    fun found(name: String?, type: String?): Boolean {
        if (name == null || !namePattern.matches(name) || !matches(type) || !tick()) return false
        if (issued || name in instances || instances.size >= 8) return close(NearbyEnd.CONFLICT)
        selected = null
        instances[name] = null
        publish()
        return true
    }

    fun lost(name: String?) {
        if (name in instances) close(NearbyEnd.CHANGED)
    }

    fun update(
        name: String, type: String?, peers: List<InetAddress>, port: Int,
        attributes: Map<String, ByteArray?>, target: String?,
    ): Boolean {
        if (!tick() || name !in instances) return false
        val remote = peers.singleOrNull()
        if (!matches(type) || port !in 1..65535 || remote == null || !subnet.contains(remote) ||
            attributes.size != 1 || attributes["v"]?.singleOrNull() != 49.toByte() ||
            target != null && !targetPattern.matches(target) ||
            runCatching { excluded(remote) }.getOrDefault(true)) return close(NearbyEnd.CONFLICT)
        val ip = InetAddress.getByAddress(remote.address).hostAddress
        val endpoint = DesktopAddress.parse("$ip:$port")
        val prior = instances[name]
        if (prior != null) {
            if (prior.address.text != endpoint.text || prior.target != target) return close(NearbyEnd.CONFLICT)
            return true
        }
        if (instances.values.any { it != null && (it.address.address == ip || target != null && it.target == target) }) {
            return close(NearbyEnd.CONFLICT)
        }
        instances[name] = NearbyChoice(name.takeLast(6), endpoint, target)
        publish()
        return true
    }

    private fun selectable(row: NearbyChoice) = !issued && tick() && !instances.containsValue(null) &&
        instances.values.any { it === row } && row.address.text != previous.endpoint

    fun select(row: NearbyChoice): Boolean {
        if (!selectable(row)) return false
        selected = row
        publish()
        return true
    }

    fun confirm(row: NearbyChoice): NearbyPermit? {
        if (selected !== row || !selectable(row)) return null
        issued = true
        val peer = checkNotNull(LanAddress.literal(row.address.address))
        return NearbyPermit(previous, row.address, {
            open && now() < deadline && sameNetwork() && !excluded(peer) && open && now() < deadline
        }, bind)
    }
}
