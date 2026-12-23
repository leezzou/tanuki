package com.tanuki.chat

import com.tanuki.web.DshConnectionState
import com.tanuki.web.DshLiveEvent
import com.tanuki.web.DshTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ModelChannelTest {
    private fun profile(provider: String, base: String?) = JSONObject()
        .put("provider", provider).put("baseUrl", base)
        .put("name", "测试渠道").put("id", "demo").put("model", "model-a")
        .put("apiKey", "fixture-key")

    @Test fun catalogRequestsUseExactlyOneVersionAndOnlyTheProviderHeader() {
        for ((provider, path, expected) in listOf(
            Triple("openai", "/prefix/v1/", "/prefix/v1/models"),
            Triple("openai", "/custom", "/custom/models"),
            Triple("anthropic", "/prefix/v1", "/prefix/v1/models"),
            Triple("anthropic", "/prefix/", "/prefix/v1/models"),
            Triple("google", "/prefix/v1beta/", "/prefix/v1beta/models"),
            Triple("google", "/prefix", "/prefix/v1beta/models")
        )) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val request = FutureTask {
                    server.accept().use { socket ->
                        socket.soTimeout = 4000
                        val lines = socket.getInputStream().bufferedReader().lineSequence()
                            .takeWhile { it.isNotEmpty() }.toList()
                        val body = if (provider == "google") """{"models":[{"name":"models/model-a"}]}"""
                            else """{"data":[{"id":"model-a"},{"id":"fixture-key"}]}"""
                        val reply = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " +
                            body.toByteArray().size + "\r\n\r\n" + body
                        socket.getOutputStream().write(reply.toByteArray())
                        lines
                    }
                }
                thread(isDaemon = true) { request.run() }
                val base = "http://127.0.0.1:" + server.localPort + path
                assertEquals(listOf("model-a"), ModelChannel.models(profile(provider, base)))
                val lines = request.get(5, TimeUnit.SECONDS)
                assertEquals("GET $expected HTTP/1.1", lines.first())
                val header = when (provider) {
                    "anthropic" -> "x-api-key: fixture-key"
                    "google" -> "x-goog-api-key: fixture-key"
                    else -> "authorization: bearer fixture-key"
                }
                assertEquals(listOf(header), lines.filter { it.contains("fixture-key") }.map { it.lowercase() })
            }
        }
    }

    @Test fun dshAnthropicAddsVersionInSdkAndOpenAiKeepsTheConfiguredPrefix() = runBlocking {
        for ((provider, base, expected) in listOf(
            Triple("anthropic", null, "https://api.anthropic.com"),
            Triple("anthropic", "https://example.org/proxy/v1/", "https://example.org/proxy"),
            Triple("anthropic", "https://example.org/proxy", "https://example.org/proxy"),
            Triple("anthropic", "https://v1", "https://v1"),
            Triple("openai", null, "https://api.openai.com/v1"),
            Triple("openai", "https://example.org/proxy/v1", "https://example.org/proxy/v1")
        )) {
            val calls = mutableListOf<String>()
            val transport = object : DshTransport {
                override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
                override suspend fun call(method: String, args: JSONObject): Any? {
                    calls += method
                    when (method) {
                        "credentials/describe" -> return JSONObject().put("DOUYA_DEMO_API_KEY",
                            JSONObject().put("configured", true))
                        "settings/mutate" -> {
                            val value = args.getJSONArray("ops").getJSONObject(0).getJSONObject("value")
                            assertEquals(expected, value.getString("baseURL"))
                            assertEquals(if (provider == "anthropic") "anthropic-messages" else "openai-completions",
                                value.getString("api"))
                            assertFalse(args.toString().contains("fixture-key"))
                        }
                        "credentials/set" -> assertEquals("fixture-key", args.getString("value"))
                    }
                    return null
                }
                override fun live(sessionId: String) = emptyFlow<DshLiveEvent>()
                override fun reset() = Unit
            }
            ModelChannel.applyDsh(transport, profile(provider, base), "local-session", false)
            assertEquals(listOf("credentials/describe", "credentials/unset", "settings/mutate",
                "credentials/set", "session/selectModel"), calls)
        }
    }
}
