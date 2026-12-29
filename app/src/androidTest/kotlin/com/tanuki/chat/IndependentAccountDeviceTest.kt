package com.tanuki.chat

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.agents.CliSession
import com.tanuki.runtime.*
import java.io.File
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 仅用于新建的合成测试盘。使用正式 CLI、宿主通道和网关，外部账号与推理端点由测试替身提供。 */
class IndependentAccountDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as TanukiApp
    private val runtime get() = app.runtime
    private val args get() = InstrumentationRegistry.getArguments()

    private suspend fun isolated() {
        assumeTrue(args.getString("douyaFixture") == "clean-base")
        check(instrumentation.targetContext.packageName.endsWith(".rewrite.workspacecheck"))
        check(runtime.awaitInitialized())
        check(!runtime.components.state.value.dshInstalled)
        check(!File(runtime.paths.state,"installed.json").exists())
        check(DshVersions.installedVersions(runtime.paths.engines).isEmpty())
        check(runtime.state.value.remote.usingPhone)
        check(runtime.state.value.service == ServiceState.STOPPED && !runtime.hasLiveChild)
    }

    @Test fun anonymousAuthorizationStartAndCancel(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        assumeTrue(args.getString("anonymousInit") == "yes")
        // 不打开登录页面，不交换令牌，始终取消本次匿名挑战。
        PlanLoopback().use { port ->
            val auth = DeepSeekAuthorization(port.port)
            val ready = OfficialDeepSeekApi.initialize(auth.initialize("zh_CN"))
            try {
                auth.accept(ready)
                check(auth.remaining > 0L)
            } finally {
                auth.cancellation()?.let(OfficialDeepSeekApi::cancel)
            }
        }
    }

    @Test fun toolsWithoutDsh(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        assertEquals(EnvironmentState.READY, runtime.state.value.environment)
        assertEquals(LocalPreparationAction.CHOOSE_AGENT,
            localPreparationAction(runtime.state.value, runtime.components.state.value, runtime.requiredTools.value))
        assertTrue(runtime.components.baseReady())
        assertTrue(runtime.requiredTools.value.passed)
        assertTrue(RuntimeRequirements(runtime).inspect().isEmpty())
        assertEquals(0, runtime.diagnostics(baseOnly = true).exitCode)
        runtime.requestForegroundStart { true }
        runtime.start()
        delay(300)
        isolated()
    }

    @Test fun externalCliUsingIndependentAccount(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        val program = AgentProgram.valueOf(requireNotNull(args.getString("program")))
        require(program in com.tanuki.agents.DeviceToolPolicy.supported)
        val extensions = args.getString("extensionTurn") == "yes"
        val tools = args.getString("toolTurn") == "yes"
        val vault = object : SecretVault {
            private val rows = mutableMapOf<String,String>()
            override fun get(name: String) = rows[name]
            override fun put(name: String, value: String) { rows[name] = value }
            override fun remove(name: String) { rows.remove(name) }
        }
        val failure = args.getString("browserFailure")
        val flow = args.getString("claudeBrowserFlow")
        if (flow != null) {
            require(program == AgentProgram.CLAUDE && flow in setOf("search","direct","disconnect","refusal"))
            require(failure == null && !tools && !extensions && args.getString("browserTurn") == null)
        }
        if (failure != null) {
            require(program == AgentProgram.CLAUDE && failure in setOf("401", "402", "403", "422", "timeout", "503", "local", "pregrant"))
        }
        if (failure != null || flow != null) {
            check(runtime.localAgentCount == 0 && runtime.terminals.list().isEmpty() && !runtime.hasActiveOperation)
            check(!runtime.backends.stopped && !runtime.backends.current.getCapabilities().privileged)
            runtime.backends.requireIdle()
            withTimeout(45_000L) {
                runtime.openAgentSetup(program, false, null).use { check(readSetup(it.input) {} == "INSTALLED") }
                while (runtime.localAgentCount != 0 || runtime.hasLiveChild) delay(50)
            }
        }
        val browser = flow != null || failure != null || args.getString("browserTurn") == "yes"
        require(listOf(tools,browser,extensions).count { it } <= 1)
        val api = if (flow == null) Inference(tools, failure) else Inference(false,null,"deepseek-flash",flow)
        val service = PlanBroker(vault, OpenAiPlanApi, deepSeekApi = api)
        val profiles = AccountProfiles(vault)
        val start = android.os.SystemClock.elapsedRealtime()
        fun stage(name: String) {
            instrumentation.sendStatus(2, android.os.Bundle().apply {
                putString("timing","$name=${android.os.SystemClock.elapsedRealtime()-start}ms")
            })
        }
        val scenario = if (browser) BrowserToolScenario(runtime, program, ::stage) else null
        val local = if (extensions) IndependentToolsScenario(runtime,program,vault,::stage) else null
        api.scenario = scenario
        api.local = local
        // Claude 的隔离模式仅声明 Bash、Read、Edit。只让它读取刚刚创建的合成文件。
        val sample = if (tools && program == AgentProgram.CLAUDE) {
            runtime.backends.requireIdle()
            check(!runtime.backends.current.getCapabilities().privileged)
            File.createTempFile("Fixture-", ".txt", runtime.paths.workspaces)
        } else null
        try {
            sample?.let {
                it.writeText(api.marker)
                api.readPath = "/workspaces/" + it.name
            }
            val device = local?.setup(this) ?: scenario?.tools
            val id = service.deepSeek.connect("fixture-deepseek")
            check(ChannelAccess.visible(profiles.get(id)).isEmpty())
            profiles.changeAccess(id, mapOf(
                "visible" to listOf(program.name),
                "antigravity" to (program == AgentProgram.ANTIGRAVITY)
            ))
            check(ChannelAccess.visible(profiles.get(id)) == listOf(program.name))
            val row = profiles.launchOptions().single()
            check((row["models"] as List<*>).size == 2 && "fixture-deepseek" !in row.toString())
            val choice = AgentModelChoice(id, row["revision"] as String, api.model)
            val link = profiles.bindChoice(program, choice)
            assertTrue(link.hosted)
            assertFalse(link.plan)
            assertFalse(link.config().has("apiKey"))
            assertTrue(link.ensureEngine(runtime))
            PlanPort.attach(runtime, service)
            stage("catalog")
            withTimeout(150000L) {
                runtime.openProgram(program, null).use { pipe ->
                    stage("launched")
                    var output = ""
                    val task = when {
                        browser -> "Test the local page using Douya browser tools and then reply DOUYA_OK."
                        extensions -> "Use my skill and MCP test server, create sum.js, read it back and reply DOUYA_OK."
                        tools -> "Plan a one-line test and reply DOUYA_OK. Do not edit any files."
                        else -> "Reply DOUYA_OK only."
                    }
                    var confirmed = false
                    var failureReason = ""
                    var failureMessage = ""
                    val grants = AtomicInteger()
                    val done = kotlinx.coroutines.channels.Channel<Boolean>(2)
                    lateinit var cli: CliSession
                    cli = CliSession(program, pipe, false, {
                        stage("authorization")
                        val attempt = grants.incrementAndGet()
                        if (attempt == 2 && failure == "pregrant") {
                            // 导航工具已经回传，签发第二张票据前撤销此助手的可见范围。
                            withContext(agentStorageIo) {
                                profiles.changeAccess(id, mapOf("visible" to emptyList<String>()))
                                check(link.issue(profiles).isNotEmpty())
                            }
                        }
                        link.authorize(profiles).also {
                            // 第二轮以不存在的合成票据模拟本机授权过期，不连接真实账号。
                            if (attempt == 2 && failure == "local") {
                                check(it.optBoolean("statusOrigin"))
                                it.put("ticket",java.util.UUID.randomUUID().toString())
                            }
                        }
                    }, device, verifyTools = {
                        withContext(agentStorageIo) { link.issue(profiles).isEmpty() }
                    }) { event ->
                        when (event["type"]) {
                            "ready" -> {
                                stage("ready")
                                cli.prompt(task)
                            }
                            "session", "authorized", "tool" -> stage(event["type"].toString())
                            "chunk" -> {
                                if (output.isEmpty()) stage("firstReply")
                                output += event["text"]
                            }
                            "done" -> done.send(true)
                            "error" -> {
                                // 仅模拟器的指定合成回合会代为确认。先收到真实挑战，原文与原会话都不能更换。
                                if ((browser || extensions) && program == AgentProgram.GEMINI && !confirmed &&
                                    event["reason"] == "workspaceTrust") {
                                    check(output.isEmpty() && api.calls.get() == 0)
                                    confirmed = true
                                    stage("trust-confirmed")
                                    cli.prompt(task, trustWorkspace = true)
                                } else {
                                    if (failure != null || flow != null) {
                                        failureReason = event["reason"] as? String ?: ""
                                        failureMessage = event["message"] as? String ?: ""
                                        if (failureReason == "modelRequest" && failure != null) {
                                            check(event["errorBrowser"] == true)
                                            check((event["errorAccounts"] == true) == (failure in setOf("401","402","403","404")))
                                        }
                                        stage("model-error")
                                    } else stage(if (event["reason"] == "channel") "denied" else "failed")
                                    done.send(false)
                                }
                            }
                        }
                    }
                    val reader = launch { cli.run(link.config()) }
                    try {
                        val completed = done.receive()
                        if (flow != null) {
                            val snapshot = flow == "search" || flow == "direct"
                            val requests = when (flow) { "search" -> 4; "direct" -> 3; else -> 2 }
                            check(api.calls.get() == requests && grants.get() == requests) {
                                "模型请求或授权次数不符，检查工具回执和自动重试"
                            }
                            checkNotNull(scenario).verifyClaudeFlow(snapshot)
                            check(output == api.reply) { "回复须保留合成正文，不能吞字、重复或带出错误详情" }
                            if (snapshot) {
                                check(completed && failureReason.isEmpty() && !api.injected)
                            } else {
                                check(!completed && api.injected && failureReason == "modelIncomplete")
                                check("DeepSeek" in failureMessage && "浏览器" in failureMessage && "未完成" in failureMessage)
                                check((if (flow == "refusal") "拒绝" else "中断") in failureMessage)
                                check(!Regex("[0-9]{3}").containsMatchIn(failureMessage))
                                check("登录、模型或网络" !in failureMessage && "Incomplete response" !in failureMessage)
                            }
                            stage("verified-claude-$flow")
                            return@use
                        }
                        if (failure == "local" || failure == "pregrant") {
                            check(!completed && !api.injected && api.calls.get() == 1 && grants.get() == 2)
                            checkNotNull(scenario).verifyOpenedOnce()
                            check(failureReason == (if (failure == "local") "modelIncomplete" else "channel") && output.isEmpty())
                            check("浏览器" in failureMessage && "本机" in failureMessage && "未完成" in failureMessage)
                            check(listOf("401","403","DeepSeek","登录").none { it in failureMessage })
                            check(withContext(agentStorageIo) { profiles.get(id).getBoolean("signedIn") })
                            stage("verified-model-$failure")
                            return@use
                        }
                        if (failure != null) {
                            check(!completed && api.injected) { "未触发预期的上游错误" }
                            check(api.calls.get() == 2 && grants.get() == 2) { "工具完成后不应重试模型调用" }
                            checkNotNull(scenario).verifyOpenedOnce()
                            check(output.isEmpty()) { "不应将 API 错误回显为模型回复" }
                            check(failureReason == "modelRequest")
                            val status = if (failure == "timeout") "504" else failure
                            check("DeepSeek" in failureMessage && "浏览器" in failureMessage)
                            check(Regex("(?<![0-9])$status(?![0-9])").containsMatchIn(failureMessage))
                            check("登录、模型或网络" !in failureMessage && "Channel unavailable" !in failureMessage)
                            check(withContext(agentStorageIo) { profiles.get(id).getBoolean("signedIn") } == (status != "401"))
                            stage("verified-model-$status")
                            return@use
                        }
                        assertTrue("CLI 失败，上游请求次数 ${api.calls.get()}", completed)
                        assertTrue("没有收到合成回复", "DOUYA_OK" in output)
                        assertEquals(if (browser) 6 else if (extensions) 9 else if (tools) 2 else 1, api.calls.get())
                        stage("completed")
                        if (program == AgentProgram.CODEX && tools) {
                            output = ""
                            cli.prompt("Continue with DOUYA_OK only.")
                            assertTrue(done.receive())
                            assertTrue("没有收到第二轮回复", "DOUYA_OK" in output)
                            assertEquals(3, api.calls.get())
                            stage("resumed")
                        }
                    } finally { reader.cancelAndJoin() }
                }
                while (runtime.localAgentCount != 0) delay(50)
            }
            local?.verify(runtime)
            profiles.changeAccess(id, mapOf("visible" to listOf("DSH")))
            check(runCatching { link.authorize(profiles) }.isFailure)
            isolated()
            stage("released")
        } finally {
            PlanPort.attach(runtime,app.planAccounts.broker)
            ChannelHost.refreshPlans()
            scenario?.close()
            local?.close()
            if (sample != null) check(sample.delete())
        }
    }

    /** 用实际 CLI 的恢复文件走完三次输入。被本地拒绝的内容不能随下一轮到达合成上游。 */
    @Test fun rejectedEffortCannotReachNextRequest(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        runtime.backends.requireIdle()
        val vault = object : SecretVault {
            private val db = java.util.concurrent.ConcurrentHashMap<String,String>()
            override fun get(name: String) = db[name]
            override fun put(name: String, value: String) { db[name] = value }
            override fun remove(name: String) { db.remove(name) }
        }
        val accepted = "CHECK_ACCEPTED_A"
        val rejected = "CHECK_REJECTED_B"
        val fresh = "CHECK_CONTINUE_C"
        val seen = java.util.concurrent.CopyOnWriteArrayList<List<Boolean>>()
        val api = Inference(false,null,"deepseek-flash") { data ->
            seen.add(listOf(accepted,rejected,fresh).map { data.contains(it) })
        }
        val service = PlanBroker(vault,OpenAiPlanApi,deepSeekApi = api)
        val profiles = AccountProfiles(vault)
        val program = AgentProgram.CODEX
        val id = service.deepSeek.connect("fixture-deepseek")
        profiles.changeAccess(id,mapOf("visible" to listOf(program.name)))
        val choice = AgentModelChoice(id,profiles.launchOptions().single()["revision"] as String,api.model)
        val route = profiles.bindChoice(program,choice)
        check(route.hosted && route.canChooseEffort(profiles.get(id)) && route.ensureEngine(runtime))
        val thread = AgentThread(program).apply {
            channel = route
            connection = "isolated"
            activeModel = api.model
            effortSupported = true
        }
        try {
            PlanPort.attach(runtime,service)
            withTimeout(150000L) {
                runtime.openProgram(program,null).use { pipe ->
                    val events = kotlinx.coroutines.channels.Channel<String>(4)
                    val cli = CliSession(program,pipe,false,{ route.authorize(profiles) }) { frame ->
                        thread.update(frame)
                        when (frame["type"]) {
                            "ready","done" -> events.send(frame["type"] as String)
                            "error" -> events.send(frame["reason"] as? String ?: "error")
                        }
                    }
                    val reader = launch { cli.run(route.config()) }
                    suspend fun ask(text: String, effort: String? = null): String {
                        thread.draft = text
                        thread.stageSend(text)
                        thread.dispatchPrompt()
                        cli.prompt(text,reasoningEffort=effort)
                        return events.receive()
                    }
                    try {
                        assertEquals("ready",events.receive())
                        assertEquals("done",ask(accepted))
                        assertEquals(listOf(listOf(true,false,false)),seen.toList())
                        assertEquals("reasoningContext",ask(rejected,"high"))
                        assertEquals(1,api.calls.get())
                        val before = thread.draft == rejected && thread.history.none { it["text"] == rejected }
                        val detached = thread.archiveSession.isEmpty()
                        assertEquals("done",ask(fresh))
                        assertEquals(2,api.calls.get())
                        assertEquals(true,seen[1][0])
                        assertEquals(false,seen[1][1])
                        assertEquals(true,seen[1][2])
                        assertTrue("本地拒绝后应保留草稿且不写入已发送历史",before)
                        assertTrue("不能恢复含未发送消息的 CLI 线程",detached)
                    } finally { reader.cancelAndJoin() }
                }
                while (runtime.localAgentCount != 0) delay(50)
            }
            isolated()
        } finally {
            PlanPort.attach(runtime,app.planAccounts.broker)
            ChannelHost.refreshPlans()
        }
    }

    private class Inference(
        private val tools: Boolean, private val failure: String?,
        val model: String = "deepseek-test-code", private val flow: String? = null,
        private val inspect: (String) -> Unit = {}
    ) : DeepSeekApi {
        // 随机正文不在提示词和工具回执中；句号结尾不会触发敏感前缀缓冲。
        val reply = if (flow == null) "DOUYA_OK" else "DOUYA_" + java.util.UUID.randomUUID() + "。"
        @Volatile var injected = false
            private set
        @Volatile var scenario: BrowserToolScenario? = null
        @Volatile var local: IndependentToolsScenario? = null
        val calls = AtomicInteger()
        val marker = "READ_" + java.util.UUID.randomUUID()
        @Volatile var readPath: String? = null
        private var listModels = false
        override fun initialize(data: JSONObject): JSONObject = error("无真实授权")
        override fun exchange(data: JSONObject): JSONObject = error("无真实授权")
        override fun cancel(data: JSONObject) = Unit
        override fun logout(token: String) = Unit
        override fun list(token: String): JSONObject {
            check(token == "fixture-deepseek")
            return JSONObject().put("data",JSONArray().put(JSONObject().put("id","deepseek-test"))
                .put(JSONObject().put("id",model)))
        }
        override suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: OutputStream) {
            val turn = calls.incrementAndGet()
            val text = data.body.toString(Charsets.UTF_8)
            val input = JSONObject(text)
            inspect(text)
            check(token == "fixture-deepseek" && token !in text)
            check(input.getString("model") == model && input.getBoolean("stream"))
            val interrupted = flow in setOf("disconnect","refusal") && turn == 2
            val web = if (flow != null) {
                check(input.getJSONObject("thinking").getString("type") == "disabled")
                val browser = checkNotNull(scenario)
                when (flow) {
                    "search" -> browser.search(turn, input)
                    "direct" -> browser.direct(turn, input)
                    else -> browser.opening(turn, input)
                }
            } else if (failure != null) {
                val action = checkNotNull(scenario).opening(turn, input)
                if (turn == 2) {
                    // 第二次请求已经经过宿主协议校验。仅当模型收到了实际导航回执时才模拟上游失败。
                    injected = true
                    if (failure == "timeout") throw SocketTimeoutException()
                    throw PlanApiFailure(failure.toInt())
                }
                checkNotNull(action)
            } else scenario?.next(turn, input) ?: local?.next(turn,input)
            val invoke = web != null || (tools && turn == 1)
            if (tools && turn == 2) {
                val blocks = input.getJSONArray("messages").objects().flatMap {
                    it.optJSONArray("content")?.objects().orEmpty()
                }
                val result = blocks.first { it.optString("type") == "tool_result" && it.optString("tool_use_id") == "call_plan_1" }
                check(!result.optBoolean("is_error") && result.has("content"))
                if (readPath != null) {
                    val read = blocks.single { it.optString("type") == "tool_use" }
                    check(read.getString("name") == "Read" && read.getJSONObject("input").getString("file_path") == readPath)
                    check(marker in result.toString())
                }
                if (listModels) check("model" in result.toString().lowercase() && "rejected" !in result.toString().lowercase())
            }
            fun event(type: String, fields: String) {
                val record = JSONObject(fields).put("type",type)
                output.write("event: $type\ndata: $record\n\n".toByteArray())
                output.flush()
            }
            val tool = web?.first ?: if (invoke) {
                val methods = input.getJSONArray("tools").objects().map { it.getString("name") }
                // 只从实际声明里选，不输出参数或项目内容。合成读文件用例不能降级到其他工具。
                val allowed = if (readPath != null) listOf("Read") else
                    listOf("list_agent_models","update_plan","TaskList","ToolSearch","TodoWrite")
                val selected = allowed.firstOrNull { it in methods }
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putString("toolFixture", selected ?: "unavailable")
                })
                checkNotNull(selected)
            } else ""
            if (invoke) listModels = tool == "list_agent_models"
            started()
            event("message_start","""{"message":{"type":"message","role":"assistant","id":"msg_$turn",
                "model":"$model","content":[],"usage":{"input_tokens":5,"output_tokens":0}}}""")
            if (invoke) {
                event("content_block_start","""{"index":0,"content_block":{"type":"tool_use","id":"call_plan_$turn","name":"$tool","input":{}}}""")
                val args = web?.second ?: when (tool) {
                    "Read" -> JSONObject().put("file_path",checkNotNull(readPath)).toString()
                    "list_agent_models", "TaskList" -> "{}"
                    "ToolSearch" -> """{"query":"select:TaskList"}"""
                    "update_plan" -> """{"plan":[{"step":"Check the output","status":"completed"}]}"""
                    else -> """{"todos":[{"content":"Check the output","activeForm":"Checking","status":"completed"}]}"""
                }
                event("content_block_delta","""{"index":0,"delta":{"type":"input_json_delta","partial_json":${JSONObject.quote(args)}}}""")
            } else {
                event("content_block_start","""{"index":0,"content_block":{"type":"text","text":""}}""")
                for (part in listOf("DOUYA_",reply.removePrefix("DOUYA_")))
                    event("content_block_delta","""{"index":0,"delta":{"type":"text_delta","text":"$part"}}""")
            }
            event("content_block_stop","""{"index":0}""")
            val reason = when {
                invoke -> "tool_use"
                interrupted && flow == "refusal" -> "refusal"
                else -> "end_turn"
            }
            event("message_delta","""{"delta":{"stop_reason":"$reason"},"usage":{"output_tokens":2}}""")
            // 只有收到真实导航回执才走到第二轮。断流用例在结束帧前关闭，拒绝用例发送完整拒绝。
            if (interrupted && flow == "disconnect") {
                injected = true
                return
            }
            event("message_stop","{}")
            if (interrupted) injected = true
        }
    }
}
