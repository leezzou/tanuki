package com.tanuki.relay

import com.tanuki.web.DshApiProtocol
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** 单次、有限大小的 HTTP/1.1 交换。只使用网关里的两种服务，没有系统代理、全局 Cookie 或重定向。 */
internal class DesktopHttp(private val tunnel: DesktopTunnel) {
    class Reply(val code: Int, val cookies: List<String>, val body: String)

    /** 固定的只读白名单。不会按手机传入的任意路径、程序名或命令请求电脑服务。 */
    suspend fun agentSnapshot(full: Boolean, only: DesktopAgent? = null): Reply =
        exchange("agents",80,DesktopAgents.path(full,only),tunnel.agentsCookie(),null,
            replyLimit = DesktopAgents.MAX_SNAPSHOT_BYTES)

    suspend fun start(): Reply = exchange("agents",80,"/dsh-go/v1/dsh",tunnel.agentsCookie(),
        """{"action":"start"}""",65000)

    suspend fun login(port: Int, path: String): String {
        require(path.startsWith("/connect?token="))
        val reply = exchange("dsh",port,path,null,null)
        pairRequire(reply.code == 302 || reply.code == 303,"电脑 DSH 登录失败，请重新连接")
        val cookie = DshApiProtocol.cookieFrom(reply.cookies)
        return cookie?.takeIf { it.length <= 4096 && it.all { c -> c.code in 33..126 } }
            ?: throw PairProblem("电脑未返回有效的会话授权，请重新连接")
    }

    suspend fun call(port: Int, method: String, cookie: String, body: String): String {
        require(DshApiProtocol.apiUrl("http://127.0.0.1:$port",method) != null)
        val reply = exchange("dsh",port,"/api/$method",cookie,body)
        if (reply.code !in 200..299) throw IOException("电脑 DSH 请求失败，请重新连接")
        return reply.body
    }

    private suspend fun exchange(
        service: String, port: Int, path: String, cookie: String?, payload: String?, limitMs: Long = 35000,
        replyLimit: Int = DshApiProtocol.MAX_RESPONSE_BYTES
    ): Reply {
        val opening = AtomicReference<DesktopPipe?>()
        val stopped = AtomicBoolean()
        return try {
            withTimeoutOrNull(limitMs) {
                desktopIo({ stopped.set(true); opening.get()?.close() }) {
                    val data = payload?.toByteArray() ?: byteArrayOf()
                    require(data.size <= 4 * 1024 * 1024 && path.length in 1..4096 &&
                        path.all { it.code in 33..126 } && cookie?.all { it.code in 33..126 } != false)
                    val request = buildString {
                        append(if (payload == null) "GET " else "POST ")
                        append(path).append(" HTTP/1.1\r\nHost: 127.0.0.1:").append(port)
                        append("\r\nConnection: close\r\nAccept: */*\r\nAccept-Encoding: identity\r\n")
                        if (cookie != null) append("Cookie: ").append(cookie).append("\r\n")
                        if (payload != null) {
                            append("Content-Type: application/json; charset=utf-8\r\nContent-Length: ")
                            append(data.size).append("\r\n")
                        }
                        append("\r\n")
                    }
                    tunnel.pipe(service,port).use { pipe ->
                        opening.set(pipe)
                        check(!stopped.get())
                        pipe.soTimeout = limitMs.toInt()
                        pipe.outputStream.write(request.toByteArray(Charsets.US_ASCII))
                        if (data.isNotEmpty()) pipe.outputStream.write(data)
                        val input = DataInputStream(BufferedInputStream(pipe.inputStream))
                        Response(input,replyLimit).read()
                    }
                }
            } ?: throw IOException()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw IOException("电脑连接中断，请核对电脑上的结果后再操作")
        }
    }

    private class Response(private val source: DataInputStream, private val limit: Int) {
        private var framing = 0

        private fun line(): String {
            val text = StringBuilder()
            while (true) {
                require(++framing <= 65536 && text.length <= 8192)
                val c = source.read()
                if (c == 13) {
                    require(source.read() == 10)
                    return text.toString()
                }
                require(c == 9 || c in 32..126)
                text.append(c.toChar())
            }
        }

        fun read(): Reply {
            val status = line().split(' ',limit = 3)
            require(status[0] == "HTTP/1.1" || status[0] == "HTTP/1.0")
            val code = status[1].toInt()
            require(code in 200..599)
            val cookies = mutableListOf<String>()
            var length: Int? = null
            var chunks = false
            while (true) {
                val field = line()
                if (field.isEmpty()) break
                require(':' in field && field.first() !in " \t")
                val value = field.substringAfter(':').trim()
                when (field.substringBefore(':').lowercase()) {
                    "set-cookie" -> cookies += value
                    "content-length" -> {
                        require(length == null && !chunks && value.all { it in '0'..'9' })
                        length = value.toInt().also { require(it in 0..limit) }
                    }
                    "transfer-encoding" -> {
                        require(length == null && !chunks && value.equals("chunked",true))
                        chunks = true
                    }
                    "content-encoding" -> require(value.equals("identity",true))
                }
            }
            // 登录只取 Cookie。任何重定向均不访问 Location，也不把正文或错误转给界面。
            if (code !in 200..299) return Reply(code,cookies,"")
            if (length != null) {
                val payload = ByteArray(length)
                source.readFully(payload)
                return Reply(code,cookies,desktopText(payload))
            }
            val buffer = ByteArrayOutputStream()
            val block = ByteArray(8192)
            while (true) {
                if (chunks) {
                    val n = line().substringBefore(';').toInt(16)
                    require(n in 0..(limit - buffer.size()))
                    if (n == 0) break
                    var left = n
                    while (left > 0) {
                        val count = minOf(left,block.size)
                        source.readFully(block,0,count)
                        buffer.write(block,0,count)
                        left -= count
                    }
                    require(line().isEmpty())
                } else {
                    val count = source.read(block)
                    if (count < 0) break
                    require(count <= limit - buffer.size())
                    buffer.write(block,0,count)
                }
            }
            return Reply(code,cookies,desktopText(buffer.toByteArray()))
        }
    }
}
