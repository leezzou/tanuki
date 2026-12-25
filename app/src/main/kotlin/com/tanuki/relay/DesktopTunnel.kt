package com.tanuki.relay

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Proxy
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/** 依据 DSH Go docs/design/desktop.md 的公开网关 v1 线协议，与 DSH Remote 共用 Noise-Java。 */
internal class DesktopTunnel private constructor(
    private val socket: Socket, private val secure: RelayNoise,
    val name: String, private val authorization: ByteArray, val address: String
) : Closeable {
    companion object {
        private val prologue = "dsh-go-gateway/1".toByteArray()
        private const val PING = 5
        private const val PONG = 6

        private fun DataInputStream.packet(limit: Int = 65535): ByteArray {
            val size = readUnsignedShort()
            require(size in 1..limit)
            return ByteArray(size).also { readFully(it) }
        }

        private fun DataOutputStream.packet(bytes: ByteArray) {
            require(bytes.size in 1..65535)
            writeShort(bytes.size)
            write(bytes)
            flush()
        }

        // 多网卡电脑会把虚拟网卡也写进二维码。只对已校验的候选排序，不探测额外地址。
        internal fun order(addresses: List<String>, nearby: (java.net.InetAddress) -> Boolean) =
            addresses.map { desktopAddress(it) ?: throw PairProblem("电脑内网地址无效") }
                .sortedByDescending { nearby(it.address) }

        internal fun allowance(remaining: Long, left: Int): Int =
            (remaining / left).coerceIn(1L,2400L).toInt()

        /** 测试以合成套接字代替网络。生产只允许直连扫码确认过的数字内网地址。 */
        fun open(
            target: DesktopEntry, identity: PairIdentity, pair: ByteArray?,
            sockets: () -> Socket = { Socket(Proxy.NO_PROXY) }, register: (Socket) -> Unit,
            nearby: (java.net.InetAddress) -> Boolean = { false }
        ): DesktopTunnel {
            val host = PairCrypto.publicKey(target.key)
            val expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            val candidates = order(target.addresses, nearby)
            for ((index,destination) in candidates.withIndex()) {
                val remaining = TimeUnit.NANOSECONDS.toMillis(expires - System.nanoTime())
                if (remaining <= 0) break
                val socket = sockets()
                var keep = false
                var noise: RelayNoise? = null
                try {
                    register(socket)
                    try {
                        socket.connect(destination,allowance(remaining,candidates.size - index))
                    } catch (_: IOException) {
                        continue
                    }
                    socket.tcpNoDelay = true
                    socket.soTimeout = 8000
                    val input = DataInputStream(socket.getInputStream())
                    val output = DataOutputStream(socket.getOutputStream())
                    noise = RelayNoise(identity.privateKey,identity.publicKey,host,prologue)
                    val hello = JSONObject().put("v",1).put("name","豆芽").put("platform","android")
                    if (pair != null) hello.put("pair",pair.encoded())
                    // 已开始握手即不再向其他地址重送一次性口令，结果不明时由用户重新确认。
                    output.packet(noise.start(hello.toString().toByteArray()))
                    val approved = noise.finish(input.packet(4096))
                    val reply = PairJson.parse(desktopText(approved),4096)
                    pairRequire(reply.number("v") == 1L,"电脑网关版本不兼容")
                    if (reply.has("error")) throw PairProblem(when (reply.text("error")) {
                        "expired" -> "配对码已过期或已使用，请在电脑上刷新"
                        "unknown" -> "电脑已不再授权本机。如需重新配对，请核实后再移除旧记录并重新扫码"
                        "version" -> "电脑网关版本不兼容"
                        else -> "电脑未接受连接，请重新确认配对"
                    })
                    val computer = desktopName(reply.text("name"))
                    pairRequire(reply.text("id") == target.fingerprint.take(16),"电脑身份已变化，请重新核对配对码")
                    if (pair != null && target.nameSpecified)
                        pairRequire(target.name == computer,"电脑名称已变化，请从该电脑重新扫码")
                    val token = reply.text("token")
                    require(token.matches(Regex("[a-zA-Z0-9_-]{1,512}")))
                    output.packet(noise.seal(byteArrayOf(PING.toByte(),0,0,0,0)))
                    val pong = noise.open(input.packet(128))
                    pairRequire(pong.contentEquals(byteArrayOf(PONG.toByte(),0,0,0,0)),"电脑尚未确认连接")
                    socket.soTimeout = 0
                    val address = "${destination.address.hostAddress}:${destination.port}"
                    val tunnel = DesktopTunnel(socket,noise,computer,token.toByteArray(),address)
                    keep = true
                    return tunnel
                } catch (e: PairProblem) {
                    throw e
                } catch (_: Exception) {
                    throw PairProblem("未能确认电脑身份或连接已断开，请核对配对码和网络")
                } finally {
                    if (!keep) {
                        runCatching { socket.close() }
                        noise?.close()
                    }
                }
            }
            throw PairProblem("找不到电脑，请确认设备在同一 Wi-Fi 下且电脑已打开 DSH Go")
        }
    }

    private val input = DataInputStream(socket.getInputStream())
    private val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(),32768))
    private val writing = Any()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val closed = AtomicBoolean()
    private val ended = CompletableDeferred<String>()
    private val pipes = ConcurrentHashMap<Int,DesktopPipe>()
    private val next = AtomicInteger(1)
    @Volatile private var received = System.nanoTime()
    @Volatile private var sending = 0L

    suspend fun disconnected(): String = ended.await()
    fun usable() = !closed.get()

    fun begin() {
        scope.launch {
            try {
                while (isActive && !closed.get()) {
                    val bytes = secure.open(input.packet())
                    require(bytes.size >= 5)
                    received = System.nanoTime()
                    val frame = ByteBuffer.wrap(bytes)
                    val type = frame.get().toInt()
                    val id = frame.int
                    when (type) {
                        PING,PONG -> {
                            require(id == 0 && !frame.hasRemaining())
                            if (type == PING) send(PONG,0)
                        }
                        // 手机不开放任何被调用服务。即使对端已通过身份验证，也不允许反向访问。
                        0 -> send(3,id)
                        1,2,3,4 -> pipes[id]?.receive(type,frame)
                        else -> throw IOException()
                    }
                }
            } catch (_: Exception) {
                // 对端内容和协议异常都不传给日志或界面。
            } finally {
                close()
            }
        }.invokeOnCompletion { synchronized(writing) { secure.close() } }
        scope.launch {
            var lastPing = 0L
            while (isActive) {
                delay(2000)
                val now = System.nanoTime()
                val quiet = TimeUnit.NANOSECONDS.toSeconds(now - received)
                val since = sending
                if (quiet >= 40 || since != 0L && TimeUnit.NANOSECONDS.toSeconds(now - since) >= 20) {
                    close()
                } else if (quiet >= 20 && lastPing != received) {
                    lastPing = received
                    launch { runCatching { send(PING,0) } }
                }
            }
        }
    }

    internal fun send(type: Int, id: Int, body: ByteArray = byteArrayOf()) {
        val frame = ByteBuffer.allocate(5 + body.size).put(type.toByte()).putInt(id).put(body).array()
        synchronized(writing) {
            if (closed.get()) throw IOException("电脑连接已关闭")
            try {
                sending = System.nanoTime()
                output.packet(secure.seal(frame))
            } catch (_: Exception) {
                close()
                throw IOException("电脑连接已断开")
            } finally {
                sending = 0L
            }
        }
    }

    fun pipe(service: String, port: Int): DesktopPipe {
        check(service == "agents" || service == "dsh")
        val id = next.getAndAdd(2)
        val stream = DesktopPipe(this,id,port)
        synchronized(pipes) {
            check(id > 0 && pipes.size < 12 && usable())
            pipes[id] = stream
        }
        try {
            send(0,id,JSONObject().put("service",service).toString().toByteArray())
            return stream
        } catch (e: Exception) {
            stream.close()
            throw e
        }
    }

    fun agentsCookie(): String = synchronized(authorization) {
        check(usable())
        "dsh-go-agents-auth=" + authorization.toString(Charsets.US_ASCII)
    }

    fun release(id: Int, reset: Boolean) {
        // 与登记和关闭快照共用锁，避免复制单元素集合时恰好移除最后一条流。发包始终在锁外。
        val released = synchronized(pipes) { pipes.remove(id) }
        if (released != null && reset && usable())
            scope.launch { runCatching { send(3,id) } }
    }

    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        synchronized(authorization) { authorization.fill(0) }
        runCatching { socket.close() }
        synchronized(pipes) { pipes.values.toList() }.forEach { it.close() }
        ended.complete("与电脑的连接已断开，请重新连接")
        scope.cancel()
    }
}

internal fun desktopText(value: ByteArray): String =
    value.toString(Charsets.UTF_8).also { require(it.toByteArray().contentEquals(value)) }
