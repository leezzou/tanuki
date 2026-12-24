package com.tanuki.web

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** 每条连接仅使用一个已确认的目标，不复用 DSH 的回环通道、Cookie、代理或重定向。 */
internal open class TlsJsonSocket : AutoCloseable {
    private val raw = Socket()
    private val random = SecureRandom()
    private val writeLock = Any()
    private lateinit var input: BufferedInputStream
    private lateinit var output: OutputStream
    private var tls: SSLSocket? = null

    protected fun openSecure(url: URI, modelId: String? = null, bearer: String = "") {
        require(bearer.length <= 4096 && bearer.all { it.code in 33..126 })
        require(url.scheme == "wss" && url.host != null && url.rawUserInfo == null &&
            url.rawQuery == null && url.rawFragment == null)
        val port = if (url.port == -1) 443 else url.port
        val host = url.host.removeSurrounding("[", "]")
        raw.tcpNoDelay = true
        raw.connect(InetSocketAddress(host, port), 10_000)
        val socket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket(raw, host, port, true) as SSLSocket
        tls = socket
        socket.soTimeout = 12_000
        socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        socket.sslParameters = socket.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        socket.startHandshake()

        val challenge = Base64.getEncoder().encodeToString(ByteArray(16).also(random::nextBytes))
        val query = modelId?.let { "?model=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
        val request = buildString {
            append("GET ").append(url.rawPath).append(query).append(" HTTP/1.1\r\n")
            append("Host: ").append(url.rawAuthority).append("\r\n")
            append("Upgrade: websocket\r\nConnection: Upgrade\r\n")
            append("Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: ").append(challenge).append("\r\n")
            if (bearer.isNotEmpty()) append("Authorization: Bearer ").append(bearer).append("\r\n")
            append("\r\n")
        }
        input = BufferedInputStream(socket.inputStream)
        output = socket.outputStream
        output.write(request.toByteArray(Charsets.US_ASCII))
        output.flush()
        verifyUpgrade(input, challenge)
        socket.soTimeout = 45_000
    }

    protected fun readTimeout(millis: Int) {
        checkNotNull(tls).soTimeout = millis.coerceIn(15_000, 270_000)
    }

    private fun write(opcode: Int, bytes: ByteArray) {
        val data = DshWebSocketFrames.encode(opcode, bytes, ByteArray(4).also(random::nextBytes), true)
        synchronized(writeLock) {
            output.write(data)
            output.flush()
        }
    }

    fun send(text: String) = write(1, text.toByteArray())
    fun ping() = write(9, byteArrayOf())
    fun receive() = readMessage(input) { write(10, it) }

    override fun close() {
        // 先断开底层 TCP，唤醒同时阻塞在握手、收包或发送中的线程。
        runCatching { raw.close() }
        runCatching { tls?.close() }
    }

    companion object {
        private const val MAX_EVENT = 1024 * 1024
        internal fun verifyUpgrade(input: InputStream, challenge: String) {
            val header = StringBuilder()
            while (!header.endsWith("\r\n\r\n")) {
                if (header.length >= 16_384) throw IOException("连接握手响应过大")
                val ch = input.read()
                if (ch == -1) throw EOFException()
                header.append(ch.toChar())
            }
            val lines = header.toString().split("\r\n")
            val status = lines.first().split(' ')
            check(status.size >= 2 && status[0] == "HTTP/1.1" && status[1] == "101")
            val fields = lines.drop(1).filter { it.isNotEmpty() }.groupBy(
                { it.substringBefore(':').trim().lowercase() }, { it.substringAfter(':').trim() }
            )
            check(fields["upgrade"]?.singleOrNull().equals("websocket", ignoreCase = true))
            check(fields["connection"]?.flatMap { it.split(',') }?.any { it.trim().equals("upgrade", true) } == true)
            check(fields["sec-websocket-accept"]?.singleOrNull() == DshWebSocketFrames.accept(challenge))
            check("sec-websocket-extensions" !in fields && "sec-websocket-protocol" !in fields)
        }

        internal fun readMessage(source: BufferedInputStream, pong: (ByteArray) -> Unit): String {
            val message = ByteArrayOutputStream()
            var fragmented = false
            while (true) {
                source.mark(2)
                val first = source.read()
                if (first == -1) throw EOFException()
                check(first and 0x70 == 0)
                val control = first and 8 != 0
                if (control) check(first and 0x80 != 0 && source.read() in 0..125)
                source.reset()
                val frame = DshWebSocketFrames.read(source, if (control) 125 else MAX_EVENT - message.size())
                when (frame.opcode) {
                    8 -> throw EOFException()
                    9 -> { pong(frame.payload); continue }
                    10 -> continue
                    1 -> check(!fragmented)
                    0 -> check(fragmented)
                    else -> throw IOException("不支持的消息帧")
                }
                message.write(frame.payload)
                if (frame.fin) return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(message.toByteArray())).toString()
                fragmented = true
            }
        }
    }
}
