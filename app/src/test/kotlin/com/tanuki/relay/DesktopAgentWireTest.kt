package com.tanuki.relay

import com.southernstorm.noise.protocol.CipherStatePair
import com.southernstorm.noise.protocol.HandshakeState
import com.tanuki.web.DshWebSocketFrames
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopAgentWireTest {
    /** 只替代最底层 TCP。用临时身份完成 Noise、通道握手和 WebSocket 升级，不进行真实网络连接。 */
    private class Peer(private val blockAt: Int) : Socket() {
        private val host = PairCrypto.generate()
        val target = DesktopEntry("测试电脑",host.publicKey.encoded(),listOf("192.168.1.2:5000"))
        private var session: CipherStatePair? = null
        private val incoming = LinkedBlockingQueue<Int>()
        private val ended = CountDownLatch(1)
        val closes = AtomicInteger()
        val requests = AtomicInteger()
        val first = CompletableDeferred<Unit>()
        val blocked = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Boolean>()
        val reading = CompletableDeferred<Unit>()
        val readClosed = CompletableDeferred<Unit>()

        override fun connect(endpoint: SocketAddress, timeout: Int) = Unit
        override fun setTcpNoDelay(on: Boolean) = Unit
        override fun setSoTimeout(timeout: Int) = Unit
        private val reader = object : InputStream() {
            override fun read(): Int {
                if (incoming.isEmpty()) reading.complete(Unit)
                val next = incoming.take()
                // DataInputStream 读帧长会连续读两字节，到达流尾后的每次读取都必须立即结束。
                if (next < 0) {
                    incoming.offer(-1)
                    readClosed.complete(Unit)
                }
                return next
            }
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

        override fun close() {
            if (closes.incrementAndGet() == 1) {
                ended.countDown()
                incoming.offer(-1)
                super.close()
            }
        }

        fun destroy() {
            session?.destroy()
            host.privateKey.fill(0)
        }

        private fun reply(bytes: ByteArray) {
            incoming.add(bytes.size ushr 8)
            incoming.add(bytes.size and 255)
            bytes.forEach { incoming.add(it.toInt() and 255) }
        }

        private fun handshake(packet: ByteArray) {
            val peer = HandshakeState("Noise_IK_25519_ChaChaPoly_SHA256",HandshakeState.RESPONDER)
            try {
                peer.localKeyPair.setPrivateKey(host.privateKey,0)
                val context = "dsh-go-gateway/1".toByteArray()
                peer.setPrologue(context,0,context.size)
                peer.start()
                peer.readMessage(packet,0,packet.size,ByteArray(512),0)
                val info = JSONObject().put("v",1).put("name",target.name).put("id",target.fingerprint.take(16))
                    .put("token","fixture").toString().toByteArray()
                val result = ByteArray(512)
                val length = peer.writeMessage(result,0,info,0,info.size)
                session = peer.split()
                reply(result.copyOf(length))
            } finally { peer.destroy() }
        }

        private fun receive(packet: ByteArray) {
            val crypto = session ?: return handshake(packet)
            val plain = ByteArray(packet.size)
            val count = crypto.receiver.decryptWithAd(null,packet,0,plain,0,packet.size)
            val frame = ByteBuffer.wrap(plain,0,count)
            val type = frame.get().toInt()
            val id = frame.int
            fun send(code: Int, data: ByteArray = byteArrayOf()) {
                val raw = ByteBuffer.allocate(5 + data.size).put(code.toByte()).putInt(id).put(data).array()
                val out = ByteArray(raw.size + crypto.sender.macLength)
                crypto.sender.encryptWithAd(null,raw,0,out,0,raw.size)
                reply(out)
            }
            when (type) {
                5 -> return send(6)
                0 -> if (blockAt != 0) return
                1 -> {
                    val data = ByteArray(frame.remaining()).also { frame.get(it) }
                    if (data.first().toInt() == 'G'.code) {
                        val request = data.toString(Charsets.US_ASCII)
                        val key = request.substringAfter("Sec-WebSocket-Key: ").substringBefore("\r\n")
                        val response = "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\n" +
                            "Upgrade: websocket\r\nSec-WebSocket-Accept: " + DshWebSocketFrames.accept(key) + "\r\n\r\n"
                        val ready = """{"op":"ready","v":1}""".toByteArray()
                        return send(1,response.toByteArray() + byteArrayOf(0x81.toByte(),ready.size.toByte()) + ready)
                    }
                    check(data.first() == 0x81.toByte())
                    val n = requests.incrementAndGet()
                    if (n == 1) first.complete(Unit)
                    if (n != blockAt) return
                }
                else -> return
            }
            // 写入未返回时，真实的隧道写锁仍被占有。只有最底层的 close 能唤醒它。
            blocked.complete(Unit)
            released.complete(ended.await(4,TimeUnit.SECONDS))
            throw IOException("测试写入被底层连接中止")
        }
    }

    private suspend fun exercise(
        blockAt: Int, expectedReason: String = "连接已断开，电脑任务可能仍在运行，请在电脑上确认",
        test: suspend CoroutineScope.(Peer,DesktopAgentWire) -> Unit
    ) {
        val peer = Peer(blockAt)
        val reasons = ConcurrentLinkedQueue<String>()
        val tunnel = DesktopTunnel.open(peer.target,PairCrypto.generate(),null,{ peer },{})
        val removals = AtomicInteger()
        val connection = DesktopConnection(tunnel) { removals.incrementAndGet() }
        val wire = DesktopAgentWire(tunnel,{ error("没有主动推送") }) {
            reasons.add(it)
            connection.close()
        }
        tunnel.begin()
        try {
            withTimeout(12_000) {
                peer.reading.await()
                if (blockAt != 0) wire.connect()
                test(peer,wire)
                wire.stop("重复关闭")
                wire.onFailure("迟到的回调")
                assertTrue(peer.released.await())
                connection.disconnected()
                peer.readClosed.await()
            }
            assertFalse(connection.usable())
            assertEquals(1,peer.closes.get())
            assertEquals(1,removals.get())
            assertEquals(listOf(expectedReason),reasons.toList())
            assertEquals(blockAt,peer.requests.get())
        } finally {
            tunnel.close()
            wire.stop()
            peer.destroy()
        }
    }

    @Test fun cancellingFromPageUnblocksOpeningAndSendingWithinOneSecond() = runBlocking {
        for (blockAt in 0..1) exercise(blockAt) { peer, wire ->
            val work = SupervisorJob(coroutineContext.job)
            val operation = async(work + Dispatchers.IO) {
                if (blockAt == 0) wire.connect() else wire.call("capabilities",JSONObject())
            }
            peer.blocked.await()
            // 模拟界面先取消子协程，再关闭聊天。取消回调同步执行，单独测量这段的返回时间。
            val elapsed = measureTimeMillis {
                work.cancel()
                wire.stop()
            }
            assertTrue("退出耗时 $elapsed ms",elapsed < 1000)
            withTimeout(1000) { operation.join() }
            assertTrue(operation.isCancelled)
        }
    }

    @Test fun stoppingWithABlockedWritePreservesTheFirstErrorForBothRequests() = runBlocking {
        exercise(2,"已确认主机变更") { peer, wire ->
            // 写入前本地撤销授权不能误断整条连接，随后的第一个合法请求才应占用写入次数。
            val skipped = runCatching { wire.call("cancel",JSONObject(),beforeWrite = { false }) }.exceptionOrNull()
            assertTrue(skipped is DesktopWriteSkipped)
            assertEquals(0,peer.requests.get())
            fun request() = async(Dispatchers.IO) {
                runCatching { wire.call("capabilities",JSONObject()) }.exceptionOrNull()
            }
            val waiting = request()
            peer.first.await()
            val sending = request()
            peer.blocked.await()
            val elapsed = measureTimeMillis { wire.stop("已确认主机变更") }
            assertTrue("退出耗时 $elapsed ms",elapsed < 1000)
            withTimeout(1000) {
                for (failure in listOf(waiting.await(),sending.await())) {
                    assertTrue(failure is PairProblem)
                    assertEquals("已确认主机变更",failure?.message)
                }
            }
        }
    }
}
