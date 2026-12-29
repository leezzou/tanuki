package com.tanuki.chat

import java.io.Closeable
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import org.json.JSONObject

/**
 * 只供测试的双向回环端口。向模型发送全新 HTTP 请求，不复制客户端头、不走系统代理、
 * Cookie 或认证处理器、不跟随重定向。双方消息长度均有上限。
 */
internal class ProjectEditHttp : Closeable {
    class Status(val code: Int) : IllegalStateException("测试上游拒绝请求")
    private val local = InetAddress.getByName("127.0.0.1")
    private val listener = ServerSocket(0, 2, local)
    private val host = "127.0.0.1:${listener.localPort}"
    val url = "http://$host/v1"
    val capability = UUID.randomUUID().toString()
    private val path = "/v1/chat/completions"
    private val limit = 1024 * 1024
    @Volatile private var client: Socket? = null
    @Volatile private var upstream: Socket? = null

    private fun DataInputStream.line(): String {
        val row = StringBuilder()
        while (row.length < 4096) {
            val b = readUnsignedByte()
            if (b == 13) {
                check(readUnsignedByte() == 10)
                return row.toString()
            }
            check(b in 32..126)
            row.append(b.toChar())
        }
        error("回环请求头过长")
    }

    private fun DataInputStream.body(request: Boolean): JSONObject {
        val first = line()
        if (request) check(first == "POST $path HTTP/1.1")
        else {
            check(first.startsWith("HTTP/1.1 ") || first.startsWith("HTTP/1.0 "))
            val status = first.substring(9,12)
            check(status.matches(Regex("[1-5][0-9]{2}")) && first.getOrNull(12) == ' ')
            if (status != "200") throw Status(status.toInt())
        }
        val fields = mutableMapOf<String, String>()
        var count = 0
        while (++count <= 96) {
            val line = line()
            if (line.isEmpty()) break
            val key = line.substringBefore(':').lowercase()
            val value = line.substringAfter(':').trim()
            if (key in setOf("authorization", "host", "content-type", "transfer-encoding", "content-length")) {
                check(fields.put(key, value) == null)
            }
        }
        check(count <= 96 && fields["content-type"]?.substringBefore(';')?.trim() == "application/json")
        if (request) {
            check(fields["host"] == host && fields["authorization"] == "Bearer $capability")
            check("transfer-encoding" !in fields)
        }
        val bytes = ByteArray(limit)
        var size = 0
        when {
            "transfer-encoding" in fields -> {
                check("content-length" !in fields && fields["transfer-encoding"].equals("chunked", true))
                while (true) {
                    val chunk = line().substringBefore(';').toInt(16)
                    check(chunk in 0..limit - size)
                    if (chunk == 0) break
                    readFully(bytes, size, chunk)
                    check(line().isEmpty())
                    size += chunk
                }
            }
            "content-length" in fields -> {
                size = fields.getValue("content-length").toInt()
                check(size in 1..limit)
                readFully(bytes, 0, size)
            }
            else -> {
                check(!request)
                while (size < limit) {
                    val n = read(bytes, size, limit - size)
                    if (n == -1) break
                    size += n
                }
                check(size < limit)
            }
        }
        val json = String(bytes, 0, size, Charsets.UTF_8)
        check(capability !in json)
        return JSONObject(json)
    }

    fun ask(input: JSONObject): JSONObject = Socket(java.net.Proxy.NO_PROXY).use { socket ->
        upstream = socket
        check(!listener.isClosed)
        socket.connect(InetSocketAddress(local, 3425), 5_000)
        socket.soTimeout = 65_000
        val bytes = input.toString().toByteArray()
        check(bytes.size in 1..limit)
        val headers = "POST $path HTTP/1.1\r\nHost: 127.0.0.1:3425\r\nContent-Type: application/json\r\n" +
            "Accept: application/json\r\nConnection: close\r\nContent-Length: ${bytes.size}\r\n\r\n"
        socket.getOutputStream().apply { write(headers.toByteArray()); write(bytes); flush() }
        DataInputStream(socket.getInputStream().buffered()).body(false)
    }

    fun serve(exchange: (JSONObject) -> JSONObject, rejected: () -> Unit) {
        while (!listener.isClosed) {
            val socket = try { listener.accept() } catch (_: Exception) { return }
            client = socket
            socket.use {
                try {
                    check(!listener.isClosed && socket.inetAddress == local)
                    socket.soTimeout = 10_000
                    val input = DataInputStream(socket.getInputStream().buffered()).body(true)
                    val bytes = exchange(input).toString().toByteArray()
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                        "Connection: close\r\nContent-Length: ${bytes.size}\r\n\r\n"
                    socket.getOutputStream().apply { write(headers.toByteArray()); write(bytes); flush() }
                } catch (_: Exception) {
                    if (!listener.isClosed) rejected()
                    // 丢弃异常文本，错误和拒绝均不回显原始报文。
                    runCatching { socket.getOutputStream().write(
                        "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()
                    ) }
                }
            }
        }
    }

    override fun close() {
        listener.close()
        client?.close()
        upstream?.close()
    }
}
