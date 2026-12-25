package com.tanuki.relay

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 只在内存中模拟一条到已确认主机的字节流，供现有 DshWebSocketClient 使用。
 * 不监听手机端口，不连接请求中的地址，限制每条流的读写额度，关闭时唤醒等待者。
 */
internal class DesktopPipe(
    private val wire: DesktopTunnel, private val id: Int, private val port: Int
) : Socket() {
    private companion object {
        const val WINDOW = 256 * 1024
        const val CHUNK = 16 * 1024
    }
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val ring = ByteArray(WINDOW)
    private var start = 0
    private var buffered = 0
    private var consumed = 0
    private var allowance = WINDOW
    private var remoteEnd = false
    private var boundOnce = false
    @Volatile private var ended = false
    @Volatile private var timeoutMs = 30000

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        lock.withLock {
            require(!boundOnce && !ended && endpoint is InetSocketAddress &&
                endpoint.port == port && endpoint.address?.hostAddress == "127.0.0.1")
            boundOnce = true
        }
    }

    override fun connect(endpoint: SocketAddress) = connect(endpoint,0)
    override fun isClosed() = ended
    override fun isConnected() = boundOnce && !ended
    override fun setSoTimeout(timeout: Int) { require(timeout >= 0); timeoutMs = timeout }
    override fun getSoTimeout() = timeoutMs
    override fun setTcpNoDelay(on: Boolean) = Unit

    fun receive(type: Int, body: ByteBuffer) {
        var reset = false
        lock.withLock {
            if (ended) return
            when (type) {
                1 -> {
                    val count = body.remaining()
                    require(!remoteEnd && count in 1..(WINDOW - buffered - consumed))
                    val at = (start + buffered) % WINDOW
                    val first = minOf(count,WINDOW - at)
                    body.get(ring,at,first)
                    if (first < count) body.get(ring,0,count - first)
                    buffered += count
                }
                2 -> {
                    require(!body.hasRemaining())
                    remoteEnd = true
                }
                3 -> reset = true
                4 -> {
                    require(body.remaining() == 4)
                    val add = body.int
                    require(add in 1..(WINDOW - allowance))
                    allowance += add
                }
            }
            changed.signalAll()
        }
        if (reset) finish(false)
    }

    private fun waitUntil(timeout: Int, ready: () -> Boolean) {
        var left = TimeUnit.MILLISECONDS.toNanos(timeout.toLong())
        while (!ended && !ready()) {
            if (timeout == 0) changed.await() else {
                if (left <= 0) throw SocketTimeoutException()
                left = changed.awaitNanos(left)
            }
        }
        if (ended) throw IOException("电脑数据流已关闭")
    }

    private val reader = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one,0,1) < 0) -1 else one[0].toInt() and 255
        }
        override fun available(): Int = lock.withLock { buffered }

        override fun read(data: ByteArray, offset: Int, size: Int): Int {
            require(offset >= 0 && size >= 0 && offset <= data.size - size)
            if (size == 0) return 0
            var grant = 0
            val count = lock.withLock {
                waitUntil(timeoutMs) { buffered != 0 || remoteEnd }
                if (buffered == 0) return -1
                val n = minOf(size,buffered,WINDOW - start)
                System.arraycopy(ring,start,data,offset,n)
                buffered -= n
                start = (start + n) % WINDOW
                consumed += n
                if (consumed >= WINDOW / 4 || buffered == 0) {
                    grant = consumed
                    consumed = 0
                }
                n
            }
            if (grant > 0) wire.send(4,id,ByteBuffer.allocate(4).putInt(grant).array())
            return count
        }

        override fun close() = this@DesktopPipe.close()
    }

    private val writer = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()),0,1)
        override fun write(data: ByteArray, offset: Int, size: Int) {
            require(offset >= 0 && size >= 0 && offset <= data.size - size)
            var sent = 0
            while (sent < size) {
                val count = lock.withLock {
                    waitUntil(20000) { allowance > 0 }
                    minOf(size - sent,allowance,CHUNK).also { allowance -= it }
                }
                wire.send(1,id,data.copyOfRange(offset + sent,offset + sent + count))
                sent += count
            }
        }

        override fun close() = this@DesktopPipe.close()
    }

    override fun getInputStream() = reader
    override fun getOutputStream() = writer

    private fun finish(reset: Boolean) {
        lock.withLock {
            if (ended) return
            ended = true
            changed.signalAll()
            ring.fill(0)
        }
        wire.release(id,reset)
    }

    override fun close() = finish(true)
}
