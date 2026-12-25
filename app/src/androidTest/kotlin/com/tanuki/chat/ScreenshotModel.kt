package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Responses 走正式宿主通道，其他两种协议监听独立回环端口。没有真实账号、外部地址或降级路径。 */
internal class ScreenshotModel(private val flow: ScreenshotProtocol) : PlanApi, AutoCloseable {
    private val key = UUID.randomUUID().toString()
    private val vault = object : SecretVault {
        private val data = ConcurrentHashMap<String, String>()
        override fun get(name: String) = data[name]
        override fun put(name: String, value: String) { data[name] = value }
        override fun remove(name: String) { data.remove(name) }
    }
    val profiles = AccountProfiles(vault)
    private val server = if (flow.protocol == "responses") null
        else ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))

    fun broker() = PlanBroker(vault, this)

    fun bind(scope: CoroutineScope, program: AgentProgram): ChannelBinding {
        val visible = listOf(program.name)
        val id = if (server == null) {
            val id = "plan-" + UUID.randomUUID().toString().replace("-", "")
            val grant = JSONObject().put("access_token", key).put("refresh_token", "fixture-refresh")
                .put("expires_in", 3600).put("token_type", "Bearer").put("scope", "resource.invoke $PLAN_USE")
            PlanRegistration("oaiapp_fixture", "synthetic")
                .withTokens(grant, System.currentTimeMillis() / 1000, rotating = false).write(vault, id)
            profiles.plan(id, mapOf(flow.model to "合成截图"), renewed = true)
            profiles.changeAccess(id, mapOf("visible" to visible))
            id
        } else {
            scope.launch(Dispatchers.IO) { serve(server) }
            profiles.save(mapOf(
                "name" to "合成截图", "provider" to if (flow.protocol == "gemini") "google" else "openai",
                "baseUrl" to "http://127.0.0.1:" + server.localPort + "/v1", "apiKey" to key,
                "model" to flow.model, "models" to listOf(flow.model), "agents" to emptyList<String>(),
                "visible" to visible,
            ))
        }
        check(ChannelAccess.visible(profiles.get(id)) == visible)
        val row = profiles.launchOptions().single()
        check(row["id"] == id && key !in row.toString())
        val link = profiles.bindChoice(program, AgentModelChoice(id, row["revision"] as String, flow.model))
        check(link.hosted == (server == null) && link.plan == link.hosted)
        check(!link.config().has("apiKey"))
        return link
    }

    override fun exchange(form: Map<String, String>): JSONObject = error("不做真实登录")
    override fun keys(): JSONObject = error("不请求外部签名密钥")
    override fun list(token: String): JSONObject = error("仅使用固定测试模型")
    override fun revoke(form: Map<String, String>) = error("无外部令牌")

    override suspend fun stream(token: String, payload: ByteArray, started: () -> Unit, output: OutputStream) {
        check(server == null && token == key)
        val response = answer(payload)
        started()
        output.write(response)
        output.flush()
    }

    private fun answer(data: ByteArray): ByteArray {
        val request = data.toString(Charsets.UTF_8)
        check(key !in request)
        return flow.next(JSONObject(request)).toByteArray()
    }

    private fun DataInputStream.header(): String = buildString {
        while (length < 4096) {
            val c = readUnsignedByte()
            if (c == 13) {
                check(readUnsignedByte() == 10)
                return@buildString
            }
            check(c in 32..126)
            append(c.toChar())
        }
        error("回环请求头过长")
    }

    private fun serve(listener: ServerSocket) {
        val google = flow.protocol == "gemini"
        val path = if (google) "/v1beta/models/" + flow.model + ":streamGenerateContent?alt=sse"
            else "/v1/chat/completions"
        while (!listener.isClosed) {
            val client = try { listener.accept() } catch (ex: java.net.SocketException) {
                if (listener.isClosed) return else throw ex
            }
            client.use {
                it.soTimeout = 10_000
                val input = DataInputStream(it.getInputStream().buffered())
                check(input.header() == "POST $path HTTP/1.1")
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = input.header()
                    if (line.isEmpty()) break
                    check(headers.size < 32)
                    check(headers.put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim()) == null)
                }
                check(headers["host"] == "127.0.0.1:" + listener.localPort)
                check(if (google) headers["x-goog-api-key"] == key else headers["authorization"] == "Bearer $key")
                check(headers["content-type"] == "application/json" && "transfer-encoding" !in headers)
                val count = headers.getValue("content-length").toInt()
                check(count in 1..(8 * 1024 * 1024))
                val response = answer(ByteArray(count).also(input::readFully))
                val sink = it.getOutputStream()
                sink.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n" +
                    "Content-Length: " + response.size + "\r\n\r\n").toByteArray())
                sink.write(response)
                sink.flush()
            }
        }
    }

    override fun close() { server?.close() }
}
