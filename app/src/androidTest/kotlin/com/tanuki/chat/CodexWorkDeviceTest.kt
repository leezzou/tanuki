package com.tanuki.chat

import android.os.Build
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 仅限明确指定的 Android 14 ARM64 测试模拟器。正式 CLI、网关、授权与审批不替换。 */
class CodexWorkDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as TanukiApp
    private val runtime get() = app.runtime
    private val codex = AgentProgram.CODEX
    private val started = SystemClock.elapsedRealtime()
    @Volatile private var phase = "guard"

    private class Memory : SecretVault {
        private val rows = ConcurrentHashMap<String,String>()
        override fun get(name: String) = rows[name]
        override fun put(name: String, value: String) { rows[name] = value }
        override fun remove(name: String) { rows.remove(name) }
        fun names(prefix: String) = rows.keys.filter { it.startsWith(prefix) }
        fun clear() = rows.clear()
    }

    private val memory = Memory()
    private val profiles = AccountProfiles(memory)
    private fun stage(step: String) {
        phase = step
        instrumentation.sendStatus(2, Bundle().apply {
            putString("codexWork", "$step ms=" + (SystemClock.elapsedRealtime() - started))
        })
    }

    private suspend fun guard() {
        check(instrumentation.targetContext.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        check(Build.VERSION.SDK_INT == 34 && Build.SUPPORTED_ABIS.first() == "arm64-v8a")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(Build.PRODUCT in setOf("sdk_gphone64_arm64", "sdk_phone64_arm64", "sdk_gphone_arm64", "sdk_arm64"))
        check(runtime.awaitInitialized() && runtime.components.baseReady())
        val state = runtime.state.value
        check(state.remote.usingPhone && !state.remote.connected && state.environment == EnvironmentState.READY)
        check(!state.operationActive && !runtime.hasActiveOperation && state.service == ServiceState.STOPPED)
        check(!runtime.components.state.value.dshInstalled && !File(runtime.paths.state, "installed.json").exists())
        check(DshVersions.installedVersions(runtime.paths.engines).isEmpty())
        check(!runtime.hasLiveChild && runtime.localAgentCount == 0 && runtime.terminals.list().isEmpty())
        check(!runtime.backends.stopped && !runtime.backends.current.getCapabilities().privileged)
        runtime.backends.requireIdle()
        withContext(Dispatchers.Main.immediate) { check(app.browserController == null) }
        val project = runtime.backends.current.workspace.projectsRoot()
        check(project == runtime.paths.workspaces && project.canonicalFile == project)
        for (name in listOf(".codex", ".agents", ".mcp.json", ".git", "AGENTS.md", "AGENTS.override.md")) {
            check(Files.notExists(File(project, name).toPath(), NOFOLLOW_LINKS))
        }
        val root = File(runtime.paths.home, ".local/share/douya-cli/CODEX")
        check(root.canonicalFile == root)
        val version = Os.readlink(File(root, "current").absolutePath)
        check(AgentUpgrade.valid(version))
        val modules = File(root, "$version/node_modules")
        val entry = File(modules, ".bin/codex").canonicalFile
        check(modules == modules.canonicalFile && entry.isFile &&
            entry == File(modules, "@openai/codex/vendor/aarch64-unknown-linux-musl/bin/codex"))
    }

    private fun verify(cleanup: String? = null, test: suspend CoroutineScope.() -> Unit): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "clean-base")
        assumeTrue(if (cleanup == null) args.getString("codexWork") == "127.0.0.1:3425"
            else args.getString("codexCleanup") == cleanup)
        try {
            withTimeout(390_000) {
                guard()
                stage("isolated")
                test()
                guard()
                stage("released")
            }
        } catch (error: Throwable) {
            // 异常可能带请求内容或路径，只回报固定阶段和行号。
            val line = error.stackTrace.firstOrNull { frame ->
                listOf("CodexWork","ProjectEdit","BrowserLoopback").any { frame.fileName?.startsWith(it) == true }
            }
            throw AssertionError("Codex 验收失败 $phase ${line?.fileName}:${line?.lineNumber} ${error.javaClass.simpleName}")
        } finally {
            memory.clear()
        }
    }

    private suspend fun route(endpoint: String, capability: String, models: List<String>): ChannelBinding =
        withContext(agentStorageIo) {
            val id = profiles.save(mapOf(
                "name" to "临时受限回环", "provider" to "openai", "baseUrl" to endpoint,
                "apiKey" to capability, "model" to models.first(), "models" to models,
                "agents" to emptyList<String>(), "visible" to emptyList<String>()
            ))
            val row = profiles.get(id)
            check(ChannelAccess.visible(row).isEmpty())
            val scope = UUID.randomUUID().toString()
            profiles.grantModel(CliModelGrant.read(mapOf(
                "id" to "", "scope" to scope, "program" to codex.name, "profileId" to id,
                "revision" to row.getString("revision"), "editRevision" to ChannelAccess.editRevision(row),
                "model" to models.first(), "confirmed" to true, "previousId" to "", "previousEditRevision" to ""
            ))) { scope }
            val saved = profiles.get(id)
            check(ChannelAccess.visible(saved) == listOf(codex.name))
            check(ChannelAccess.filter(saved,codex.name) == listOf(models.first()))
            val binding = checkNotNull(profiles.binding(codex))
            check(binding.id == id && binding.model == models.first() && !binding.account && !binding.direct)
            check(!binding.config().has("apiKey") && binding.ensureEngine(runtime))
            binding
        }

    private suspend fun drain() = withTimeout(30_000) {
        while (runtime.hasLiveChild || runtime.localAgentCount != 0) delay(50)
    }

    private suspend fun useHome(route: ChannelBinding, test: suspend () -> Unit) {
        val home = BrowserLoopbackHome(runtime)
        try {
            home.create(route)
            test()
            drain()
            home.verify()
        } finally {
            withContext(NonCancellable) { drain(); home.close() }
        }
    }

    private suspend fun talk(
        route: ChannelBinding, tools: DeviceTools, prompts: List<String>, answers: List<String>, expectedRequests: Int,
    ): Unit = coroutineScope {
        runtime.openProgram(codex, null).use { pipe ->
            val done = CompletableDeferred<Boolean>()
            val text = StringBuilder()
            var turn = 0
            var authorized = 0
            var grants = 0
            var session: String? = null
            lateinit var cli: CliSession
            cli = CliSession(codex, pipe, false, {
                check(++grants <= expectedRequests)
                route.authorize(profiles).also {
                    check(it.getString("ticket").isNotBlank() && !it.has("apiKey") && !it.has("baseUrl"))
                }
            }, tools, verifyTools = { withContext(agentStorageIo) { route.issue(profiles).isEmpty() } }) { event ->
                when (event["type"]) {
                    "ready" -> { stage("ready"); cli.prompt(prompts.first()) }
                    "authorized" -> check(++authorized == turn + 1)
                    "session" -> {
                        val id = event["id"] as String
                        check(id.isNotBlank() && (session == null || session == id))
                        session = id
                    }
                    "chunk" -> {
                        check(authorized == turn + 1 && text.length < 4096)
                        text.append(event["text"] as String)
                    }
                    "done" -> {
                        check(session != null && text.toString().trim() == answers[turn])
                        text.clear()
                        stage("turn-${++turn}-confirmed")
                        if (turn == prompts.size) done.complete(true) else cli.prompt(prompts[turn])
                    }
                    "error" -> {
                        val reason = event["reason"] as? String
                        stage(if (reason in setOf("channel", "modelRequest", "modelIncomplete", "workspaceProc"))
                            "failed-$reason" else "failed-cli")
                        done.complete(false)
                    }
                }
            }
            val reader = launch {
                try { cli.run(route.config()) } finally { done.complete(false) }
            }
            try {
                check(done.await() && authorized == prompts.size && grants == expectedRequests)
            } finally {
                withContext(NonCancellable) { cli.close(); reader.cancelAndJoin() }
            }
        }
    }

    @Test fun readResumeProposeAndCheck() = verify {
        val fixture = ProjectEditFixture(runtime, memory, codex, ::stage, readTwice = true)
        val relay = CodexWorkRelay(::stage, fixture)
        val listener = launch(Dispatchers.IO) { relay.serve() }
        try {
            val route = route(relay.endpoint, relay.capability, relay.models.take(1))
            useHome(route) {
                talk(route, fixture.setup(this), relay.prompts, relay.answers, 5)
                drain()
                relay.verify(5)
                guard()
                fixture.review("apply")
                fixture.verifyAppliedFile()
            }
        } finally {
            withContext(NonCancellable) {
                relay.close()
                listener.cancelAndJoin()
                fixture.cleanup()
            }
        }
    }

    @Test fun readBrowserMarker() = verify {
        val relay = BrowserLoopbackRelay(::stage, codex)
        val page = BrowserLoopbackPage(runtime, relay, ::stage)
        val listener = launch(Dispatchers.IO) { relay.serve() }
        try {
            val route = route(relay.endpoint, relay.capability, listOf(relay.model))
            useHome(route) {
                talk(route, page.open(codex), listOf(relay.task), listOf(relay.marker), 3)
                relay.verify()
                page.verify()
                stage("marker-confirmed")
            }
        } finally {
            withContext(NonCancellable) {
                try { relay.close(); listener.cancelAndJoin() } finally { page.close() }
            }
        }
    }

    @Test fun releaseBrowserProfile() = verify("remove") {
        withContext(Dispatchers.Main.immediate) { BrowserLoopbackPage.release(instrumentation.targetContext) }
        stage("profile-removed")
    }

    @Test fun verifyBrowserProfile() = verify("verify") {
        withContext(Dispatchers.Main.immediate) { BrowserLoopbackPage.verifyRelease(instrumentation.targetContext) }
        stage("profile-gone")
    }

    @Test fun switchThenRevoke() = verify {
        val relay = CodexWorkRelay(::stage)
        val listener = launch(Dispatchers.IO) { relay.serve() }
        try {
            val first = route(relay.endpoint, relay.capability, relay.models)
            val second = first.copy(model = relay.models.last())
            withContext(agentStorageIo) {
                check(second.issue(profiles).isNotEmpty())
                val row = profiles.changeAccess(first.id, mapOf("modelAccess" to mapOf(codex.name to relay.models)),
                    ChannelAccess.editRevision(profiles.get(first.id)))
                check(ChannelAccess.visible(row) == listOf(codex.name) && second.issue(row).isEmpty())
            }
            useHome(first) { useHome(second) { switch(first, second, relay) } }
            relay.verify(2)
            stage("revoked-no-requests")
        } finally {
            withContext(NonCancellable) { relay.close(); listener.cancelAndJoin() }
        }
    }

    private suspend fun switch(first: ChannelBinding, second: ChannelBinding, relay: CodexWorkRelay) =
        withContext(Dispatchers.Main) {
            val pool = AgentPool(runtime, null, store = AgentSessionStore(memory, memory::names), device = { _, _ -> null })
            fun select(route: ChannelBinding) = CliSelection.launched(AgentModelChoice(route.id, route.revision, route.model))
            try {
                pool.start(codex, confirmed = select(first))
                val thread = checkNotNull(pool.current)
                suspend fun submit(message: String) {
                    check(pool.current === thread && thread.live && !thread.running && !thread.loading)
                    thread.models.checkSend(thread.models.ticket)
                    pool.editDraft(thread, thread.edit + 1, message)
                    pool.send(thread, message).join()
                    pool.changes.first { !thread.running }
                }
                pool.changes.first { !thread.loading }
                for ((i, route) in listOf(first, second).withIndex()) {
                    check(thread.channel == route && thread.activeModel == route.model)
                    submit(relay.prompts[i])
                    check(thread.latest.trim() == relay.answers[i] && thread.history.size == (i + 1) * 2)
                    check(thread.continuation.isNotEmpty() && thread.models.firstUse == null)
                    relay.verify(i + 1)
                    if (i == 0) {
                        val before = thread.connection
                        if (thread.models.carryIssue.isNotEmpty()) {
                            val cause = CliCarryIssue.entries.firstOrNull { it.text == thread.models.carryIssue }
                            stage("history-" + (cause?.name ?: "UNKNOWN"))
                            error("本轮没有可切换的完整文字记录")
                        }
                        pool.chooseModel(thread.id, thread.models.ticket, select(second), keep = true)
                        pool.changes.first { thread.models.pending == null && !thread.loading }
                        check(thread.connection != before && thread.continuation.isEmpty() && thread.history.size == 2)
                        check(!thread.models.blocked && thread.models.firstUse != null)
                        stage("switched")
                    }
                }
                withContext(agentStorageIo) {
                    check(profiles.binding(codex) == first)
                    val row = profiles.changeAccess(first.id, mapOf("enabled" to false),
                        ChannelAccess.editRevision(profiles.get(first.id)))
                    check(!ChannelAccess.enabled(row) && second.issue(row).isNotEmpty())
                }
                pool.refreshChannels()
                check(thread.channelIssue.isNotBlank())
                val saved = thread.response to thread.continuation
                val denied = "REJECTED" + UUID.randomUUID()
                submit(denied)
                check(thread.channelIssue.isNotBlank() && thread.draft == denied && thread.history.size == 4)
                check((thread.response to thread.continuation) == saved)
                relay.verify(2)
            } finally {
                withContext(NonCancellable) {
                    val jobs = pool.threads.mapNotNull { it.job }
                    pool.close()
                    withTimeout(30_000) { jobs.joinAll() }
                    withContext(agentStorageIo) { Unit }
                }
            }
        }
}
