package com.tanuki.chat

import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.agents.CliSession
import com.tanuki.agents.DeviceTools
import com.tanuki.runtime.*
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 自选的匿名回环验收。真实 Claude Code、渠道转换、MCP、原生浏览器和网页回读，禁止任意工具。 */
class BrowserLoopbackDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as TanukiApp
    private val runtime get() = app.runtime
    private val start = SystemClock.elapsedRealtime()
    private val agent = AgentProgram.CLAUDE
    @Volatile private var phase = "guard"

    private fun stage(name: String) {
        phase = name
        instrumentation.sendStatus(2,Bundle().apply {
            putString("browserLoopback","$name ms=" + (SystemClock.elapsedRealtime() - start))
        })
    }

    private class Memory : SecretVault {
        private val rows = ConcurrentHashMap<String,String>()
        override fun get(name: String) = rows[name]
        override fun put(name: String, value: String) { rows[name] = value }
        override fun remove(name: String) { rows.remove(name) }
        fun clear() = rows.clear()
    }

    private suspend fun isolated() {
        check(instrumentation.targetContext.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        check(runtime.awaitInitialized() && runtime.components.baseReady())
        val state = runtime.state.value
        check(!runtime.components.state.value.dshInstalled && !File(runtime.paths.state,"installed.json").exists())
        check(DshVersions.installedVersions(runtime.paths.engines).isEmpty())
        check(state.remote.usingPhone && !state.remote.connected && state.environment == EnvironmentState.READY)
        check(!state.operationActive && !runtime.hasActiveOperation && state.service == ServiceState.STOPPED)
        check(runtime.localAgentCount == 0 && !runtime.hasLiveChild && runtime.terminals.list().isEmpty())
        check(!runtime.backends.stopped && !runtime.backends.current.getCapabilities().privileged)
        runtime.backends.requireIdle()
        val root = runtime.backends.current.workspace.projectsRoot().canonicalFile
        check(root == runtime.paths.workspaces.canonicalFile)
        for (name in listOf(".claude",".mcp.json","CLAUDE.md","CLAUDE.local.md",".git")) {
            check(Files.notExists(File(root,name).toPath(),NOFOLLOW_LINKS))
        }
        // 不接受 PATH 下的同名程序。仅使用安装器登记的官方 Linux ARM64 入口。
        val dir = File(runtime.paths.home,".local/share/douya-cli/CLAUDE")
        val version = Os.readlink(File(dir,"current").absolutePath)
        check(AgentUpgrade.valid(version))
        val modules = File(dir,"$version/node_modules")
        val binary = File(modules,".bin/claude").canonicalFile
        check(modules.canonicalFile == modules && binary.isFile &&
            binary == File(modules,"@anthropic-ai/claude-code-linux-arm64/claude"))
        withContext(Dispatchers.Main.immediate) { check(app.browserController == null) }
    }

    private fun route(profiles: AccountProfiles, relay: BrowserLoopbackRelay): ChannelBinding {
        val id = profiles.save(mapOf(
            "name" to "临时浏览器验收","provider" to "openai","baseUrl" to relay.endpoint,
            "apiKey" to relay.capability,"model" to relay.model,"models" to listOf(relay.model),
            "agents" to emptyList<String>(),"visible" to listOf(agent.name)
        ))
        check(ChannelAccess.visible(profiles.get(id)) == listOf(agent.name))
        val row = profiles.launchOptions().single()
        check(row["id"] == id && relay.model in (row["models"] as List<*>))
        val binding = profiles.bindChoice(agent,AgentModelChoice(id,row["revision"] as String,relay.model))
        check(binding.agent == agent && !binding.hosted && !binding.account && !binding.config().has("apiKey"))
        return binding
    }

    private suspend fun exercise(
        binding: ChannelBinding, profiles: AccountProfiles, relay: BrowserLoopbackRelay, tools: DeviceTools
    ): Unit = coroutineScope {
        val grants = AtomicInteger()
        val completion = CompletableDeferred<Boolean>()
        val answer = StringBuilder()
        val phases = mutableListOf<Pair<String,String>>()
        var authorized = false
        var prompted = false
        runtime.openProgram(agent,null).use { pipe ->
            stage("launched")
            lateinit var cli: CliSession
            cli = CliSession(agent,pipe,false,{
                check(grants.incrementAndGet() <= 3)
                binding.authorize(profiles).also {
                    // 密钥只应出现在测试服务实际收到的 HTTP 头，桥只能拿到单次票据。
                    check(it.opt("provider") == "openai" && it.opt("mode") == "chat" && it.optInt("core") == 1)
                    check(it.getString("ticket").isNotBlank() && !it.has("apiKey") && !it.has("baseUrl"))
                    check(relay.capability !in it.toString() && relay.endpoint !in it.toString())
                }
            },tools,verifyTools = {
                withContext(agentStorageIo) { binding.issue(profiles).isEmpty() }
            }) { event ->
                when (event["type"]) {
                    "ready" -> {
                        check(!prompted)
                        prompted = true
                        stage("ready")
                        cli.prompt(relay.task)
                    }
                    "authorized" -> { check(!authorized); authorized = true; stage("authorized") }
                    "tool" -> {
                        check(authorized && phases.size < 4)
                        val id = event["callId"] as String
                        val status = event["status"] as String
                        check(status == if (phases.size % 2 == 0) "running" else "completed")
                        if (phases.size % 2 == 1) check(phases.last().first == id)
                        else check(phases.none { it.first == id })
                        phases.add(id to status)
                        stage("tool-" + phases.size + "-" + status)
                    }
                    "chunk" -> {
                        check(authorized && answer.length < 4096)
                        answer.append(event["text"] as String)
                    }
                    "done" -> completion.complete(true)
                    "error" -> {
                        val code = event["reason"] as? String
                        stage(if (code in setOf("channel","modelRequest","modelIncomplete","workspaceProc"))
                            "failed-$code" else "failed-cli")
                        completion.complete(false)
                    }
                }
            }
            val reader = launch {
                try { cli.run(binding.config()) } finally { completion.complete(false) }
            }
            try {
                check(completion.await())
                check(authorized && grants.get() == 3 && phases.size == 4)
                check(answer.toString().trim() == relay.marker)
                stage("marker-confirmed")
            } finally {
                withContext(NonCancellable) {
                    cli.close()
                    reader.cancelAndJoin()
                }
            }
        }
    }

    private suspend fun drained() = withTimeout(30_000) {
        while (runtime.hasLiveChild || runtime.localAgentCount != 0) delay(50)
    }

    private suspend fun runFixture(): Unit = coroutineScope {
        isolated()
        val vault = Memory()
        val profiles = AccountProfiles(vault)
        val home = BrowserLoopbackHome(runtime)
        val relay = BrowserLoopbackRelay(::stage)
        val page = BrowserLoopbackPage(runtime,relay,::stage)
        val listener = launch(Dispatchers.IO) { relay.serve() }
        try {
            val binding = route(profiles,relay)
            check(binding.ensureEngine(runtime))
            home.create(binding)
            stage("isolated-home")
            val tools = page.open()
            exercise(binding,profiles,relay,tools)
            drained()
            relay.verify()
            page.verify()
            home.verify()
            stage("verified")
        } finally {
            withContext(NonCancellable) {
                try {
                    relay.close()
                    listener.cancelAndJoin()
                } finally {
                    vault.clear()
                    try { page.close() } finally { drained(); home.close() }
                }
            }
        }
        isolated()
        stage("released")
    }

    @Test fun releaseBrowserFixture(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "clean-base" &&
            args.getString("browserLoopbackCleanup") == "confirm-test-profile")
        isolated()
        withContext(Dispatchers.Main.immediate) { BrowserLoopbackPage.release(instrumentation.targetContext) }
        stage("profile-removed")
    }

    @Test fun verifyBrowserFixtureReleased(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "clean-base" &&
            args.getString("browserLoopbackCleanup") == "verify-test-profile")
        isolated()
        withContext(Dispatchers.Main.immediate) { BrowserLoopbackPage.verifyRelease(instrumentation.targetContext) }
        stage("profile-gone")
    }

    @Test fun claudeReadsPageMarker(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "clean-base" && args.getString("browserLoopback") == "127.0.0.1:3425")
        try {
            withTimeout(250_000) { runFixture() }
        } catch (error: Throwable) {
            // 失败只报告已知阶段、测试行号和类型，禁止带出会话、授权、请求或页面。
            val where = error.stackTrace.firstOrNull { it.fileName?.startsWith("BrowserLoopback") == true }
            throw AssertionError("浏览器回环验收失败 $phase ${where?.fileName}:${where?.lineNumber} ${error.javaClass.simpleName}")
        }
    }
}
