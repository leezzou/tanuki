package com.tanuki.chat

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.agents.CliSession
import com.tanuki.agents.DeviceTools
import com.tanuki.runtime.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 仅在无 DSH 的专用测试盘运行。正式 CLI、桥、工具和文件系统保持不变。 */
class ProjectEditCliDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private val app get() = instrumentation.targetContext.applicationContext as TanukiApp
    private val runtime get() = app.runtime

    private class MemoryVault : SecretVault {
        private val data = ConcurrentHashMap<String,String>()
        override fun get(name: String) = data[name]
        override fun put(name: String, value: String) { data[name] = value }
        override fun remove(name: String) { data.remove(name) }
    }

    private fun stage(name: String) {
        instrumentation.sendStatus(2, android.os.Bundle().apply { putString("projectEdit", name) })
    }

    private suspend fun isolated() {
        assumeTrue(args.getString("douyaFixture") == "clean-base")
        check(instrumentation.targetContext.packageName.endsWith(".rewrite.workspacecheck"))
        check(runtime.awaitInitialized() && runtime.components.baseReady())
        val state = runtime.state.value
        check(!runtime.components.state.value.dshInstalled)
        check(!File(runtime.paths.state, "installed.json").exists())
        check(DshVersions.installedVersions(runtime.paths.engines).isEmpty())
        check(state.remote.usingPhone && !state.remote.connected && state.environment == EnvironmentState.READY)
        check(state.service == ServiceState.STOPPED && !runtime.hasLiveChild && runtime.localAgentCount == 0)
        check(!state.operationActive && !runtime.hasActiveOperation && runtime.terminals.list().isEmpty())
        check(!runtime.backends.stopped && !runtime.backends.current.getCapabilities().privileged)
        check(runtime.backends.current.workspace.projectsRoot().canonicalFile == runtime.paths.workspaces.canonicalFile)
        runtime.backends.requireIdle()
    }

    @Test fun syntheticCodex() = synthetic(AgentProgram.CODEX)
    @Test fun syntheticClaude() = synthetic(AgentProgram.CLAUDE)

    private fun synthetic(program: AgentProgram): Unit = runBlocking(Dispatchers.IO) {
        val outcomes = listOf("apply", "conflict", "dismiss")
        val requested = args.getString("editOutcome") ?: "all"
        require(requested == "all" || requested in outcomes)
        for (outcome in outcomes.filter { requested == "all" || requested == it }) {
            isolated()
            stage("synthetic-${program.name}-$outcome")
            val vault = MemoryVault()
            val profiles = AccountProfiles(vault)
            val fixture = ProjectEditFixture(runtime, vault, program, ::stage)
            val model = ProjectEditInference(fixture, ::stage)
            val service = PlanBroker(vault, OpenAiPlanApi, deepSeekApi = model)
            val id = service.deepSeek.connect(model.token)
            check(ChannelAccess.visible(profiles.get(id)).isEmpty())
            profiles.changeAccess(id, mapOf("visible" to listOf(program.name), "antigravity" to false))
            val link = choice(program, profiles, id, model.model)
            check(link.hosted && !link.plan)
            PlanPort.attach(runtime, service)
            try {
                exercise(fixture, outcome, profiles, link, model.calls)
            } finally {
                PlanPort.attach(runtime, app.planAccounts.broker)
                ChannelHost.refreshPlans()
            }
        }
    }

    /** 仅显式指定本机地址时启用。真实模型决定两个工具的参数，代理只缩小工具范围并校验。 */
    @Test fun loopbackCodex(): Unit = runBlocking(Dispatchers.IO) {
        assumeTrue(args.getString("editLoopback") == "127.0.0.1:3425")
        isolated()
        stage("loopback-CODEX-apply")
        val vault = MemoryVault()
        val profiles = AccountProfiles(vault)
        val fixture = ProjectEditFixture(runtime, vault, AgentProgram.CODEX, ::stage)
        val relay = ProjectEditLoopback(fixture, ::stage)
        val worker = launch { relay.serve() }
        try {
            val id = profiles.save(mapOf(
                "name" to "合成项目回环", "provider" to "openai", "baseUrl" to relay.url,
                "apiKey" to relay.capability, "model" to relay.model, "models" to listOf(relay.model),
                "agents" to emptyList<String>(), "visible" to listOf("CODEX")
            ))
            val link = choice(AgentProgram.CODEX, profiles, id, relay.model)
            check(!link.account && !link.hosted)
            exercise(fixture, "apply", profiles, link, relay.calls)
        } finally {
            relay.close()
            worker.cancelAndJoin()
        }
    }

    private fun choice(program: AgentProgram, profiles: AccountProfiles, id: String, model: String): ChannelBinding {
        check(ChannelAccess.visible(profiles.get(id)) == listOf(program.name))
        val row = profiles.launchOptions().single()
        check(row["id"] == id && model in (row["models"] as List<*>))
        val link = profiles.bindChoice(program, AgentModelChoice(id, row["revision"] as String, model))
        check(link.agent == program && link.model == model && !link.config().has("apiKey"))
        return link
    }

    private suspend fun exercise(
        fixture: ProjectEditFixture, outcome: String, profiles: AccountProfiles, link: ChannelBinding, calls: AtomicInteger
    ): Unit = coroutineScope {
        check(link.ensureEngine(runtime))
        try {
            val tools = fixture.setup(this)
            withTimeout(240_000L) {
                runCli(link, profiles, tools)
                while (runtime.localAgentCount != 0 || runtime.hasLiveChild) delay(50)
            }
            check(calls.get() == 3)
            isolated()
            stage("released")
            fixture.review(outcome)
            stage("verified-$outcome")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { fixture.cleanup() }
        }
    }

    private suspend fun runCli(link: ChannelBinding, profiles: AccountProfiles, tools: DeviceTools) = coroutineScope {
        runtime.openProgram(link.agent, null).use { pipe ->
            val done = CompletableDeferred<Boolean>()
            var authorized = 0
            var replies = 0
            lateinit var cli: CliSession
            cli = CliSession(link.agent, pipe, false, { link.authorize(profiles) }, tools, verifyTools = {
                withContext(agentStorageIo) { link.issue(profiles).isEmpty() }
            }) { event ->
                when (event["type"]) {
                    "ready" -> { stage("ready"); cli.prompt(ProjectEditFixture.TASK) }
                    "authorized" -> authorized++
                    "chunk" -> if ((event["text"] as? String)?.isNotBlank() == true) replies++
                    "done" -> done.complete(true)
                    "error" -> {
                        val reason = event["reason"] as? String
                        val category = if (reason in setOf("modelRequest","channel","workspaceTrust","workspaceProc")) reason else "other"
                        stage("reply-error-$category")
                        done.complete(false)
                    }
                }
            }
            val reader = launch {
                try { cli.run(link.config()) } finally { done.complete(false) }
            }
            try {
                check(done.await()) { "合成项目回合失败" }
                check(authorized > 0 && replies > 0)
                stage("completed-$authorized-$replies")
            } finally {
                withContext(NonCancellable) { reader.cancelAndJoin() }
            }
        }
    }
}
