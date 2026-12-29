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

    private suspend fun guard(required: Set<AgentProgram>) {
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
        for (name in listOf(".codex", ".agents", ".mcp.json", ".git", "AGENTS.md", "AGENTS.override.md",
                ".claude", ".claude.json", "CLAUDE.md", "CLAUDE.local.md", ".gemini", ".env", "GEMINI.md",
                ".opencode", "opencode.json", "opencode.jsonc")) {
            check(Files.notExists(File(project, name).toPath(), NOFOLLOW_LINKS))
        }
        if (AgentProgram.GEMINI in required) {
            // Gemini 的目录信任清单独立于模型 HOME，不读取或覆盖既有授权。
            val original = File(runtime.paths.home,".gemini")
            check(original.canonicalFile == original && Files.notExists(File(original,"trustedFolders.json").toPath(),NOFOLLOW_LINKS))
        }
        for (program in required) {
            val root = File(runtime.paths.home, ".local/share/douya-cli/" + program.name)
            check(root.canonicalFile == root)
            val version = Os.readlink(File(root, "current").absolutePath)
            check(AgentUpgrade.valid(version))
            val modules = File(root, "$version/node_modules")
            val bin = File(modules, ".bin")
            val target = Os.readlink(File(bin, program.argv.single()).absolutePath)
            val official = when (program) {
                AgentProgram.CODEX -> listOf("@openai/codex/vendor/aarch64-unknown-linux-musl/bin/codex")
                AgentProgram.CLAUDE -> listOf("", "-musl").map { "@anthropic-ai/claude-code-linux-arm64$it/claude" }
                AgentProgram.GEMINI -> listOf("@google/gemini-cli/bundle/gemini.js")
                AgentProgram.OPENCODE -> listOf("", "-musl").map { "opencode-linux-arm64$it/bin/opencode" }
                else -> error("未授权该助手")
            }
            val entry = File(modules, official.single { target == "../$it" })
            check(bin == bin.canonicalFile && entry.isFile && entry == entry.canonicalFile)
        }
    }

    private fun verify(
        cleanup: String? = null, scenario: String? = null, synthetic: Boolean = false,
        account: AgentProgram? = null, test: suspend CoroutineScope.() -> Unit
    ): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "clean-base")
        assumeTrue(when {
            account != null -> account in setOf(codex,AgentProgram.CLAUDE) && !synthetic && cleanup == null &&
                args.getString("accountBrowser") == "127.0.0.1:3425" && args.getString("accountCase") == scenario
            synthetic -> scenario in setOf("gemini-browser","opencode-browser") &&
                args.getString("browserContract") == scenario && !args.containsKey("realMore")
            cleanup != null -> args.getString("codexCleanup") == cleanup
            scenario != null -> args.getString("realMore") == "127.0.0.1:3425" && args.getString("agentCase") == scenario
            else -> args.getString("codexWork") == "127.0.0.1:3425"
        })
        val required = if (account != null) setOf(account) else when (scenario) {
            "claude-edit" -> setOf(AgentProgram.CLAUDE)
            "gemini-browser" -> setOf(AgentProgram.GEMINI)
            "opencode-browser" -> setOf(AgentProgram.OPENCODE)
            "mcp-scope" -> setOf(codex, AgentProgram.CLAUDE)
            null -> if (cleanup == null) setOf(codex) else emptySet()
            else -> error("未授权该场景")
        }
        try {
            withTimeout(390_000) {
                guard(required)
                stage("isolated")
                test()
                guard(required)
                stage("released")
            }
        } catch (error: Throwable) {
            // 异常可能带请求内容或路径，只回报固定阶段和行号。
            val line = error.stackTrace.firstOrNull { frame ->
                listOf("CodexWork","ProjectEdit","BrowserLoopback","ApprovedRead","GeminiWork","AccountBrowser").any { frame.fileName?.startsWith(it) == true }
            }
            throw AssertionError("CLI 验收失败 $phase ${line?.fileName}:${line?.lineNumber} ${error.javaClass.simpleName}")
        } finally {
            memory.clear()
        }
    }

    private suspend fun route(
        endpoint: String, capability: String, models: List<String>, program: AgentProgram = codex
    ): ChannelBinding = withContext(agentStorageIo) {
        val id = profiles.save(mapOf(
            "name" to "临时受限回环", "provider" to "openai", "baseUrl" to endpoint,
            "apiKey" to capability, "model" to models.first(), "models" to models,
            "agents" to emptyList<String>(), "visible" to emptyList<String>()
        ))
        check(ChannelAccess.visible(profiles.get(id)).isEmpty())
        grant(id, models.first(), program)
    }

    private suspend fun grant(id: String, model: String, program: AgentProgram, account: Boolean = false): ChannelBinding {
        val row = profiles.get(id)
        val before = ChannelAccess.visible(row)
        check(program.name !in before && !ChannelAccess.allowed(row, program.name, model))
        val scope = UUID.randomUUID().toString()
        profiles.grantModel(CliModelGrant.read(mapOf(
            "id" to "", "scope" to scope, "program" to program.name, "profileId" to id,
            "revision" to row.getString("revision"), "editRevision" to ChannelAccess.editRevision(row),
            "model" to model, "confirmed" to true, "previousId" to "", "previousEditRevision" to ""
        ))) { scope.takeIf { runtime.state.value.remote.usingPhone } }
        val saved = profiles.get(id)
        check(ChannelAccess.visible(saved) == before + program.name)
        check(ChannelAccess.filter(saved,program.name) == listOf(model))
        val binding = checkNotNull(profiles.binding(program))
        check(binding.id == id && binding.model == model && binding.account == account && !binding.direct)
        check(binding.hosted == account && !binding.plan && saved.isDeepSeek() == account)
        check(!binding.config().has("apiKey") && binding.ensureEngine(runtime))
        return binding
    }

    private suspend fun drain() = withTimeout(30_000) {
        while (runtime.hasLiveChild || runtime.localAgentCount != 0) delay(50)
    }

    private suspend fun useHome(route: ChannelBinding, syntheticAccount: Boolean = false, test: suspend () -> Unit) {
        val home = BrowserLoopbackHome(runtime)
        try {
            home.create(route, syntheticAccount = syntheticAccount)
            test()
            drain()
            home.verify()
        } finally {
            withContext(NonCancellable) { drain(); home.close() }
        }
    }

    private suspend fun pipe(program: AgentProgram, run: suspend (AgentPipe, () -> Unit) -> Unit) {
        if (program == AgentProgram.GEMINI) runtime.geminiWorkPipe(run)
        else runtime.openProgram(program,null).use { run(it) { error("该助手不允许目录信任") } }
    }

    private suspend fun talk(
        route: ChannelBinding, tools: DeviceTools?, prompts: List<String>, answers: List<String>, expectedRequests: Int,
        refused: Boolean = false, revoke: (suspend () -> Unit)? = null,
    ): Unit = coroutineScope {
        pipe(route.agent) { pipe, checkEmpty ->
            val done = CompletableDeferred<Boolean>()
            val text = StringBuilder()
            var turn = 0
            var authorized = 0
            var grants = 0
            var session: String? = null
            var trustConfirmed = false
            var revoked = false
            var refusedOnce = false
            var denials = 0
            var revokedAttempts = 0
            lateinit var cli: CliSession
            cli = CliSession(route.agent, pipe, false, {
                if (revoked) {
                    // 必须由正式签发器拒绝。若意外签发，丢弃票据且判本轮验收失败。
                    check(++revokedAttempts == 1)
                    try { route.authorize(profiles) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (denied: IllegalStateException) {
                        denials++
                        throw denied
                    }
                    error("撤权后签发了票据")
                }
                check(++grants <= expectedRequests)
                route.authorize(profiles).also {
                    check(it.getString("ticket").isNotBlank() && !it.has("apiKey") && !it.has("baseUrl"))
                    if (route.hosted) {
                        check(it.opt("provider") == DEEPSEEK_PROVIDER && it.opt("statusOrigin") == true)
                        check(!it.has("token") && !it.has("profileId") && route.id !in it.toString())
                        check(if (route.agent == codex) it.opt("reasoningRevision") == route.revision
                            else !it.has("reasoningRevision"))
                    }
                }
            }, tools, verifyTools = { withContext(agentStorageIo) { route.issue(profiles).isEmpty() } }) { event ->
                when (event["type"]) {
                    "ready" -> {
                        stage("ready")
                        // 受控账号测试只验证工具回传，不为模型伪造思考签名。
                        val effort = if (route.hosted && route.agent == codex) "none" else null
                        cli.prompt(prompts.first(), reasoningEffort = effort)
                    }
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
                        check(!refused && session != null && text.toString().trim() == answers[turn])
                        text.clear()
                        stage("turn-${++turn}-confirmed")
                        when {
                            turn < prompts.size -> cli.prompt(prompts[turn])
                            revoke == null -> done.complete(true)
                            else -> {
                                revoke()
                                revoked = true
                                cli.prompt("Denied-" + UUID.randomUUID())
                            }
                        }
                    }
                    "error" -> {
                        val reason = event["reason"] as? String
                        when {
                            refused -> {
                                check(route.hosted && !refusedOnce && !done.isCompleted && text.isEmpty())
                                check(reason == "modelRequest" && event["errorBrowser"] == true &&
                                    event["errorAccounts"] == true && event["checkDeepSeekLogin"] != true)
                                val message = event["message"] as String
                                check("DeepSeek（403）" in message && "浏览器" in message && "登录" !in message)
                                refusedOnce = true
                                stage("account-refusal-confirmed")
                                done.complete(true)
                            }
                            reason == "workspaceTrust" && route.agent == AgentProgram.GEMINI && !trustConfirmed -> {
                                check(InstrumentationRegistry.getArguments().getString("trustTestWorkspace") == "true")
                                check(turn == 0 && text.isEmpty() && grants == 0 && authorized == 0)
                                checkEmpty()
                                trustConfirmed = true
                                stage("trust-confirmed")
                                cli.prompt(prompts.first(), trustWorkspace = true)
                            }
                            reason == "channel" && revoked && denials == 1 && text.isEmpty() -> {
                                stage("revoked-denied")
                                done.complete(true)
                            }
                            else -> {
                                stage(if (reason in setOf("channel", "modelRequest", "modelIncomplete", "workspaceProc"))
                                    "failed-$reason" else "failed-cli")
                                done.complete(false)
                            }
                        }
                    }
                }
            }
            val reader = launch {
                try { cli.run(route.config()) } finally { done.complete(false) }
            }
            try {
                check(done.await() && authorized == prompts.size && grants == expectedRequests)
                check(refusedOnce == refused && turn == if (refused) 0 else prompts.size)
                check(revokedAttempts == denials && denials == if (revoke == null) 0 else 1)
            } finally {
                withContext(NonCancellable) { cli.close(); reader.cancelAndJoin() }
            }
        }
    }

    @Test fun readResumeProposeAndCheck() = verify { projectFlow(codex) }

    @Test fun claudeEditsProject() = verify(scenario = "claude-edit") { projectFlow(AgentProgram.CLAUDE) }

    private suspend fun CoroutineScope.projectFlow(program: AgentProgram) {
        val fixture = ProjectEditFixture(runtime, memory, program, ::stage, readTwice = true)
        val relay = CodexWorkRelay(::stage, fixture)
        val listener = launch(Dispatchers.IO) { relay.serve() }
        try {
            val route = route(relay.endpoint, relay.capability, relay.models, program)
            useHome(route) {
                talk(route, fixture.setup(this), relay.prompts, relay.answers, 5)
                drain()
                relay.verify(5)
                guard(setOf(program))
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

    @Test fun readBrowserMarker() = verify { browserFlow(codex) }

    @Test fun geminiReadsPage() = verify(scenario = "gemini-browser") { browserFlow(AgentProgram.GEMINI) }

    @Test fun opencodeReadsPage() = verify(scenario = "opencode-browser") { browserFlow(AgentProgram.OPENCODE) }

    @Test fun geminiContract() = verify(scenario = "gemini-browser", synthetic = true) {
        browserFlow(AgentProgram.GEMINI, synthetic = true)
    }

    @Test fun opencodeContract() = verify(scenario = "opencode-browser", synthetic = true) {
        browserFlow(AgentProgram.OPENCODE, synthetic = true)
    }

    private suspend fun CoroutineScope.browserFlow(program: AgentProgram, synthetic: Boolean = false) {
        val relay = BrowserLoopbackRelay(::stage, program, synthetic)
        val page = BrowserLoopbackPage(runtime, relay, ::stage)
        val listener = launch(Dispatchers.IO) { relay.serve() }
        try {
            val route = route(relay.endpoint, relay.capability, listOf(relay.model), program)
            useHome(route) {
                talk(route, page.open(program), listOf(relay.task), listOf(relay.marker), 3)
                relay.verify()
                page.verify()
                stage(if (synthetic) "contract-confirmed" else "marker-confirmed")
            }
        } finally {
            withContext(NonCancellable) {
                try { relay.close(); listener.cancelAndJoin() } finally { page.close() }
            }
        }
    }

    @Test fun claudeAccountReadsPage() = accountBrowser(AgentProgram.CLAUDE, false)
    @Test fun codexAccountReadsPage() = accountBrowser(codex, false)
    @Test fun claudeAccountRefusedAfterRead() = accountBrowser(AgentProgram.CLAUDE, true)
    @Test fun codexAccountRefusedAfterRead() = accountBrowser(codex, true)

    // 只允许单场景显式启动。登录、换票、目录和拒绝均合成，工具决定及成功路径的回答来自匿名回环。
    private fun accountBrowser(program: AgentProgram, refused: Boolean) = verify(
        scenario = program.name.lowercase() + if (refused) "-403" else "-read", account = program
    ) {
        val relay = BrowserLoopbackRelay(::stage,program)
        val page = BrowserLoopbackPage(runtime,relay,::stage)
        val account = AccountBrowserService(memory,relay,refused,::stage)
        try {
            val id = account.login(profiles,program)
            val route = withContext(agentStorageIo) { grant(id,account.model,program,account = true) }
            check(route.agent == program && route.config().optString("model") == account.model)
            stage("account-granted")
            PlanPort.attach(runtime,account.service)
            try {
                useHome(route, syntheticAccount = true) {
                    talk(route,page.open(program),listOf(relay.task),listOf(relay.marker),3,refused = refused)
                    page.verify()
                }
                // 等进程彻底退出后再核对累计次数及登录状态，避免首个失败事件掩盖重放。
                account.verify(profiles,route)
                page.verify()
                stage(if (refused) "account-403-no-replay" else "account-marker-confirmed")
            } finally {
                PlanPort.attach(runtime,app.planAccounts.broker)
            }
        } finally {
            withContext(NonCancellable) {
                try { relay.close() } finally { page.close() }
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

    @Test fun approvedCommandAndScopedRevocation() = verify(scenario = "mcp-scope") {
        val proof = ApprovedReadWork(runtime, memory, ::stage)
        val relay = CodexWorkRelay(::stage, command = proof)
        val listener = launch(Dispatchers.IO) { relay.serve() }
        try {
            val first = route(relay.endpoint, relay.capability, relay.models)
            val peer = withContext(agentStorageIo) {
                grant(first.id, first.model, AgentProgram.CLAUDE).also {
                    check(it.revision == first.revision && it.id == first.id && profiles.binding(codex) == first)
                }
            }
            useHome(first) {
                talk(first, proof.setup(this), relay.prompts.take(1), relay.answers.take(1), 2) {
                    proof.verify()
                    relay.verify(2)
                    withContext(agentStorageIo) {
                        val row = profiles.changeAccess(first.id, mapOf("visible" to listOf(peer.agent.name)),
                            ChannelAccess.editRevision(profiles.get(first.id)))
                        check(ChannelAccess.visible(row) == listOf(peer.agent.name))
                        check(first.issue(row).isNotEmpty() && peer.issue(row).isEmpty())
                        check(profiles.binding(peer.agent) == peer)
                    }
                }
            }
            relay.verify(2)
            stage("scoped-no-requests")
            useHome(peer) {
                talk(peer, null, relay.prompts.takeLast(1), relay.answers.takeLast(1), 1)
            }
            relay.verify(3)
            proof.verify()
            stage("peer-confirmed")
        } finally {
            withContext(NonCancellable) { relay.close(); listener.cancelAndJoin(); proof.cleanup() }
        }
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
