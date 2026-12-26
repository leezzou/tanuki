package com.tanuki

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.agents.CliSession
import com.tanuki.chat.*
import com.tanuki.download.Downloader
import com.tanuki.runtime.*
import com.tanuki.storage.DataSnapshots
import com.tanuki.update.restorePrivateSnapshot
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 仅供隔离测试盘。基础归档从网络获取或重新校验公开缓存，真实 CLI 仅与合成上游对话。 */
class FreshCliDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val started = SystemClock.elapsedRealtime()
    private lateinit var program: AgentProgram

    private fun stage(label: String) {
        instrumentation.sendStatus(2, Bundle().apply {
            val client = if (::program.isInitialized) program.name else "DSH"
            putString("freshCli", "$client $label ms=${SystemClock.elapsedRealtime() - started}")
        })
    }

    /** 只有额外指定独立场景才安装本机 DSH，不触碰宿主的程序、项目、账号或后台服务。 */
    @Test fun freshDshVersionRepairAndRestore(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("须显式选择 DSH 恢复测试", args.getString("douyaFreshDsh") == "restore")
        val context = instrumentation.targetContext
        check(benchmarkDevice(args.getString("douyaFixture"), context.packageName,
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            Build.TYPE, Build.HARDWARE, Build.SUPPORTED_ABIS.firstOrNull()))
        val app = context.applicationContext as TanukiApp
        val host = app.runtime
        check(host.awaitInitialized())
        val parent = context.filesDir.canonicalFile
        check(parent.usableSpace >= 5L * 1024 * 1024 * 1024)
        withIdleHost(host) {
            check(!ChannelHost.ready(200)) { "本机已有通道，跳过独立安装" }
            val dir = File(parent, "fd-" + UUID.randomUUID().toString().take(10))
            check(dir.mkdir())
            fun identity() = Os.lstat(dir.path).let { it.st_dev to it.st_ino }
            val owned = identity()
            val runtime = RuntimeManager(Fixture(context, dir, simulateKeepAlive = true), backgroundRecovery = true)
            // 主机通道是进程级资源。在测试服务可能接入之前换为空内存账号库，两种供应商调用均为合成实现。
            PlanPort.attach(runtime, AccountFirst().broker)
            try {
                check(runtime.awaitInitialized())
                noDsh(runtime)
                copyArchives(File(parent, "downloads"), runtime)
                prepare(runtime)
                withTimeout(2_400_000L) { exerciseDshRecovery(runtime, ::stage) }
            } finally {
                withContext(NonCancellable) {
                    stage("cleanup")
                    runtime.cancel()
                    runtime.stop()
                    withTimeout(90_000L) {
                        runtime.scope.coroutineContext.job.cancelAndJoin()
                        while (runtime.hasActiveOperation || runtime.hasLiveChild || ChannelHost.ready(150)) delay(50)
                    }
                    runtime.backends.requireIdle()
                    PlanPort.attach(host, app.planAccounts.broker)
                    check(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) && dir.canonicalFile == dir && identity() == owned)
                    RuntimeManager.deleteTree(dir)
                    check(Files.notExists(dir.toPath(), NOFOLLOW_LINKS))
                }
            }
        }
        stage("complete")
    }

    @Test fun freshBaseAndOnlyRequestedCli(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("须显式选择单个 CLI", args.containsKey("douyaFreshCli"))
        program = when (args.getString("douyaFreshCli")) {
            "CODEX" -> AgentProgram.CODEX
            "CLAUDE" -> AgentProgram.CLAUDE
            else -> error("douyaFreshCli 只接受 CODEX 或 CLAUDE")
        }
        val context = instrumentation.targetContext
        check(benchmarkDevice(args.getString("douyaFixture"), context.packageName,
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            Build.TYPE, Build.HARDWARE, Build.SUPPORTED_ABIS.firstOrNull())) { "仅允许专用 ARM64 测试模拟器" }

        val app = context.applicationContext as TanukiApp
        check(app.runtime.awaitInitialized())
        withIdleHost(app.runtime) {}

        // 不在系统可自动清理的缓存目录解包。只删除本次成功排他创建、身份未变的子目录。
        val parent = context.filesDir.canonicalFile
        check(parent.usableSpace >= 2L * 1024 * 1024 * 1024) { "临时环境至少需要 2 GiB 可用空间" }
        val dir = File(parent, "fc-" + UUID.randomUUID().toString().take(10))
        check(dir.mkdir())
        fun identity() = Os.lstat(dir.path).let { it.st_dev to it.st_ino }
        val owned = identity()
        var created: RuntimeManager? = null
        try {
            check(dir.list()?.isEmpty() == true)
            val runtime = RuntimeManager(Fixture(context, dir), backgroundRecovery = true)
            created = runtime
            check(runtime.awaitInitialized())
            check(runtime.paths.base == dir && !runtime.paths.root.exists() && !runtime.paths.node.exists())
            check(!runtime.components.baseReady() && !runtime.requiredTools.value.checked)
            check(runtime.paths.home.list()?.isEmpty() == true && runtime.paths.workspaces.list()?.isEmpty() == true)
            check(preparation(runtime) == LocalPreparationAction.INITIALIZE)
            noDsh(runtime)
            val account = if (program == AgentProgram.CODEX) {
                stage("empty-home")
                val account = AccountFirst()
                withTimeout(30_000L) { account.loginAndSelect(::stage) }
                check(!runtime.paths.root.exists() && !runtime.paths.node.exists())
                check(runtime.paths.home.list()?.isEmpty() == true && runtime.paths.workspaces.list()?.isEmpty() == true)
                check(preparation(runtime) == LocalPreparationAction.INITIALIZE)
                noDsh(runtime)
                account
            } else null
            val source = args.getString("douyaFreshSource") ?: "cache"
            when (source) {
                "network" -> {
                    check(runtime.paths.downloads.list()?.isEmpty() == true)
                    stage("empty-downloads")
                }
                "cache" -> copyArchives(File(parent, "downloads"), runtime)
                else -> error("请选择 network 或 cache")
            }
            prepare(runtime)
            if (source == "network") {
                // 再次校验本轮空目录里留下的公开归档，不复用或覆盖宿主已有文件。
                for (component in listOf(RuntimeComponent.UBUNTU, RuntimeComponent.NODE)) {
                    val artifact = runtime.components.selected(component)
                    val file = File(runtime.paths.downloads, artifact.cacheName)
                    check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
                        file.length() == artifact.size && Downloader.hash(file) == artifact.sha256)
                    stage("network-verified-${artifact.cacheName}-${artifact.size}")
                }
            }
            inventory(runtime, installed = false)
            install(runtime)
            val version = checkNotNull(inventory(runtime, installed = true))
            verifyBinary(runtime, version)
            // 真实安装的可执行文件、模块和相对链接也要经过一次独立快照往返。
            withTimeout(480_000L) { verifyHomeRestore(runtime) }
            check(inventory(runtime, installed = true) == version)
            verifyBinary(runtime, version)
            checkManagedTerminal(runtime, mapOf(program to version))
            noDsh(runtime)
            stage("restored-terminal")
            if (account != null) {
                // 安装后重新从同一内存仓库读取授权与选择。只在宿主空闲且持有独占锁时短暂接管账号端口。
                val profiles = AccountProfiles(account.vault)
                val link = checkNotNull(profiles.binding(program))
                check(link == account.pick && link.ensureEngine(runtime))
                withIdleHost(app.runtime) {
                    PlanPort.attach(runtime, account.broker)
                    try {
                        withTimeout(240_000L) { ask(runtime, profiles, link, account.turn) }
                    } finally {
                        PlanPort.attach(app.runtime, app.planAccounts.broker)
                    }
                }
                noDsh(runtime)
                stage("deepseek-reply")
            }
            withTimeout(240_000L) { conversation(runtime) }
            if (program == AgentProgram.CODEX) exerciseBoundCli(runtime)
            check(inventory(runtime, installed = true) == version)
            check((runtime.context as Fixture).serviceRequests.get() == 0)
            noDsh(runtime)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                stage("cleanup")
                created?.let { runtime ->
                    runtime.cancel()
                    withTimeout(90_000L) {
                        while (runtime.hasActiveOperation || runtime.hasLiveChild) delay(50)
                        runtime.scope.coroutineContext[Job]!!.cancelAndJoin()
                    }
                    runtime.backends.requireIdle()
                }
                check(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) && dir.canonicalFile == dir && identity() == owned)
                RuntimeManager.deleteTree(dir)
                check(Files.notExists(dir.toPath(), NOFOLLOW_LINKS))
            }
        }
        stage("complete")
    }

    private suspend fun verifyHomeRestore(runtime: RuntimeManager) {
        val paths = runtime.paths
        val changes = runtime.backends.changes
        val home = File(paths.home, ".test-snapshot")
        val project = File(paths.workspaces, "unrelated-project")
        check(home.createNewFile() && project.createNewFile())
        home.writeText("before")
        project.writeText("before")
        val former = DataSnapshots.cliSessionLogin(paths, "test-login")
        val before = runtime.state.value.update
        val epoch = runtime.backends.workspaceGeneration.value
        stage("snapshot")
        changes.withDataFiles { DataSnapshots.create(paths) }
        home.writeText("latest")
        project.writeText("latest")
        stage("restore")
        restorePrivateSnapshot(paths, changes, runtime.state)
        check(runtime.state.value.update == before && runtime.backends.workspaceGeneration.value != epoch)
        check(home.readText() == "before" && project.readText() == "latest")
        check(DataSnapshots.cliSessionLogin(paths, "test-login") != former)
        check(DataSnapshots.restorePhase(paths) == "verified")
        noDsh(runtime)
        stage("home-restored")
    }

    private suspend fun withIdleHost(host: RuntimeManager, action: suspend () -> Unit) {
        lockIdleFixture(host)
        try {
            check(host.state.value.remote.usingPhone && host.localAgentCount == 0 && !host.hasLiveChild &&
                host.state.value.service == ServiceState.STOPPED && !host.state.value.operationActive &&
                host.fileTransfers.state.value.isEmpty() && host.terminals.list().isEmpty()) { "测试盘被占用" }
            host.backends.requireIdle()
            action()
        } finally { host.mutation.unlock() }
    }

    private fun preparation(runtime: RuntimeManager) = checkedPreparation(
        runtime.state.value, runtime.components.state.value, runtime.requiredTools.value,
        runtime.components.verification.status.value
    )

    private fun noDsh(runtime: RuntimeManager) {
        check(!runtime.components.state.value.dshInstalled && runtime.state.value.service == ServiceState.STOPPED)
        check(runtime.paths.engines.list()?.isEmpty() == true)
        check(Files.notExists(File(runtime.paths.state, "installed.json").toPath(), NOFOLLOW_LINKS))
        check(!runtime.backends.rootAccess.allowed && !runtime.backends.current.getCapabilities().privileged)
    }

    private fun copyArchives(source: File, runtime: RuntimeManager) {
        check(source.canonicalFile == source && Files.isDirectory(source.toPath(), NOFOLLOW_LINKS)) {
            "缺少同一测试应用的公开下载目录"
        }
        for (key in listOf(RuntimeComponent.UBUNTU, RuntimeComponent.NODE)) {
            val artifact = runtime.components.selected(key)
            val input = File(source, artifact.cacheName)
            val copy = File(runtime.paths.downloads, artifact.cacheName)
            check(Files.isRegularFile(input.toPath(), NOFOLLOW_LINKS) && input.length() == artifact.size) {
                "缺少公开缓存或长度不匹配 ${artifact.cacheName}"
            }
            check(Os.lstat(input.path).st_nlink == 1L) { "拒绝共享文件链接" }
            Files.newInputStream(input.toPath(), NOFOLLOW_LINKS).use { Files.copy(it, copy.toPath()) }
            check(copy.length() == artifact.size && Downloader.hash(copy) == artifact.sha256) {
                "公开缓存 SHA-256 校验失败 ${artifact.cacheName}"
            }
            stage("verified-${artifact.cacheName}")
        }
    }

    private suspend fun prepare(runtime: RuntimeManager) {
        lockIdleFixture(runtime)
        runtime.mutation.unlock()
        // 完整准备包含 apt 工具、Node、Bridge 和普通后端自检。单独安装 Ubuntu 只做启动检查。
        runtime.initialize()
        withTimeout(2_400_000L) {
            var last = ""
            var since = 0L
            var next = 0L
            while (runtime.hasActiveOperation || runtime.state.value.operationActive) {
                val snapshot = runtime.state.value
                // 只传枚举名与真实测量，不能直接传阶段原文。时间从首次采到该阶段起算。
                val step = AptStep.entries.firstOrNull { it.label == snapshot.stage }
                val phase = snapshot.environment.name + (step?.let { "-${it.name}" } ?: "")
                val now = SystemClock.elapsedRealtime()
                if (phase != last || now >= next) {
                    val previous = if (last.isNotEmpty() && phase != last) " prev=$last prevMs=${now - since}" else ""
                    if (phase != last) since = now
                    val percent = snapshot.phasePercent?.takeIf { step != null && it in 0..100 }
                    val progress = percent?.let { " percent=$it" }.orEmpty()
                    stage("base-$phase observedMs=${now - since}$progress$previous")
                    next = now + 20_000
                    last = phase
                }
                delay(200)
            }
        }
        val state = runtime.state.value
        check(state.environment == EnvironmentState.READY && state.health == HealthState.HEALTHY &&
            state.error.isEmpty()) { "基础准备未通过 ${state.environment} ${state.health}" }
        check(preparation(runtime) == LocalPreparationAction.CHOOSE_AGENT)
        check(runtime.components.baseReady() && runtime.components.toolsMatch())
        check(runtime.components.verification.status.value == BaseStatus.VERIFIED)
        check(runtime.components.installedUbuntuVersion() == RuntimeManager.UBUNTU)
        check(runtime.components.installedNodeVersion() == RuntimeManager.NODE)
        check(runtime.backends.decision().activeVerified && !runtime.backends.stopped)
        noDsh(runtime)
        stage("base-ready-${runtime.backends.current.id}")
    }

    /** 标准输出是阻塞管道，取消时须主动关闭，避免超时后仍占用临时环境。 */
    private suspend fun <T> pipe(
        runtime: RuntimeManager, open: suspend () -> AgentPipe, block: suspend (AgentPipe) -> T
    ): T = coroutineScope {
        val result = open().use { pipe ->
            val closer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { pipe.close() }
            }
            try { block(pipe) } finally { closer.cancel() }
        }
        withTimeout(30_000L) { runtime.localAgentCounts.first { it == 0 } }
        result
    }

    private suspend fun inventory(runtime: RuntimeManager, installed: Boolean): String? = withTimeout(120_000L) {
        val rows = pipe(runtime, { runtime.openAgentInventory(null) }) { readProgramInventory(it.input) }
        check(rows.keys == AgentProgram.entries.toSet())
        for ((cli, row) in rows) {
            if (installed && cli == program) {
                check(row["state"] == "INSTALLED" && row["source"] == "LOCAL")
                check(row["version"] == row["targetVersion"])
            } else {
                check(row["state"] == "MISSING") { "${cli.name} 意外出现 ${row["state"]}" }
                val folder = File(runtime.paths.home, ".local/share/douya-cli/${cli.name}")
                check(Files.notExists(folder.toPath(), NOFOLLOW_LINKS))
            }
        }
        noDsh(runtime)
        stage("inventory-" + rows.values.count { it["state"] == "INSTALLED" } + "-of-${rows.size}")
        rows.getValue(program)["version"] as? String
    }

    private suspend fun install(runtime: RuntimeManager) = withTimeout(750_000L) {
        val steps = mutableListOf<String>()
        val result = pipe(runtime, { runtime.openAgentSetup(program, true, null) }) { pipe ->
            readSetup(pipe.input) { steps.add(it); stage("setup-$it") }
        }
        check(result == "INSTALLED") { "官方 CLI 安装失败 $result" }
        check(steps == listOf("DOWNLOAD", "VERIFY"))
        noDsh(runtime)
    }

    private suspend fun verifyBinary(runtime: RuntimeManager, version: String) {
        val subdir = ".local/share/douya-cli/${program.name}"
        val base = File(runtime.paths.home, subdir)
        check(base.canonicalFile == base && AgentUpgrade.valid(version))
        check(Os.readlink(File(base, "current").path) == version)
        val modules = File(base, "$version/node_modules")
        val binary = if (program == AgentProgram.CODEX) "@openai/codex/vendor/aarch64-unknown-linux-musl/bin/codex"
            else "@anthropic-ai/claude-code-linux-arm64/claude"
        val executable = ".bin/${program.argv.single()}"
        val entry = File(modules, executable).canonicalFile
        check(modules.canonicalFile == modules && entry == File(modules, binary) && entry.isFile)
        val command = "/home/tanuki/$subdir/current/node_modules/$executable"
        val result = runtime.launcher.run(runtime.paths.root, listOf(command, "--version"), 90_000L)
        check(result.exitCode == 0 && Regex("(?<![\\d.])${Regex.escape(version)}(?![\\d.])")
            .containsMatchIn(result.stdout)) { "CLI 版本自报与官方清单不一致，退出码 ${result.exitCode}" }
        stage("version-$version")
    }

    private class MemoryVault : SecretVault {
        private val entries = ConcurrentHashMap<String, String>()
        override fun get(name: String) = entries[name]
        override fun put(name: String, value: String) { entries[name] = value }
        override fun remove(name: String) { entries.remove(name) }
    }

    private class Turn {
        val model = "deepseek-test-code"
        val question = "Q" + UUID.randomUUID()
        val answer = "A" + UUID.randomUUID() + "。"
        val calls = AtomicInteger()
        val done = CompletableDeferred<Boolean>()

        fun verify(data: JSONObject) {
            check(calls.incrementAndGet() == 1)
            check(data.optBoolean("stream") && data.optString("model") == model)
            val messages = checkNotNull(data.optJSONArray("messages"))
            val last = checkNotNull(messages.optJSONObject(messages.length() - 1))
            check(last.optString("role") == "user" && question in last.toString())
            check(answer !in data.toString())
        }
    }

    // 未选中的渠道禁止触网，即使错误回退也必须失败。
    private object DisabledPlan : PlanApi {
        override fun exchange(form: Map<String, String>): JSONObject = error("未选择此渠道")
        override fun keys(): JSONObject = error("未选择此渠道")
        override fun list(token: String): JSONObject = error("未选择此渠道")
        override fun revoke(form: Map<String, String>): Unit = error("未选择此渠道")
        override suspend fun stream(token: String, payload: ByteArray, started: () -> Unit, output: OutputStream): Unit =
            error("未选择此渠道")
    }

    /** 仅替代授权网站与外部 API，回调校验、登录入库、可见范围、选模、宿主网关均走正式实现。 */
    private class AccountFirst : DeepSeekApi {
        val vault = MemoryVault()
        val broker = PlanBroker(vault, DisabledPlan, deepSeekApi = this)
        val turn = Turn()
        lateinit var pick: ChannelBinding
            private set
        private val code = UUID.randomUUID().toString()
        private val grant = UUID.randomUUID().toString()
        private lateinit var challenge: JSONObject

        suspend fun loginAndSelect(stage: (String) -> Unit) {
            val profiles = AccountProfiles(vault)
            check(profiles.list().isEmpty())
            // 合成网页直接递交本次回调，不打开浏览器、不监听或连接任何登录端口。
            val auth = DeepSeekAuthorization(15780)
            auth.accept(initialize(auth.initialize("zh_CN")))
            val callback = "/oauth/callback?code=$code&state=" + challenge.getString("state")
            val answer = checkNotNull(auth.callback(callback))
            check(auth.callback(callback) == null)
            val reply = exchange(auth.exchange(answer, broker.deepSeek.deviceId(), "fixture", "fixture"))
            val id = broker.deepSeek.connect(auth.grant(reply), deepSeekSubject(reply.optJSONObject("user")))
            val row = profiles.launchOptions().single()
            check(row["id"] == id && row["signedIn"] == true && row["available"] == true)
            check(row["models"] == listOf("deepseek-test", turn.model) && row["model"] != turn.model)
            check(grant !in row.toString() && ChannelAccess.visible(profiles.get(id)).isEmpty())
            stage("deepseek-signed-in")
            val program = AgentProgram.CODEX
            profiles.changeAccess(id, mapOf("visible" to listOf(program.name)))
            check(ChannelAccess.visible(profiles.get(id)) == listOf(program.name))
            stage("codex-only")
            val option = profiles.launchOptions().single()
            val choice = AgentModelChoice(id, option["revision"] as String, turn.model)
            pick = profiles.bindChoice(program, choice)
            check(pick.account && pick.hosted && !pick.plan && !pick.config().has("apiKey"))
            check(pick.model == turn.model && grant !in pick.config().toString() && turn.calls.get() == 0)
            stage("model-selected")
        }

        override fun initialize(data: JSONObject): JSONObject {
            check(data.optString("code_challenge_method") == "S256" && !data.has("code_verifier"))
            challenge = data
            val id = UUID.randomUUID().toString()
            return JSONObject().put("authorize_id", id).put("expires_in", 300)
                .put("authorize_url", "https://platform.deepseek.com/dsh/authorize?authorize_id=$id")
        }

        override fun exchange(data: JSONObject): JSONObject {
            val digest = MessageDigest.getInstance("SHA-256").digest(data.optString("code_verifier").toByteArray())
            check(Base64.getUrlEncoder().withoutPadding().encodeToString(digest) == challenge.optString("code_challenge"))
            check(data.optString("code") == code && data.optString("redirect_uri") == challenge.optString("redirect_uri"))
            return JSONObject().put("token", grant).put("user", JSONObject().put("id", UUID.randomUUID().toString()))
                .put("authorized_url", "https://platform.deepseek.com/dsh/authorized")
        }

        override fun cancel(data: JSONObject) = Unit
        override fun logout(token: String) = Unit
        override fun list(token: String): JSONObject {
            check(token == grant)
            return JSONObject().put("data", JSONArray().put(JSONObject().put("id", "deepseek-test"))
                .put(JSONObject().put("id", turn.model)))
        }

        override suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: OutputStream) {
            val text = data.body.toString(Charsets.UTF_8)
            check(token == grant && grant !in text)
            turn.verify(JSONObject(text))
            fun event(type: String, fields: String) {
                val record = JSONObject(fields).put("type", type)
                output.write("event: $type\ndata: $record\n\n".toByteArray())
                output.flush()
            }
            started()
            event("message_start", """{"message":{"type":"message","role":"assistant","id":"msg_fresh",
                "model":"${turn.model}","content":[],"usage":{"input_tokens":5,"output_tokens":0}}}""")
            event("content_block_start", """{"index":0,"content_block":{"type":"text","text":""}}""")
            event("content_block_delta", """{"index":0,"delta":{"type":"text_delta","text":"${turn.answer}"}}""")
            event("content_block_stop", """{"index":0}""")
            event("message_delta", """{"delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}""")
            event("message_stop", "{}")
        }
    }

    private suspend fun conversation(runtime: RuntimeManager): Unit = coroutineScope {
        val profiles = AccountProfiles(MemoryVault())
        val turn = Turn()
        val http = ProjectEditHttp()
        val server = launch(Dispatchers.IO) {
            http.serve({ data ->
                turn.verify(data)
                val message = JSONObject().put("role", "assistant").put("content", turn.answer)
                val choice = JSONObject().put("index", 0).put("finish_reason", "stop").put("message", message)
                JSONObject().put("id", "chatcmpl-fresh").put("object", "chat.completion")
                    .put("created", System.currentTimeMillis() / 1000).put("model", turn.model)
                    .put("choices", JSONArray().put(choice))
            }, { turn.done.complete(false) })
        }
        try {
            val id = profiles.saveFromEditor(mapOf(
                "name" to "隔离回环", "provider" to "openai", "baseUrl" to http.url, "apiKey" to http.capability,
                "model" to turn.model, "models" to listOf(turn.model), "agents" to listOf(program.name)
            ), false)
            val link = checkNotNull(profiles.binding(program))
            check(link.id == id && !link.account && !link.hosted && link.ensureEngine(runtime))
            ask(runtime, profiles, link, turn)
            stage("loopback-reply")
        } finally {
            http.close()
            withContext(NonCancellable) { server.cancelAndJoin() }
        }
    }

    private suspend fun ask(runtime: RuntimeManager, profiles: AccountProfiles, link: ChannelBinding, turn: Turn) =
        coroutineScope {
            pipe(runtime, { runtime.openProgram(program, null) }) { process ->
                val output = StringBuilder()
                var authorized = 0
                lateinit var cli: CliSession
                cli = CliSession(program, process, false, { link.authorize(profiles) }) { event ->
                    when (event["type"]) {
                        "ready" -> { stage("cli-ready"); cli.prompt(turn.question) }
                        "authorized" -> authorized++
                        "chunk" -> output.append(event["text"] as String)
                        "done" -> turn.done.complete(true)
                        "error" -> turn.done.complete(false)
                    }
                }
                val reader = launch(Dispatchers.IO) {
                    try { cli.run(link.config()) } finally { turn.done.complete(false) }
                }
                try {
                    check(turn.done.await() && authorized == 1 && turn.calls.get() == 1 &&
                        output.toString().trim() == turn.answer) {
                        "合成回合失败，授权 $authorized 次，回环请求 ${turn.calls.get()} 次"
                    }
                } finally {
                    // CliSession 已登记取消联动。先取消读取协程，避免将主动关闭后得到的 EOF 当成协议错误。
                    withContext(NonCancellable) { reader.cancelAndJoin() }
                }
            }
        }

    /** 资产和原生库来自受测 APK。偏好只在内存中存在，应用上下文也不能取回宿主偏好。 */
    private class Fixture(
        base: Context, private val directory: File, private val simulateKeepAlive: Boolean = false
    ) : ContextWrapper(base) {
        private val prefs = ConcurrentHashMap<String, MemoryPreferences>()
        val serviceRequests = AtomicInteger()
        override fun startForegroundService(service: android.content.Intent): android.content.ComponentName {
            serviceRequests.incrementAndGet()
            if (simulateKeepAlive && service.action == "KEEPALIVE") return android.content.ComponentName(packageName, "TestOnly")
            error("隔离夹具不得启动宿主服务")
        }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = directory
        override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            prefs.getOrPut(name) { MemoryPreferences() }
    }

    private class MemoryPreferences : SharedPreferences {
        @Volatile private var values = emptyMap<String, Any>()
        override fun getAll() = HashMap(values)
        override fun contains(key: String) = key in values
        override fun getBoolean(key: String, defValue: Boolean) = values[key] as? Boolean ?: defValue
        override fun getFloat(key: String, defValue: Float) = values[key] as? Float ?: defValue
        override fun getInt(key: String, defValue: Int) = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long) = values[key] as? Long ?: defValue
        override fun getString(key: String, defValue: String?) = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?) =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun edit(): SharedPreferences.Editor = Edit()

        private inner class Edit : SharedPreferences.Editor {
            private val changes = mutableMapOf<String, Any?>()
            private var reset = false
            private fun set(key: String, value: Any?): SharedPreferences.Editor {
                changes[key] = value
                return this
            }
            override fun putBoolean(key: String, value: Boolean) = set(key, value)
            override fun putInt(key: String, value: Int) = set(key, value)
            override fun putLong(key: String, value: Long) = set(key, value)
            override fun putFloat(key: String, value: Float) = set(key, value)
            override fun putString(key: String, value: String?) = set(key, value)
            override fun putStringSet(key: String, values: MutableSet<String>?) = set(key, values?.toSet())
            override fun remove(key: String) = set(key, null)
            override fun clear(): SharedPreferences.Editor { reset = true; return this }
            override fun apply() { commit() }
            override fun commit(): Boolean = synchronized(this@MemoryPreferences) {
                val next = if (reset) mutableMapOf() else values.toMutableMap()
                changes.forEach { (key, value) -> if (value == null) next.remove(key) else next[key] = value }
                values = next
                true
            }
        }
    }
}
