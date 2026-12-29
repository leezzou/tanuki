package com.tanuki

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.agents.CliSession
import com.tanuki.chat.*
import com.tanuki.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** 仅隔离设备显式启用。请求只有固定的合成句子，不读取已保存账号、工作区文件或会话。 */
class OfficialCliTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val runtime get() = (context.applicationContext as TanukiApp).runtime
    private val args get() = InstrumentationRegistry.getArguments()
    private fun isolated() {
        assumeTrue(args.getString("douyaFixture") == "isolated")
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
    }

    /** 在手工装载的 Ubuntu + Node 测试根中跑真实安装管线。已有同名引擎时禁止覆盖。 */
    @Test fun installVerifiedFixture(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        assumeTrue(args.getString("prepareEngine") == "verified")
        check(runtime.awaitInitialized())
        val version = RuntimeManager.DSH
        check(!java.io.File(runtime.paths.engines, version).exists())
        check(runtime.mutation.tryLock())
        try {
            runtime.requireLocalAgentsIdle()
            check(!runtime.hasLiveChild)
            runtime.installEngine(version)
            assertTrue(DshVersions.isLockVerified(runtime.paths.engines, version))
        } finally {
            runtime.mutation.unlock()
        }
    }

    @Test fun privateArchiveRoundTrip(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        val store = AgentFiles(context)
        val vault = AndroidKeystoreVault(store, "douya.instrumentation.archive")
        val id = UUID.randomUUID().toString()
        val archive = AgentArchive(store, vault, id)
        val source = AgentThread(AgentProgram.QWEN).apply {
            begin("档案合成文本")
            update(mapOf("type" to "chunk", "text" to "测试完成"))
            update(mapOf("type" to "done"))
            continuation = "synthetic-thread"
        }
        try {
            source.begin("下一条合成提问")
            source.update(mapOf("type" to "chunk", "text" to "已显示的部分"))
            source.draft = "临时草稿"
            source.endConnection()
            archive.snapshot(source).invoke()
            val restored = archive.load().single()
            assertTrue(restored.archived)
            assertEquals(source.continuation, restored.continuation)
            assertEquals(source.latest, restored.latest)
            assertEquals("临时草稿", restored.draft)
            assertTrue(restored.lastUsed > 0)
            assertEquals(source.lastUsed, restored.lastUsed)
            assertEquals(true, restored.history.last()["interrupted"])
            assertNull(restored.draftHint)
            assertTrue(AgentArchive(store, vault, "different-$id").load().isEmpty())
            val file = store.names("threads_").single { it.endsWith(source.id) }
            assertFalse(store.getString(file)!!.contains("档案合成文本"))
            // 暂停期间关闭再恢复，不把临时气泡、未确认的提问或厂商恢复标识写进会话。
            source.channel = com.tanuki.chat.ChannelBinding("fixture","r1","qwen",AgentProgram.QWEN,false)
            source.stageSend(source.draft)
            source.dispatchPrompt()
            archive.snapshot(source).invoke()
            val waiting = archive.load().single()
            assertEquals("", waiting.continuation)
            assertEquals("临时草稿", waiting.draft)
            assertEquals(restored.history, waiting.history)
            source.update(mapOf("type" to "error", "reason" to "channel"))
            source.endConnection()
            archive.snapshot(source).invoke()
            assertEquals(restored.history, archive.load().single().history)
        } finally { archive.delete(source.id) }
        assertTrue(archive.load().isEmpty())
    }

    /** 仅给显式指定的隔离模拟器安装缺失的测试 CLI，复用用户在界面点击安装时的通道。 */
    @Test fun addMissingProgram(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        assumeTrue(args.containsKey("prepareMissing"))
        val program = AgentProgram.valueOf(requireNotNull(args.getString("prepareMissing")))
        require(program != AgentProgram.CUSTOM)
        suspend fun setup(install: Boolean) = withTimeout(760_000L) {
            runtime.openAgentSetup(program, install, null).use { pipe ->
                val cancel = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { pipe.close() }
                }
                try { readSetup(pipe.input) {} } finally { cancel.cancel() }
            }
        }
        when (val current = setup(false)) {
            "INSTALLED", "AVAILABLE" -> return@runBlocking
            "MISSING" -> {
                assertEquals("INSTALLED", setup(true))
                assertEquals("INSTALLED", setup(false))
            }
            else -> error(current)
        }
    }

    /** 读取安装状态时不启动任何 CLI。只核对隔离设备中主动指定的已装程序。 */
    @Test fun installedProgramInventory(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        val names = args.getString("installedPrograms").orEmpty()
        assumeTrue(names.isNotBlank())
        check(runtime.awaitInitialized())
        val results = withTimeout(40_000L) {
            runtime.openAgentInventory(null).use { pipe ->
                val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { pipe.close() }
                }
                try { readAgentInventory(pipe.input) } finally { closer.cancel() }
            }
        }
        assertEquals(AgentProgram.entries.toSet(), results.keys)
        names.split(',').forEach { assertEquals(it, "INSTALLED", results[AgentProgram.valueOf(it)]) }
    }

    @Test fun localGatewayTurn(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        assumeTrue(args.containsKey("gatewayAgent"))
        // 为逐项指定装载器，夹具直接打开启动器。先和生产 localPipe 一样等待冷启动恢复释放环境锁。
        check(withTimeout(60_000) { runtime.awaitInitialized() } && runtime.components.baseReady())
        val agent = AgentProgram.valueOf(requireNotNull(args.getString("gatewayAgent")))
        // 仅在隔离测试显式要求时记录累计耗时，不收集网关地址、请求、响应或命令行。
        val started = android.os.SystemClock.elapsedRealtime()
        fun measure(stage: String) {
            if (args.getString("measureStages") != "true") return
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("timing", "$stage=${android.os.SystemClock.elapsedRealtime() - started}ms")
            })
        }
        val provider = when (agent) {
            AgentProgram.GEMINI, AgentProgram.ANTIGRAVITY -> "google"
            AgentProgram.CLAUDE -> "anthropic"
            AgentProgram.QWEN, AgentProgram.CODEX, AgentProgram.PI, AgentProgram.OPENCODE, AgentProgram.GOOSE -> "openai"
            else -> error("此用例不允许登录或执行自定义程序")
        }
        val suffix = if (provider == "google") "/v1beta" else "/v1"
        val sharing = args.getString("sharedGateway")
        if (agent == AgentProgram.ANTIGRAVITY) require(sharing in setOf("magpie", "translate"))
        var authorize: (suspend () -> JSONObject)? = null
        var granted = false
        val plan = if (sharing == "plan") PlanFixture(context.applicationContext as TanukiApp) else null
        try {
            val config = if (plan != null) {
                plan.connect()
                val binding = plan.binding(agent)
                authorize = { binding.authorize(plan.profiles).also { granted = true } }
                binding.config().also { check(!it.has("apiKey") && !it.has("baseUrl")) }
            } else if (sharing in setOf("magpie","translate")) {
                // 独立的内存后端只保留本次合成记录。复用真实 Keystore、协议选择和凭据投影路径。
                val encrypted = mutableMapOf<String, String>()
                val backing = object : KeyValueStore {
                    override fun getString(key: String) = encrypted[key]
                    override fun putString(key: String, value: String) { encrypted[key] = value }
                    override fun remove(key: String) { encrypted.remove(key) }
                    override fun clear() = encrypted.clear()
                }
                val vault = AndroidKeystoreVault(backing, "douya.instrumentation.magpie")
                val profiles = AccountProfiles(vault)
                val programs = listOf("CODEX", "CLAUDE", "GEMINI", "QWEN", "OPENCODE", "PI", "GOOSE")
                val model = "deepseek/deepseek-flash"
                val source = if(sharing=="magpie") "magpie" else "openai"
                val profileId = profiles.save(mapOf("name" to "合成共享网关", "provider" to source, "model" to model,
                    "models" to listOf(model,"fixture-other"),
                    "baseUrl" to "http://127.0.0.1:3425/v1", "noAuth" to true, "agents" to programs))
                assertFalse(encrypted.values.single().contains(model))
                val restored = AccountProfiles(vault)
                assertEquals(programs.toSet(), (restored.list().single()["agents"] as List<*>).toSet())
                if (agent == AgentProgram.ANTIGRAVITY) {
                    // 验证原七个程序的授权不会延伸到新增助手，随后显式授权同一渠道。
                    assertFalse(ChannelAccess.allowed(restored.get(profileId), agent.name))
                    restored.changeAccess(profileId,mapOf("visible" to programs + agent.name, "antigravity" to true))
                    restored.assign(agent,profileId,model)
                }
                val binding=requireNotNull(restored.binding(agent))
                assertEquals(model,binding.model)
                assertTrue(model in ModelChannel.models(binding.requireAvailable(restored)))
                authorize = { binding.authorize(restored).also { granted=true } }
                binding.config().also {
                    assertFalse(it.has("apiKey"))
                    assertFalse(it.has("baseUrl"))
                }
            } else JSONObject().put("provider", provider).put("baseUrl", "http://127.0.0.1:3425$suffix")
                .put("noAuth", true).put("model", "deepseek/deepseek-flash")
            measure("config")
            if (authorize==null) assertTrue(config.getString("model") in ModelChannel.models(config))
            measure("catalog")
            val request = AgentSetupRequest.launch(context, agent)
            val leases = LocalAgentLeases(Mutex(), this) {}
            withTimeout(150000L) {
                val mode = args.getString("bridgeMode")?.let(EngineLaunchMode::valueOf) ?: EngineLaunchMode.PROOT
                var selected = EngineLaunchMode.PROOT
                leases.open({}, spawn = { runtime.launcher.spawnSelectedAgent(agent.argv, request, mode) { selected = it } }).use { pipe ->
                    assertEquals(mode, selected)
                    measure("launch")
                    var text = ""
                    val done = CompletableDeferred<Boolean>()
                    val prompt = "Reply with DOUYA_OK only. Do not use any tools."
                    val trustFixture = agent == AgentProgram.GEMINI && args.getString("trustTestWorkspace") == "true"
                    var approved = false
                    lateinit var session: CliSession
                    session = CliSession(agent, pipe, false, authorize) { event ->
                        when (event["type"]) {
                            "ready" -> {
                                measure("ready")
                                session.prompt(prompt)
                            }
                            "chunk" -> {
                                if (text.isEmpty()) measure("firstReply")
                                text += event["text"]
                            }
                            "error" -> if (trustFixture && !approved && event["reason"] == "workspaceTrust") {
                                approved = true
                                session.prompt(prompt, trustWorkspace = true)
                            } else done.complete(false)
                            "done" -> done.complete(true)
                        }
                    }
                    val reader = launch { session.run(config) }
                    try {
                        assertTrue("CLI 未成功结束", done.await())
                        measure("completed")
                        if(authorize!=null)assertTrue("未实际调用渠道",granted)
                        assertTrue("未收到合成回复", text.contains("DOUYA_OK"))
                        if (trustFixture) assertTrue("未验证首次拒绝及明确重试", approved)
                    } finally { reader.cancelAndJoin() }
                }
                while (leases.count > 0) delay(100)
                measure("released")
            }
            plan?.checkRequests()
        } finally { plan?.close() }
    }
}
