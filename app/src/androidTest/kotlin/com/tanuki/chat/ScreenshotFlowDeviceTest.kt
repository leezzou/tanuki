package com.tanuki.chat

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.agents.CliSession
import com.tanuki.runtime.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 只在显式指定的无 DSH 测试盘运行。可通过 screenshotAgent 和 screenshotProtocol 分别筛选。 */
class ScreenshotFlowDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private val app get() = instrumentation.targetContext.applicationContext as TanukiApp
    private val runtime get() = app.runtime

    private suspend fun isolated() {
        check(instrumentation.targetContext.packageName.endsWith(".rewrite.workspacecheck"))
        check(runtime.awaitInitialized() && runtime.components.baseReady())
        val state = runtime.state.value
        check(!runtime.components.state.value.dshInstalled && !File(runtime.paths.state, "installed.json").exists())
        check(DshVersions.installedVersions(runtime.paths.engines).isEmpty())
        check(state.remote.usingPhone && !state.remote.connected && state.environment == EnvironmentState.READY)
        check(state.service == ServiceState.STOPPED && !runtime.hasLiveChild && runtime.localAgentCount == 0)
        check(!state.operationActive && !runtime.hasActiveOperation && runtime.terminals.list().isEmpty())
        check(!runtime.backends.stopped && !runtime.backends.current.getCapabilities().privileged)
        runtime.backends.requireIdle()
    }

    @Test fun browserImages(): Unit = runBlocking(Dispatchers.IO) {
        assumeTrue(args.getString("douyaFixture") == "clean-base")
        val agents = listOf(AgentProgram.CLAUDE, AgentProgram.CODEX)
        val protocols = listOf("responses", "chat", "gemini")
        val agent = args.getString("screenshotAgent")?.uppercase() ?: "ALL"
        val protocol = args.getString("screenshotProtocol")?.lowercase() ?: "all"
        require(agent == "ALL" || agents.any { it.name == agent })
        require(protocol == "all" || protocol in protocols)
        for (program in agents.filter { agent == "ALL" || it.name == agent }) {
            isolated()
            withTimeout(45_000L) {
                runtime.openAgentSetup(program, false, null).use {
                    check(readSetup(it.input) {} == "INSTALLED") { "请在测试盘预装官方 $program" }
                }
                while (runtime.localAgentCount != 0 || runtime.hasLiveChild) delay(50)
            }
            for (kind in protocols.filter { protocol == "all" || it == protocol }) {
                fun stage(value: String) {
                    instrumentation.sendStatus(2, android.os.Bundle().apply {
                        putString("screenshot", "$program-$kind-$value")
                    })
                }
                isolated()
                stage("start")
                withTimeout(180_000L) {
                    ScreenshotBrowser(runtime, program, ::stage).use { browser ->
                        browser.open()
                        val flow = ScreenshotProtocol(kind, browser::verifyImage, browser::protectTab, browser::inspect)
                        ScreenshotModel(flow).use { model ->
                            val link = model.bind(this, program)
                            check(link.ensureEngine(runtime))
                            try {
                                if (link.plan) PlanPort.attach(runtime, model.broker())
                                exercise(link, model.profiles, browser, flow)
                            } finally {
                                if (link.plan) {
                                    PlanPort.attach(runtime, app.planAccounts.broker)
                                    ChannelHost.refreshPlans()
                                }
                            }
                        }
                    }
                    while (runtime.localAgentCount != 0 || runtime.hasLiveChild) delay(50)
                }
                isolated()
                stage("verified")
            }
        }
    }

    private suspend fun exercise(
        link: ChannelBinding, profiles: AccountProfiles, browser: ScreenshotBrowser, flow: ScreenshotProtocol,
    ): Unit = coroutineScope {
        runtime.openProgram(link.agent, null).use { pipe ->
            val done = CompletableDeferred<Boolean>()
            val granted = AtomicInteger()
            val output = StringBuilder()
            lateinit var cli: CliSession
            cli = CliSession(link.agent, pipe, false, {
                link.authorize(profiles).also { granted.incrementAndGet() }
            }, browser, verifyTools = {
                withContext(agentStorageIo) { link.issue(profiles).isEmpty() }
            }) { event ->
                when (event["type"]) {
                    "ready" -> cli.prompt("Use Douya browser_view for this isolated test. Report the final result.")
                    "chunk" -> output.append(event["text"] as String)
                    "done" -> done.complete(true)
                    "error" -> done.complete(false)
                }
            }
            val reader = launch { cli.run(link.config()) }
            try {
                check(done.await()) { "截图会话失败，网关请求次数 " + flow.requests }
                check(flow.answer in output && flow.requests == 5 && granted.get() == 5)
            } finally {
                reader.cancelAndJoin()
            }
        }
    }
}
