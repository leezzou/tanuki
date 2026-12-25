package com.tanuki.chat

import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

/** 仅服务当前 OAuth 尝试，拒绝其他主机和路径。不把授权参数反射回网页。 */
internal class PlanLoopback : AutoCloseable {
    private val server =
        ServerSocket().apply {
            reuseAddress = false
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4)
            soTimeout = 600
        }
    val port
        get() = server.localPort

    suspend fun await(attempt: PlanAuthorization): PlanAuthorization.Callback = await(attempt::callback)

    suspend fun await(callback: (String) -> PlanAuthorization.Callback?): PlanAuthorization.Callback =
        withTimeout(600_000L) {
            var answer: PlanAuthorization.Callback? = null
            while (answer == null) {
                currentCoroutineContext().ensureActive()
                val socket =
                    try {
                        server.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                socket.use { connection ->
                    val result = runCatching { request(connection, callback) }.getOrNull()
                    runCatching { reply(connection, result) }
                    answer = result
                }
            }
            requireNotNull(answer)
        }

    private fun request(
        connection: Socket,
        callback: (String) -> PlanAuthorization.Callback?,
    ): PlanAuthorization.Callback? {
        require(connection.inetAddress.isLoopbackAddress)
        connection.soTimeout = 1200
        val input = BufferedInputStream(connection.getInputStream())
        val deadline = System.nanoTime() + 3_000_000_000L
        var size = 0
        fun line(): String = buildString {
            while (length <= 8192 && ++size <= 24_576 && System.nanoTime() < deadline) {
                val byte = input.read()
                if (byte == 13) {
                    require(input.read() == 10)
                    return@buildString
                }
                require(byte in 32..126 || byte == 9)
                append(byte.toChar())
            }
            error("请求无效")
        }
        val first = line().split(' ')
        require(first.size == 3 && first[0] == "GET" && first[2] == "HTTP/1.1")
        var host = false
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            require(header[0] != ' ' && ':' in header)
            when (header.substringBefore(':').lowercase()) {
                "host" -> {
                    require(!host && header.substringAfter(':').trim() == "127.0.0.1:$port")
                    host = true
                }
                "transfer-encoding" -> error("不能上传")
                "content-length" -> require(header.substringAfter(':').trim() == "0")
            }
        }
        return if (host) callback(first[1]) else null
    }

    private fun reply(connection: Socket, result: PlanAuthorization.Callback?) {
        val text =
            when {
                result == null -> "此页面已失效，请关闭后回到豆芽。"
                result.denied -> "本次授权未完成。可以关闭页面并回到豆芽。"
                else -> "已收到授权回调。请关闭页面，回到豆芽查看登录结果。"
            }
        val body =
            """<!doctype html><html lang="zh"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>豆芽</title><main><h1>豆芽</h1><p>$text</p></main></html>"""
                .toByteArray()
        val code = if (result == null) "400 Bad Request" else "200 OK"
        val header =
            "HTTP/1.1 $code\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n" +
                "Content-Security-Policy: default-src 'none'; base-uri 'none'; frame-ancestors 'none'\r\n\r\n"
        connection.getOutputStream().apply {
            write(header.toByteArray())
            write(body)
            flush()
        }
    }

    override fun close() = server.close()
}
