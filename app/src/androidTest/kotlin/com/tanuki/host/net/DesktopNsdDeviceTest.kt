// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.test.platform.app.InstrumentationRegistry
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.ThreadLocalRandom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 专用模拟器在系统注册临时服务，只处理自己的随机编号。测试不连接任何其他设备。 */
class DesktopNsdDeviceTest {
    @Test fun selfAnnouncementCannotBecomeAnAddress() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("nearbyFixture") == "self" && Build.VERSION.SDK_INT >= 34)
        check(Build.HARDWARE == "ranchu")
        if (Build.VERSION.SDK_INT >= 34) exercise()
    }

    @RequiresApi(34)
    private fun exercise() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        val system = checkNotNull(context.getSystemService(NsdManager::class.java))
        val cm = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val wifi = checkNotNull(cm.activeNetwork)
        val caps = checkNotNull(cm.getNetworkCapabilities(wifi))
        check(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        val link = checkNotNull(cm.getLinkProperties(wifi)).linkAddresses.single { it.address is Inet4Address }
        val subnet = checkNotNull(NearbySubnet.create(link.address,link.prefixLength))
        val owner = PairedDesktop("test","合成","linux","offline","","","","", emptyList(),0,0, emptyList())
        val name = "Douya-" + ThreadLocalRandom.current().nextInt(100000,1000000)
        val type = DesktopNearbySession.TYPE
        val ready = CompletableDeferred<Boolean>()
        val found = CompletableDeferred<NsdServiceInfo>()
        val resolved = CompletableDeferred<NsdServiceInfo>()
        val released = CompletableDeferred<Boolean>()
        val stopped = CompletableDeferred<Boolean>()
        val untracked = CompletableDeferred<Boolean>()
        val registration = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) { ready.complete(false) }
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) { released.complete(false) }
            override fun onServiceRegistered(info: NsdServiceInfo) { ready.complete(info.serviceName == name) }
            override fun onServiceUnregistered(info: NsdServiceInfo) { released.complete(true) }
        }
        val search = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                found.completeExceptionally(IllegalStateException("无法启用系统查找"))
            }
            override fun onStopDiscoveryFailed(type: String, code: Int) { stopped.complete(false) }
            override fun onDiscoveryStopped(type: String) { stopped.complete(true) }
            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceName == name && info.network == wifi) found.complete(info)
            }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
        }
        val tracking = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(code: Int) {
                resolved.completeExceptionally(IllegalStateException("无法启用服务监听"))
            }
            override fun onServiceInfoCallbackUnregistered() { untracked.complete(true) }
            override fun onServiceLost() = Unit
            override fun onServiceUpdated(info: NsdServiceInfo) {
                if (info.network == wifi && info.serviceName == name && info.hostAddresses.isNotEmpty())
                    resolved.complete(info)
            }
        }
        var registered = false
        var browsing = false
        var observing = false
        // 只绑定本机环回。测试期间不接受连接或对外传输业务数据。
        ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { socket ->
            try {
                val record = NsdServiceInfo().apply {
                    network = wifi
                    serviceName = name
                    serviceType = type
                    port = socket.localPort
                    setAttribute("v","1")
                }
                system.registerService(record,NsdManager.PROTOCOL_DNS_SD,registration)
                registered = true
                check(withTimeout(10_000) { ready.await() })
                system.discoverServices(type,NsdManager.PROTOCOL_DNS_SD,wifi,context.mainExecutor,search)
                browsing = true
                val current = withTimeout(12_000) { found.await() }
                val attempt = DesktopNearbySession(owner,subnet,SystemClock::elapsedRealtime,
                    { cm.activeNetwork == wifi },{ NetworkInterface.getByInetAddress(it) != null },
                    { error("不能向模拟器自身发起连接") })
                check(attempt.found(current.serviceName,current.serviceType))
                system.registerServiceInfoCallback(current,context.mainExecutor,tracking)
                observing = true
                val actual = withTimeout(6_000) { resolved.await() }
                check(actual.port == socket.localPort && actual.attributes["v"]?.singleOrNull() == 49.toByte())
                check(actual.hostAddresses.any { it == link.address })
                check(!attempt.update(name,actual.serviceType,actual.hostAddresses,actual.port,actual.attributes,null))
                check(attempt.state.value.candidates.isEmpty() && attempt.state.value.end == NearbyEnd.CONFLICT)
            } finally {
                if (observing) runCatching { system.unregisterServiceInfoCallback(tracking) }
                if (browsing) runCatching { system.stopServiceDiscovery(search) }
                if (registered) runCatching { system.unregisterService(registration) }
            }
            withTimeout(6_000) { check(untracked.await() && stopped.await() && released.await()) }
        }
    }
}
