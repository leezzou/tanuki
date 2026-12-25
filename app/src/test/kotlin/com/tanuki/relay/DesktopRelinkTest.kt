package com.tanuki.relay

import com.southernstorm.noise.protocol.CipherStatePair
import com.southernstorm.noise.protocol.HandshakeState
import com.tanuki.runtime.AesGcmSecretVault
import com.tanuki.runtime.SecretVault
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 只替换传输底层。合成电脑核对原客户端公钥，拒绝出现任何配对口令、助手请求或未经确认的地址。 */
class DesktopRelinkTest {
    @get:Rule val temp = TemporaryFolder()

    private class Memory : PairDisk {
        var value: String? = null
        var fail = false
        var writes = 0
        override fun read() = value
        override fun write(text: String) {
            writes++
            if (fail) throw IOException("合成落盘错误")
            value = text
        }
    }

    private class Fixture : AutoCloseable {
        val computer = PairCrypto.generate()
        val client = PairCrypto.generate()
        val stranger = PairCrypto.generate()
        val original = DesktopEntry("fixture", computer.publicKey.encoded(), listOf("192.168.5.2:4100"))
        val first = "10.1.0.9:5123"
        val second = "172.29.0.3:5511"
        val clock = AtomicLong(1000)
        val memory = Memory()
        val revision = UUID.randomUUID().toString()
        val bookmark = DesktopAgentBookmark.created(
            original.id, revision, DesktopAgentIdentity(DesktopAgent.CLAUDE,
                "claude/" + UUID.randomUUID(), UUID.randomUUID().toString(), "/project"),
            "default", null
        ).next(UUID.randomUUID().toString())
        val addresses = mutableListOf<String>()
        var presented = computer
        var name = "fixture"
        var refusal: String? = null
        var initialPair = false
        var wrongId = false
        var block = false
        var wrongPong = false
        val unreachable = mutableSetOf<String>()
        val started = CompletableDeferred<Unit>()
        var duringHandshake: () -> Unit = {}
        val received = AtomicInteger()
        val closed = AtomicInteger()
        val gateways = mutableListOf<Gateway>()
        val hosts = DesktopHosts(memory, ::socket, clock::get)
        init {
            val row = JSONObject().put("key",original.key).put("name",original.name)
                .put("addresses",JSONArray(original.addresses)).put("revision",revision)
                .put("client",client.publicKey.encoded()).put("privateKey",client.privateKey.encoded())
                .put("resume", JSONObject().put("serial", UUID.randomUUID().toString()).put("value",bookmark.toJson()))
            memory.value = JSONObject().put(original.id,row).toString()
        }
        fun link(address: String = first, key: String = original.key, label: String = original.name) =
            checkNotNull(DesktopLink.parse("dshgo://pair?v=1&k=$key&s=${ByteArray(16).encoded()}&n=$label&a=$address"))
        fun row() = PairJson.parse(checkNotNull(memory.value)).objectAt(original.id)
        fun socket() = Gateway().also { gateways.add(it) }

        inner class Gateway : Socket() {
            private val incoming = LinkedBlockingQueue<Int>()
            private var keys: CipherStatePair? = null
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                val target = endpoint as InetSocketAddress
                val dest = "${target.address.hostAddress}:${target.port}"
                addresses.add(dest)
                if (dest in unreachable) throw IOException()
            }
            override fun setTcpNoDelay(on: Boolean) = Unit
            override fun setSoTimeout(timeout: Int) = Unit
            private val reader = object : InputStream() {
                override fun read(): Int = incoming.take().also { if (it < 0) incoming.offer(-1) }
            }
            private val writer = object : ByteArrayOutputStream() {
                override fun flush() {
                    val packet = ByteBuffer.wrap(toByteArray())
                    reset()
                    val size = packet.short.toInt() and 65535
                    check(size == packet.remaining())
                    receive(ByteArray(size).also { packet.get(it) })
                }
            }
            override fun getInputStream() = reader
            override fun getOutputStream() = writer
            @Synchronized override fun close() {
                if (isClosed) return
                closed.incrementAndGet()
                incoming.offer(-1)
                super.close()
            }
            fun destroy() { close(); keys?.destroy() }
            private fun reply(bytes: ByteArray) {
                incoming.add(bytes.size ushr 8)
                incoming.add(bytes.size and 255)
                bytes.forEach { incoming.add(it.toInt() and 255) }
            }
            private fun receive(packet: ByteArray) {
                val crypto = keys ?: return handshake(packet)
                val plain = ByteArray(packet.size)
                val count = crypto.receiver.decryptWithAd(null,packet,0,plain,0,packet.size)
                assertTrue(plain.copyOf(count).contentEquals(byteArrayOf(5,0,0,0,0)))
                if (block) return
                val data = byteArrayOf(if (wrongPong) 5 else 6,0,0,0,0)
                val out = ByteArray(data.size + crypto.sender.macLength)
                crypto.sender.encryptWithAd(null,data,0,out,0,data.size)
                reply(out)
            }
            private fun handshake(packet: ByteArray) {
                val peer = HandshakeState("Noise_IK_25519_ChaChaPoly_SHA256",HandshakeState.RESPONDER)
                try {
                    peer.localKeyPair.setPrivateKey(presented.privateKey,0)
                    val context = "dsh-go-gateway/1".toByteArray()
                    peer.setPrologue(context,0,context.size)
                    peer.start()
                    val plain = ByteArray(512)
                    val size = peer.readMessage(packet,0,packet.size,plain,0)
                    val hello = JSONObject(plain.copyOf(size).toString(Charsets.UTF_8))
                    if (initialPair) {
                        assertTrue(hello.has("pair"))
                    } else {
                        assertFalse(hello.has("pair"))
                        assertTrue(ByteArray(32).also { peer.remotePublicKey.getPublicKey(it,0) }.contentEquals(client.publicKey))
                    }
                    received.incrementAndGet()
                    duringHandshake()
                    val answer = JSONObject().put("v",1)
                    if (refusal != null) answer.put("error",refusal)
                    else answer.put("id",if (wrongId) "wrong" else original.fingerprint.take(16))
                        .put("name",name).put("token","fixture")
                    val data = answer.toString().toByteArray()
                    val result = ByteArray(1024)
                    val length = peer.writeMessage(result,0,data,0,data.size)
                    keys = peer.split()
                    reply(result.copyOf(length))
                    started.complete(Unit)
                } finally { peer.destroy() }
            }
        }
        override fun close() {
            gateways.forEach { it.destroy() }
            listOf(client, computer, stranger).forEach { it.privateKey.fill(0) }
        }
    }

    private suspend fun Fixture.review(link: DesktopLink = link()): DesktopAddressReview =
        hosts.reviewAddress(link) as DesktopAddressReview

    private suspend fun denied(action: suspend () -> Unit) {
        val failure = runCatching { action() }.exceptionOrNull()
        assertTrue(failure is PairProblem)
    }

    @Test fun confirmOnceUsesOriginalIdentityAndOnlyVerifiedDestinationKeepingOwnedResume() = runBlocking {
        Fixture().use { f ->
            val original = f.row()
            val link = f.link("${f.original.addresses.first()},${f.first},${f.second}")
            val review = f.review(link)
            assertThrows(PairProblem::class.java) { link.takeSecret() }
            assertTrue(f.addresses.isEmpty())
            assertEquals(0,f.memory.writes)
            assertEquals(f.original.addresses,review.original.addresses)
            assertEquals(listOf(f.first,f.second),review.target.addresses)
            f.unreachable.add(f.first)
            val updated = review.confirm()
            assertEquals(f.original.id,updated.id)
            assertEquals(listOf(f.second),updated.addresses)
            assertEquals(listOf(f.first,f.second),f.addresses)
            assertEquals(2,f.closed.get())
            assertEquals(1,f.received.get())
            assertEquals(1,f.memory.writes)
            original.put("addresses",JSONArray(listOf(f.second)))
            assertTrue(original.toString()==f.row().toString())
            denied { review.confirm() }
            f.hosts.connect(f.original.id).use { connection ->
                val slot = f.hosts.resumeSlot(connection)
                val retained = requireNotNull(slot.previous())
                assertTrue(f.bookmark.sameOwner(retained))
                assertEquals(f.bookmark.submissions,retained.submissions)
                assertEquals(f.second,f.addresses.last())
            }
        }
    }

    @Test fun closedExpiredWrongKeyAndUnchangedHintsNeverConnect() = runBlocking {
        Fixture().use { f ->
            val before = f.memory.value
            val cancelled = f.review()
            assertTrue(cancelled.cancel())
            denied { cancelled.confirm() }
            val expired = f.review()
            f.clock.addAndGet(300001)
            denied { expired.confirm() }
            denied { f.hosts.reviewAddress(f.link(f.original.addresses.first())) }
            for (hint in listOf(
                f.link(key=f.stranger.publicKey.encoded()),
                f.link(f.original.addresses.first(),f.stranger.publicKey.encoded(),"other")
            )) hint.use {
                assertSame(DesktopPairReview.DifferentComputer,f.hosts.reviewAddress(it))
            }
            f.link(key=f.stranger.publicKey.encoded(),label="other").use {
                assertSame(DesktopPairReview.NewComputer,f.hosts.reviewAddress(it))
            }
            assertTrue(before==f.memory.value)
            assertEquals(0,f.memory.writes)
            assertTrue(f.addresses.isEmpty())
        }
    }

    @Test fun failedAuthenticationAndLateExpiryLeaveExactOldEntryAndNeverAutoPair() = runBlocking {
        val problems = listOf("expired","unknown","version","wrongKey","wrongId","wrongName","noPong","offline","late","storage")
        for (problem in problems) Fixture().use { f ->
            val before = f.memory.value
            val review = f.review()
            when (problem) {
                "wrongKey" -> f.presented=f.stranger
                "wrongId" -> f.wrongId=true
                "wrongName" -> f.name="another"
                "noPong" -> f.wrongPong=true
                "offline" -> f.unreachable.add(f.first)
                "late" -> f.duringHandshake={ f.clock.addAndGet(300001) }
                "storage" -> f.memory.fail=true
                else -> f.refusal=problem
            }
            denied { review.confirm() }
            assertTrue(problem,before==f.memory.value)
            assertEquals(1,f.addresses.size)
            assertEquals(1,f.closed.get())
            if (problem!="storage") assertEquals(0,f.memory.writes)
        }
    }

    @Test fun inFlightCloseOrAnotherOwnerCannotChangeTheRecord() = runBlocking {
        withTimeout(5000) {
            Fixture().use { f ->
                f.block = true
                val initial = f.memory.value
                val review = f.review()
                val other = f.review(f.link(f.second))
                val job = async { review.confirm() }
                f.started.await()
                denied { other.confirm() }
                assertTrue(review.cancel())
                job.cancelAndJoin()
                assertTrue(initial==f.memory.value)
                assertEquals(0,f.memory.writes)
                assertEquals(1,f.closed.get())
            }
        }
    }

    @Test fun reviewIsInvalidatedByActiveConnectionConcurrentRefreshRemovalAndRecordReplacement() = runBlocking {
        Fixture().use { f ->
            val first = f.review()
            val stale = f.review(f.link(f.second))
            first.confirm()
            denied { stale.confirm() }
            assertEquals(1,f.addresses.size)
            val on = f.review(f.link(f.second))
            f.hosts.connect(f.original.id).use { connection ->
                denied { on.confirm() }
                assertTrue(connection.usable())
            }
            val retired = f.review(f.link(f.second))
            f.hosts.forget(f.original.id)
            denied { retired.confirm() }
            assertTrue(f.hosts.list().isEmpty())
        }
        Fixture().use { f ->
            val review = f.review()
            var replacement: String? = null
            f.duringHandshake = {
                val newer = f.row().put("revision",UUID.randomUUID().toString())
                replacement = JSONObject().put(f.original.id,newer).toString()
                f.memory.value = replacement
            }
            denied { review.confirm() }
            assertNotNull(replacement)
            assertTrue(replacement==f.memory.value)
            assertEquals(0,f.memory.writes)
        }
    }

    @Test fun newResumeOwnerDuringHandshakeKeepsItsRecordAndItsAddress() = runBlocking {
        Fixture().use { f ->
            val review = f.review()
            var changed: String? = null
            f.duringHandshake = {
                val next = f.row()
                next.objectAt("resume").put("serial",UUID.randomUUID().toString())
                changed = JSONObject().put(f.original.id,next).toString()
                f.memory.value = changed
            }
            denied { review.confirm() }
            assertNotNull(changed)
            assertTrue(changed == f.memory.value)
            assertEquals(0,f.memory.writes)
        }
    }

    @Test fun portOnlyRefreshCanSurviveAnotherComputersRemovalButCannotBeReplayed() = runBlocking {
        Fixture().use { f ->
            val other = DesktopEntry("different",f.stranger.publicKey.encoded(),listOf("10.1.0.41:3000"))
            f.memory.value = JSONObject().put(f.original.id,f.row())
                .put(other.id,JSONObject().put("name",other.name).put("key",other.key)
                    .put("addresses",JSONArray(other.addresses))).toString()
            val next = "192.168.5.2:4101"
            val review = f.review(f.link(next))
            val stale = f.review(f.link(f.second))
            f.hosts.forget(other.id)
            assertEquals(listOf(next),review.confirm().addresses)
            val revert = f.review(f.link(f.original.addresses.single()))
            assertEquals(f.original.addresses,revert.confirm().addresses)
            denied { stale.confirm() }
            assertEquals(2,f.addresses.size)
            assertEquals(f.original.id,f.hosts.list().single().id)
        }
    }

    @Test fun cancellationOrExpiryDuringEncryptionDoesNotReplaceTheOriginalFile() = runBlocking {
        for (expire in listOf(false,true)) Fixture().use { f ->
            val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
            val directory = temp.newFolder()
            var duringSave: () -> Unit = {}
            val disk = DesktopDisk({ directory }) { store ->
                val delegate = AesGcmSecretVault(key,store)
                object : SecretVault by delegate {
                    override fun put(name: String, value: String) {
                        duringSave()
                        delegate.put(name,value)
                    }
                }
            }
            disk.write(checkNotNull(f.memory.value))
            val before = checkNotNull(directory.listFiles()).single().readBytes()
            val hosts = DesktopHosts(disk,f::socket,f.clock::get)
            val review = hosts.reviewAddress(f.link()) as DesktopAddressReview
            duringSave = { if (expire) f.clock.addAndGet(300000) else check(review.cancel()) }
            denied { review.confirm() }
            val after = checkNotNull(directory.listFiles()).single().readBytes()
            assertTrue(before.contentEquals(after))
            assertTrue(f.memory.value==disk.read())
            assertEquals(1,f.received.get())
        }
    }

    @Test fun cancellingFirstPairDuringEncryptionLeavesNoLocalPairAndCannotReplay() = runBlocking {
        Fixture().use { f ->
            f.initialPair = true
            val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
            val consent = DesktopPairConsent()
            var cancel = true
            val disk = DesktopDisk({ temp.root }) { store ->
                val delegate = AesGcmSecretVault(key,store)
                object : SecretVault by delegate {
                    override fun put(name: String, value: String) {
                        if (cancel) check(consent.cancel())
                        delegate.put(name,value)
                    }
                }
            }
            val hosts = DesktopHosts(disk,f::socket,f.clock::get)
            f.link().use { link -> denied { hosts.pair(link,consent) } }
            assertEquals(1,f.received.get())
            assertTrue(hosts.list().isEmpty())
            assertEquals(0,temp.root.listFiles()?.size)
            cancel = false
            f.link().use { link -> denied { hosts.pair(link,consent) } }
            assertEquals(1,f.received.get())
            val saved = f.link().use { link -> hosts.pair(link) }
            assertEquals(saved.id,hosts.list().single().id)
            assertEquals(2,f.received.get())
        }
    }

    @Test fun firstPairCancellationAndCommitHaveOnlyOneWinner() = runBlocking {
        val consent = DesktopPairConsent()
        consent.once {
            consent.beginCommit()
            assertFalse(consent.cancel())
            denied { consent.beginCommit() }
        }
        assertTrue(consent.cancel())
        denied { consent.once { fail("重复使用了首次配对确认") } }
    }

    @Test fun atomicStorageRejectsCancelledFinalReplaceAndKeepsPreviousCiphertext() {
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        val disk = DesktopDisk({ temp.root }) { AesGcmSecretVault(key,it) }
        disk.write("original")
        assertThrows(PairProblem::class.java) {
            disk.writeConfirmed("updated") { throw PairProblem("已取消") }
        }
        assertEquals("original",disk.read())
        assertEquals(1,temp.root.listFiles()?.size)
    }
}
