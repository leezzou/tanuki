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
            archive.snapshot(source).invoke()
            val restored = archive.load().single()
            assertTrue(restored.archived)
            assertEquals(source.continuation, restored.continuation)
            assertEquals(source.latest, restored.latest)
            assertTrue(AgentArchive(store, vault, "different-$id").load().isEmpty())
            val file = store.names("threads_").single { it.endsWith(source.id) }
            assertFalse(store.getString(file)!!.contains("档案合成文本"))
        } finally { archive.delete(source.id) }
        assertTrue(archive.load().isEmpty())
    }

    /** 仅给显式指定的隔离模拟器安装缺失的测试 CLI，复用用户在界面点击安装时的通道。 */
    @Test fun addMissingProgram(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        assumeTrue(args.containsKey("prepareMissing"))
        val program = AgentProgram.valueOf(requireNotNull(args.getString("prepareMissing")))
        require(program in setOf(AgentProgram.PI, AgentProgram.OPENCODE))
        suspend fun setup(install: Boolean) = withTimeout(660_000L) {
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

    @Test fun localGatewayTurn(): Unit = runBlocking(Dispatchers.IO) {
        isolated()
        assumeTrue(args.containsKey("gatewayAgent"))
        val agent = AgentProgram.valueOf(requireNotNull(args.getString("gatewayAgent")))
        check(agent in setOf(AgentProgram.QWEN, AgentProgram.CODEX, AgentProgram.PI, AgentProgram.OPENCODE))
        val config = JSONObject().put("provider", "openai").put("baseUrl", "http://127.0.0.1:3425/v1")
            .put("noAuth", true).put("model", "deepseek/deepseek-flash")
        assertTrue(config.getString("model") in ModelChannel.models(config))
        val request = AgentSetupRequest.launch(context, agent)
        val leases = LocalAgentLeases(Mutex(), this) {}
        withTimeout(150000L) {
            val mode = args.getString("bridgeMode")?.let(EngineLaunchMode::valueOf) ?: EngineLaunchMode.PROOT
            var selected = EngineLaunchMode.PROOT
            leases.open({}, { runtime.launcher.spawnSelectedAgent(agent.argv, request, mode) { selected = it } }).use { pipe ->
                assertEquals(mode, selected)
                var text = ""
                val done = CompletableDeferred<Boolean>()
                lateinit var session: CliSession
                session = CliSession(agent, pipe, false) { event ->
                    when (event["type"]) {
                        "ready" -> session.prompt("Reply with DOUYA_OK only. Do not use any tools.")
                        "chunk" -> text += event["text"]
                        "done", "error" -> done.complete(event["type"] == "done")
                    }
                }
                val reader = launch { session.run(config) }
                try {
                    assertTrue("CLI 未成功结束", done.await())
                    assertTrue("未收到合成回复", text.contains("DOUYA_OK"))
                } finally { reader.cancelAndJoin() }
            }
            while (leases.count > 0) delay(100)
        }
    }
}
