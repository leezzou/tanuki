package com.tanuki

import com.tanuki.agents.LocalExtensions
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.SecretVault
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*

/** 仅与组件测试新建的环境通信。配置只在内存中，未启用服务，也未授权任何助手。 */
internal class McpProbeScenario(private val runtime: RuntimeManager) {
    private val tools = LocalExtensions(runtime, object : SecretVault {
        private var data: String? = null
        override fun get(name: String) = data
        override fun put(name: String, value: String) { data = value }
        override fun remove(name: String) { data = null }
    })

    suspend fun checkList(http: Boolean) {
        val list = tools.manage("hubExtLocalList", emptyMap<String, Any>()) as Map<*, *>
        assertEquals(http, list["httpReady"])
        assertEquals(false, list["ready"])
        assertFalse(runtime.hasLiveChild)
    }

    /** 真实受管 Node 读取回环工具列表。若多出一次调用，或客户端尝试执行命令，测试失败。 */
    suspend fun checkLoopback() = coroutineScope {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 25_000
            val path = "/mcp/${UUID.randomUUID()}"
            val create = mapOf("op" to "create", "agents" to emptyList<String>())
            val server = "hubExtLocalServer"
            tools.manage(server, create + mapOf("revision" to 0L, "name" to "test", "http" to true,
                "url" to "http://127.0.0.1:${listener.localPort}$path"))
            tools.manage(server, create + mapOf("revision" to 1L, "name" to "command", "http" to false,
                "command" to "/bin/false", "args" to emptyList<String>()))
            checkList(http = true)
            val probe = mapOf("revision" to 2L, "op" to "probe")
            // 必须按已保存的传输方式准入，不能信任调用方临时传入的 http 标志。
            val denied = runCatching { tools.manage(server, probe + mapOf("name" to "command", "http" to true)) }
            assertTrue(denied.exceptionOrNull() is IllegalArgumentException)
            assertFalse(runtime.hasLiveChild)
            val exchange = async(Dispatchers.IO) {
                for (method in listOf("initialize", "notifications/initialized", "tools/list")) {
                    listener.accept().use { socket ->
                        socket.soTimeout = 4_000
                        val body = request(DataInputStream(socket.getInputStream()), path)
                        check(body.getString("method") == method)
                        val payload = when (method) {
                            "initialize" -> """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}}}"""
                            "tools/list" -> """{"tools":[{"name":"one","inputSchema":{"type":"object"}}]}"""
                            else -> null
                        }
                        val response = if (payload == null) "" else JSONObject().put("jsonrpc", "2.0")
                            .put("id", body.getString("id")).put("result", JSONObject(payload)).toString()
                        val status = if (payload == null) "202 Accepted" else "200 OK"
                        val bytes = response.toByteArray()
                        val headers = "HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().apply { write(headers.toByteArray()); write(bytes); flush() }
                    }
                }
            }
            val result = tools.manage(server, probe + ("name" to "test")) as Map<*, *>
            assertEquals(true, result["ok"])
            assertEquals(1, result["count"])
            exchange.await()
            withTimeout(12_000) { runtime.localAgentCounts.first { it == 0 } }
            checkList(http = true)
        }
    }

    private fun request(input: DataInputStream, path: String): JSONObject {
        val headers = StringBuilder()
        while (!headers.endsWith("\r\n\r\n")) {
            check(headers.length < 4_096)
            headers.append(input.readUnsignedByte().toChar())
        }
        val lines = headers.split("\r\n")
        check(lines.first() == "POST $path HTTP/1.1")
        val length = lines.single { it.startsWith("Content-Length:", ignoreCase = true) }
            .substringAfter(':').trim().toInt()
        check(length in 1..4_096)
        return JSONObject(ByteArray(length).also { input.readFully(it) }.decodeToString())
    }
}
