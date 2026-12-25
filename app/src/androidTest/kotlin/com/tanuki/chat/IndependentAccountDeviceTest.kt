package com.tanuki.chat

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.agents.CliSession
import com.tanuki.runtime.*
import java.io.File
import java.io.OutputStream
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
        val browser = args.getString("browserTurn") == "yes"
        require(listOf(tools,browser,extensions).count { it } <= 1)
        val api = Inference(tools)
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
        try {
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
                    val done = kotlinx.coroutines.channels.Channel<Boolean>(2)
                    lateinit var cli: CliSession
                    cli = CliSession(program, pipe, false, {
                        stage("authorization")
                        link.authorize(profiles)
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
                                    stage(if (event["reason"] == "channel") "denied" else "failed")
                                    done.send(false)
                                }
                            }
                        }
                    }
                    val reader = launch { cli.run(link.config()) }
                    try {
                        val completed = done.receive()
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
        }
    }

    private class Inference(private val tools: Boolean) : DeepSeekApi {
        @Volatile var scenario: BrowserToolScenario? = null
        @Volatile var local: IndependentToolsScenario? = null
        val calls = AtomicInteger()
        private var listModels = false
        val model = "deepseek-test-code"
        override fun initialize(data: JSONObject): JSONObject = error("无真实授权")
        override fun exchange(data: JSONObject): JSONObject = error("无真实授权")
        override fun cancel(data: JSONObject) = Unit
        override fun logout(token: String) = Unit
        override fun list(token: String): JSONObject {
            check(token == "fixture-deepseek")
            return JSONObject().put("data",JSONArray().put(JSONObject().put("id","deepseek-test"))
                .put(JSONObject().put("id",model)))
        }
        override suspend fun stream(token: String, data: ByteArray, started: () -> Unit, output: OutputStream) {
            val turn = calls.incrementAndGet()
            val text = data.toString(Charsets.UTF_8)
            val input = JSONObject(text)
            check(token == "fixture-deepseek" && token !in text)
            check(input.getString("model") == model && input.getBoolean("stream"))
            val web = scenario?.next(turn, input) ?: local?.next(turn,input)
            val invoke = web != null || (tools && turn == 1)
            if (tools && turn == 2) {
                val blocks = input.getJSONArray("messages").objects().flatMap {
                    it.optJSONArray("content")?.objects().orEmpty()
                }
                val result = blocks.first { it.optString("type") == "tool_result" && it.optString("tool_use_id") == "call_plan_1" }
                if (listModels) check("model" in result.toString().lowercase() && "rejected" !in result.toString().lowercase())
            }
            fun event(type: String, fields: String) {
                val record = JSONObject(fields).put("type",type)
                output.write("event: $type\ndata: $record\n\n".toByteArray())
                output.flush()
            }
            val tool = web?.first ?: if (invoke) {
                val methods = input.getJSONArray("tools").objects().map { it.getString("name") }
                listOf("list_agent_models","update_plan","TodoWrite").first { it in methods }
            } else ""
            if (invoke) listModels = tool == "list_agent_models"
            started()
            event("message_start","""{"message":{"type":"message","role":"assistant","id":"msg_$turn",
                "model":"$model","content":[],"usage":{"input_tokens":5,"output_tokens":0}}}""")
            if (invoke) {
                event("content_block_start","""{"index":0,"content_block":{"type":"tool_use","id":"call_plan_$turn","name":"$tool","input":{}}}""")
                val args = web?.second ?: when (tool) {
                    "list_agent_models" -> "{}"
                    "update_plan" -> """{"plan":[{"step":"Check the output","status":"completed"}]}"""
                    else -> """{"todos":[{"content":"Check the output","activeForm":"Checking","status":"completed"}]}"""
                }
                event("content_block_delta","""{"index":0,"delta":{"type":"input_json_delta","partial_json":${JSONObject.quote(args)}}}""")
            } else {
                event("content_block_start","""{"index":0,"content_block":{"type":"text","text":""}}""")
                for (part in listOf("DOUYA_","OK"))
                    event("content_block_delta","""{"index":0,"delta":{"type":"text_delta","text":"$part"}}""")
            }
            event("content_block_stop","""{"index":0}""")
            val reason = if (invoke) "tool_use" else "end_turn"
            event("message_delta","""{"delta":{"stop_reason":"$reason"},"usage":{"output_tokens":2}}""")
            event("message_stop","{}")
        }
    }
}
