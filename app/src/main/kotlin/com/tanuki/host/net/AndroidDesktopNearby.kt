// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executor
import kotlinx.coroutines.Job

/** 系统代管组播。只在前台用户点选后创建，绝不回退到全网络发现或一次性 resolveService。 */
@RequiresApi(34)
internal class AndroidDesktopNearby private constructor(
    private val app: Context,
    private val connectivity: ConnectivityManager,
    private val manager: NsdManager,
    private val wifi: Wifi,
    private val owner: () -> Boolean,
    previous: PairedDesktop,
) : NsdManager.DiscoveryListener {
    companion object {
        private fun accepts(caps: NetworkCapabilities) =
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

        private fun current(manager: ConnectivityManager): Wifi? {
            val network = manager.activeNetwork ?: return null
            if (manager.getNetworkCapabilities(network)?.let(::accepts) != true) return null
            val properties = manager.getLinkProperties(network) ?: return null
            val name = properties.interfaceName?.takeIf { it.isNotBlank() } ?: return null
            val local = properties.linkAddresses.singleOrNull { it.address is Inet4Address } ?: return null
            return Wifi(network, name, local.address as Inet4Address, local.prefixLength)
        }

        fun start(context: Context, network: DesktopNetwork, previous: PairedDesktop): AndroidDesktopNearby? {
            if (!network.canFindNearby(previous)) return null
            return runCatching {
                val app = context.applicationContext
                val connectivity = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
                val manager = checkNotNull(app.getSystemService(NsdManager::class.java))
                val wifi = checkNotNull(current(connectivity))
                AndroidDesktopNearby(app, connectivity, manager, wifi, network.nearbyOwner(previous), previous)
                    .apply { begin() }
            }.getOrNull()
        }
    }

    private data class Wifi(val network: Network, val name: String, val address: Inet4Address, val prefix: Int) {
        override fun toString() = "Wi-Fi"
    }

    private fun valid() = owner() &&
        app.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED &&
        current(connectivity) == wifi

    // 同网段仍可能存在经网关或另一接口的更具体路由。只核对这一条数字地址，不查询邻居。
    private fun excluded(peer: InetAddress): Boolean {
        if (NetworkInterface.getByInetAddress(peer) != null) return true
        val routes = connectivity.getLinkProperties(wifi.network)?.routes?.filter { it.matches(peer) } ?: return true
        val best = routes.maxOfOrNull { it.destination.prefixLength } ?: return true
        val route = routes.singleOrNull { it.destination.prefixLength == best } ?: return true
        return best != wifi.prefix || route.type != RouteInfo.RTN_UNICAST ||
            route.hasGateway() || route.getInterface() != wifi.name
    }

    private val session = DesktopNearbySession(
        previous, checkNotNull(NearbySubnet.create(wifi.address, wifi.prefix)),
        SystemClock::elapsedRealtime, ::valid,
        ::excluded, { wifi.network.bindSocket(it) },
    )
    val state get() = session.state
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executor { main.post(it) }
    private val queue = ArrayDeque<NsdServiceInfo>()
    private val callbacks = mutableListOf<Tracking>()
    private var resolving: Tracking? = null
    private var watching = false
    private var browsing = false
    private var closed = false
    private var verification: Job? = null

    private val watcher = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network != wifi.network) close(NearbyEnd.CHANGED)
        }
        override fun onLost(network: Network) = close(NearbyEnd.CHANGED)
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (blocked || network != wifi.network) close(NearbyEnd.CHANGED)
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network != wifi.network || !accepts(caps)) close(NearbyEnd.CHANGED)
        }
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val local = properties.linkAddresses.singleOrNull { it.address is Inet4Address }
            if (network != wifi.network || properties.interfaceName != wifi.name ||
                local?.address != wifi.address || local.prefixLength != wifi.prefix) close(NearbyEnd.CHANGED)
        }
    }

    private fun event(block: () -> Unit) {
        if (closed) return
        try { block() }
        catch (_: Exception) { close(NearbyEnd.UNAVAILABLE) }
        finally { if (!session.open) close() }
    }

    private val tick = object : Runnable {
        override fun run() = event {
            if (session.tick()) main.postDelayed(this, 1_000)
        }
    }

    private fun begin() = event {
        if (!session.tick()) return@event
        connectivity.registerDefaultNetworkCallback(watcher, main)
        watching = true
        if (!session.tick()) return@event
        manager.discoverServices(DesktopNearbySession.TYPE, NsdManager.PROTOCOL_DNS_SD, wifi.network, executor, this)
        browsing = true
        main.postDelayed(tick, 1_000)
        main.postDelayed({ close(NearbyEnd.TIMEOUT) }, DesktopNearbySession.DURATION)
    }

    fun select(row: NearbyChoice) = event { session.select(row) }

    fun confirm(network: DesktopNetwork, row: NearbyChoice): Job? {
        if (closed || verification != null) return null
        event {
            val permit = session.confirm(row) ?: return@event
            verification = network.recoverNearby(permit)
        }
        return verification
    }

    fun close(end: NearbyEnd = NearbyEnd.CLOSED) {
        if (closed) return
        closed = true
        session.close(end)
        verification?.cancel()
        main.removeCallbacksAndMessages(null)
        if (watching) runCatching { connectivity.unregisterNetworkCallback(watcher) }
        if (browsing) runCatching { manager.stopServiceDiscovery(this) }
        callbacks.forEach { runCatching { manager.unregisterServiceInfoCallback(it) } }
        callbacks.clear()
        queue.clear()
        resolving = null
    }

    override fun onStartDiscoveryFailed(type: String, error: Int) = close(NearbyEnd.UNAVAILABLE)
    override fun onDiscoveryStopped(type: String) = close(NearbyEnd.UNAVAILABLE)
    override fun onStopDiscoveryFailed(type: String, error: Int) = close(NearbyEnd.UNAVAILABLE)
    override fun onDiscoveryStarted(type: String) {
        if (closed) runCatching { manager.stopServiceDiscovery(this) }
        else if (!DesktopNearbySession.matches(type)) close(NearbyEnd.UNAVAILABLE)
    }

    override fun onServiceFound(info: NsdServiceInfo) = event {
        if (info.network != wifi.network) return@event
        if (!session.found(info.serviceName, info.serviceType)) return@event
        queue.addLast(info)
        next()
    }

    override fun onServiceLost(info: NsdServiceInfo) = event { session.lost(info.serviceName) }

    /** 限制为一个正在解析的实例。已解析实例仍监听变化，失联、冲突时整次作废。 */
    private fun next() {
        if (resolving != null || queue.isEmpty() || !session.tick()) return
        val info = queue.removeFirst()
        val callback = Tracking(info.serviceName)
        callbacks += callback
        resolving = callback
        manager.registerServiceInfoCallback(info, executor, callback)
        main.postDelayed({ if (resolving === callback) close(NearbyEnd.UNAVAILABLE) }, 3_000)
    }

    private inner class Tracking(val name: String) : NsdManager.ServiceInfoCallback {
        override fun onServiceInfoCallbackRegistrationFailed(code: Int) = close(NearbyEnd.UNAVAILABLE)
        override fun onServiceInfoCallbackUnregistered() = close(NearbyEnd.CHANGED)
        override fun onServiceLost() = close(NearbyEnd.CHANGED)
        override fun onServiceUpdated(info: NsdServiceInfo) = event {
            if (info.network != wifi.network || info.serviceName != name) {
                close(NearbyEnd.CHANGED)
                return@event
            }
            // 36 起系统提供不含 .local. 后缀的 SRV 目标；旧平台绝不自行进行 DNS 查询。
            val target = if (Build.VERSION.SDK_INT >= 36) info.hostname.orEmpty() else null
            if (!session.update(name, info.serviceType, info.hostAddresses, info.port, info.attributes, target)) return@event
            if (resolving === this) {
                resolving = null
                next()
            }
        }
    }
}
