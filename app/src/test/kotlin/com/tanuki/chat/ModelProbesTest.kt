package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 合成密钥、合成账号和本机回环。没有安装 Agent，也不接触外部服务。 */
class ModelProbesTest {
    private val vault = InMemoryPlanVault()
    private val store = AccountProfiles(vault)
    private val model = "example/second"
    private fun profile(base: String, noAuth: Boolean = false): String = store.saveFromEditor(mapOf(
        "name" to "测试", "provider" to "openai", "baseUrl" to base,
        "apiKey" to if (noAuth) "" else "key-fixture", "noAuth" to noAuth,
        "model" to "first", "models" to listOf("first", model),
        "agents" to emptyList<String>(), "visible" to emptyList<String>()
    ), false)

    private fun fields(id: String, agent: String = ""): Frame {
        val row = store.get(id)
        return mapOf("id" to "", "lookup" to "once", "scope" to "phone", "profileId" to id,
            "revision" to row.getString("revision"), "editRevision" to ChannelAccess.editRevision(row),
            "model" to model, "agent" to agent, "confirmed" to true)
    }

    private fun server() = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 4000 }
    private val ServerSocket.base get() = "http://127.0.0.1:$localPort/proxy/v1"
    private fun inspect(socket: Socket, noAuth: Boolean) {
        socket.soTimeout = 4000
        val input = DataInputStream(socket.getInputStream())
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            val c = input.read()
            check(c >= 0 && header.length < 8192)
            header.append(c.toChar())
        }
        assertTrue(header.startsWith("POST /proxy/v1/chat/completions HTTP/1.1"))
        assertEquals(!noAuth, "Authorization: Bearer key-fixture" in header)
        val length = header.lines().single { it.startsWith("Content-Length:", true) }.substringAfter(':').trim().toInt()
        val payload = JSONObject(String(ByteArray(length).also(input::readFully)))
        assertEquals(model, payload.getString("model"))
        assertEquals(1, payload.getJSONArray("messages").length())
        assertEquals("Reply with OK only.", payload.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertFalse(payload.has("tools"))
    }

    private fun probes() = ModelProbes(store, { error("不得调用账号服务") }, prepare = { mode, id, from, stream, bytes ->
        assertEquals("chat", mode)
        assertEquals(model, id)
        MagpieCodec.Wire(from, stream, bytes)
    })

    private fun roundTrip(code: Int, content: String, body: String, noAuth: Boolean = false) = runBlocking {
        server().use { listener ->
            val id = profile(listener.base, noAuth)
            val check = ModelProbePick.read(fields(id))
            val sent = async(Dispatchers.IO) {
                listener.accept().use { socket ->
                    inspect(socket, noAuth)
                    val message = "HTTP/1.1 $code Test\r\nContent-Type: $content\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body"
                    socket.getOutputStream().write(message.toByteArray())
                }
            }
            val result = withTimeout(6000) { probes().test(check) { true } }
            sent.await()
            assertFalse(result.toString().contains("key-fixture") || result.toString().contains("private-body"))
            assertNull(store.binding(AgentProgram.CODEX))
            assertTrue(store.get(id).getJSONArray("visible").length() == 0)
            assertEquals("first", store.get(id).getString("model"))
            result
        }
    }

    @Test fun onlyRealTextSucceedsAndNothingIsAssignedToAnAgent() {
        val sse = """data: {"choices":[{"delta":{"content":"private-body"}}]}

data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

data: [DONE]

"""
        assertEquals(true, roundTrip(200, "text/event-stream", sse)["ok"])
        assertEquals(true, roundTrip(200, "text/plain", sse)["ok"])
        val body = """{"choices":[{"message":{"role":"assistant","content":"private-body"}}]}"""
        assertEquals(true, roundTrip(200, "application/json", body, true)["ok"])
        assertEquals(false, roundTrip(200, "application/json", "{}")["ok"])
        assertEquals(false, roundTrip(200, "text/event-stream", sse.substringBefore("\n\n"))["ok"])
        assertTrue("网页" in roundTrip(200, "text/html", "<html>private-body</html>")["message"].toString())
        for (status in listOf(302, 401, 403, 404, 429, 502)) {
            val result = roundTrip(status, "application/json", "private-body")
            assertEquals(false, result["ok"])
            assertTrue(status.toString() in result["message"].toString())
        }
    }

    @Test fun rejectsUnconfirmedStaleRemoteOrTamperedRequestsBeforePreparing() = runBlocking {
        val id = profile("https://example.invalid/v1")
        val args = fields(id)
        for (patch in listOf(mapOf("confirmed" to false), mapOf("body" to "extra"), mapOf("url" to "other"))) {
            assertThrows(IllegalArgumentException::class.java) { ModelProbePick.read(args + patch) }
        }
        val service = ModelProbes(store, { error("无账号") }, prepare = { _, _, _, _, _ -> fail("不应转换"); error("") })
        val current = ModelProbePick.read(args)
        assertEquals(false, service.test(current) { false }["ok"])
        for (patch in listOf("revision" to "old", "editRevision" to "old", "model" to "unknown", "agent" to "DSH")) {
            assertEquals(false, service.test(ModelProbePick.read(args + patch)) { true }["ok"])
        }
        store.changeAccess(id, mapOf("enabled" to false))
        assertEquals(false, service.test(current) { true }["ok"])
    }

    @Test fun cancellingOrRevokingAccessClosesTheConnectionAndNoOtherTestCanSlipIn() = runBlocking {
        for (revoke in listOf(false, true)) server().use { listener ->
            val id = profile(listener.base)
            val check = ModelProbePick.read(fields(id))
            val service = probes()
            val arrived = CompletableDeferred<Unit>()
            val done = async(Dispatchers.IO) {
                listener.accept().use { socket ->
                    inspect(socket, false)
                    arrived.complete(Unit)
                    socket.getInputStream().read()
                }
            }
            val task = async { service.test(check) { true } }
            withTimeout(5000) { arrived.await() }
            assertEquals(false, service.test(check) { true }["ok"])
            service.cancel("unrelated")
            assertTrue(task.isActive)
            if (revoke) store.changeAccess(id, mapOf("enabled" to false)) else service.cancel("once")
            val result = withTimeout(3000) { task.await() }
            assertEquals(false, result["ok"])
            assertTrue((if (revoke) "权限" else "取消") in result["message"].toString())
            assertEquals(-1, withTimeout(3000) { done.await() })
        }
    }

    @Test fun conversionTimeoutAndFailureAreLocalAndNoFallbackCanBeSent() = runBlocking {
        val pick = ModelProbePick.read(fields(profile("https://example.invalid/v1")))
        val hanging = ModelProbes(store, { error("无账号") }, timeout = 150, prepare = { _,_,_,_,_ -> awaitCancellation() })
        assertTrue("超时" in hanging.test(pick) { true }["message"].toString())
        val failed = ModelProbes(store, { error("无账号") }, prepare = { _,_,_,_,_ -> error("private-body") })
        val message = failed.test(pick) { true }["message"].toString()
        assertTrue("转换失败" in message && "private-body" !in message)
    }

    @Test fun checksOwnershipAgainAfterConversionBeforeOpeningTheSocket() = runBlocking {
        server().use { listener ->
            val pick = ModelProbePick.read(fields(profile(listener.base)))
            var owner = true
            val service = ModelProbes(store, { error("无账号") }, prepare = { _,_,from,stream,bytes ->
                owner = false
                MagpieCodec.Wire(from, stream, bytes)
            })
            val result = withTimeout(2000) { service.test(pick) { owner } }
            assertEquals(false, result["ok"])
            listener.soTimeout = 150
            assertThrows(java.net.SocketTimeoutException::class.java) { listener.accept().close() }
            Unit
        }
    }

    @Test fun transportSentinelNeverReplacesProtocolCompletion() {
        fun reply(protocol: String, vararg records: String) = ProbeReply().apply {
            for (entry in records) write("data: $entry\n\n".toByteArray())
        }.check(protocol, true)
        val deltas = listOf(
            Triple("responses", """{"type":"response.output_text.delta","delta":"ok"}""",
                """{"type":"response.completed"}"""),
            Triple("messages", """{"type":"content_block_delta","delta":{"type":"text_delta","text":"ok"}}""",
                """{"type":"message_stop"}"""),
            Triple("chat", """{"choices":[{"delta":{"content":"ok"}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"stop"}]}"""),
            Triple("gemini", """{"candidates":[{"content":{"parts":[{"text":"ok"}]}}]}""",
                """{"candidates":[{"finishReason":"STOP"}]}""")
        )
        for ((protocol, delta, complete) in deltas) {
            assertEquals(protocol, ProbeReply.State.ERROR, reply(protocol, delta, "[DONE]"))
            assertEquals(protocol, ProbeReply.State.ERROR, reply(protocol, delta, "[DONE]", complete))
            assertEquals(protocol, ProbeReply.State.OK, reply(protocol, delta, complete, "[DONE]"))
            assertEquals(protocol, ProbeReply.State.OK, reply(protocol, delta, complete))
        }
    }

    @Test fun probesRejectTruncationAndRefusalDespiteText() {
        fun rejected(protocol: String, delta: String, ending: String) {
            val result = ProbeReply().apply {
                write("data: $delta\n\ndata: $ending\n\ndata: [DONE]\n\n".toByteArray())
            }.check(protocol, true)
            assertEquals(protocol, ProbeReply.State.ERROR, result)
        }
        rejected("responses", """{"type":"response.output_text.delta","delta":"a"}""",
            """{"type":"response.output_item.done","status":"completed"}""")
        rejected("messages", """{"type":"content_block_delta","delta":{"type":"text_delta","text":"ok"}}""",
            """{"type":"message_stop","stop_reason":"refusal"}""")
        rejected("gemini", """{"candidates":[{"content":{"parts":[{"text":"a"}]}}]}""",
            """{"candidates":[{"finishReason":"STOP","safetyRatings":[{"blocked":true}]}]}""")
        rejected("chat", """{"choices":[{"delta":{"content":"partial"}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"length"}]}""")
    }

    @Test fun recognizesOnlyAssistantTextForEachWireProtocol() {
        fun answer(protocol: String, body: String, events: Boolean = false) = ProbeReply().apply {
            write(body.toByteArray())
        }.check(protocol, events)
        val ok = ProbeReply.State.OK
        assertEquals(ok, answer("messages", """{"role":"assistant","content":[{"type":"text","text":"ok"}]}"""))
        assertEquals(ok, answer("responses", """{"output":[{"role":"assistant","content":[{"type":"output_text","text":"yes"}]}]}"""))
        assertEquals(ok, answer("gemini", """{"candidates":[{"content":{"role":"model","parts":[{"text":"yes"}]}}]}"""))
        assertNotEquals(ok, answer("gemini", """{"candidates":[{"content":{"parts":[{"thought":true,"text":"yes"}]}}]}"""))
        assertNotEquals(ok, answer("chat", """{"choices":[{"message":{"role":"user","content":"yes"}}]}"""))
        assertNotEquals(ok, answer("chat", """{"choices":[{"delta":{"reasoning_content":"ok"}}]}"""))
        assertNotEquals(ok, answer("messages", """{"role":"assistant","content":[{"type":"thinking","text":"yes"}]}"""))
        assertNotEquals(ok, answer("responses", """data: {"type":"response.output_text.delta","delta":"ok"}

data: {"type":"response.failed"}""", true))
    }

    @Test fun hostedAccountsRequireTheirOwnAssignedAssistantAndExistingAuthorization() = runBlocking {
        var count = 0
        var expired = false
        val plan = object : PlanApi {
            override fun exchange(form: Map<String, String>) = error("无续期")
            override fun keys() = error("无登录")
            override fun list(token: String) = error("无目录")
            override fun revoke(form: Map<String, String>) = error("无撤回")
            override suspend fun stream(token: String, payload: ByteArray, started: () -> Unit, output: OutputStream) {
                assertEquals("access-fixture-1", token)
                assertEquals(model, JSONObject(String(payload)).getString("model"))
                count++
                started()
                output.write("""data: {"type":"response.output_text.delta","delta":"ok"}

data: {"type":"response.completed"}

""".toByteArray())
            }
        }
        val deepSeek = object : DeepSeekApi {
            override fun initialize(data: JSONObject) = error("无登录")
            override fun exchange(data: JSONObject) = error("无交换")
            override fun cancel(data: JSONObject) = error("无撤回")
            override fun list(token: String) = error("无目录")
            override fun logout(token: String) = error("无登出")
            override suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: OutputStream) {
                assertEquals("fixture-deepseek", token)
                assertEquals(model, data.model)
                if (expired) throw PlanApiFailure(401)
                count++
                started()
                output.write("""data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"ok"}}

data: {"type":"message_stop"}

""".toByteArray())
            }
        }
        val broker = PlanBroker(vault, plan, { 1001L }, deepSeekApi = deepSeek)
        val service = ModelProbes(store, { broker })
        val planId = "plan-" + "a".repeat(32)
        val loginId = "deepseek-" + "b".repeat(32)
        val models = mapOf(model to "Second")
        PlanRegistration("oaiapp_test", "synthetic").withTokens(syntheticGrant(), 1000, false).write(vault, planId)
        store.plan(planId, models, renewed = true)
        vault.put("auth_$loginId", "fixture-deepseek")
        store.deepSeek(loginId, models, renewed = true)
        for (id in listOf(planId, loginId)) {
            store.changeAccess(id, mapOf("visible" to listOf("CODEX", "CLAUDE")))
            assertEquals(false, service.test(ModelProbePick.read(fields(id, "CODEX"))) { true }["ok"])
            store.assign(AgentProgram.CODEX, id, model)
            val selected = ModelProbePick.read(fields(id, "CODEX"))
            assertEquals(false, service.test(ModelProbePick.read(fields(id, "CLAUDE"))) { true }["ok"])
            assertEquals(true, service.test(selected) { true }["ok"])
            if (id == loginId) {
                expired = true
                val failure = service.test(selected) { true }
                assertTrue(failure.toString(), "401" in failure["message"].toString())
                assertFalse(store.get(id).getBoolean("signedIn"))
            }
            store.changeAccess(id, mapOf("visible" to emptyList<String>()))
            assertEquals(false, service.test(selected) { true }["ok"])
        }
        assertEquals(2, count)
    }
}
