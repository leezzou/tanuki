// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import com.tanuki.lan.LanAddress
import com.tanuki.runtime.AesGcmSecretVault
import com.tanuki.runtime.SecretVault
import java.net.InetAddress
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 仅注入数字地址和系统回调的合成数据，不接触本机网卡、设备或真实账号。 */
class DesktopNearbyTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val device = HostWireFixture.credential()
    private val paired = PairedDesktop("a", "合成", "linux", "offline", "", device.cwd, device.endpoint,
        device.fingerprint, device.agents, 0, 0, device.permissions)
    private val name = "Douya-000318"
    private val type = "_douya-host._tcp."
    private val target = "dy-0123456789abcdef0123"
    private val version = mapOf("v" to byteArrayOf(49))
    private var clock = 100L
    private var valid = true
    private fun ip(text: String) = checkNotNull(LanAddress.literal(text))

    private fun attempt() = DesktopNearbySession(
        paired, checkNotNull(NearbySubnet.create(ip("192.168.4.10"), 24)), { clock }, { valid },
        { it == ip("192.168.4.20") }, { error("不得创建套接字") },
    )

    private fun DesktopNearbySession.offer(
        label: String = name, peers: List<InetAddress> = listOf(ip("192.168.4.12")), port: Int = 48428,
        attributes: Map<String, ByteArray> = version, host: String? = target,
    ) = update(label, type, peers, port, attributes, host)

    private fun ready(): DesktopNearbySession = attempt().apply {
        assertTrue(found(name, type))
        assertTrue(offer())
    }

    @Test fun onlyTheAnnouncedProtocolAndUnambiguousPrivateNetworkAreAccepted() {
        for ((local, prefix) in listOf("192.168.1.0" to 24, "192.168.1.255" to 24, "192.168.2.1" to 15,
            "10.1.2.1" to 7, "172.16.1.1" to 11, "192.168.4.1" to 31, "198.18.1.2" to 24,
            "100.64.1.3" to 24, "172.32.3.2" to 16, "2001:db8::5" to 64)) {
            assertNull(NearbySubnet.create(ip(local), prefix))
        }
        for ((local, prefix) in listOf("10.1.2.1" to 8, "172.31.255.2" to 12, "192.168.4.2" to 30)) {
            assertNotNull(NearbySubnet.create(ip(local), prefix))
        }
        val s = attempt()
        for (label in listOf("Douya-12345", "Douya-1234567", "Douya-１２３４５６", "MyComputer", "Douya-000318.local")) {
            assertFalse(s.found(label, type))
        }
        for (kind in listOf("_ssh._tcp.", "_douya-host._udp", "_douya-host._tcp.example", "_tanuki-remote._tcp")) {
            assertFalse(s.found(name, kind))
        }
        assertTrue(s.found(name, "._douya-host._tcp.local."))
        assertTrue(s.offer())
        val row = s.state.value.candidates.single()
        assertEquals("000318", row.code)
        assertEquals("192.168.4.12:48428", row.address.text)
        for (summary in listOf(row.toString(), s.state.value.toString(), s.toString())) {
            assertFalse(summary.contains("192.168"))
            assertFalse(summary.contains(row.code))
            HostWireFixture.checkRedacted(summary)
        }
    }

    @Test fun rejectMalformedPrivateSelfOrAmbiguousRecords() {
        val cases = listOf<DesktopNearbySession.() -> Boolean>(
            { offer(peers = emptyList()) },
            { offer(peers = listOf(ip("192.168.4.12"), ip("192.168.4.15"))) },
            { offer(peers = listOf(ip("2001:db8::5"))) },
            { offer(peers = listOf(ip("192.168.4.0"))) },
            { offer(peers = listOf(ip("192.168.4.255"))) },
            { offer(peers = listOf(ip("192.168.4.10"))) },
            { offer(peers = listOf(ip("192.168.4.20"))) },
            { offer(peers = listOf(ip("192.168.5.11"))) },
            { offer(peers = listOf(ip("198.51.100.11"))) },
            { offer(port = 0) }, { offer(port = 65536) },
            { offer(attributes = emptyMap()) },
            { offer(attributes = mapOf("v" to byteArrayOf(50))) },
            { offer(attributes = version + ("extra" to byteArrayOf(49))) },
            { offer(host = "name.local") },
        )
        for (bad in cases) {
            val s = attempt()
            assertTrue(s.found(name, type))
            assertFalse(s.bad())
            assertTrue(s.state.value.candidates.isEmpty())
        }
    }

    @Test fun selectedRowCannotBeReusedOrSwitchToAnotherResult() {
        val s = ready()
        val row = s.state.value.candidates.single()
        val another = ready().state.value.candidates.single()
        assertNull(s.confirm(row))
        assertFalse(s.select(another))
        assertTrue(s.select(row))
        assertNull(s.confirm(another))
        val approval = checkNotNull(s.confirm(row))
        approval.claim()
        assertThrows(HostFailure::class.java) { approval.claim() }
        assertNull(s.confirm(row))
        s.close()
        assertThrows(HostFailure::class.java) { approval.verify() }
        assertFalse(s.offer())
        assertTrue(s.state.value.candidates.isEmpty())
    }

    @Test fun lossNewAnnouncementChangedTargetOrExpirationInvalidateConfirmation() {
        for (event in listOf<DesktopNearbySession.() -> Unit>(
            { lost(name) }, { offer(port = 4222) }, { offer(host = "dy-1123456789abcdef0123") },
            { found("Douya-321654", type) }, { found(name, type) }, { valid = false }, { clock += 12_000L },
            { close() },
        )) {
            valid = true
            val s = ready()
            val row = s.state.value.candidates.single()
            assertTrue(s.select(row))
            val approval = checkNotNull(s.confirm(row))
            approval.claim()
            s.event()
            assertThrows(HostFailure::class.java) { approval.verify() }
            s.tick()
            assertTrue(s.state.value.candidates.isEmpty())
            assertFalse(s.offer())
        }
    }

    @Test fun partialAndDuplicateResultsNeverReachTheConfirmationStep() {
        val s = ready()
        val row = s.state.value.candidates.single()
        assertTrue(s.found("Douya-321654", type))
        assertFalse(s.select(row))
        assertFalse(s.offer("Douya-321654", port = 4123))
        assertTrue(s.state.value.candidates.isEmpty())
        val bounded = attempt()
        repeat(8) { assertTrue(bounded.found("Douya-12345$it", type)) }
        assertFalse(bounded.found("Douya-123458", type))
        assertNotNull(bounded.state.value.end)
    }

    @Test fun revocationDuringEncryptionPreservesOriginalSnapshot() = runBlocking {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val s = ready()
        val row = s.state.value.candidates.single()
        assertTrue(s.select(row))
        val approval = checkNotNull(s.confirm(row))
        approval.claim()
        var interrupt = false
        val vault = EncryptedHostVault({ folder.root }) { backing ->
            val cipher = AesGcmSecretVault(key, backing)
            object : SecretVault by cipher {
                override fun put(name: String, value: String) {
                    cipher.put(name, value)
                    if (interrupt) s.close()
                }
            }
        }
        vault.write(listOf(device))
        val bytes = folder.root.listFiles()!!.single { it.length() > 0 }.readBytes()
        interrupt = true
        HostWireFixture.failure("stale") { vault.replaceNearby(device, approval) }
        assertArrayEquals(bytes, folder.root.listFiles()!!.single { it.length() > 0 }.readBytes())
        assertTrue(vault.read().single().sameBinding(device))
        assertFalse(folder.root.listFiles()!!.any { it.name.endsWith(".tmp") })
        interrupt = false
        val fresh = ready()
        val address = fresh.state.value.candidates.single()
        assertTrue(fresh.select(address))
        val approved = checkNotNull(fresh.confirm(address))
        approved.claim()
        vault.replaceNearby(device, approved)
        assertTrue(vault.read().single().sameBinding(device.atAddress(approved.address)))
    }
}
