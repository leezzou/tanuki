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
    private fun usage(pick: ModelProbePick) = ChannelUsageLedger(vault).summary(pick.id, pick.revision, 1)
    private fun verifyProbe(pick: ModelProbePick, client: String, status: Int?) {
        val summary = usage(pick)
        assertEquals(1L, summary["requests"])
        assertEquals(1L, summary["tests"])
        assertEquals(status, summary["lastStatus"])
        val group = (summary["groups"] as List<*>).single() as Map<*, *>
        assertEquals(client, group["client"])
        assertEquals(model, group["model"])
        assertEquals(true, group["test"])
    }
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
            verifyProbe(check, "PROBE", code)
            if (result["ok"] == false) assertNotEquals("SUCCESS", usage(check)["lastOutcome"])
            if (code != 200) assertEquals(usageHttpFailure(code).name, usage(check)["lastOutcome"])
            if (content == "text/html") assertEquals("PROTOCOL", usage(check)["lastOutcome"])
            assertFalse(result.toString().contains("key-fixture") || result.toString().contains("private-body"))
            assertNull(store.binding(AgentProgram.CODEX))
            assertTrue(store.get(id).getJSONArray("visible").length() == 0)
            assertEquals("first", store.get(id).getString("model"))
            result
        }
    }

    @Test fun regularKeyCallUsesActualResponseTypeWithoutAddingATestOrASecondCharge() = runBlocking {
        server().use { listener ->
            val id = profile(listener.base, noAuth = true)
            store.changeAccess(id, mapOf("visible" to listOf("CODEX")))
            store.assign(AgentProgram.CODEX, id, model)
            val row = store.get(id)
            val binding = checkNotNull(store.binding(AgentProgram.CODEX))
            val passes = KeyPasses({ "synthetic" })
            val ticket = passes.issue(binding, row, store, null, null).getString("ticket")
            val grant = checkNotNull(passes.redeem(ticket))
            assertNull(passes.redeem(ticket))
            val wire = MagpieCodec.Wire("chat", true, ModelProbes.prompt(model, false))
            val answer = """{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":3}}"""
            val sent = async(Dispatchers.IO) {
                listener.accept().use { socket ->
                    inspect(socket, noAuth = true)
                    val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${answer.length}\r\n\r\n"
                    socket.getOutputStream().write((head + answer).toByteArray())
                }
            }
            val sink = java.io.ByteArrayOutputStream()
            val markers = mutableListOf<Pair<Int, Boolean>>()
            withTimeout(6000) {
                grant.stream(grant.checked(), wire, { code, sse -> markers.add(code to sse) }, sink)
            }
            sent.await()
            assertEquals(answer, sink.toString("UTF-8"))
            assertEquals(listOf(200 to false), markers)
            val summary = ChannelUsageLedger(vault).summary(id, grant.choice.revision, 1)
            assertEquals(1L, summary["requests"])
            assertEquals(0L, summary["tests"])
            assertEquals(8L, summary["totalTokens"])
            assertEquals(1L, summary["success"])
            assertEquals("CODEX", ((summary["groups"] as List<*>).single() as Map<*, *>)["client"])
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
        val empty = """{"choices":[{"message":{"role":"assistant","content":""},"finish_reason":"stop"}]}"""
        assertEquals(false, roundTrip(200, "application/json", empty)["ok"])
        assertEquals(false, roundTrip(200, "text/event-stream", sse.substringBefore("\n\n"))["ok"])
        assertTrue("网页" in roundTrip(200, "text/html", "<html>private-body</html>")["message"].toString())
        for (status in listOf(302, 401, 403, 404, 429, 502)) {
            val result = roundTrip(status, "application/json", "private-body")
            assertEquals(false, result["ok"])
            assertTrue(status.toString() in result["message"].toString())
        }
    }

    @Test fun streamErrorsKeepTheSafeReasonWithoutTreatingA200AsAnHttpFailure() {
        for ((field, value, reason) in listOf(
            Triple("type", "permission_error", "权限"),
            Triple("status", "PERMISSION_DENIED", "权限"),
            Triple("code", "invalid_api_key", "认证"),
            Triple("type", "rate_limit_error", "额度"),
            Triple("code", "insufficient_quota", "额度"),
            Triple("status", "RESOURCE_EXHAUSTED", "额度")
        )) {
            val error = """{"error":{"$field":"$value","message":"private-body 403 key-fixture"}}"""
            val result = roundTrip(200, "text/event-stream", "event: error\ndata: $error\n\n")
            val message = result["message"].toString()
            assertEquals(false, result["ok"])
            assertTrue(message, reason in message)
            assertFalse("403" in message)
        }
        val ambiguous = roundTrip(200, "application/json", """{"error":{"message":"private-body 403 permission_error"}}""")
        assertFalse("权限" in ambiguous["message"].toString())
        val flat = roundTrip(200, "text/event-stream", "event: error\ndata: {\"code\":\"permission_denied\"}\n\n")
        assertTrue("权限" in flat["message"].toString())
        val responses = ProbeReply().apply {
            write("""data: {"type":"response.failed","response":{"error":{"code":"permission_denied"}}}

""".toByteArray())
        }
        assertEquals("DENIED", responses.check("responses", true).name)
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
            verifyProbe(check, "PROBE", null)
            assertEquals(1L, usage(check)["cancelled"])
        }
    }

    @Test fun conversionTimeoutAndFailureAreLocalAndNoFallbackCanBeSent() = runBlocking {
        val pick = ModelProbePick.read(fields(profile("https://example.invalid/v1")))
        val hanging = ModelProbes(store, { error("无账号") }, timeout = 150, prepare = { _,_,_,_,_ -> awaitCancellation() })
        assertTrue("超时" in hanging.test(pick) { true }["message"].toString())
        val failed = ModelProbes(store, { error("无账号") }, prepare = { _,_,_,_,_ -> error("private-body") })
        val message = failed.test(pick) { true }["message"].toString()
        assertTrue("转换失败" in message && "private-body" !in message)
        assertEquals(0L, usage(pick)["requests"])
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

    @Test fun requireClosedEventFramesEvenWhenFinishReasonWasPresent() {
        fun checkWire(value: String) = ProbeReply().apply { write(value.toByteArray()) }.check("chat", false).name
        val data = """data: {"choices":[{"delta":{"content":"OK"},"finish_reason":"stop"}]}"""
        for (separator in listOf("\r\n", "\r", "\n")) {
            val closed = data + separator + separator
            assertEquals("OK", checkWire(closed))
            assertNotEquals("OK", checkWire(data))
            assertNotEquals("OK", checkWire(data + separator))
            assertNotEquals("OK", checkWire(closed + "event: error"))
            assertNotEquals("OK", checkWire(closed + "data: [DONE]" + separator))
            assertEquals("OK", checkWire(closed + "data: [DONE]" + separator + separator))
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

    private val loginApi = object : DeepSeekApi {
        var count = 0
        var status = 200
        var onRequest: suspend () -> Unit = {}
        override fun initialize(data: JSONObject) = error("不启动登录")
        override fun exchange(data: JSONObject) = error("不兑换")
        override fun cancel(data: JSONObject) = error("不取消授权")
        override fun logout(token: String) = Unit
        override fun list(token: String) = JSONObject("""{"data":[{"id":"first"},{"id":"$model"},{"id":"image","output_modalities":["image"]}]}""")
        override suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: OutputStream) {
            count++
            assertEquals("fixture-deepseek", token)
            val body = JSONObject(String(data.body))
            assertEquals(model, body.getString("model"))
            assertEquals(1, body.getJSONArray("messages").length())
            assertEquals("Reply with OK only.", body.getJSONArray("messages").getJSONObject(0).getString("content"))
            assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
            assertEquals(96, body.getInt("max_tokens"))
            assertFalse(data.hasToolAddition || body.has("tools") || body.has("system"))
            onRequest()
            if (status != 200) throw PlanApiFailure(status)
            started()
            output.write("""data: {"type":"message_start","message":{"usage":{"input_tokens":2}}}

data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"private-body"}}

data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}

data: {"type":"message_stop"}

""".toByteArray())
        }
    }
    private val login = PlanBroker(vault, object : PlanApi {
        override fun exchange(form: Map<String, String>) = error("不得登录其他账号")
        override fun keys() = error("无登录")
        override fun list(token: String) = error("无目录")
        override fun revoke(form: Map<String, String>) = error("无撤回")
        override suspend fun stream(token: String, payload: ByteArray, started: () -> Unit, output: OutputStream) =
            error("不得切换计费渠道")
    }, deepSeekApi = loginApi)

    @Test fun deepSeekOwnerMayTestBeforeSharingButOnlyExplicitCodexSelectionEnablesTheAgent() = runBlocking {
        val id = login.deepSeek.connect("fixture-deepseek")
        val service = ModelProbes(store, { login })
        val initial = store.list().single()
        assertEquals(listOf("first", model), initial["models"])
        assertEquals(emptyList<String>(), initial["visible"])
        val args = fields(id)
        val pick = ModelProbePick.read(args)
        for (other in listOf("agent" to "CODEX", "agent" to "DSH", "model" to "image",
            "revision" to "old", "editRevision" to "stale")) {
            assertEquals(false, service.test(ModelProbePick.read(args + other)) { true }["ok"])
        }
        var checks = 0
        assertEquals(false, service.test(pick) { ++checks == 1 }["ok"])
        assertEquals(0, loginApi.count)
        assertEquals(0L, usage(pick)["requests"])
        val result = service.test(pick) { true }
        verifyProbe(pick, "PROBE", 200)
        assertEquals("SUCCESS", usage(pick)["lastOutcome"])
        assertEquals(3L, usage(pick)["totalTokens"])
        assertEquals(true, result["ok"])
        assertFalse("private-body" in result.toString())
        assertEquals(1, loginApi.count)
        assertEquals(initial, store.list().single())
        assertNull(store.binding(AgentProgram.CODEX))
        assertTrue(login.catalog().isEmpty())
        // 通用推理桥仍拒绝空助手及未授权的助手，不能用测试入口发送任意内容。
        for (name in listOf("", "CODEX", "DSH")) {
            val denied = runCatching {
                login.stream(PlanSelection(id, pick.revision, model, name),
                    """{"model":"$model","messages":[{"role":"user","content":"other"}]}""".toByteArray(),
                    {}, ProbeReply())
            }
            assertTrue(denied.exceptionOrNull() is IllegalStateException)
        }
        assertEquals(1, loginApi.count)
        store.changeAccess(id, mapOf("visible" to listOf("CODEX")))
        store.assign(AgentProgram.CODEX, id, model)
        assertEquals(model, store.binding(AgentProgram.CODEX)?.model)
        assertNull(store.binding(AgentProgram.CLAUDE))
        assertTrue(login.catalog().isEmpty())
        assertEquals(false, service.test(pick) { true }["ok"])
        assertEquals(1, loginApi.count)
    }

    @Test fun deepSeekOwnerProbeHonorsRevocationAndReportsAuthorizationWithoutRetry() = runBlocking {
        val id = login.deepSeek.connect("fixture-deepseek")
        val service = ModelProbes(store, { login })
        fun pick() = ModelProbePick.read(fields(id))
        for (pause in listOf(false, true)) {
            val sent = CompletableDeferred<Unit>()
            loginApi.onRequest = { sent.complete(Unit); awaitCancellation() }
            val reply = async { service.test(pick()) { true } }
            withTimeout(2500) { sent.await() }
            if (pause) store.changeAccess(id, mapOf("enabled" to false)) else service.cancel("once")
            val result = withTimeout(2500) { reply.await() }
            assertEquals(false, result["ok"])
            assertTrue((if (pause) "权限" else "取消") in result["message"].toString())
        }
        assertEquals(false, service.test(pick()) { true }["ok"])
        assertEquals(2, loginApi.count)
        store.changeAccess(id, mapOf("enabled" to true))
        loginApi.onRequest = {}
        for (code in listOf(403, 401)) {
            loginApi.status = code
            val result = service.test(pick()) { true }
            assertTrue(result.toString(), code.toString() in result["message"].toString())
            assertEquals(code != 401, store.get(id).getBoolean("signedIn"))
        }
        assertEquals(false, service.test(pick()) { true }["ok"])
        assertEquals(4, loginApi.count)
    }

    @Test fun assignedAssistantProbesRequireTheirOwnExistingAuthorization() = runBlocking {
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

data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":7,"output_tokens":2}}}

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
                output.write("""data: {"type":"message_start","message":{"usage":{"input_tokens":7}}}

data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"ok"}}

data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}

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
        assertEquals(false, service.test(ModelProbePick.read(fields(planId))) { true }["ok"])
        vault.put("auth_$loginId", "fixture-deepseek")
        store.deepSeek(loginId, models, renewed = true)
        for (id in listOf(planId, loginId)) {
            store.changeAccess(id, mapOf("visible" to listOf("CODEX", "CLAUDE")))
            assertEquals(false, service.test(ModelProbePick.read(fields(id, "CODEX"))) { true }["ok"])
            store.assign(AgentProgram.CODEX, id, model)
            val selected = ModelProbePick.read(fields(id, "CODEX"))
            assertEquals(false, service.test(ModelProbePick.read(fields(id, "CLAUDE"))) { true }["ok"])
            assertEquals(true, service.test(selected) { true }["ok"])
            verifyProbe(selected, "CODEX", 200)
            assertEquals(1L, usage(selected)["success"])
            assertEquals(9L, usage(selected)["totalTokens"])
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
