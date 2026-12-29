package com.tanuki.agents

import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CliSessionTest {
    private class Harness(
        remote: Boolean, program: AgentProgram = AgentProgram.CODEX,
        tools: DeviceTools? = null,
        verify: (suspend () -> Boolean)? = null,
        authorize: (suspend () -> JSONObject)? = null
    ) : AgentPipe {
        val client = Channel<JSONObject>(Channel.UNLIMITED)
        val events = Channel<Map<String, Any?>>(Channel.UNLIMITED)
        override val input = PipedInputStream(65536)
        private val writer = PipedOutputStream(input)
        var beforeFlush: (() -> Unit)? = null
        override val output = object : ByteArrayOutputStream() {
            override fun flush() {
                beforeFlush?.invoke()
                client.trySend(JSONObject(toString("UTF-8")))
                reset()
            }
        }
        val cli = CliSession(program, this, remote, authorize, tools, verify) { events.trySend(it) }
        fun finishOutput() = writer.close()
        fun send(frame: String) {
            writer.write((frame + "\n").toByteArray())
            writer.flush()
        }
        override fun close() { writer.close(); input.close() }
    }

    @Test fun 本机命令事件不提交未授权的草稿且只接受本轮编号和已知状态() = runBlocking {
        withTimeout(6000) {
            val h = Harness(false, AgentProgram.CODEX) { JSONObject().put("provider","openai") }
            val worker = launch(Dispatchers.IO) { h.cli.run(JSONObject().put("managed", true)) }
            try {
                assertTrue(h.client.receive().optBoolean("codexCommandEvents"))
                h.send("""{"type":"ready"}""")
                h.events.receive()
                var prior = ""
                repeat(2) {
                    h.cli.prompt("合成输入")
                    h.client.receive()
                    h.send("""{"type":"codexCommand","slot":0,"status":"running"}""")
                    h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                    h.client.receive()
                    h.send("""{"type":"modelStarted"}""")
                    assertEquals("authorized",h.events.receive()["type"])
                    h.send("""{"type":"codexCommand","slot":0,"status":"running","output":"private"}""")
                    h.send("""{"type":"codexCommand","slot":"0","status":"running"}""")
                    h.send("""{"type":"codexCommand","slot":90000,"status":"running"}""")
                    h.send("""{"type":"codexCommand","slot":0,"status":"private"}""")
                    h.send("""{"type":"codexCommand","slot":0,"status":"running"}""")
                    val first = h.events.receive()
                    val id = first.getValue("callId") as String
                    assertNotEquals(prior,id)
                    prior = id
                    h.send("""{"type":"tool","callId":"$id","name":"读取页面","status":"completed"}""")
                    h.send("""{"type":"tool","callId":"forged","name":"Codex 命令","status":"completed"}""")
                    assertEquals(mapOf("type" to "tool", "callId" to id, "name" to "Codex 命令", "status" to "RUNNING"), first)
                    h.send("""{"type":"codexCommand","slot":0,"status":"running"}""")
                    h.send("""{"type":"codexCommand","slot":0,"status":"nonzero"}""")
                    assertEquals(first + ("status" to "NONZERO"), h.events.receive())
                    h.send("""{"type":"codexCommand","slot":0,"status":"completed"}""")
                    h.send("""{"type":"done","historyKind":"tool"}""")
                    assertEquals("done",h.events.receive()["type"])
                }
            } finally { worker.cancelAndJoin() }
        }
    }

    @Test fun 仅本机受管桥能证明本轮只有文字且不透传私有字段() = runBlocking {
        withTimeout(5_000) {
            for (managed in listOf(true, false)) {
                val h = if (managed) Harness(false, AgentProgram.CLAUDE) { JSONObject().put("provider", "openai") } else Harness(true)
                val worker = launch(Dispatchers.IO) {
                    h.cli.run(if (managed) JSONObject().put("managed", true) else JSONObject())
                }
                try {
                    assertEquals(managed, h.client.receive().optBoolean("verifyPlainHistory"))
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    for (kind in listOf("text", "tool", "unknown", "synthetic-private", null)) {
                        h.cli.prompt("普通提问")
                        h.client.receive()
                        if (managed) {
                            h.send("""{"type":"channel","pendingModel":true,"request":"00000000-0000-0000-0000-000000000000"}""")
                            h.client.receive()
                            h.send("""{"type":"modelStarted"}""")
                            assertEquals("authorized", h.events.receive()["type"])
                        }
                        h.send(JSONObject().put("type", "done").put("historyKind", kind).toString())
                        val event = h.events.receive()
                        assertEquals("done", event["type"])
                        assertEquals(if (managed) kind?.takeIf { it == "text" || it == "tool" } ?: "unknown" else null,
                            event["historyKind"])
                        assertFalse("synthetic-private" in event.toString())
                    }
                    if (managed) {
                        h.cli.prompt("旧桥回合")
                        h.client.receive()
                        h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                        h.client.receive()
                        assertEquals("authorized", h.events.receive()["type"])
                        h.send("""{"type":"done","historyKind":"text"}""")
                        assertEquals("unknown", h.events.receive()["historyKind"])
                    }
                } finally { worker.cancelAndJoin(); h.cli.close() }
            }
        }
    }

    @Test fun localCustomScriptMayAnswerWithoutUsingTheSelectedModel(): Unit = runBlocking {
        withTimeout(5000) {
            for (copy in listOf(true,false)) {
                var requests = 0
                val h = Harness(false,AgentProgram.CUSTOM) {
                    requests++
                    error("合成撤权")
                }
                val config = JSONObject().put("managed",true)
                if (copy) config.put("customScript",JSONObject())
                val worker = launch(Dispatchers.IO) { runCatching { h.cli.run(config) } }
                try {
                    assertFalse(h.client.receive().optBoolean("waitForModelStart"))
                    h.send("""{"type":"ready"}""")
                    assertEquals("ready",h.events.receive()["type"])
                    h.cli.prompt("仅本机")
                    h.client.receive()
                    h.send("""{"type":"text","text":"本机结果"}""")
                    h.send("""{"type":"done"}""")
                    assertEquals(mapOf("type" to "chunk","text" to "本机结果"),h.events.receive())
                    assertEquals("done",h.events.receive()["type"])
                    assertEquals(0,requests)
                    h.cli.prompt("尝试使用已撤销渠道")
                    h.client.receive()
                    h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                    assertTrue(h.client.receive().isNull("route"))
                    h.send("""{"type":"error","reason":"channel"}""")
                    val error = h.events.receive()
                    assertEquals("error",error["type"])
                    assertEquals("channel",error["reason"])
                    assertEquals(1,requests)
                } finally {
                    h.cli.close()
                    worker.cancelAndJoin()
                }
            }
        }
    }

    @Test fun cancelledChannelCheckDoesNotReleaseALateCredentialOrAuthorizeTools() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var calls = 0
            val h = Harness(false) {
                calls++
                started.complete(Unit)
                release.await()
                JSONObject().put("provider", "openai").put("apiKey", "synthetic-only")
            }
            val worker = launch(Dispatchers.IO) { runCatching { h.cli.run(JSONObject().put("managed", true)) } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                h.cli.prompt("模拟请求")
                h.client.receive()
                val request = """{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}"""
                h.send(request)
                started.await()
                h.cli.cancel()
                assertEquals("cancel", h.client.receive().getString("type"))
                release.complete(Unit)
                assertTrue(h.client.receive().isNull("route"))
                h.send(request)
                assertTrue(h.client.receive().isNull("route"))
                assertEquals(1, calls)
                h.send("""{"type":"done","reason":"cancelled"}""")
                assertEquals("cancelled", h.events.receive()["reason"])
                h.cli.prompt("主动发起新回合")
                h.client.receive()
                h.send(request)
                assertFalse(h.client.receive().isNull("route"))
                assertEquals(2, calls)
                h.send("""{"type":"modelStarted"}""")
                assertEquals("authorized", h.events.receive()["type"])
            } finally { release.complete(Unit); h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun modelErrorIsLocalAndTracksConfirmedNavigationForThisTurnOnly() = runBlocking {
        val browser = object : DeviceTools {
            override fun names() = setOf("browser_action")
            override suspend fun invoke(name: String, method: String, params: JSONObject, active: () -> Boolean) =
                JSONObject().put("ok", active())
        }
        withTimeout(5_000) {
            val h = Harness(false, AgentProgram.CLAUDE, browser) {
                JSONObject().put("provider","deepseek-login")
            }
            val worker = launch(Dispatchers.IO) { runCatching { h.cli.run(JSONObject().put("managed",true)) } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                for (code in listOf(403, 998, 997, 401, 402, 404, 422, 504, 429, 999)) {
                    h.cli.prompt("合成回归")
                    h.client.receive()
                    h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                    h.client.receive()
                    assertEquals("authorized",h.events.receive()["type"])
                    val opened = code in listOf(403, 998, 997)
                    if (opened) {
                        h.send("""{"type":"device","request":"11111111-1111-1111-1111-111111111111","tool":"browser_action","method":"navigate","params":{"url":"https://example.invalid"}}""")
                        assertTrue(h.client.receive().getBoolean("last"))
                    }
                    if (code == 997) h.send("""{"type":"error","message":"private"}""")
                    else h.send("""{"type":"error","reason":"modelRequest","status":$code,"message":"private","provider":"private","errorBrowser":true,"errorAccounts":true}""")
                    val event = h.events.receive()
                    val message = event["message"].toString()
                    assertFalse(message.contains("private"))
                    assertEquals(opened, "浏览器" in message)
                    assertEquals(code < 997, "DeepSeek" in message && code.toString() in message)
                    assertEquals(if (code >= 997) "" else "modelRequest", event["reason"])
                    assertEquals(code == 401, event["checkDeepSeekLogin"] == true)
                    assertEquals(opened, event["errorBrowser"] == true)
                    assertEquals(code in setOf(401,402,403,404), event["errorAccounts"] == true)
                    if (code in 997..998) {
                        assertTrue("回复" in message && "重复" in message)
                        assertTrue(listOf("登录", "网络", "403", "DeepSeek").none { it in message })
                    }
                    assertTrue(h.events.tryReceive().isFailure)
                }
            } finally { h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun modelErrorsNameOnlyTheTrustedChannelAndNeverTheBridgeClaim() = runBlocking {
        withTimeout(5_000) {
            val routes = listOf(
                JSONObject().put("provider", "deepseek-login"),
                JSONObject().put("provider", "deepseek").put("core", 1).put("mode", "deepseek"),
                JSONObject().put("provider", "deepseek").put("core", 1).put("mode", "chat")
            )
            for (route in routes) {
                val proxy = route.optString("mode") == "chat"
                val h = Harness(false, AgentProgram.CLAUDE) { route }
                val worker = launch(Dispatchers.IO) { h.cli.run(JSONObject().put("managed", true)) }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    for (reason in listOf("modelRequest", "modelIncomplete")) {
                        h.cli.prompt("合成拒绝")
                        h.client.receive()
                        h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000001"}""")
                        h.client.receive()
                        assertEquals("authorized", h.events.receive()["type"])
                        // 让错误帧谎报相反的路由，HTTP 200 后的流内错误也不能借此编造 403。
                        val claimed = if (proxy) "deepseek" else "chat"
                        h.send("""{"type":"error","reason":"$reason","status":403,"cause":"permission_error","core":1,"provider":"deepseek","mode":"$claimed","message":"private"}""")
                        val event = h.events.receive()
                        val message = event["message"].toString()
                        assertEquals(reason, event["reason"])
                        assertEquals(message, proxy, "兼容网关" in message)
                        assertEquals(message, !proxy, "DeepSeek" in message)
                        assertEquals(reason == "modelRequest", "403" in message)
                        assertTrue("调用权限" in message && event["errorAccounts"] == true)
                        assertFalse("private" in message || "checkDeepSeekLogin" in event || "errorBrowser" in event)
                    }
                } finally { worker.cancel(); h.cli.close(); worker.join() }
            }
        }
    }

    @Test fun deniedSecondGrantKeepsOnlyAnAcceptedNavigation() = runBlocking {
        withTimeout(5_000) {
            for (accepted in listOf(true, false)) {
                val browser = object : DeviceTools {
                    override fun names() = setOf("browser_action")
                    override suspend fun invoke(name: String, method: String, params: JSONObject, active: () -> Boolean) =
                        JSONObject().put("ok", accepted && active())
                }
                var grants = 0
                val h = Harness(false, AgentProgram.CLAUDE, browser) {
                    check(++grants == 1) { "private" }
                    JSONObject().put("provider","deepseek-login")
                }
                val worker = launch(Dispatchers.IO) { h.cli.run(JSONObject().put("managed",true)) }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("合成导航")
                    h.client.receive()
                    h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000001","pendingModel":true}""")
                    assertFalse(h.client.receive().isNull("route"))
                    h.send("""{"type":"modelStarted"}""")
                    assertEquals("authorized", h.events.receive()["type"])
                    h.send("""{"type":"device","request":"11111111-1111-1111-1111-111111111111","tool":"browser_action","method":"new_tab","params":{"url":"https://example.invalid"}}""")
                    assertTrue(h.client.receive().getBoolean("last"))
                    h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000002"}""")
                    assertTrue(h.client.receive().isNull("route"))
                    h.send("""{"type":"error","reason":"channel","status":401,"message":"private"}""")
                    val denied = h.events.receive()
                    val message = denied["message"].toString()
                    assertEquals("channel", denied["reason"])
                    assertFalse("checkDeepSeekLogin" in denied)
                    assertEquals(accepted, denied["errorBrowser"] == true)
                    assertTrue(denied["errorAccounts"] == true)
                    assertEquals(accepted, "浏览器已接收" in message)
                    if (accepted) assertTrue("本机" in message && "未完成" in message)
                    assertTrue("渠道" in message)
                    assertTrue(listOf("401", "403", "登录", "DeepSeek", "private").none { it in message })
                    assertEquals(2, grants)
                    assertTrue(h.events.tryReceive().isFailure)
                } finally { worker.cancel(); h.cli.close(); worker.join() }
            }
        }
    }

    @Test fun providerAndStatusInUntrustedFramesCannotInvalidateADeepSeekLogin() = runBlocking {
        withTimeout(5_000) {
            for (provider in listOf("plan", "deepseek", "openai", "deepseek-login")) {
                val h = Harness(false, AgentProgram.CLAUDE) { JSONObject().put("provider",provider) }
                val worker = launch(Dispatchers.IO) { h.cli.run(JSONObject().put("managed",true)) }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("合成错误")
                    h.client.receive()
                    if (provider != "deepseek-login") {
                        h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000001"}""")
                        h.client.receive()
                        assertEquals("authorized", h.events.receive()["type"])
                    }
                    h.send("""{"type":"error","reason":"modelRequest","status":401,"provider":"deepseek-login","checkDeepSeekLogin":true}""")
                    val event = h.events.receive()
                    assertFalse("checkDeepSeekLogin" in event)
                    assertEquals(provider != "deepseek-login", event["reason"] == "modelRequest")
                } finally { worker.cancel(); h.cli.close(); worker.join() }
            }
        }
    }

    @Test fun eofRetainsAnAcknowledgedOpenOnlyForThisTask() = runBlocking {
        withTimeout(5_000) {
            for (accepted in listOf(true, false)) {
                val tools = object : DeviceTools {
                    override fun names() = setOf("browser_action")
                    override suspend fun invoke(name: String, method: String, params: JSONObject, active: () -> Boolean) =
                        JSONObject().put("ok", accepted && active())
                }
                val h = Harness(false, AgentProgram.CLAUDE, tools)
                val worker = async(Dispatchers.IO) { runCatching { h.cli.run(JSONObject()) }.exceptionOrNull() }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("打开页面")
                    h.client.receive()
                    h.send("""{"type":"device","request":"11111111-1111-1111-1111-111111111111","tool":"browser_action","method":"new_tab","params":{"url":"https://example.invalid"}}""")
                    assertTrue(h.client.receive().getBoolean("last"))
                    h.finishOutput()
                    val error = worker.await()
                    assertNotNull(error)
                    val message = error?.message.orEmpty()
                    assertEquals(accepted, "浏览器已接收" in message)
                    assertFalse("登录" in message)
                } finally { h.cli.close(); worker.cancelAndJoin() }
            }
        }
    }

    @Test fun planDenialDoesNotAssumeTheModelSawTheRequest() = runBlocking {
        withTimeout(5_000) {
            val h = Harness(false) { JSONObject().put("provider","plan") }
            val worker = launch(Dispatchers.IO) { runCatching { h.cli.run(JSONObject().put("managed", true)) } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                h.cli.prompt("合成拒绝")
                h.client.receive()
                h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                h.client.receive()
                h.send("""{"type":"modelStarted"}""")
                assertEquals("authorized",h.events.receive()["type"])
                h.send("""{"type":"error","reason":"modelRequest","status":403}""")
                val message = h.events.receive()["message"].toString()
                assertTrue(message, "ChatGPT（403）账号授权或模型请求被拒绝" in message)
            } finally { h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun localLimitBeforeAuthorizationDoesNotClaimThatAProviderWasCalled() = runBlocking {
        withTimeout(5_000) {
            for (remote in listOf(false, true)) {
                val h = if (remote) Harness(true, AgentProgram.CLAUDE)
                    else Harness(false, AgentProgram.CLAUDE) { error("本机已拦截超限请求") }
                val worker = launch(Dispatchers.IO) {
                    runCatching { if (remote) h.cli.run() else h.cli.run(JSONObject().put("managed", true)) }
                }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("合成回归")
                    h.client.receive()
                    h.send("""{"type":"error","reason":"requestTooLarge","message":"private"}""")
                    val event = h.events.receive()
                    assertEquals(if (remote) "" else "requestTooLarge", event["reason"])
                    assertEquals(!remote, "请求过大" in event["message"].toString())
                    assertFalse("DeepSeek" in event.toString() || "private" in event.toString())
                } finally { h.cli.close(); worker.cancelAndJoin() }
            }
        }
    }

    @Test fun localFirstRequestWaitsForSizeCheckAndLaterLimitsKeepNavigation() = runBlocking {
        val browser = object : DeviceTools {
            override fun names() = setOf("browser_action")
            override suspend fun invoke(name: String, method: String, params: JSONObject, active: () -> Boolean) =
                JSONObject().put("ok", active())
        }
        withTimeout(5000) {
            for (program in listOf(AgentProgram.CLAUDE,AgentProgram.CODEX)) {
                val h = Harness(false,program,browser) { JSONObject().put("provider","deepseek-login") }
                val worker = launch(Dispatchers.IO) { runCatching { h.cli.run(JSONObject().put("managed",true)) } }
                try {
                    assertTrue(h.client.receive().optBoolean("waitForModelStart"))
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    for (reason in listOf("requestTooLarge","modelIncomplete","modelRequest")) {
                        h.cli.prompt("合成回归")
                        h.client.receive()
                        h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000","pendingModel":true}""")
                        assertFalse(h.client.receive().isNull("route"))
                        if (reason != "requestTooLarge") {
                            h.send("""{"type":"modelStarted"}""")
                            assertEquals("authorized",h.events.receive()["type"])
                            h.send("""{"type":"device","request":"11111111-1111-1111-1111-111111111111","tool":"browser_action","method":"navigate","params":{"url":"https://example.invalid"}}""")
                            assertTrue(h.client.receive().getBoolean("last"))
                        }
                        h.send("""{"type":"error","reason":"$reason","cause":"localLimit","status":413,"message":"private"}""")
                        val event = h.events.receive()
                        assertEquals(reason,event["reason"])
                        val message = event["message"].toString()
                        assertEquals(reason != "requestTooLarge","浏览器" in message)
                        assertEquals(reason == "modelRequest","413" in message && "DeepSeek" in message)
                        assertEquals(reason != "modelRequest","未发送" in message)
                        assertFalse("private" in message)
                        assertTrue(h.events.tryReceive().isFailure)
                    }
                } finally { h.cli.close(); worker.cancelAndJoin() }
            }
        }
    }

    @Test fun noRemoteOrUngrantableFrameMayImpersonateAModelError() = runBlocking {
        withTimeout(5_000) {
            for (remote in listOf(true,false)) {
                val h = Harness(remote, AgentProgram.CLAUDE)
                val worker = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("合成回归")
                    h.client.receive()
                    h.send("""{"type":"error","reason":"modelRequest","status":403,"message":"private"}""")
                    val event=h.events.receive()
                    assertEquals("",event["reason"])
                    assertFalse("403" in event.toString() || "private" in event.toString())
                    assertFalse("errorAccounts" in event || "errorBrowser" in event)
                    h.cli.prompt("模拟断流")
                    h.client.receive()
                    h.send("""{"type":"error","reason":"modelIncomplete","cause":"permission_error","message":"private"}""")
                    val interrupted = h.events.receive()
                    assertEquals("",interrupted["reason"])
                    assertFalse("调用权限" in interrupted.toString() || "private" in interrupted.toString())
                } finally { h.cli.close(); worker.cancelAndJoin() }
            }
        }
    }

    @Test fun channelGrantIsOncePerTurnAndNeverContainsCredentials() = runBlocking {
        withTimeout(5_000) {
            var enabled=true
            val h=Harness(false, AgentProgram.QWEN) {
                check(enabled)
                JSONObject().put("provider","openai").put("apiKey","synthetic-only")
            }
            val worker=launch(Dispatchers.IO) { runCatching { h.cli.run(JSONObject().put("managed",true)) } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                for (allow in listOf(true,false,true)) {
                    enabled=allow
                    h.cli.prompt("测试")
                    h.client.receive()
                    repeat(2) {
                        h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                        val access=h.client.receive()
                        assertEquals(!allow,access.isNull("route"))
                    }
                    if (allow) {
                        h.send("""{"type":"done"}""")
                        assertEquals(mapOf("type" to "authorized"),h.events.receive())
                        assertEquals("done",h.events.receive()["type"])
                    } else {
                        h.send("""{"type":"error","reason":"channel"}""")
                        assertEquals("channel",h.events.receive()["reason"])
                    }
                    assertTrue(h.events.tryReceive().isFailure)
                }
            } finally { h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun missingChannelAndGeminiProjectConflictNeverOfferSubscriptionOrTrust() = runBlocking {
        withTimeout(5000) {
            for (program in listOf(AgentProgram.GEMINI, AgentProgram.CLAUDE)) {
                val h = Harness(false, program)
                val result = async(Dispatchers.IO) { runCatching { h.cli.run() }.exceptionOrNull() }
                try {
                    h.client.receive()
                    h.send("""{"type":"error","reason":"channelRequired","message":"private"}""")
                    val message = result.await()?.message.orEmpty()
                    assertTrue("账号与模型" in message && "private" !in message)
                } finally { h.cli.close(); result.cancelAndJoin() }
            }
            val h = Harness(false, AgentProgram.GEMINI)
            val reader = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                h.cli.prompt("本轮")
                h.client.receive()
                h.send("""{"type":"error","reason":"workspaceAuth","message":"private"}""")
                val event = h.events.receive()
                assertTrue(".gemini" in event["message"].toString() && "private" !in event.toString())
                assertNotEquals("workspaceTrust", event["reason"])
                assertTrue(runCatching { h.cli.prompt("本轮", true) }.isFailure)
            } finally { h.cli.close(); reader.cancelAndJoin() }
        }
    }

    @Test fun onlyPhoneGeminiMayRequestTemporaryTrust() = runBlocking {
        withTimeout(5000) {
            for ((remote, program) in listOf(false to AgentProgram.GEMINI,
                true to AgentProgram.GEMINI, false to AgentProgram.CODEX)) {
                val h = Harness(remote, program)
                val reader = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("本轮")
                    assertFalse(h.client.receive().has("trustWorkspace"))
                    h.send("""{"type":"error","reason":"workspaceTrust","message":"private"}""")
                    val event = h.events.receive()
                    val allowed = !remote && program == AgentProgram.GEMINI
                    assertEquals(allowed, event["reason"] == "workspaceTrust")
                    assertFalse(event.toString().contains("private"))
                    assertEquals(allowed, runCatching { h.cli.prompt("本轮", true) }.isSuccess)
                    if (allowed) assertTrue(h.client.receive().getBoolean("trustWorkspace"))
                    else assertTrue(h.client.tryReceive().isFailure)
                } finally { h.cli.close(); reader.cancelAndJoin() }
            }
        }
    }

    @Test fun onlyLocalClaudeCanReportUnavailableProcessDirectory() = runBlocking {
        withTimeout(5000) {
            for ((remote, program) in listOf(false to AgentProgram.CLAUDE,
                true to AgentProgram.CLAUDE, false to AgentProgram.CODEX)) {
                val h = Harness(remote, program)
                val reader = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("测试")
                    h.client.receive()
                    h.send("""{"type":"error","reason":"workspaceProc","message":"private"}""")
                    val event = h.events.receive()
                    val allowed = !remote && program == AgentProgram.CLAUDE
                    assertEquals(allowed,event["reason"] == "workspaceProc")
                    assertEquals(allowed,event["message"].toString().contains("运行环境"))
                    assertFalse(event.toString().contains("private"))
                } finally { h.cli.close(); reader.cancelAndJoin() }
            }
        }
    }

    @Test fun thinkingEffortIsExplicitAndOnlySentForTheCurrentManagedCodexPrompt() = runBlocking {
        withTimeout(5000) {
            for (program in listOf(AgentProgram.CODEX, AgentProgram.CLAUDE)) {
                val h = Harness(false, program, authorize = { JSONObject() })
                val reader = launch(Dispatchers.IO) {
                    runCatching { h.cli.run(JSONObject().put("managed", true).put("model", "deepseek-flash")) }
                }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    val invalid = if (program == AgentProgram.CODEX) "unlisted" else "low"
                    assertTrue(runCatching { h.cli.prompt("拒绝", reasoningEffort = invalid) }.isFailure)
                    assertTrue(h.client.tryReceive().isFailure)
                    if (program == AgentProgram.CODEX) {
                        for (effort in listOf("none", "low", "high", "max", null)) {
                            h.cli.prompt("本次消息", reasoningEffort = effort)
                            val frame = h.client.receive()
                            if (effort == null) assertFalse(frame.has("reasoningEffort"))
                            else assertEquals(effort, frame.getString("reasoningEffort"))
                            h.send("""{"type":"done"}""")
                            h.events.receive()
                        }
                    }
                } finally { h.cli.close(); reader.cancelAndJoin() }
            }
            val personal = Harness(false)
            val ssh = Harness(true)
            for (h in listOf(personal, ssh)) {
                assertTrue(runCatching { h.cli.prompt("拒绝", reasoningEffort = "high") }
                    .exceptionOrNull() is IllegalArgumentException)
                h.cli.close()
            }
        }
    }

    @Test fun localCodexPreflightProtectsDraftUntilModelStartAndResetsOnFailure() = runBlocking {
        withTimeout(5_000) {
            val h = Harness(false) { JSONObject().put("provider", "deepseek-login") }
            val reader = launch(Dispatchers.IO) {
                runCatching { h.cli.run(JSONObject().put("managed", true).put("model", "deepseek-flash")) }
            }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                assertEquals("ready", h.events.receive()["type"])
                for (reason in listOf(null, "reasoningContext", "reasoningUnsupported", null)) {
                    h.cli.prompt("本轮消息", reasoningEffort = if (reason == null) null else "high")
                    assertEquals("prompt", h.client.receive().getString("type"))
                    val request = """{"type":"channel","request":"00000000-0000-0000-0000-000000000000","pendingModel":true}"""
                    h.send(request)
                    assertFalse(h.client.receive().isNull("route"))
                    if (reason != null) {
                        h.send("""{"type":"error","reason":"$reason"}""")
                        val error = h.events.receive()
                        assertEquals("error", error["type"])
                        assertEquals(reason, error["reason"])
                    } else {
                        h.send("""{"type":"modelStarted"}""")
                        assertEquals("authorized", h.events.receive()["type"])
                        // 工具结果续接需再次校验渠道，不能让同一问题重复提交。
                        h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000001"}""")
                        assertFalse(h.client.receive().isNull("route"))
                        h.send("""{"type":"text","text":"回答"}""")
                        assertEquals("chunk", h.events.receive()["type"])
                        h.send("""{"type":"done"}""")
                        assertEquals("done", h.events.receive()["type"])
                    }
                }
            } finally { h.cli.close(); reader.cancelAndJoin() }
        }
    }

    @Test fun onlyManagedLocalCodexReportsUnrecoverableDeepSeekReasoning() = runBlocking {
        withTimeout(5000) {
            for (managed in listOf(true, false)) {
                val authorize: (suspend () -> JSONObject)? = if (managed) ({ JSONObject() }) else null
                val h = Harness(false, AgentProgram.CODEX, authorize = authorize)
                val reader = launch(Dispatchers.IO) {
                    runCatching { h.cli.run(JSONObject().put("managed", managed)) }
                }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("测试")
                    h.client.receive()
                    h.send("""{"type":"error","reason":"reasoningContext","message":"fixture-private"}""")
                    val event = h.events.receive()
                    assertEquals(managed, event["message"].toString().contains("思考上下文"))
                    assertFalse(event.toString().contains("fixture-private"))
                } finally { h.cli.close(); reader.cancelAndJoin() }
            }
        }
    }

    @Test fun immediateStopQueuesBehindThePromptBeingWritten() = runBlocking {
        withTimeout(5000) {
            val h = Harness(false)
            val resume = CountDownLatch(1)
            val worker = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                h.beforeFlush = { check(resume.await(3, TimeUnit.SECONDS)) }
                val send = launch(start = CoroutineStart.UNDISPATCHED) { h.cli.prompt("本轮") }
                val stop = launch(start = CoroutineStart.UNDISPATCHED) { h.cli.cancel() }
                assertFalse(stop.isCompleted)
                resume.countDown()
                joinAll(send, stop)
                assertEquals("prompt", h.client.receive().getString("type"))
                assertEquals("cancel", h.client.receive().getString("type"))
                h.send("""{"type":"done","reason":"cancelled"}""")
                assertEquals("cancelled", h.events.receive()["reason"])
                h.cli.cancel()
                h.cli.prompt("下一轮")
                assertEquals("下一轮", h.client.receive().getString("text"))
            } finally { resume.countDown(); h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun serializesTurnsAndCancels() = runBlocking {
        withTimeout(5000) {
            val h = Harness(false)
            val worker = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
            try {
                assertEquals("init", h.client.receive().getString("type"))
                h.send("""{"type":"ready"}""")
                assertEquals("ready", h.events.receive()["type"])
                h.cli.prompt("你好\n世界")
                assertEquals("你好\n世界", h.client.receive().getString("text"))
                assertTrue(runCatching { h.cli.prompt("并发") }.isFailure)
                h.send("""{"type":"text","text":"合成"}""")
                assertEquals("合成", h.events.receive()["text"])
                h.cli.cancel()
                assertEquals("cancel", h.client.receive().getString("type"))
                h.send("""{"type":"done","reason":"cancelled"}""")
                assertEquals("cancelled", h.events.receive()["reason"])
                h.cli.prompt("继续")
                h.send("""{"type":"error","message":"private-test"}""")
                assertFalse(h.events.receive().toString().contains("private-test"))
            } finally { h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun sshNeverReceivesLocalCredentials() = runBlocking {
        val h = Harness(true)
        assertTrue(runCatching { h.cli.run(JSONObject().put("apiKey", "fixture")) }.isFailure)
        assertTrue(h.client.tryReceive().isFailure)
        h.close()
    }

    @Test fun rejectsMalformedOrUnboundedEvents() = runBlocking {
        for (bad in listOf("X".repeat(1024 * 1024 + 1), "[".repeat(128), """{"type":"ready"}{}""", """{"type":"error","message":"secret"}""")) {
            val pipe = object : AgentPipe {
                override val input = ByteArrayInputStream((bad + "\n").toByteArray())
                override val output = ByteArrayOutputStream()
                override fun close() = Unit
            }
            val failure = runCatching { CliSession(AgentProgram.CLAUDE, pipe, true) { fail() }.run() }.exceptionOrNull()
            assertTrue(failure is CliSession.Failure)
            assertFalse(failure!!.message!!.contains("secret"))
        }
    }

    @Test fun antigravityVersionFailureRecommendsInstallWithoutImplyingLogin() = runBlocking {
        withTimeout(5000) {
            for (started in listOf(false,true)) {
                val h = Harness(false, AgentProgram.ANTIGRAVITY) { error("不应发起渠道请求") }
                val worker = async(Dispatchers.IO) {
                    runCatching { h.cli.run(JSONObject().put("managed",true).put("profileRevision","r|demo").put("model","demo")) }
                }
                try {
                    h.client.receive()
                    if (started) {
                        h.send("""{"type":"ready"}""")
                        h.events.receive()
                        h.cli.prompt("测试")
                        h.client.receive()
                    }
                    h.send("""{"type":"error","reason":"agyVersion","message":"private"}""")
                    val message = if (started) h.events.receive()["message"].toString()
                        else worker.await().exceptionOrNull()?.message.orEmpty()
                    assertTrue(message.contains("1.6.4"))
                    assertFalse(message.contains("登录"))
                    assertFalse(message.contains("private"))
                } finally { h.cli.close(); worker.cancelAndJoin() }
            }
        }
    }

    @Test fun methodsAreScopedAndReadDoesNotImplyControl() {
        val policy = DeviceToolPolicy
        assertEquals(emptySet<String>(), policy.offered("off", "off", "off"))
        assertEquals(setOf("status", "browser_view"), policy.offered("view", "off", "off"))
        assertEquals(setOf("shared_files", "android_screen", "android_click"), policy.offered("off", "view", "confirm"))
        for (method in listOf("tabs", "snapshot", "screenshot")) assertTrue(policy.accepts("browser_view",method))
        for (method in listOf("click", "type", "select_tab", "navigate", "zoom", "find")) {
            assertTrue(policy.accepts("browser_action",method))
            assertFalse(policy.accepts("browser_view",method))
        }
        for (name in policy.offered("control","view","confirm")) {
            for (method in listOf("request_control", "delete", "write_begin", "write_commit", "android_shell", "eval"))
                assertFalse(policy.accepts(name,method))
        }
        assertFalse(policy.accepts("android_screen","tap"))
        assertFalse(policy.accepts("shared_files","screenshot"))
        assertTrue(policy.accepts("shared_files","read"))
        assertFalse(policy.accepts("status","tabs"))
        assertFalse(policy.accepts("browser_action","status"))
        assertEquals(emptySet<String>(),policy.offered("control ","write","true"))
    }

    private class LocalTools : DeviceTools {
        @Volatile var enabled = true
        var calls = 0
        var receive: suspend (active: () -> Boolean) -> JSONObject = {
            JSONObject().put("text","片".repeat(70000))
        }
        override fun names() = if (enabled) setOf("browser_view") else emptySet()
        override suspend fun invoke(name: String, method: String, params: JSONObject, active: () -> Boolean): JSONObject {
            calls++
            return receive(active)
        }
    }

    private val toolRequest = """{"type":"device","tool":"browser_view","method":"snapshot","request":"11111111-1111-1111-1111-111111111111","params":{}}"""

    @Test fun managedCodexCannotPublishOrOperateBeforeModelStart() = runBlocking {
        withTimeout(5_000) {
            val tools = LocalTools().apply { receive = { JSONObject().put("ok",true) } }
            val h = Harness(false, AgentProgram.CODEX, tools, { true }, { JSONObject() })
            val worker = launch(Dispatchers.IO) {
                runCatching { h.cli.run(JSONObject().put("managed",true).put("model","deepseek-chat")) }
            }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                fun premature() {
                    h.send("""{"type":"text","text":"未请求模型"}""")
                    h.send("""{"type":"tool","callId":"old","status":"running"}""")
                    h.send("""{"type":"session","id":"unconfirmed"}""")
                }
                for (reject in listOf(true, false)) {
                    h.cli.prompt("尚未发送")
                    h.client.receive()
                    premature()
                    h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                    assertFalse(h.client.receive().isNull("route"))
                    premature()
                    h.send(toolRequest)
                    assertTrue(h.client.receive().optBoolean("denied"))
                    assertEquals(0, tools.calls)
                    if (reject) h.send("""{"type":"error","reason":"reasoningContext"}""")
                    else h.send("""{"type":"done"}""")
                    assertEquals("error", h.events.receive()["type"])
                    assertTrue(h.events.tryReceive().isFailure)
                }
            } finally { h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun managedToolRejectsExpiredChannelDuringTurn() = runBlocking {
        withTimeout(5_000) {
            var live = true
            val tools = LocalTools().apply { receive = { JSONObject().put("ok",true) } }
            val h = Harness(false, AgentProgram.CODEX, tools, { live }, { JSONObject() })
            val worker = launch(Dispatchers.IO) { runCatching { h.cli.run(JSONObject().put("managed",true)) } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                h.cli.prompt("模拟请求")
                h.client.receive()
                h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                assertFalse(h.client.receive().isNull("route"))
                h.send("""{"type":"modelStarted"}""")
                assertEquals("authorized", h.events.receive()["type"])
                live = false
                h.send(toolRequest)
                assertTrue(h.client.receive().optBoolean("denied"))
                assertEquals(0, tools.calls)
            } finally { h.cli.close(); worker.cancelAndJoin() }
        }
    }

    @Test fun antigravityToolsRequireExplicitGrantsAndLiveManagedChannel() = runBlocking {
        withTimeout(5000) {
            val agy = AgentProgram.ANTIGRAVITY
            assertTrue(agy in DeviceToolPolicy.supported)
            for (kind in DeviceToolPolicy.modes.keys) assertEquals("off", DeviceToolPolicy.initial(agy, kind))
            assertEquals("control", DeviceToolPolicy.initial(AgentProgram.CODEX, "browser"))
            for (managed in listOf(false,true)) {
                var allowed = true
                val tools = LocalTools().apply { receive = { JSONObject().put("ok",true) } }
                val authorize: (suspend () -> JSONObject)? = if (managed) ({ JSONObject() }) else null
                val h = Harness(false, agy, tools, { allowed }, authorize)
                val config = if (!managed) JSONObject() else JSONObject()
                    .put("managed",true).put("profileRevision","r|vendor/pro").put("model","vendor/pro")
                val reader = launch(Dispatchers.IO) { runCatching { h.cli.run(config) } }
                try {
                    assertFalse(h.client.receive().has("deviceTools"))
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("测试")
                    assertEquals(managed, h.client.receive().has("deviceTools"))
                    h.send(toolRequest)
                    assertTrue(h.client.receive().getBoolean("denied"))
                    if (managed) {
                        h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                        assertFalse(h.client.receive().isNull("route"))
                        assertEquals("authorized", h.events.receive()["type"])
                        h.send(toolRequest)
                        assertTrue(h.client.receive().has("chunk"))
                        allowed = false
                        h.send(toolRequest)
                        assertTrue(h.client.receive().getBoolean("denied"))
                    }
                    assertEquals(if (managed) 1 else 0, tools.calls)
                } finally { h.cli.close(); reader.cancelAndJoin() }
            }
        }
    }

    @Test fun scopedToolReturnsOnlyToOriginAndCannotRegrantUntilNextTurn() = runBlocking {
        withTimeout(5000) {
            val tools = LocalTools()
            val h = Harness(false, tools = tools)
            val reader = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
            try {
                assertFalse(h.client.receive().has("deviceTools"))
                h.send("""{"type":"ready"}""")
                h.events.receive()
                h.cli.prompt("查看网页")
                assertEquals("browser_view", h.client.receive().getJSONArray("deviceTools").getString(0))
                h.send(toolRequest.replace("browser_view","browser_action"))
                assertTrue(h.client.receive().getBoolean("denied"))
                h.send(toolRequest.replace("\"params\":{}", "\"params\":{\"x\":\"" + "a".repeat(65536) + "\"}"))
                assertTrue(h.client.receive().getBoolean("denied"))
                assertEquals(0, tools.calls)
                h.send(toolRequest)
                val content = ByteArrayOutputStream()
                var pieces = 0
                do {
                    val part = h.client.receive()
                    assertEquals("deviceResult",part.getString("type"))
                    assertEquals("11111111-1111-1111-1111-111111111111",part.getString("request"))
                    assertTrue(part.getString("chunk").length<=65536)
                    content.write(java.util.Base64.getDecoder().decode(part.getString("chunk")))
                    pieces++
                } while (!part.getBoolean("last"))
                assertEquals(5,pieces)
                assertEquals("片".repeat(70000),JSONObject(content.toString("UTF-8")).getString("text"))
                assertTrue(h.events.tryReceive().isFailure)
                tools.enabled = false
                h.send(toolRequest)
                assertTrue(h.client.receive().getBoolean("denied"))
                h.send("""{"type":"done"}""")
                assertEquals("done",h.events.receive()["type"])
                h.cli.prompt("再试")
                assertFalse(h.client.receive().has("deviceTools"))
                tools.enabled = true
                h.send(toolRequest)
                assertTrue(h.client.receive().getBoolean("denied"))
                assertEquals(1,tools.calls)
            } finally { h.cli.close(); reader.cancelAndJoin() }
        }
    }

    @Test fun cancellationPreventsReturningAnOutstandingPage() = runBlocking {
        withTimeout(5000) {
            val started = CompletableDeferred<Unit>()
            val tools = LocalTools().apply {
                receive = { active ->
                    started.complete(Unit)
                    while (active()) delay(5)
                    JSONObject().put("text","只在已授权时可见")
                }
            }
            val h = Harness(false, tools = tools)
            val reader = launch(Dispatchers.IO) { runCatching { h.cli.run() } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                h.cli.prompt("测试")
                h.client.receive()
                h.send(toolRequest)
                started.await()
                h.cli.cancel()
                val replies = listOf(h.client.receive(),h.client.receive())
                assertTrue(replies.any { it.optString("type") == "cancel" })
                assertTrue(replies.any { it.optBoolean("denied") })
                assertFalse(replies.any { it.has("chunk") })
                assertTrue(h.events.tryReceive().isFailure)
            } finally { h.cli.close(); reader.cancelAndJoin() }
        }
    }

    @Test fun remoteCannotAttachLocalTools() = runBlocking {
        val h = Harness(true, tools = LocalTools())
        try {
            val error = runCatching { h.cli.run() }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertTrue(h.client.tryReceive().isFailure)
        } finally { h.cli.close() }
    }

    @Test fun brokenToolHistoryIsLocalEvenBeforeCodexStartsTheModel() = runBlocking {
        withTimeout(5000) {
            for (program in listOf(AgentProgram.CODEX,AgentProgram.CLAUDE)) {
                val h = Harness(false, program) { JSONObject().put("provider","deepseek-login") }
                val worker = launch(Dispatchers.IO) { runCatching { h.cli.run(JSONObject().put("managed",true)) } }
                try {
                    h.client.receive()
                    h.send("""{"type":"ready"}""")
                    h.events.receive()
                    h.cli.prompt("合成回归")
                    h.client.receive()
                    h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                    h.client.receive()
                    if (program == AgentProgram.CLAUDE) assertEquals("authorized",h.events.receive()["type"])
                    h.send("""{"type":"error","reason":"modelIncomplete","cause":"toolHistory","status":403,"message":"private"}""")
                    val event = h.events.receive()
                    assertEquals("modelIncomplete",event["reason"])
                    val message = event["message"].toString()
                    assertTrue("工具" in message && "新建" in message && "未完成" in message)
                    assertFalse("403" in message || "private" in message)
                } finally { h.cli.close(); worker.cancelAndJoin() }
            }
        }
    }

    @Test fun partialModelReplyKeepsVisibleTextWithoutAnInventedHttpCode() = runBlocking {
        withTimeout(5_000) {
            val h = Harness(false, AgentProgram.CLAUDE) { JSONObject().put("provider","deepseek-login") }
            val worker = launch(Dispatchers.IO) { runCatching { h.cli.run(JSONObject().put("managed",true)) } }
            try {
                h.client.receive()
                h.send("""{"type":"ready"}""")
                h.events.receive()
                for (cause in listOf("permission_error","refusal","pause_turn","stream","max_tokens","toolReference","localChannel","localFormat","outputCap","modelSettings","private")) {
                    h.cli.prompt("合成回归")
                    h.client.receive()
                    h.send("""{"type":"channel","request":"00000000-0000-0000-0000-000000000000"}""")
                    h.client.receive()
                    assertEquals("authorized",h.events.receive()["type"])
                    h.send("""{"type":"text","text":"已收到正文"}""")
                    assertEquals("已收到正文",h.events.receive()["text"])
                    h.send("""{"type":"error","reason":"modelIncomplete","cause":"$cause","status":403,"message":"private"}""")
                    val event = h.events.receive()
                    assertEquals("error",event["type"])
                    assertEquals(if (cause == "private") "" else "modelIncomplete",event["reason"])
                    val message = event["message"].toString()
                    assertFalse("private" in message || "403" in message || "502" in message)
                    assertTrue("未完成" in message)
                    if (cause == "outputCap") assertTrue("输出上限" in message)
                    if (cause == "modelSettings") assertTrue("模型设置" in message)
                    if (cause in setOf("localChannel","localFormat","outputCap","modelSettings")) assertTrue("本机" in message && "DeepSeek" !in message)
                    if (cause !in setOf("private","toolReference","localChannel","localFormat","outputCap","modelSettings")) assertTrue("DeepSeek" in message)
                }
            } finally { h.cli.close(); worker.cancelAndJoin() }
        }
    }
}
