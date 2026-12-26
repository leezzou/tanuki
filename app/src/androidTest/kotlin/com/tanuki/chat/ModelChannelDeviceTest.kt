package com.tanuki.chat

import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.runtime.*
import com.tanuki.web.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID

/** 仅限隔离模拟器。默认只检查合成配置。需显式指定单独的回环测试才发出一次模型请求。 */
class ModelChannelDeviceTest {
    @Test fun localPlanFailureRoundTrip() = isolated("plan-errors")
    @Test fun localPlanRoundTrip() = isolated("plan")
    @Test fun localTeamGrantRoundTrip() = isolated("team-grant")
    @Test fun localQuestionRoundTrip() = isolated("questions")
    @Test fun localTeamModeRoundTrip() = isolated("team")
    @Test fun localModelChannelRoundTrip() = isolated("synthetic")
    @Test fun localDshGatewayTurn() = isolated("gateway")

    private fun isolated(mode: String): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.getString("douyaChannel") == mode)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        val failures = mode == "plan-errors"
        if (failures) {
            check(com.tanuki.benchmarkDevice(args.getString("douyaFixture"), context.packageName,
                context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
                Build.TYPE, Build.HARDWARE, Build.SUPPORTED_64_BIT_ABIS.firstOrNull()))
        }
        val runtime = (context.applicationContext as TanukiApp).runtime
        // hasActiveOperation 包含 mutation.isLocked，必须在获取本测试的租约前检查。
        check(runtime.awaitInitialized())
        com.tanuki.lockIdleFixture(runtime)
        try {
            runtime.requireLocalAgentsIdle()
            check(!runtime.hasLiveChild && !runtime.state.value.operationActive && runtime.state.value.remote.usingPhone)
            val version = args.getString("engineVersion") ?: RuntimeManager.DSH
            if (failures) {
                check(runtime.state.value.service == ServiceState.STOPPED && runtime.fileTransfers.state.value.isEmpty())
                check(DshVersions.isInstalled(runtime.paths.engines, version))
                check(!ChannelHost.ready(150))
            }
            val entry = RuntimeFailurePolicy().startArguments(version, false, false)
            val tmp = runtime.paths.guestTmp.toPath()
            check(!Files.isSymbolicLink(tmp))
            val dir = Files.createTempDirectory(Files.createDirectories(tmp), "channel-").toFile()
            var process: Child? = null
            try {
                // tawcroot 需要标准挂载，故只在本次 Node 进程加载 DSH 前重新指定数据目录。
                for (name in listOf("home", "dsh", "work")) check(File(dir, name).mkdir())
                val harness = File(dir, "tools").apply { check(mkdir()) }
                if (failures) {
                    // 只在本次临时目录内准备启动组件，不修改已安装的 DSH 或正式启动缓存。
                    for (name in DshStartup.components) {
                        val folder = when (name) {
                            "model-gateway.cjs" -> "cli"
                            "douya-mcp.mjs" -> "tools"
                            else -> "dsh-startup"
                        }
                        context.assets.open("$folder/$name").use { File(harness, name).writeBytes(it.readBytes()) }
                    }
                    File(harness, "channel-address").writeText(ChannelHost.address)
                } else {
                    val original = checkNotNull(DshStartup.prepare(context, runtime.paths))
                    for (name in DshStartup.components + "channel-address") {
                        File(original.parentFile, name).copyTo(File(harness, name))
                    }
                }
                val startup = File(harness, DshStartup.SCRIPT_NAME)
                // 使用隔离的挂载副本，不改变生产启动参数、Direct 入口检查或真实数据目录。
                startup.appendText("\n" + """
                    process.env.HOME = '/tmp/${dir.name}/home';
                    process.env.DSH_HOME = '/tmp/${dir.name}/dsh';
                    process.env.PWD = '/tmp/${dir.name}/work';
                    if (require('node:worker_threads').isMainThread) process.chdir(process.env.PWD);
                """.trimIndent())
                if (failures) startup.appendText("\n" + """
                    for (const key of ['XDG_CONFIG_HOME','XDG_DATA_HOME','XDG_STATE_HOME','XDG_CACHE_HOME','TMPDIR']) {
                        const path = process.env.HOME + '/' + key;
                        require('node:fs').mkdirSync(path,{recursive:true});
                        process.env[key]=path;
                    }
                """.trimIndent())
                val selected = args.getString("bridgeMode")?.let(EngineLaunchMode::valueOf) ?: EngineLaunchMode.TAWCROOT
                var runningEndpoint: DshEndpoint? = null
                suspend fun withEngine(engine: EngineLaunchMode, block: suspend (DshNativeClient) -> Unit) {
                    val child = runtime.launcher.start(runtime.paths.root, listOf("/opt/node/bin/node") + entry,
                        phoneFiles = true, sessionTools = DshSessionTools(startup, DshStartupConfig()), launchMode = engine)
                    process = child
                    check(child.launchMode == engine)
                    exercise(child, block, failures) { runningEndpoint = it }
                    check(!child.process.isAlive)
                    if (failures) withTimeout(5_000) {
                        while (ChannelHost.ready(100)) delay(50)
                    }
                }
                if (mode == "gateway") {
                    val sessions = mutableListOf<String>()
                    withEngine(selected) { sessions += gatewayTurn(it) }
                    // 关闭原服务后再读，防止只验证了进程内的缓存。
                    val next = args.getString("readMode")?.let(EngineLaunchMode::valueOf) ?: selected
                    withEngine(next) { client -> sessions.forEach { verifyMessages(client, it) } }
                } else if (failures) {
                    PlanFixture(context.applicationContext as TanukiApp, refuseRequests = true).use { fixture ->
                        fixture.connect()
                        val sessions = mutableListOf<String>()
                        withEngine(selected) { sessions.addAll(fixture.exerciseFailures(it)) }
                        check(sessions.size == 2)
                        withEngine(selected) { client ->
                            sessions.forEach { fixture.verifyFailureHistory(client, it) }
                        }
                    }
                } else if (mode == "plan" || mode == "team-grant") {
                    PlanFixture(context.applicationContext as TanukiApp).use { fixture ->
                        fixture.connect()
                        withEngine(selected) { client -> fixture.exercise(client, team = mode == "team-grant") }
                    }
                } else if (mode == "questions") {
                    withEngine(selected) { client -> exerciseQuestion(client, requireNotNull(runningEndpoint)) }
                } else if (mode == "team") {
                    lateinit var first: String
                    lateinit var second: String
                    withEngine(selected) { client ->
                        val admin = DshSessionAdminClient(DshAdminTransportAdapter(client::call, client::reset))
                        first = admin.createSession().getOrThrow()
                        second = admin.createSession().getOrThrow()
                        val tools = com.tanuki.tools.ToolsApi(client::call)
                        check(tools.team(first)["teamAvailable"] == true) { "主机未返回团队投影" }
                        check(tools.team(first)["teamEnabled"] == false)
                        check(tools.setTeamMode(first, previous = false)["teamEnabled"] == true)
                        check(tools.team(second)["teamEnabled"] == false)
                    }
                    // 重启后读取两份隔离会话，不能把上次进程的内存值当成保存成功。
                    withEngine(selected) { client ->
                        val tools = com.tanuki.tools.ToolsApi(client::call)
                        check(tools.team(first)["teamEnabled"] == true)
                        check(tools.team(second)["teamEnabled"] == false)
                    }
                } else withEngine(selected) { roundTrip(it) }
            } finally {
                process?.takeIf { it.process.isAlive }?.stop()
                check(process?.process?.isAlive != true)
                RuntimeManager.deleteTree(dir)
            }
        } finally { runtime.mutation.unlock() }
    }

    private suspend fun exercise(
        child: Child, block: suspend (DshNativeClient) -> Unit,
        failures: Boolean, connected: (DshEndpoint) -> Unit,
    ) = coroutineScope {
        val endpoint = CompletableDeferred<DshEndpoint>()
        val address = Regex("""(http://127\.0\.0\.1:\d+)/[^\s\u001B]+""")
        // 只在内存中解析本次子进程的入口，原始输出不进入运行日志或断言文本。
        fun drain(stream: InputStream, stderr: Boolean) = launch(Dispatchers.IO) {
            try {
                stream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (stderr && line.startsWith("TANUKI_IDENTITY ")) child.observe(line)
                        if (!endpoint.isCompleted && "dsh web:" in line) {
                            address.find(line)?.let {
                                endpoint.complete(DshEndpoint(it.groupValues[1], it.value,
                                    if (failures) PlanPort::consumeIssue else null))
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                if (!child.stopping) endpoint.completeExceptionally(IllegalStateException("DSH 输出提前中断"))
            }
        }
        drain(child.process.inputStream, false)
        drain(child.process.errorStream, true)
        try {
            val target = withTimeout(90_000) {
                while (!endpoint.isCompleted && child.process.isAlive) delay(50)
                assertTrue("DSH 未启动", endpoint.isCompleted)
                endpoint.await()
            }
            connected(target)
            val client = DshNativeClient { target.takeIf { child.process.isAlive } }
            try {
                block(client)
            } catch (error: Exception) {
                // 响应正文可能携带认证参数。仅报告错误类型与测试源码中的调用位置。
                val location = error.stackTrace.firstOrNull {
                    it.fileName in setOf("PlanFixture.kt", "ModelChannelDeviceTest.kt", "QuestionFixture.kt")
                }?.let { " ${it.fileName}:${it.lineNumber}" }.orEmpty()
                throw AssertionError("合成渠道协议验证失败（${error.javaClass.simpleName}$location）")
            } finally { client.reset() }
        } finally {
            // 先关服务才能唤醒两个阻塞读取线程。
            child.stop()
        }
    }

    private suspend fun gatewayTurn(client: DshNativeClient) = coroutineScope {
        val admin = DshSessionAdminClient(DshAdminTransportAdapter(client::call, client::reset))
        val session = admin.createSession().getOrThrow()
        val profile = JSONObject().put("id", UUID.randomUUID().toString().replace("-", ""))
            .put("name", "本机回环测试").put("provider", "openai").put("baseUrl", "http://127.0.0.1:3425/v1")
            .put("noAuth", true).put("model", "deepseek/deepseek-flash")
        ModelChannel.applyDsh(client, profile, session, remove = false)
        val rights = SessionPermissions(client::call)
        val previous = rights.read(session)["current"] as String
        if (previous != "read-only") rights.select(session, previous, "read-only", false) { true }
        assertTrue("权限未生效", rights.read(session)["current"] == "read-only")
        val ready = CompletableDeferred<Unit>()
        val result = CompletableDeferred<Boolean>()
        val job = launch {
            client.live(session).collect { frame ->
                when (frame) {
                    is DshLiveEvent.Snapshot -> ready.complete(Unit)
                    is DshLiveEvent.Message -> if (frame.message.role == DshMessageRole.ASSISTANT &&
                        "DOUYA_CHAT_OK" in frame.message.text) result.complete(true)
                    is DshLiveEvent.Failure -> { ready.complete(Unit); result.complete(false) }
                    else -> Unit
                }
            }
        }
        try {
            withTimeout(20_000) { ready.await() }
            assertTrue("回环监听未就绪", !result.isCompleted)
            client.send(session, "Reply only DOUYA_CHAT_OK. Do not use tools.").getOrThrow()
            val received = withTimeout(120_000) { result.await() }
            assertTrue("DSH 问答未成功", received)
            val seq = verifyMessages(client, session)
            val fork = branchDsh(session, seq, "合成历史", client::call)
            assertTrue("分支未就绪", fork.ready && fork.id != session)
            verifyMessages(client, fork.id)
            listOf(session, fork.id)
        } finally { job.cancelAndJoin() }
    }

    private suspend fun verifyMessages(client: DshNativeClient, id: String): Int {
        val rows = client.messages(id).getOrThrow().messages
        assertTrue("没有保存提问", rows.any { it.role == DshMessageRole.USER && "DOUYA_CHAT_OK" in it.text })
        val answer = rows.lastOrNull { it.role == DshMessageRole.ASSISTANT && "DOUYA_CHAT_OK" in it.text }
        assertTrue("没有保存回答", answer != null)
        return checkNotNull(answer).seq
    }

    private suspend fun roundTrip(client: DshTransport) {
        val admin = DshSessionAdminClient(DshAdminTransportAdapter(client::call, client::reset))
        for (provider in listOf("openai", "anthropic")) testChannel(client, admin, provider)
    }

    private suspend fun testChannel(client: DshTransport, admin: DshSessionAdminClient, provider: String) {
        val sessions = List(2) { admin.createSession().getOrThrow() }
        val id = UUID.randomUUID().toString().replace("-", "")
        val route = "douya-$id"
        val ref = route.uppercase().replace('-', '_') + "_API_KEY"
        val profile = JSONObject().put("id", id).put("name", "本机合成渠道")
            .put("baseUrl", "http://127.0.0.1:1/v1").put("noAuth", true)
        suspend fun configured(): Boolean {
            val result = client.call("credentials/describe", JSONObject().put("refs", JSONArray().put(ref))) as JSONObject
            return result.getJSONObject(ref).getBoolean("configured")
        }
        suspend fun models() = admin.models().getOrThrow().groups.singleOrNull { it.id == route }?.models
        assertTrue("合成渠道已存在", !configured() && models() == null)
        try {
            val choices = sessions.mapIndexed { index, session -> session to "synthetic-$provider-$index" }
            for ((session, model) in choices) {
                profile.put("provider", provider).put("model", model)
                ModelChannel.applyDsh(client, profile, session, remove = false)
                assertTrue("合成凭据未生效", configured())
            }
            assertTrue("模型目录未保留全部选择", models()?.map { it.id }?.toSet() == choices.map { it.second }.toSet())
            for ((session, model) in choices) {
                val request = JSONObject().put("request", JSONObject().put("sessionId", session))
                val snapshot = client.call("session/projections", request) as JSONObject
                val next = snapshot.getJSONObject("values").getJSONObject("modelSelection").getJSONObject("next")
                assertTrue("新会话未切换模型", next.optString("provider") == route && next.optString("model") == model)
            }
        } finally {
            withContext(NonCancellable) {
                ModelChannel.applyDsh(client, profile, null, remove = true)
                assertTrue("合成渠道或凭据未移除", !configured() && models() == null)
            }
        }
    }
}
