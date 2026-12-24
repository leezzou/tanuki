package com.tanuki.chat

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

/** 仅限隔离模拟器。启动独立的 DSH，使用临时账号目录和合成渠道，整个过程不发出模型请求。 */
class ModelChannelDeviceTest {
    @Test fun localModelChannelRoundTrip(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.getString("douyaChannel") == "synthetic")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        val runtime = (context.applicationContext as TanukiApp).runtime
        // hasActiveOperation 包含 mutation.isLocked，必须在获取本测试的租约前检查。
        check(runtime.awaitInitialized() && !runtime.hasActiveOperation && runtime.mutation.tryLock())
        try {
            runtime.requireLocalAgentsIdle()
            check(!runtime.hasLiveChild && !runtime.state.value.operationActive && runtime.state.value.remote.usingPhone)
            val version = args.getString("engineVersion") ?: RuntimeManager.DSH
            val entry = RuntimeFailurePolicy().startArguments(version, false, false)
            val tmp = runtime.paths.guestTmp.toPath()
            check(!Files.isSymbolicLink(tmp))
            val dir = Files.createTempDirectory(Files.createDirectories(tmp), "channel-").toFile()
            var process: Child? = null
            try {
                // tawcroot 需要标准挂载，故只在本次 Node 进程加载 DSH 前重新指定数据目录。
                for (name in listOf("home", "dsh", "work")) check(File(dir, name).mkdir())
                File(dir, "fixture.cjs").writeText("""
                    process.env.HOME = __dirname + '/home';
                    process.env.DSH_HOME = __dirname + '/dsh';
                    process.env.PWD = __dirname + '/work';
                    if (require('node:worker_threads').isMainThread) process.chdir(process.env.PWD);
                """.trimIndent())
                val child = runtime.launcher.start(runtime.paths.root,
                    listOf("/opt/node/bin/node", "--require", "/tmp/${dir.name}/fixture.cjs") + entry,
                    phoneFiles = true, startupTools = DshStartup.prepare(context, runtime.paths),
                    startupConfig = DshStartupConfig(), launchMode = EngineLaunchMode.TAWCROOT)
                process = child
                exercise(child)
            } finally {
                if (process?.process?.isAlive == true) process.stop()
                check(process?.process?.isAlive != true)
                RuntimeManager.deleteTree(dir)
            }
        } finally { runtime.mutation.unlock() }
    }

    private suspend fun exercise(child: Child) = coroutineScope {
        val endpoint = CompletableDeferred<DshEndpoint>()
        val address = Regex("""(http://127\.0\.0\.1:\d+)/[^\s\u001B]+""")
        // 只在内存中解析本次子进程的入口，原始输出不进入运行日志或断言文本。
        fun drain(stream: InputStream, stderr: Boolean) = launch(Dispatchers.IO) {
            try {
                stream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (stderr && line.startsWith("TANUKI_IDENTITY ")) child.observe(line)
                        if (!endpoint.isCompleted && "dsh web:" in line) {
                            address.find(line)?.let { endpoint.complete(DshEndpoint(it.groupValues[1], it.value)) }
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
            check(child.launchMode == EngineLaunchMode.TAWCROOT)
            val target = withTimeout(90_000) {
                while (!endpoint.isCompleted && child.process.isAlive) delay(50)
                assertTrue("DSH 未启动", endpoint.isCompleted)
                endpoint.await()
            }
            val client = DshNativeClient { target.takeIf { child.process.isAlive } }
            try {
                roundTrip(client)
            } catch (error: Exception) {
                // 解析或网络异常可能携带响应正文。只保留错误类型，禁止把认证参数或会话交给测试报告。
                throw AssertionError("合成渠道协议验证失败（${error.javaClass.simpleName}）")
            } finally { client.reset() }
        } finally {
            // 先关服务才能唤醒两个阻塞读取线程。
            child.stop()
        }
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
