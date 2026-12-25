package com.tanuki.lan

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

/** 全部地址均为合成字面量，不发起服务浏览或网络连接。 */
class LanSshDiscoveryTest {
    private fun ip(value: String) = checkNotNull(LanAddress.literal(value))
    private fun ssh(name: String = "Office", port: Int = 2222, address: String = "192.168.10.7") =
        checkNotNull(LanDiscoveryTxt.parseSsh(name, port, address))
    private val remote = ssh("Relay").copy(
        sshOnly = false, dshPort = 3080, protocolVersion = 1,
        hostId = "a".repeat(32), fingerprint = "b".repeat(16)
    )

    @Test fun ordinarySshUsesSrvPortWithoutInventedAccountOrDshFields() {
        val row = ssh("书房 Mac._ssh._tcp.local.")
        assertTrue(row.sshOnly && row.connectable)
        assertEquals("书房 Mac", row.name)
        assertEquals("192.168.10.7:2222", row.endpoint)
        assertEquals("", row.hostId)
        assertEquals("", row.fingerprint)
        assertEquals(0, row.dshPort)
        assertEquals(0, row.protocolVersion)
        assertEquals("SSH · " + row.endpoint, LanDiscoveryCopy.itemSubtitle(row))
        assertFalse(row.copy(online = false).connectable)
    }

    @Test fun onlyTwoTypesAndTheirOwnSuffixesAreRecognized() {
        for (service in listOf("_ssh._tcp.", "._SSH._TCP.local.", "_ssh._tcp")) {
            assertTrue(LanService.SSH.matches(service))
            assertFalse(LanService.REMOTE.matches(service))
        }
        for (service in listOf(null, "_ssh._udp", "_sftp-ssh._tcp", "_ssh._tcp.other", "_http._tcp")) {
            assertFalse(LanService.SSH.matches(service))
            assertFalse(LanService.REMOTE.matches(service))
        }
        assertTrue(LanService.REMOTE.matches("_tanuki-remote._tcp.local."))
        assertEquals(LanService.SSH.key("Mac"), LanService.SSH.key("MAC._ssh._tcp.local."))
        assertNotEquals(LanService.SSH.key("Mac"), LanService.REMOTE.key("Mac"))
        assertEquals("A B", ssh("A\u202eB").name)
    }

    @Test fun malformedLabelsPortsAndAddressesAreNotListed() {
        for (name in listOf("", " ", "A\rBC", "._ssh._tcp", "字".repeat(22))) {
            assertNull(LanDiscoveryTxt.parseSsh(name, 22, "192.168.10.8"))
        }
        for (port in listOf(-1, 0, 65536)) assertNull(LanDiscoveryTxt.parseSsh("Mac", port, "192.168.10.8"))
        for (bad in listOf(
            null, "localhost", "example.test", "192.168.1.9:22", "127.0.0.1", "0.1.2.3", "169.254.1.2",
            "224.0.0.251", "255.255.255.255", "127.1", "0300.0.0.1", "10.-2.1.1", "10.2.1.256",
            "10.2.1.2 ", "10.2.1.3\n", "::1", "::", "ff02::fb", "fe80::1", "fe80::3%wlan0",
            "::ffff:c0a8:0102", "::ffff:127.0.0.1", "::abcd:1234", "2001:db8::1:2::3", "2001:::123",
            "[2001:db8::1]:22", "2001:db8:12345::", "fd12::1%35", "fd12:3456:abcd:1:2:3:4:5:6"
        )) assertNull(bad, LanDiscoveryTxt.parseSsh("Office", 22, bad))
    }

    @Test fun wifiFilteringRejectsSelfOffLinkAndDirectedBroadcastAndPrefersIpv4() {
        val wifi = setOf(LanSubnet(ip("192.168.10.3"), 25), LanSubnet(ip("fd12:3456::3"), 64))
        val rejected = listOf("192.168.10.3","192.168.10.0","192.168.10.127","192.168.10.129",
            "198.51.100.1","fd12:3456::3","fd12:3457::4").map(::ip)
        assertNull(LanSubnet.select(wifi, rejected))
        assertNull(LanSubnet.select(emptySet(), listOf(ip("192.168.10.4"))))
        assertNull(LanSubnet.select(wifi, listOf(InetAddress.getLoopbackAddress())))
        val six = ip("fd12:3456::7")
        assertEquals(six.hostAddress, LanSubnet.select(wifi, rejected + six))
        assertEquals("192.168.10.7", LanSubnet.select(wifi, rejected + six + ip("192.168.10.7")))
        val route = setOf(LanSubnet(ip("10.0.0.0"), 31))
        assertEquals("10.0.0.1", LanSubnet.select(route, listOf(ip("10.0.0.1"))))
        assertNull(LanSubnet.select(setOf(LanSubnet(ip("10.0.0.1"), 0)), listOf(ip("10.0.0.2"))))
    }

    @Test fun canonicalAddressAndPortDeduplicateOnlyTheSameEndpoint() {
        val a = ssh(address = "fd12:3456::7")
        val b = ssh("New", address = "[fd12:3456:0:0:0:0:0:7]")
        assertEquals(a.identity, b.identity)
        assertTrue(a.endpoint.startsWith("[") && a.endpoint.endsWith("]:2222"))
        val rows = listOf(a,b,ssh(port = 22),ssh(port = 2222),ssh(address = "192.168.10.8"))
        assertEquals(4, LanDiscoveryList.finishScan(rows, 50).size)
    }

    @Test fun bothAnnouncementsAreKeptUntilEachIsLostInEitherOrder() {
        for (first in listOf("ssh","remote")) {
            val book = LanDirectory<String>()
            book.start()
            val other = if (first == "ssh") "remote" else "ssh"
            for (key in listOf(first, other)) {
                book.found(key, key)
                assertTrue(book.complete(book.next()!!, if (key == "ssh") ssh() else remote, 10))
            }
            val merged = book.snapshot(11).single()
            assertFalse(merged.sshOnly)
            book.lost(first, 12)
            val survivor = book.snapshot(13).single()
            assertTrue(survivor.online)
            assertEquals(other == "ssh", survivor.sshOnly)
            book.lost(other, 14)
            assertFalse(book.snapshot(15).single().connectable)
            assertTrue(book.snapshot(31_000).isEmpty())
            book.retry(32_000)
            assertNull(book.next())
        }
    }

    @Test fun serialResolutionRetriesOnlyKnownServicesAndRejectsLateResults() {
        val book = LanDirectory<String>()
        book.start()
        book.found("ssh", "first")
        book.found("ssh", "latest")
        book.found("other", "two")
        val old = book.next()!!
        assertEquals("latest",old.value)
        assertNull(book.next())
        book.lost("ssh",1)
        assertFalse(book.complete(old,ssh(),2))
        val failed = book.next()!!
        assertFalse(book.complete(failed,null,3))
        assertNull(book.next())
        book.retry(5_000)
        val retried = book.next()!!
        assertEquals("other",retried.name)
        assertTrue(book.complete(retried,remote,5_001))
        book.retry(7_000)
        assertNull(book.next())
        book.retry(15_001)
        assertEquals("other",book.next()!!.name)
    }

    @Test fun stopResumeAndNetworkChangeDiscardEvenAnIdenticallyNamedOldResult() {
        val book = LanDirectory<String>()
        book.start()
        book.found("same", "wifi1")
        val stale = book.next()!!
        book.stop()
        book.found("old", "ignore")
        book.start()
        book.found("same", "wifi2")
        assertNull(book.next())
        assertFalse(book.complete(stale, ssh(), 100))
        val next = book.next()!!
        assertEquals("wifi2", next.value)
        assertTrue(book.complete(next, ssh(address = "192.168.10.8"), 101))
        assertFalse(book.complete(stale, ssh(), 102))
        assertEquals("192.168.10.8",book.snapshot(103).single().address)
        book.stop(keepResults = true)
        assertTrue(book.snapshot(104).single().online)
        book.start()
        assertFalse(book.snapshot(16_000).single().online)
        book.stop()
        assertTrue(book.snapshot(16_001).isEmpty())
    }

    @Test fun lostCallbackTimesOutAndDoesNotBlockOrOverrideTheNextAddress() {
        val book = LanDirectory<String>()
        book.start()
        book.found("first","old")
        book.found("second","new")
        val expired = book.next()!!
        assertFalse(book.complete(expired,null,4000))
        val current = book.next()!!
        assertEquals("new",current.value)
        assertFalse(book.complete(expired,ssh(),4001))
        assertTrue(book.complete(current,ssh(address = "192.168.10.8"),4002))
        assertEquals("192.168.10.8",book.snapshot(4003).single().address)
    }

    @Test fun queueAndVisibleRowsAreBounded() {
        val book = LanDirectory<Int>()
        book.start()
        repeat(100) { book.found("test-$it", it) }
        var count = 0
        while (true) {
            val request = book.next() ?: break
            assertTrue(book.complete(request, ssh(port = request.value + 1), 23))
            count++
        }
        assertEquals(64, count)
        assertEquals(64,book.snapshot(24).size)
    }
}
