package com.tanuki.chat

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets.US_ASCII
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class KeyTransportTest {
    private val model = "selected"
    private val payload = """{"model":"selected","stream":true,"messages":[]}""".toByteArray()

    // 官方域名只参与纯路径运算。所有真实 HTTP 都使用本测试临时创建的回环端口。
    @Test fun pinsProtocolAndPrefix() {
        fun url(provider: String, protocol: String, base: String = "", id: String = model, stream: Boolean = true) =
            KeyTransport.destination(provider, base, id, protocol, stream).toASCIIString()
        assertEquals("https://api.openai.com/v1/chat/completions", url("openai", "chat"))
        assertEquals("https://api.openai.com/v1/responses", url("openai", "responses", "https://api.openai.com/"))
        val pinned = "https://proxy.invalid/team/v1/responses"
        assertEquals(pinned, url("openai", "responses", "$pinned/"))
        assertThrows(IllegalArgumentException::class.java) { url("openai", "chat", pinned) }
        assertEquals("https://proxy.invalid/team/chat/completions", url("openai", "chat", "https://proxy.invalid/team"))
        assertEquals("https://proxy.invalid/team/v1/chat/completions",
            url("openai", "chat", "https://proxy.invalid/team/v1/chat/completions/"))
        for (base in listOf("", "https://api.deepseek.com", "https://API.DEEPSEEK.COM:443/v1/")) {
            val root = if (base.endsWith("443/v1/")) "https://API.DEEPSEEK.COM:443" else "https://api.deepseek.com"
            assertEquals("$root/v1/chat/completions", url("deepseek", "chat", base))
            assertEquals("$root/v1/responses", url("deepseek", "responses", base))
            assertEquals("$root/anthropic/v1/messages", url("deepseek", "messages", base))
        }
        assertEquals("https://api.anthropic.com/v1/messages", url("anthropic", "messages"))
        assertEquals("https://gate.invalid/x/v1/messages", url("anthropic", "messages", "https://gate.invalid/x/v1"))
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse",
            url("google", "gemini"))
        assertEquals("https://gate.invalid/root/v1beta/tunedModels/a:generateContent",
            url("google", "gemini", "https://gate.invalid/root/v1beta", "tunedModels/a", false))
        assertEquals("https://openrouter.ai/api/v1/chat/completions", url("openrouter", "chat"))
        assertEquals("https://api.groq.com/openai/v1/chat/completions", url("groq", "chat"))
        assertEquals("https://api.mistral.ai/v1/chat/completions", url("mistral", "chat"))
        for ((provider, protocol) in listOf("openai" to "messages", "deepseek" to "gemini",
            "openrouter" to "responses", "groq" to "gemini", "mistral" to "messages",
            "anthropic" to "chat", "google" to "messages", "deepseek-login" to "messages", "plan" to "responses")) {
            assertThrows(IllegalArgumentException::class.java) { url(provider, protocol) }
        }
        for (provider in listOf("deepseek", "openai")) {
            val host = "api.$provider.com"
            for (base in listOf("https://$host.invalid/v1", "https://$host:8443/v1",
                "https://$host/team/v1", "http://127.0.0.1/v1")) {
                assertThrows(IllegalArgumentException::class.java) { url(provider, "responses", base) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            url("deepseek", "messages", "https://api.deepseek.com/proxy/v1")
        }
        for (base in listOf("https://p.invalid/a/../team", "https://p.invalid/a/%2e%2e/team",
            "https://p.invalid/a/%2Fteam", "https://p.invalid/v1?token=fixture", "https://user@p.invalid/v1",
            "https://p.invalid/v1#bad", "http://p.invalid/v1")) {
            assertTrue(runCatching { url("openai","chat",base) }.isFailure)
        }
    }

    @Test fun geminiCatalogAndGenerationShareOneVersionAndKeepTheProxyPrefix() {
        for (prefix in listOf("https://gate.invalid/team", "https://generativelanguage.googleapis.com", "https://v1")) {
            for (suffix in listOf("", "/v1", "/v1/", "/v1/models", "/v1beta", "/v1beta/models/")) {
                val base = prefix + suffix
                assertEquals("$prefix/v1beta/models", ModelChannel.catalogUrl(profile(base, "google")))
                assertEquals("$prefix/v1beta/models/$model:streamGenerateContent?alt=sse",
                    KeyTransport.destination("google", base, model, "gemini", true).toASCIIString())
            }
        }
        assertEquals("https://gate.invalid/v1/tenant/v1beta/models",
            ModelChannel.catalogUrl(profile("https://gate.invalid/v1/tenant/v1", "google")))
    }

    private fun profile(base: String, provider: String = "openai", noAuth: Boolean = false) = JSONObject()
        .put("provider", provider).put("baseUrl", base).put("model", "other")
        .put("models", JSONArray(listOf("other", model))).put("noAuth", noAuth)
        .put("apiKey", if (noAuth) null else "fixture-only")

    private class Request(val start: String, val headers: Map<String,String>, val bytes: ByteArray)

    private fun request(socket: Socket): Request {
        val input = socket.getInputStream()
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            val c = input.read()
            check(c >= 0 && header.length < 16384)
            header.append(c.toChar())
        }
        val lines = header.toString().trimEnd().split("\r\n")
        val fields = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val bytes = ByteArray(fields.getValue("content-length").toInt())
        java.io.DataInputStream(input).readFully(bytes)
        return Request(lines.first(), fields, bytes)
    }

    private fun server() = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5000 }
    private val ServerSocket.base get() = "http://127.0.0.1:$localPort/team/v1"

    private suspend fun exchange(
        protocol: String = "chat", noAuth: Boolean = false, body: ByteArray = payload,
        reply: String = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}",
        expected: Pair<Int,Boolean> = 200 to false, content: String = "{}"
    ): Request = coroutineScope {
        server().use { listener ->
            val incoming = async(Dispatchers.IO) {
                listener.accept().use { socket ->
                    socket.soTimeout = 3000
                    request(socket).also { socket.getOutputStream().write(reply.toByteArray(US_ASCII)) }
                }
            }
            val started = mutableListOf<Pair<Int,Boolean>>()
            val out = ByteArrayOutputStream()
            KeyTransport.stream(profile(listener.base, "magpie", noAuth), model, protocol, true, body,
                { status, sse -> started.add(status to sse) }, out)
            assertEquals(listOf(expected), started)
            assertEquals(content, out.toString("UTF-8"))
            incoming.await()
        }
    }

    @Test fun sendsOnlyFixedHeadersAndExactBytes() = runBlocking {
        for ((protocol, suffix) in mapOf("chat" to "/v1/chat/completions", "responses" to "/v1/responses",
            "messages" to "/v1/messages", "gemini" to "/v1beta/models/selected:streamGenerateContent?alt=sse")) {
            val body = if (protocol == "gemini") """{"contents":[]}""".toByteArray() else payload
            for (noAuth in listOf(true, false)) {
                val request = exchange(protocol, noAuth, body)
                assertEquals("POST /team$suffix HTTP/1.1", request.start)
                assertArrayEquals(body, request.bytes)
                val key = if (noAuth) null else "fixture-only"
                assertEquals(if (protocol == "messages") key else null, request.headers["x-api-key"])
                assertEquals(if (protocol == "gemini") key else null, request.headers["x-goog-api-key"])
                assertEquals(if (!noAuth && protocol in setOf("chat", "responses")) "Bearer $key" else null,
                    request.headers["authorization"])
                assertEquals(if (protocol == "messages") "2023-06-01" else null, request.headers["anthropic-version"])
                assertNull(request.headers["cookie"])
                assertEquals("identity", request.headers["accept-encoding"])
                assertEquals("application/json", request.headers["content-type"])
            }
        }
    }

    @Test fun messagesBetaFollowsTheToolBlockAndNeverCallerTextOrHeaders() = runBlocking {
        fun frame(content: String) =
            """{"model":"$model","anthropic-beta":"untrusted","messages":[{"role":"update","content":[$content]}]}""".toByteArray()
        val block = """{"type":"tool_addition","tool":{"type":"tool_reference","name":"Read"}}"""
        val original = frame(block)
        val request = exchange("messages", body = original)
        assertEquals("mid-conversation-tool-changes-2026-07-01", request.headers["anthropic-beta"])
        assertArrayEquals(original, request.bytes)
        assertNull(exchange("chat", body = original).headers["anthropic-beta"])
        val nested = frame("""{"type":"text","text":"tool_addition","extra":$block}""")
        assertNull(exchange("messages", body = nested).headers["anthropic-beta"])
    }

    @Test fun checksTopLevelOnlyWithoutRewriting() = runBlocking {
        val bytes = """{"messages":[{"model":"other","models":[{"value":"} ] \" } {"}]}],"m\u006fdel":"selec\u0074ed"}"""
            .toByteArray()
        assertArrayEquals(bytes, exchange(body = bytes).bytes)
    }

    @Test fun rejectsUnknownOrChangedBillingBeforeOpeningSocket() = runBlocking<Unit> {
        server().use { listener ->
            val row = profile(listener.base)
            suspend fun denied(data: ByteArray, profile: JSONObject = row, protocol: String = "chat", id: String = model) {
                val failure = runCatching {
                    withTimeout(1800) {
                        KeyTransport.stream(profile, id, protocol, true, data, { _, _ -> fail("unexpected") }, ByteArrayOutputStream())
                    }
                }.exceptionOrNull()
                assertTrue(failure is IllegalArgumentException && !failure.toString().contains("fixture"))
            }
            for (body in listOf("{}", """{"model":"other"}""", """{"model":"selected","models":[]}""",
                """{"model":"selected","m\u006fdels":null}""", """{"model":"selected","model":"selected"}""",
                """{"model":true}""", """{"model":["selected"]}""", """{"message":{"model":"selected"}}""",
                """{"model":"selected","Models":[]}""", """{"model":"selected","extra":unsafe}""",
                """{"model":"selected"} {"model":"other"}""")) denied(body.toByteArray())
            denied("""{"model":"other"}""".toByteArray(), protocol = "gemini", profile = profile(listener.base,"magpie"))
            denied(payload, profile(listener.base).put("enabled", false))
            denied(payload, profile(listener.base).put("account", true))
            denied(payload, profile(listener.base).put("apiKey", "fixture\r\nOther: injected"))
            denied(payload, profile(listener.base).put("apiKey", ""))
            denied(payload, profile(listener.base).put("models", JSONArray(listOf("other"))))
            denied(payload, protocol = "responses")
            denied(payload, id = "../fixture")
            denied(ByteArray(12 * 1024 * 1024 + 1))
            listener.soTimeout = 100
            assertThrows(java.net.SocketTimeoutException::class.java) { listener.accept().close() }
        }
    }

    @Test fun passesOnlyHttpCodeIncludingRedirectsAndNeverRetries() = runBlocking<Unit> {
        server().use { destination ->
            for (code in listOf(201, 302, 307, 308, 401, 403, 408, 429, 503)) {
                exchange(reply = "HTTP/1.1 $code No\r\nLocation: ${destination.base}\r\nRetry-After: 0\r\n" +
                    "Content-Type: text/event-stream\r\nContent-Length: 7\r\n\r\nprivate",
                    expected = code to false, content = "")
            }
            destination.soTimeout = 100
            assertThrows(java.net.SocketTimeoutException::class.java) { destination.accept().close() }
        }
    }

    @Test fun streamsFirstFrameBeforeCompletionAndClosesOnCancellation() = runBlocking {
        // 固定长度和分块响应都可能在读取时卡住。取消必须实际释放对端连接。
        for (framing in listOf("", "Content-Length: 1024\r\n", "Transfer-Encoding: chunked\r\n")) {
            server().use { listener ->
                val submitted = CompletableDeferred<Unit>()
                val flushed = CompletableDeferred<Unit>()
                val started = mutableListOf<Pair<Int, Boolean>>()
                val target = object : OutputStream() {
                    val bytes = ByteArrayOutputStream()
                    override fun write(b: Int) = bytes.write(b)
                    override fun flush() { if (bytes.size() == 1) flushed.complete(Unit) }
                }
                val released = async(Dispatchers.IO) {
                    listener.accept().use { socket ->
                        socket.soTimeout = 5000
                        request(socket)
                        if (framing.isNotEmpty()) {
                            val first = if (framing.startsWith("Transfer")) "1\r\nx\r\n" else "x"
                            socket.getOutputStream().write(("HTTP/1.1 200 OK\r\n$framing" +
                                "Content-Type: TEXT/EVENT-STREAM; charset=utf-8\r\n\r\n$first").toByteArray(US_ASCII))
                        }
                        submitted.complete(Unit)
                        try { socket.getInputStream().read() == -1 } catch (_: SocketException) { true }
                    }
                }
                val pending = async {
                    KeyTransport.stream(profile(listener.base), model, "chat", true, payload,
                        { code, sse -> started.add(code to sse) }, target)
                }
                withTimeout(5000) {
                    submitted.await()
                    if (framing.isNotEmpty()) flushed.await()
                }
                withTimeout(1800) {
                    pending.cancelAndJoin()
                    assertTrue(released.await())
                }
                assertTrue(pending.isCancelled)
                assertEquals(if (framing.isEmpty()) emptyList() else listOf(200 to true), started)
            }
        }
    }

    @Test fun supportsChunkedSseAndJsonUntilEof() = runBlocking {
        exchange(reply = "HTTP/1.1 103 Early Hints\r\n\r\nHTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
            "Transfer-Encoding: chunked\r\n\r\n6;ext=1\r\ndata: \r\n4\r\nok\n\n\r\n0\r\nX-Ignore: body\r\n\r\n",
            expected = 200 to true, content = "data: ok\n\n")
        exchange(reply = "HTTP/1.0 200 OK\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n{}")
        exchange(reply = "HTTP/1.0 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\n\r\n{}")
        Unit
    }

    @Test fun recognizesStreamFramesAcrossHttpChunksWhenGatewayLabelsThemAsPlainText() = runBlocking {
        for (type in listOf("Content-Type: text/plain; charset=utf-8\r\n", "", "Content-Type: application/json\r\n")) {
            for (prefix in listOf("data: ", "event: error\n", ": comment\n\n", "id: x\n", "retry: 100\n")) {
                val body = "\r\n" + prefix + "{}\n\n"
                // HTTP 分块边界和 SSE 字段无关。标识之前不可提前上报 JSON，标识字节也不能丢。
                val chunks = body.map { "1\r\n$it\r\n" }.joinToString("")
                exchange(reply = "HTTP/1.1 200 OK\r\n" + type + "Transfer-Encoding: chunked\r\n\r\n" +
                    chunks + "0\r\n\r\n", expected = 200 to true, content = body)
            }
            for (body in listOf("", "  \n{}", "[]", "{\"text\":\"data: x\"}", "demo")) {
                exchange(reply = "HTTP/1.1 200 OK\r\n" + type + "Content-Length: ${body.length}\r\n\r\n" + body,
                    expected = 200 to false, content = body)
            }
        }
    }

    @Test fun noReplayOnDisconnectOrAmbiguousFraming() = runBlocking {
        for (partial in listOf("", "HTTP/1.1 200 OK\r\nContent-Length: 29\r\n\r\nfixture",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nabc",
            "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\n\r\nfixture")) {
            server().use { listener ->
                val peer = async(Dispatchers.IO) {
                    listener.accept().use {
                        request(it)
                        it.getOutputStream().write(partial.toByteArray(US_ASCII))
                    }
                }
                val failure = runCatching {
                    KeyTransport.stream(profile(listener.base), model, "chat", true, payload, { _, _ -> }, ByteArrayOutputStream())
                }.exceptionOrNull()
                peer.await()
                assertTrue(failure is IOException && !failure.toString().contains("fixture"))
                listener.soTimeout = 100
                assertThrows(java.net.SocketTimeoutException::class.java) { listener.accept().close() }
            }
        }
    }
}
