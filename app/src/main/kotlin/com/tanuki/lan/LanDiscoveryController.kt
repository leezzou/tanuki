package com.tanuki.lan

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 只在连接页前台可见时浏览主动公告的服务，不尝试建立 SSH 连接。所有状态在主线程更新。 */
class LanDiscoveryController(context: Context) {
    private val app = context.applicationContext
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executor { handler.post(it) }
    private val _state = MutableStateFlow(LanDiscoveryState())
    val state: StateFlow<LanDiscoveryState> = _state.asStateFlow()
    private var active = false
    private var watcher: ConnectivityManager.NetworkCallback? = null
    private data class Wifi(val network: Network, val subnets: Set<LanSubnet>)
    private val available = linkedMapOf<Network, Wifi>()
    private var wifi: Wifi? = null
    private var lock: WifiManager.MulticastLock? = null
    private val listeners = mutableMapOf<LanService, Browse>()
    private data class Service(val kind: LanService, val info: NsdServiceInfo)
    private val directory = LanDirectory<Service>()
    private var resolver: Resolution? = null

    private val finishScan = Runnable {
        if (active) _state.update { it.copy(scanning = false, hosts = directory.snapshot(now())) }
    }

    // 保持监听，避免定时拆除服务造成漏报。只复核已公告的实例，失败的监听独立重试。
    private val nextCycle = Runnable {
        if (active && allowed()) {
            if (watcher == null) watchWifi()
            if (active && wifi != null) {
                browse()
                directory.retry(now())
                resolveNext()
                publish()
            }
            if (active) schedule()
        }
    }

    fun start() {
        if (active || !allowed()) return
        active = true
        refresh()
    }

    fun stop() {
        active = false
        handler.removeCallbacks(nextCycle)
        handler.removeCallbacks(finishScan)
        val old = watcher
        watcher = null
        if (old != null) runCatching { connectivity?.unregisterNetworkCallback(old) }
        available.clear()
        wifi = null
        endDiscovery()
        _state.update { it.copy(scanning = false, hosts = emptyList()) }
    }

    fun refresh() {
        if (!active || !allowed()) return
        scanning()
        if (watcher == null) watchWifi()
        if (!active) return
        if (wifi != null) {
            endDiscovery(keepResults = true)
            beginDiscovery()
        }
        if (active) schedule()
    }

    private fun schedule() {
        handler.removeCallbacks(nextCycle)
        handler.postDelayed(nextCycle, 5_000L)
    }

    private fun allowed(): Boolean {
        if (hasPermission(app)) return true
        denied()
        return false
    }

    private fun denied() {
        stop()
        _state.update { it.copy(permissionDenied = true, error = "") }
    }

    private fun scanning() {
        _state.update {
            it.copy(scanning = true, error = "", permissionDenied = false,
                hosts = directory.snapshot(now()), lastScanAtMillis = now())
        }
        handler.removeCallbacks(finishScan)
        handler.postDelayed(finishScan, 2_000L)
    }

    /** 被动监听现有 Wi-Fi，不发起网络请求，也不读取 SSID、BSSID 或位置。 */
    private fun watchWifi() {
        val manager = connectivity ?: return fail()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (!active || watcher !== this) return
                val links = linkProperties.linkAddresses.mapNotNull { link ->
                    if (LanAddress.usable(link.address)) LanSubnet(link.address, link.prefixLength) else null
                }.toSet()
                if (links.isEmpty()) available.remove(network) else available[network] = Wifi(network, links)
                selectNetwork()
            }

            override fun onLost(network: Network) {
                if (!active || watcher !== this) return
                available.remove(network)
                selectNetwork()
            }
        }
        watcher = callback
        try {
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
            manager.registerNetworkCallback(request, callback, handler)
        } catch (_: SecurityException) {
            denied()
        } catch (_: RuntimeException) {
            watcher = null
            fail()
        }
    }

    private fun selectNetwork() {
        val next = available.values.firstOrNull()
        if (next == wifi) return
        wifi = next
        endDiscovery()
        _state.update { it.copy(hosts = emptyList(), scanning = false, error = "") }
        if (next != null && allowed()) {
            scanning()
            beginDiscovery()
        }
    }

    private fun beginDiscovery() {
        directory.start()
        val manager = app.getSystemService(WifiManager::class.java)
        lock = runCatching {
            manager?.createMulticastLock("douya-lan")?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        browse()
    }

    private fun endDiscovery(keepResults: Boolean = false) {
        directory.stop(keepResults)
        listeners.values.toList().forEach { it.stopListening() }
        resolver?.cancel()
        runCatching { lock?.release() }
        lock = null
    }

    private fun browse() {
        for (kind in LanService.entries) {
            if (!active || wifi == null) return
            val current = listeners[kind]
            if (current == null) Browse(kind).startListening() else current.retryIfStuck()
        }
    }

    private inner class Browse(private val kind: LanService) : NsdManager.DiscoveryListener {
        private var stopping = false
        private var stopAttempts = 0
        private fun current() = listeners[kind] === this
        private fun live() = active && current() && !stopping && wifi != null

        fun startListening() {
            val network = wifi?.network ?: return
            val manager = nsd ?: return fail()
            listeners[kind] = this
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    manager.discoverServices(kind.type, NsdManager.PROTOCOL_DNS_SD, network, executor, this)
                } else manager.discoverServices(kind.type, NsdManager.PROTOCOL_DNS_SD, this)
            } catch (_: SecurityException) {
                listeners.remove(kind)
                denied()
            } catch (_: RuntimeException) {
                listeners.remove(kind)
                fail()
            }
        }

        fun retryIfStuck() {
            if (stopping && stopAttempts >= 3) {
                stopping = false
                stopAttempts = 0
                stopListening()
            }
        }

        fun stopListening() {
            if (!current() || stopping) return
            stopping = true
            stopAttempts++
            try {
                nsd?.stopServiceDiscovery(this)
            } catch (_: IllegalArgumentException) {
                listeners.remove(kind)
            } catch (_: RuntimeException) {
                stopFailed()
            }
        }

        private fun stopFailed() {
            if (!current()) return
            // 停止失败时旧监听可能仍在系统中。它只允许重试注销，不能更新结果或重叠注册。
            if (stopAttempts < 3) handler.postDelayed({
                if (current() && stopping) {
                    stopping = false
                    stopListening()
                }
            }, 500L)
            else fail()
        }

        override fun onDiscoveryStarted(serviceType: String) {
            handler.post { if (live()) _state.update { it.copy(error = "") } }
        }

        override fun onDiscoveryStopped(serviceType: String) {
            handler.post {
                if (current()) {
                    listeners.remove(kind)
                    if (active && wifi != null && stopping) browse()
                }
            }
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            handler.post {
                if (current()) {
                    listeners.remove(kind)
                    fail()
                }
            }
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            handler.post { stopFailed() }
        }

        private fun key(info: NsdServiceInfo): String? {
            if (!live() || !kind.matches(info.serviceType) || !sameNetwork(info)) return null
            return kind.key(info.serviceName)
        }

        override fun onServiceFound(info: NsdServiceInfo) {
            handler.post {
                val name = key(info) ?: return@post
                directory.found(name, Service(kind, info))
                resolveNext()
            }
        }

        override fun onServiceLost(info: NsdServiceInfo) {
            handler.post {
                val name = key(info) ?: return@post
                directory.lost(name, now())
                publish()
            }
        }
    }

    private fun sameNetwork(info: NsdServiceInfo) = Build.VERSION.SDK_INT < 33 ||
        info.network == null || info.network == wifi?.network

    @Suppress("DEPRECATION") // 兼容 API 26，所有公告全局串行解析。
    private fun resolveNext() {
        if (!active || resolver != null || wifi == null) return
        val manager = nsd ?: return
        val request = directory.next() ?: return
        val callback = Resolution(request)
        resolver = callback
        try {
            manager.resolveService(request.value.info, callback)
            callback.watch()
        } catch (_: SecurityException) {
            callback.finish(null)
            denied()
        } catch (_: RuntimeException) {
            callback.finish(null)
        }
    }

    private inner class Resolution(
        private val request: LanResolveQueue.Request<Service>
    ) : NsdManager.ResolveListener {
        // 旧系统不能取消，部分厂商也不会返回最终回调。只释放本次队列位置，迟到结果被丢弃。
        private val deadline = Runnable {
            if (resolver === this) {
                cancel()
                finish(null)
            }
        }
        fun watch() { handler.postDelayed(deadline, 4_000L) }

        fun cancel() {
            if (Build.VERSION.SDK_INT >= 34) {
                try { nsd?.stopServiceResolution(this) }
                catch (_: IllegalArgumentException) { finish(null) }
                catch (_: RuntimeException) { finish(null) }
            }
        }

        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) { handler.post { finish(null) } }
        override fun onResolutionStopped(info: NsdServiceInfo) { handler.post { finish(null) } }
        override fun onStopResolutionFailed(info: NsdServiceInfo, errorCode: Int) { handler.post { finish(null) } }
        override fun onServiceResolved(info: NsdServiceInfo) { handler.post { finish(info) } }

        fun finish(info: NsdServiceInfo?) {
            if (resolver !== this) return
            handler.removeCallbacks(deadline)
            resolver = null
            val row = if (active && request.valid && info != null) runCatching { parse(info) }.getOrNull() else null
            if (directory.complete(request, row, now())) publish()
            if (active) handler.post { resolveNext() }
        }

        @Suppress("DEPRECATION")
        private fun parse(info: NsdServiceInfo): LanDiscoveredHost? {
            val kind = request.value.kind
            if (!sameNetwork(info) || !kind.matches(info.serviceType) || kind.key(info.serviceName) != request.name) return null
            val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
            val address = LanSubnet.select(wifi?.subnets ?: return null, addresses) ?: return null
            return when (kind) {
                LanService.SSH -> LanDiscoveryTxt.parseSsh(info.serviceName, info.port, address, now())
                LanService.REMOTE -> LanDiscoveryTxt.parse(info.serviceName, info.attributes, address, now())
            }
        }
    }

    private fun publish() {
        _state.update { it.copy(hosts = directory.snapshot(now())) }
    }

    private fun fail() {
        if (active && listeners.isEmpty()) _state.update {
            it.copy(scanning = false, error = "暂时无法发现电脑，请刷新或手动填写地址。")
        }
    }

    private fun now() = SystemClock.elapsedRealtime()

    companion object {
        fun hasPermission(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
    }
}

/** 持久保存是否已经询问；在发起请求前记下，拒绝或进程重建后均不反复弹窗。 */
class LanDiscoveryPreferences(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("tanuki_lan_discovery", Context.MODE_PRIVATE)
    fun permissionAsked() = preferences.getBoolean("permission_asked", false)
    fun markPermissionAsked() { preferences.edit().putBoolean("permission_asked", true).apply() }
}
