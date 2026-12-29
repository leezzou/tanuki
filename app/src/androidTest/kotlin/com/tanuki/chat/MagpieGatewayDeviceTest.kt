package com.tanuki.chat

import android.net.LocalSocket
import android.net.LocalSocketAddress
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 真实 Android UID、单次票据、APK 内 Go 进程、HTTP 流。仅允许临时内存账号和本机回环。 */
class MagpieGatewayDeviceTest {
    private val model = "fixture/second"
    private val secret = "synthetic-call-only"
    private val vault = object : SecretVault {
        val memory = ConcurrentHashMap<String, String>()
        override fun get(name: String) = memory[name]
        override fun put(name: String, value: String) { memory[name] = value }
        override fun remove(name: String) { memory.remove(name) }
    }

    private fun isolated() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".rewrite.workspacecheck"))
    }

    private fun send(grant: JSONObject, protocol: String, content: String): String {
        val body = content.toByteArray()
        assertFalse(grant.toString().contains(secret))
        assertFalse(grant.has("apiKey") || grant.has("baseUrl"))
        assertEquals(1, grant.getInt("core"))
        return LocalSocket().use { client ->
            client.connect(LocalSocketAddress(grant.getString("address"), LocalSocketAddress.Namespace.ABSTRACT))
            client.soTimeout = 25_000
            val request = "key " + grant.getString("ticket") + " $protocol true " + body.size + "\n"
            client.outputStream.write(request.toByteArray())
            client.outputStream.write(body)
            client.outputStream.flush()
            client.inputStream.bufferedReader().readText()
        }
    }

    @Test fun twoAgentsAndOneKey() = runBlocking(Dispatchers.IO) {
        isolated()
        val profiles = AccountProfiles(vault)
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 25_000
            val profile = profiles.save(mapOf(
                "provider" to "openai", "model" to "fixture/first", "name" to "合成渠道",
                "models" to listOf("fixture/first", model), "apiKey" to secret,
                "baseUrl" to "http://127.0.0.1:" + server.localPort + "/tenant/v1/chat/completions",
                "agents" to listOf("CODEX", "CLAUDE")
            ))
            check(profiles.binding(AgentProgram.GEMINI) == null)
            for ((agent, source) in listOf(AgentProgram.CODEX to "responses", AgentProgram.CLAUDE to "messages")) {
                profiles.assign(agent, profile, model)
                val binding = requireNotNull(profiles.binding(agent))
                val permit = binding.authorize(profiles)
                val body = JSONObject().put("model", model).put("stream", true)
                if (source == "responses") body.put("input", "测试")
                else body.put("max_tokens", 128).put("messages", org.json.JSONArray()
                    .put(JSONObject().put("role", "user").put("content", "测试")))
                val expected = if (source == "messages") 403 else 200
                val receiver = async {
                    server.accept().use { socket ->
                        socket.soTimeout = 12_000
                        val bytes = socket.getInputStream().buffered()
                        fun line(): String = buildString {
                            while (true) {
                                val c = bytes.read()
                                require(c >= 0 && length <= 4096)
                                if (c == 10) break
                                if (c != 13) append(c.toChar())
                            }
                        }
                        check(line() == "POST /tenant/v1/chat/completions HTTP/1.1")
                        val headers = generateSequence { line().ifEmpty { null } }.associate {
                            it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
                        }
                        check(headers["authorization"] == "Bearer $secret")
                        val data = ByteArray(headers.getValue("content-length").toInt())
                        java.io.DataInputStream(bytes).readFully(data)
                        val outgoing = JSONObject(data.decodeToString())
                        check(outgoing.getString("model") == model && outgoing.getBoolean("stream"))
                        check(outgoing.getJSONArray("messages").getJSONObject(0).getString("content") == "测试")
                        check(!data.decodeToString().contains(secret))
                        val content = if (expected == 200) "data: [DONE]\n\n" else "upstream-private-denial"
                        val text = "HTTP/1.1 $expected Test\r\nContent-Length: " + content.length +
                            "\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n$content"
                        socket.getOutputStream().write(text.toByteArray())
                    }
                }
                val result = send(permit, source, body.toString())
                receiver.await()
                assertEquals(if (expected == 200) "+200 chat sse\ndata: [DONE]\n\n" else "+403 chat json\n", result)
                assertEquals("403L\n", send(permit, source, body.toString()))
                val altered = binding.authorize(profiles)
                assertEquals("422L\n", send(altered, source, body.put("model", "fixture/first").toString()))
                val stale = binding.authorize(profiles)
                profiles.changeAccess(profile, mapOf("enabled" to false))
                assertEquals("403L\n", send(stale, source, body.put("model", model).toString()))
                profiles.changeAccess(profile, mapOf("enabled" to true))
            }
        }
    }
}
