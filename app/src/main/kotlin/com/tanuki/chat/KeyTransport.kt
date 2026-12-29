package com.tanuki.chat

import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 仅供已核验的本机渠道使用。调用者负责绑定助手、账号版本和撤权，不能传入 URL、请求头或登录令牌。 */
internal object KeyTransport {
    // 保留可安全展示的内容类型错误，绝不回传网页、标头或地址。
    class NonModelContent : IOException("返回内容不是模型协议")
    private const val TIMEOUT = 180_000
    private const val MAX_BODY = 12 * 1024 * 1024

    // 只把已知供应商的版本尾段当作协议的一部分。代理前缀和第三方 Responses 专用端点保持原样。
    internal fun destination(provider: String, base: String, model: String, protocol: String, stream: Boolean): URI {
        require(ChannelAccess.valid(model) && (provider in ModelChannel.defaults || provider == "magpie"))
        val saved = checkedServiceUrl(base.ifEmpty { requireNotNull(ModelChannel.defaults[provider]) })
        val original = URI(saved)
        require(original.rawAuthority == original.host + if (original.port < 0) "" else ":" + original.port)
        require(original.path.none { it.isISOControl() || it in "\\%?#" } &&
            original.path.split('/').none { it == "." || it == ".." } &&
            !original.rawPath.contains("%2f", true) && !original.rawPath.contains("//"))
        val root = ModelChannel.enteredBase(provider, saved)
        val uri = URI(root)
        require(uri.rawAuthority == original.rawAuthority && uri.scheme == original.scheme)
        val path = uri.rawPath
        val official = uri.scheme == "https" && (uri.port == -1 || uri.port == 443) &&
            (path.isEmpty() || path == "/v1") && uri.host.equals("api.$provider.com", true)
        val deepSeek = provider == "deepseek" && official
        val pinned = provider == "openai" && path.endsWith("/v1/responses")
        val url = when (protocol) {
            "chat" -> {
                require(provider != "anthropic" && provider != "google" && !pinned)
                root + (if (deepSeek && path.isEmpty()) "/v1" else "") + "/chat/completions"
            }
            "responses" -> {
                require(pinned || provider == "magpie" || deepSeek || provider == "openai" && official)
                if (pinned) root else root + (if (deepSeek && path.isEmpty()) "/v1" else "") + "/responses"
            }
            "messages" -> {
                require(deepSeek || provider == "anthropic" || provider == "magpie")
                val prefix = if (path.endsWith("/v1")) root.removeSuffix("/v1") else root
                prefix + (if (deepSeek) "/anthropic" else "") + "/v1/messages"
            }
            "gemini" -> {
                require(provider == "google" || provider == "magpie")
                val prefix = if (provider == "magpie") root.removeSuffix("/v1")
                    else ModelChannel.googleRoot(saved)
                val id = if (model.startsWith("models/") || model.startsWith("tunedModels/")) model else "models/$model"
                "$prefix/v1beta/$id" + if (stream) ":streamGenerateContent?alt=sse" else ":generateContent"
            }
            else -> throw IllegalArgumentException()
        }
        return URI(URI(url).toASCIIString()).also {
            require(it.rawAuthority == original.rawAuthority && it.scheme == original.scheme)
        }
    }

    suspend fun stream(
        profile: JSONObject, model: String, protocol: String, stream: Boolean, body: ByteArray,
        started: (Int, Boolean) -> Unit, output: OutputStream
    ) = withContext(Dispatchers.IO) {
        val owner = coroutineContext.job
        val usage = coroutineContext[UsageDispatch]
        owner.ensureActive()
        val (url, header) = try {
            require(body.size in 1..MAX_BODY && !profile.optBoolean("account") &&
                ChannelAccess.enabled(profile) && ChannelAccess.available(profile))
            if (profile.has("models")) {
                require(profile.optJSONArray("models") != null && model in ChannelAccess.catalog(profile))
            } else require(!profile.has("model") || profile.opt("model") == model)
            val url = destination(profile.getString("provider"), profile.optString("baseUrl"), model, protocol, stream)
            val additions = ModelCheck(body).verify(model, protocol)
            url to headers(url, profile, protocol, body.size, additions)
        } catch (_: Exception) {
            // URI 和 JSON 解析器可能在异常中带回请求正文或完整地址。
            throw IllegalArgumentException("无效的模型渠道请求")
        }
        owner.ensureActive()
        // 一条连接只写一个 POST。直接关闭底层 TCP，避免 disconnect 等待正在读分块的输入流锁。
        // 没有代理、Cookie、系统认证、重定向、连接池或失败后的隐式重发。
        val socket = Socket(Proxy.NO_PROXY)
        var tls: SSLSocket? = null
        try {
            streamTransport(socket::close).use {
                owner.ensureActive()
                val secure = url.scheme == "https"
                val host = url.host.removeSurrounding("[", "]")
                val port = if (url.port >= 0) url.port else if (secure) 443 else 80
                val address = InetSocketAddress(host, port)
                if (!secure) require(address.address?.isLoopbackAddress == true)
                owner.ensureActive()
                socket.tcpNoDelay = true
                socket.soTimeout = 12_000
                socket.connect(address, 10_000)
                owner.ensureActive()
                val connection = if (!secure) socket else {
                    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(socket, host, port, true) as SSLSocket
                    tls = ssl
                    ssl.soTimeout = 12_000
                    ssl.enabledProtocols = ssl.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                    ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    ssl.startHandshake()
                    ssl
                }
                connection.soTimeout = TIMEOUT
                // Socket 的读超时不覆盖大文件写入，对端不收包时也须能结束请求。
                val timer = launch { delay(TIMEOUT.toLong()); runCatching { socket.close() } }
                try {
                    owner.ensureActive()
                    connection.getOutputStream().apply {
                        write(header)
                        owner.ensureActive()
                        usage?.sent = true
                        write(body)
                        flush()
                    }
                } finally {
                    timer.cancel()
                }
                Response(connection.getInputStream().buffered(), owner, usage).receive(started, output)
                owner.ensureActive()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            owner.ensureActive()
            if (failure is NonModelContent) throw failure
            if (failure is SocketTimeoutException) throw SocketTimeoutException("模型连接超时")
            throw IOException("模型连接中断")
        } finally {
            header.fill(0)
            runCatching { tls?.close() }
        }
    }

    private fun headers(url: URI, profile: JSONObject, protocol: String, length: Int, additions: Boolean): ByteArray {
        val noAuth = if (profile.has("noAuth")) profile.opt("noAuth") as Boolean else false
        val key = if (profile.has("apiKey")) profile.opt("apiKey") as String else ""
        require(if (noAuth) key.isEmpty() else key.length in 1..4096 && key.all { it.code in 33..126 })
        return buildString {
            append("POST ").append(url.rawPath)
            url.rawQuery?.let { append('?').append(it) }
            append(" HTTP/1.1\r\nHost: ").append(url.rawAuthority)
            append("\r\nConnection: close\r\nAccept-Encoding: identity\r\nCache-Control: no-store\r\n")
            append("Content-Type: application/json\r\nAccept: text/event-stream, application/json\r\n")
            if (protocol == "messages") {
                append("anthropic-version: 2023-06-01\r\n")
                if (additions) append("anthropic-beta: mid-conversation-tool-changes-2026-07-01\r\n")
            }
            if (!noAuth) {
                append(when (protocol) {
                    "messages" -> "x-api-key: "
                    "gemini" -> "x-goog-api-key: "
                    else -> "Authorization: Bearer "
                }).append(key).append("\r\n")
            }
            append("Content-Length: ").append(length).append("\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)
    }

    // 不复制消息、工具结果和图片。除顶层模型名外，只识别 Messages 更新块里的工具变更。
    // 对键名解转义，避免 Android 和服务端对重复键、备用模型列表的解释不同。
    private class ModelCheck(private val bytes: ByteArray) {
        private var i = 0
        private fun peek() = if (i < bytes.size) (bytes[i].toInt() and 255).toChar() else '\u0000'
        private fun take(c: Char): Boolean {
            if (peek() != c) return false
            i++
            return true
        }
        private fun space() { while (peek() in " \r\n\t") i++ }

        fun verify(expected: String, protocol: String): Boolean {
            var seen = false
            var additions = false
            space()
            require(take('{'))
            space()
            if (!take('}')) {
                do {
                    space()
                    val name = string(8)
                    space()
                    require(take(':') && !name.equals("models", true))
                    space()
                    if (name.equals("model", true)) {
                        require(name == "model" && !seen && string(180) == expected)
                        seen = true
                    } else if (protocol == "messages" && name == "messages" && peek() == '[') {
                        additions = changes(1) || additions
                    } else skip(1)
                    space()
                } while (take(','))
                require(take('}'))
            }
            space()
            require((seen || protocol == "gemini") && i == bytes.size)
            return additions
        }

        // 仅检查 messages[].role 及 content[].type，字段顺序不限。嵌套的工具参数、
        // 回执、提示文字或来路不明的 beta 头都不能给用户的请求追加功能标记。
        private fun changes(depth: Int): Boolean {
            val list = depth == 1 || depth == 3
            val end = if (list) ']' else '}'
            require(take(if (list) '[' else '{'))
            space()
            if (take(end)) return false
            var found = false
            var update = false
            do {
                space()
                if (list) {
                    if (peek() == '{') found = changes(depth + 1) || found else skip(depth + 1)
                } else {
                    val name = string(7)
                    space()
                    require(take(':'))
                    space()
                    when {
                        depth == 2 && name == "role" && peek() == '"' -> update = string(6) == "update"
                        depth == 2 && name == "content" && peek() == '[' -> found = changes(3)
                        depth == 4 && name == "type" && peek() == '"' -> found = string(13) == "tool_addition"
                        else -> skip(depth + 1)
                    }
                }
                space()
            } while (take(','))
            require(take(end))
            return found && (depth != 2 || update)
        }

        private fun string(limit: Int): String? {
            require(take('"'))
            val text = if (limit > 0) StringBuilder() else null
            while (!take('"')) {
                var c = peek()
                require(c >= ' ')
                i++
                if (c == '\\') {
                    c = peek()
                    i++
                    if (c == 'u') {
                        var value = 0
                        repeat(4) { value = value * 16 + peek().digitToInt(16); i++ }
                        c = value.toChar()
                    } else {
                        require(c in "\"\\/bfnrt")
                        if (c in "bfnrt") c = '\u0000'
                    }
                }
                if (text != null && text.length <= limit) text.append(c)
            }
            return text?.toString()
        }

        private fun skip(depth: Int) {
            require(depth <= 128)
            when (peek()) {
                '"' -> string(0)
                '{', '[' -> {
                    val obj = peek() == '{'
                    val end = if (obj) '}' else ']'
                    i++
                    space()
                    if (!take(end)) {
                        do {
                            space()
                            if (obj) { string(0); space(); require(take(':')); space() }
                            skip(depth + 1)
                            space()
                        } while (take(','))
                        require(take(end))
                    }
                }
                'n' -> literal("null")
                't' -> literal("true")
                'f' -> literal("false")
                else -> number()
            }
        }

        private fun literal(value: String) { for (c in value) require(take(c)) }
        private fun digits() {
            require(peek() in '0'..'9')
            while (peek() in '0'..'9') i++
        }
        private fun number() {
            take('-')
            if (!take('0')) digits()
            if (take('.')) digits()
            if (take('e') || take('E')) {
                if (!take('+')) take('-')
                digits()
            }
        }
    }

    /** HTTP/1.1 单次响应。错误正文、Cookie、重定向地址和诊断文本不出本层。 */
    private class Response(
        private val input: BufferedInputStream, private val owner: Job, private val usage: UsageDispatch?
    ) {
        private var budget = 65536
        private fun line(): String {
            val value = StringBuilder()
            while (true) {
                require(--budget > 0 && value.length <= 16384)
                val c = input.read()
                if (c == 13) {
                    require(input.read() == 10)
                    return value.toString()
                }
                require(c == 9 || c in 32..126 || c in 128..255)
                value.append(c.toChar())
            }
        }

        fun receive(started: (Int, Boolean) -> Unit, output: OutputStream) {
            var status: Int
            do {
                val fields = line().split(' ', limit = 3)
                require(fields[0] == "HTTP/1.1" || fields[0] == "HTTP/1.0")
                require(fields[1].length == 3 && fields[1].all { it in '0'..'9' })
                status = fields[1].toInt()
                require(status in 100..599)
                if (status == 101) break
                if (status < 200) while (line().isNotEmpty()) owner.ensureActive()
            } while (status < 200)
            usage?.status = status
            if (status != 200) {
                owner.ensureActive()
                started(status, false)
                return
            }
            var length: Long? = null
            var chunked = false
            var media: String? = null
            while (true) {
                val field = line()
                if (field.isEmpty()) break
                val name = field.substringBefore(':')
                require(':' in field && name.isNotEmpty() && name.all { it.code in 33..126 })
                val value = field.substringAfter(':').trim()
                when (name.lowercase()) {
                    "content-length" -> {
                        require(!chunked && length == null && value.all { it in '0'..'9' })
                        length = value.toLong()
                    }
                    "transfer-encoding" -> {
                        require(!chunked && length == null && value.equals("chunked", true))
                        chunked = true
                    }
                    "content-encoding" -> require(value.equals("identity", true))
                    "content-type" -> {
                        require(media == null)
                        media = value.substringBefore(';').trim().lowercase()
                    }
                }
            }
            val sse = media == "text/event-stream"
            if (!sse && media != null && media != "application/json" && media != "text/plain" && !media.endsWith("+json"))
                throw NonModelContent()
            owner.ensureActive()
            // 一些兼容网关将 SSE 标为 text/plain、JSON 或省略类型。先解开 HTTP 分块，
            // 再把真实格式交给桥。只看第一个字段，最多暂存 512 字节，原始数据逐字节保留。
            val prefix = ByteArray(512)
            var size = 0
            var ready = false
            var field = -1
            val markers = listOf("data:", "event:", ":", "id:", "retry:")
            fun announce(events: Boolean) {
                if (ready) return
                ready = true
                started(200, events)
                if (size > 0) output.write(prefix, 0, size)
            }
            if (sse) announce(true)
            val block = ByteArray(16384)
            fun forward(count: Int) {
                var offset = 0
                while (!ready && offset < count) {
                    val byte = block[offset++]
                    prefix[size++] = byte
                    if (field < 0 && byte.toInt().toChar() !in " \t\r\n") field = size - 1
                    if (field >= 0) {
                        val name = String(prefix, field, size - field, Charsets.US_ASCII)
                        if (name in markers) announce(true)
                        else if (markers.none { it.startsWith(name) }) announce(false)
                    }
                    if (size == prefix.size) announce(false)
                }
                if (offset < count) output.write(block, offset, count - offset)
                if (ready) output.flush()
            }
            fun copy(size: Long?) {
                var left = size ?: Long.MAX_VALUE
                while (left > 0) {
                    owner.ensureActive()
                    val count = input.read(block, 0, minOf(left, block.size.toLong()).toInt())
                    if (count < 0 && size == null) break
                    require(count > 0)
                    owner.ensureActive()
                    forward(count)
                    left -= count
                }
            }
            if (!chunked) {
                copy(length)
                announce(false)
                return
            }
            while (true) {
                owner.ensureActive()
                budget = 4096
                val size = line().substringBefore(';').trim()
                require(size.isNotEmpty() && size.all { it in "0123456789abcdefABCDEF" })
                val n = size.toLong(16)
                if (n == 0L) {
                    budget = 65536
                    while (line().isNotEmpty()) owner.ensureActive()
                    announce(false)
                    return
                }
                copy(n)
                require(line().isEmpty())
            }
        }
    }
}
