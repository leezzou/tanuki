package com.tanuki.relay

import com.tanuki.runtime.AesGcmSecretVault
import java.io.IOException
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopLinkTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = PairCrypto.generate().also { it.privateKey.fill(0) }.publicKey.encoded()
    private val code = ByteArray(16) { (it + 7).toByte() }.encoded()
    private val prefix = "dshgo://pair?v=1&k=$key&s=$code"
    private val valid = "$prefix&n=%E7%94%B5%E8%84%91%20A&a=192.168.1.2:49003"

    @Test fun matchingNetworkGoesFirstAndTwelveAddressesAllShareTheDeadline() {
        val addresses = (1..11).map { "10.10.0.$it:49123" } + "192.168.1.21:49123"
        val local = java.net.InetAddress.getByAddress(byteArrayOf(-64,-88,1,19))
        val near = com.tanuki.lan.LanSubnet(local,24)
        val ordered = DesktopTunnel.order(addresses) { near.contains(it) }
        assertEquals("192.168.1.21",ordered.first().address.hostAddress)
        assertEquals((1..11).map { "10.10.0.$it" }, ordered.drop(1).map { it.address.hostAddress })
        assertEquals(12,ordered.size)
        var budget = 12000L
        for (left in 12 downTo 1) {
            val allocated = DesktopTunnel.allowance(budget,left)
            assertTrue(allocated in 950..2400)
            budget -= allocated + 2L
        }
        assertEquals(2400,DesktopTunnel.allowance(12000,1))
    }

    @Test fun scanOnlyParsesConfirmedPrivateIpv4AndDiscardsRelay() {
        val link = checkNotNull(DesktopLink.parse(valid + ",10.1.1.2:123,8.8.8.8:53,192.168.1.2:49003" +
            "&r=https%3A%2F%2Frelay.example.org"))
        assertEquals("电脑 A",link.name)
        assertEquals(listOf("192.168.1.2:49003","10.1.1.2:123"),link.addresses)
        assertTrue(link.hasRelay)
        assertEquals(PairCrypto.fingerprint(PairCrypto.decode(key)),link.fingerprint)
        assertEquals(64,link.fingerprint.length)
        assertFalse(link.toString().contains(code))
        assertFalse(link.toString().contains(key))
        link.close()
        assertThrows(PairProblem::class.java) { link.takeSecret() }
        assertNull(DesktopLink.parse("dsh-remote://pair#other"))
        assertNull(DesktopLink.parse("https://example.com"))
    }

    @Test fun ambiguousAuthoritiesDuplicateFieldsUnsafeNamesAndInvalidCredentialsAreRejected() {
        for (input in listOf(valid.replace("pair?","other@pair?"),valid.replace("pair?","pair:443?"),
            valid.replace("pair?","pair/path?"),"$valid#foo","$valid&v=1","$valid&k=$key","$valid&a=10.0.0.9:88",
            valid.replace("v=1","v=2"),valid.replace(key,"AA"),valid.replace(key,ByteArray(32).encoded()),
            valid.replace(code,"eA"),valid.replace(code,"dummy="),valid.replace("A&a=","%0D%0A&a="),
            valid.replace("A&a=","%E2%80%AE&a="),valid.replace("A&a=","%ff&a="),
            "$valid&extra=ignored","$valid&r=https://u:p@relay.example/","$valid&r=",
            "$prefix&r=https%3A%2F%2Frelay.example","$valid&r=" + "x".repeat(5000))) {
            val failure = assertThrows(PairProblem::class.java) { DesktopLink.parse(input) }
            assertFalse(failure.message.orEmpty().contains(code))
            assertFalse(failure.message.orEmpty().contains(key))
        }
    }

    @Test fun neverResolveDnsOrReachLoopbackPublicSharedLinkLocalAndAmbiguousNumericTargets() {
        for (address in listOf("localhost:80","example.org:443","127.0.0.1:5","[::1]:1","10.1:2",
            "172.15.255.1:3","172.32.0.1:5","192.169.2.1:10","192.168.1.1:0","192.168.1.1:65536",
            "10.2.3.4:01","10.2.3.04:1","10.2.3.255:1","10.2.3.0:1","10.2.3.4:+1","100.64.0.1:8",
            "169.254.169.254:80","0x0a000202:80","2130706433:80","8.8.8.8:80","192.168.1.1:443/path")) {
            assertNull(desktopAddress(address))
            assertThrows(PairProblem::class.java) { DesktopLink.parse("$prefix&a=$address") }
        }
        assertNotNull(desktopAddress("10.0.0.1:1"))
        assertNotNull(desktopAddress("172.16.1.1:65535"))
        assertNotNull(desktopAddress("172.31.1.254:6000"))
        assertNotNull(desktopAddress("192.168.1.2:3456"))
    }

    private class Memory(private val broken: Boolean = false) : PairDisk {
        var saved = false
        override fun read(): String? = if (broken) throw IOException("不应回显") else null
        override fun write(text: String) { saved = true }
    }

    @Test fun unconfirmedClosedOrUnreadableStoreNeverConnect() = runBlocking {
        for (broken in listOf(false,true)) {
            val memory = Memory(broken)
            val links = AtomicInteger()
            val service = DesktopHosts(memory) { links.incrementAndGet(); error("不允许发起网络请求") }
            val link = checkNotNull(DesktopLink.parse(valid))
            if (!broken) link.close()
            assertEquals(0,links.get())
            val error = runCatching { service.pair(link) }.exceptionOrNull()
            assertTrue(error is PairProblem)
            assertFalse(error?.message.orEmpty().contains("不应回显"))
            assertEquals(0,links.get())
            assertFalse(memory.saved)
            assertThrows(PairProblem::class.java) { link.takeSecret() }
        }
    }

    @Test fun encryptedSnapshotRejectsMissingKeysAndCorruptionWithoutReplacingTheRecord() = runBlocking {
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        val disk = DesktopDisk({ temp.root }) { AesGcmSecretVault(key,it) }
        val input = """{"name":"sample-computer","synthetic":"fixture-only"}"""
        assertNull(disk.read())
        disk.write(input)
        val file = checkNotNull(temp.root.listFiles()).single()
        val encrypted = file.readText()
        assertFalse(encrypted.contains("sample-computer"))
        assertFalse(encrypted.contains("fixture-only"))
        assertEquals(input,DesktopDisk({ temp.root }) { AesGcmSecretVault(key,it) }.read())
        val other = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        val lost = DesktopDisk({ temp.root }) { AesGcmSecretVault(other,it) }
        val service = DesktopHosts(lost) { error("密钥失效时不能发起连接") }
        assertTrue(runCatching { service.pair(checkNotNull(DesktopLink.parse(valid))) }.exceptionOrNull() is PairProblem)
        assertTrue(runCatching { service.forget("desktop:test") }.exceptionOrNull() is PairProblem)
        assertEquals(encrypted,file.readText())
        file.writeText("invalid")
        assertThrows(PairProblem::class.java) { disk.read() }
        assertEquals("invalid",file.readText())
    }

    @Test fun userCancellationClosesPendingDialWithoutSendingOrSavingAnything() = runBlocking {
        val memory = Memory()
        val started = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        val service = DesktopHosts(memory) {
            object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    started.complete(Unit)
                    runBlocking { withTimeout(2500) { disconnected.await() } }
                    throw SocketTimeoutException()
                }
                override fun close() {
                    disconnected.complete(Unit)
                    super.close()
                }
            }
        }
        val link = checkNotNull(DesktopLink.parse(valid))
        val operation = async { service.pair(link) }
        withTimeout(3000) {
            started.await()
            operation.cancelAndJoin()
            disconnected.await()
        }
        assertTrue(operation.isCancelled)
        assertFalse(memory.saved)
        assertThrows(PairProblem::class.java) { link.takeSecret() }
        Unit
    }
}
