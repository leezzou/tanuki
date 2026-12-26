package com.tanuki.chat

import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.runtime.*
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 官方 Codex + 实际本机桥。两个账号、五次推理、流式停顿和授权撤回都只在本用例内合成。 */
class LiveModelDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as TanukiApp
    private val runtime get() = app.runtime
    private val codex = AgentProgram.CODEX
    private val started = SystemClock.elapsedRealtime()
    private val fixture = Inference()
    private var phase = "guard"

    private fun stage(name: String) {
        phase = name
        instrumentation.sendStatus(2, Bundle().apply {
            putString("liveModel", "$name calls=${fixture.calls.get()} ms=${SystemClock.elapsedRealtime() - started}")
        })
    }

    private suspend fun isolated() {
        check(runtime.awaitInitialized())
        val state = runtime.state.value
        check(state.remote.usingPhone && !state.operationActive && !runtime.hasLiveChild)
        check(state.service == ServiceState.STOPPED && state.environment == EnvironmentState.READY)
        check(!runtime.backends.stopped && !runtime.components.state.value.dshInstalled)
        check(!File(runtime.paths.state, "installed.json").exists())
        check(DshVersions.installedVersions(runtime.paths.engines).isEmpty())
        runtime.backends.requireIdle()
        // 不接受 PATH 里另一个名为 codex 的命令。
        val root = File(runtime.paths.home, ".local/share/douya-cli/CODEX")
        val version = Os.readlink(File(root, "current").absolutePath)
        check(AgentUpgrade.valid(version))
        val modules = File(root, "$version/node_modules")
        val entry = File(modules, ".bin/codex").canonicalFile
        check(modules.canonicalFile == modules && entry.isFile &&
            entry.toPath().startsWith(File(modules, "@openai/codex").toPath()))
    }

    private class Memory : SecretVault {
        private val data = ConcurrentHashMap<String, String>()
        override fun put(name: String, value: String) { data[name] = value }
        override fun get(name: String): String? = data[name]
        override fun remove(name: String) { data.remove(name) }
        fun names(prefix: String) = data.keys.filter { it.startsWith(prefix) }
    }

    // 不创建外部授权会话；不提供任何到真实计费 API 的回退路径。
    private object DisabledPlan : PlanApi {
        override fun exchange(form: Map<String, String>): JSONObject = error("禁止授权")
        override fun keys(): JSONObject = error("禁止授权")
        override fun list(token: String): JSONObject = error("禁止访问外部目录")
        override fun revoke(form: Map<String, String>) = error("禁止授权")
        override suspend fun stream(token: String, payload: ByteArray, started: () -> Unit, output: OutputStream) =
            error("禁止访问外部模型")
    }

    private companion object {
        const val FIRST = "deepseek-test-code"
        const val NEXT = "deepseek-flash"
    }

    /** 输出随机标记只用于内存中的布尔断言。不会把请求、回复、会话号或授权值写入测试报告。 */
    private class Inference : DeepSeekApi {
        val calls = AtomicInteger()
        val opened = List(5) { CompletableDeferred<Unit>() }
        val release = List(5) { CompletableDeferred<Unit>() }
        val questions = List(5) { "QUESTION_" + UUID.randomUUID() }
        val answers = List(5) { "ANSWER_" + UUID.randomUUID() + "。" }
        val draft = "DRAFT_" + UUID.randomUUID()
        val rejected = "REJECTED_" + UUID.randomUUID()
        val primary = "fixture-" + UUID.randomUUID()
        val alternate = "fixture-" + UUID.randomUUID()
        val earlier = ConcurrentHashMap.newKeySet<String>()
        val invalid = AtomicInteger()
        override fun initialize(data: JSONObject): JSONObject = error("禁止授权")
        override fun exchange(data: JSONObject): JSONObject = error("禁止授权")
        override fun cancel(data: JSONObject) = Unit
        override fun logout(token: String) = Unit
        override fun list(token: String): JSONObject {
            check(token == primary || token == alternate)
            return JSONObject().put("data", JSONArray().put(JSONObject().put("id", FIRST))
                .put(JSONObject().put("id", NEXT)))
        }

        private fun verify(index: Int, token: String, request: String): String {
            check(index in 0..4 && token == if (index == 4) alternate else primary)
            val model = if (index in 2..3) NEXT else FIRST
            val input = JSONObject(request)
            check(input.getString("model") == model && input.getBoolean("stream"))
            check(primary !in request && alternate !in request && draft !in request && rejected !in request)
            check(earlier.none { it in request })
            val messages = input.getJSONArray("messages").toString()
            for (i in questions.indices) {
                val expected = if (index == 4) i == 4 else i <= index
                check((questions[i] in messages) == expected)
                check((answers[i] in messages) == (expected && i < index))
            }
            check(messages.indexOf(questions[index]) == messages.lastIndexOf(questions[index]))
            return model
        }

        override suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: OutputStream) {
            val index = calls.getAndIncrement()
            val model = try {
                verify(index, token, data.body.toString(Charsets.UTF_8))
            } catch (error: Exception) {
                invalid.set(index + 1)
                opened.getOrNull(index)?.complete(Unit)
                throw PlanApiFailure(422)
            }
            fun event(type: String, fields: String) {
                val record = JSONObject(fields).put("type", type)
                output.write("event: $type\ndata: $record\n\n".toByteArray())
                output.flush()
            }
            started()
            event("message_start", """{"message":{"type":"message","role":"assistant","id":"msg_$index",
                "model":"$model","content":[],"usage":{"input_tokens":5,"output_tokens":0}}}""")
            event("content_block_start", """{"index":0,"content_block":{"type":"text","text":""}}""")
            event("content_block_delta", """{"index":0,"delta":{"type":"text_delta","text":"ANSWER_"}}""")
            opened[index].complete(Unit)
            withTimeout(30_000) { release[index].await() }
            val end = answers[index].removePrefix("ANSWER_")
            event("content_block_delta", """{"index":0,"delta":{"type":"text_delta","text":"$end"}}""")
            event("content_block_stop", """{"index":0}""")
            event("message_delta", """{"delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}""")
            event("message_stop", "{}")
        }
    }

    // 与 bridge.cjs 的受管 HOME 同一公开命名方式。只预留新生成的随机账号目录。
    private class Homes(private val runtime: RuntimeManager) {
        private val root = File(runtime.paths.home, ".local/share/douya-cli/profiles")
        private val owned = mutableMapOf<File, Pair<Long, Long>>()
        private fun identity(file: File) = Os.lstat(file.absolutePath).let { it.st_dev to it.st_ino }

        suspend fun create(choices: List<AgentModelChoice>) = runtime.mutation.withLock {
            runtime.backends.changes.commit {
                check(root.canonicalFile == root && (root.isDirectory || root.mkdir()))
                for (pick in choices) {
                    val input = """["CODEX","openai","managed","${pick.revision}|${pick.model}","${pick.model}"]"""
                    val name = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
                        .joinToString("") { "%02x".format(it) }
                    val dir = File(root, name)
                    check(dir.mkdir())
                    owned[dir] = identity(dir)
                    Os.chmod(dir.absolutePath, 448)
                }
            }
        }

        suspend fun clear() = runtime.mutation.withLock {
            runtime.backends.changes.commit {
                check(!runtime.hasLiveChild)
                owned.forEach { (dir, expected) ->
                    check(dir.canonicalFile == dir && Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
                    check(identity(dir) == expected)
                    Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            Files.delete(file)
                            return FileVisitResult.CONTINUE
                        }
                        override fun postVisitDirectory(folder: Path, error: IOException?): FileVisitResult {
                            check(error == null)
                            Files.delete(folder)
                            return FileVisitResult.CONTINUE
                        }
                    })
                }
                owned.clear()
            }
        }
    }

    private val memory = Memory()
    private val store = AgentSessionStore(memory, memory::names)
    private val profiles = AccountProfiles(memory)
    private var active: AgentPool? = null
    private val pool get() = checkNotNull(active)

    private suspend fun open() = withContext(Dispatchers.Main) {
        check(active == null)
        // 禁止加载设备授权、浏览器和本地扩展目录。
        active = AgentPool(runtime, null, store = store, device = { _, _ -> null })
    }

    private suspend fun close() {
        val jobs = withContext(Dispatchers.Main) {
            val previous = active ?: return@withContext emptyList<Job>()
            active = null
            val jobs = previous.threads.mapNotNull { it.job }
            previous.close()
            jobs
        }
        jobs.joinAll()
        runtime.localAgentCounts.first { it == 0 }
        withContext(agentStorageIo) { Unit }
    }

    private suspend fun await(predicate: (AgentThread) -> Boolean): AgentThread = withTimeout(60_000) {
        withContext(Dispatchers.Main) {
            pool.changes.first {
                val thread = pool.current ?: return@first false
                check(fixture.invalid.get() == 0)
                if (predicate(thread)) true else {
                    check(thread.live || thread.loading)
                    false
                }
            }
            checkNotNull(pool.current)
        }
    }

    private suspend fun send(thread: AgentThread, text: String, effort: String? = null) {
        withContext(Dispatchers.Main) {
            check(thread === pool.current)
            thread.models.checkSend(thread.frame().getValue("modelTicket") as String)
            thread.edit++
            thread.draft = text
            val setting = effort?.let { thread.effortFor(thread.frame().getValue("effortMarker") as String, it) }
            pool.send(thread, text, effort = setting)
        }.join()
    }

    private suspend fun begin(thread: AgentThread, index: Int) {
        stage("turn-${index + 1}")
        send(thread, fixture.questions[index])
        withTimeout(55_000) { fixture.opened[index].await() }
        check(fixture.invalid.get() == 0 && fixture.calls.get() == index + 1)
        await { it === thread && it.running && it.history.lastOrNull()?.get("text") == fixture.questions[index] }
    }

    private suspend fun queue(thread: AgentThread, choice: AgentModelChoice): String {
        withContext(Dispatchers.Main) {
            val ticket = thread.models.ticket
            val selection = CliSelection.launched(choice)
            pool.chooseModel(thread.id, ticket, selection, true)
            check(runCatching { pool.chooseModel(thread.id, ticket, selection, true) }.isFailure)
            check(runCatching { pool.send(thread, fixture.rejected) }.isFailure)
        }
        await { it === thread && it.running && it.models.pending?.label?.isNotBlank() == true }
        return withContext(Dispatchers.Main) {
            val state = checkNotNull(thread.models.frame())
            check(state["model"] == choice.model && state["keep"] == true)
            state.getValue("ticket") as String
        }
    }

    private suspend fun defaults(choice: AgentModelChoice) = withContext(agentStorageIo) {
        val bound = checkNotNull(profiles.binding(codex))
        check(bound.id == choice.id && bound.revision == choice.revision && bound.model == choice.model)
    }

    private suspend fun exercise(first: AgentModelChoice, next: AgentModelChoice, other: AgentModelChoice) {
        open()
        withContext(Dispatchers.Main) { pool.start(codex, confirmed = CliSelection.launched(first)) }
        val thread = await { it.live && it.activeModel == FIRST }
        val original = withContext(Dispatchers.Main) { thread.connection }

        begin(thread, 0)
        val cancelled = queue(thread, next)
        withContext(Dispatchers.Main) {
            pool.cancelModel(thread.id, cancelled)
            check(thread.running && !thread.models.blocked && thread.activeModel == FIRST)
        }
        fixture.release[0].complete(Unit)
        await { it === thread && !it.running && it.latest == fixture.answers[0] && it.connection == original }
        defaults(first)
        stage("cancelled")

        begin(thread, 1)
        queue(thread, next)
        val oldTicket = withContext(Dispatchers.Main) {
            check(runCatching { pool.cancelModel(thread.id, cancelled) }.isFailure)
            check(thread.continuation.isNotBlank() && thread.activeModel == FIRST)
            fixture.earlier += thread.continuation
            thread.edit++
            thread.draft = fixture.draft
            thread.models.ticket
        }
        fixture.release[1].complete(Unit)
        await { it === thread && it.live && !it.running && it.activeModel == NEXT && it.connection != original }
        withContext(Dispatchers.Main) {
            check(thread.channel?.id == first.id && thread.continuation.isEmpty() && !thread.models.blocked)
            check(thread.draft == fixture.draft && thread.history.size == 4)
            check(runCatching { thread.models.checkSend(oldTicket) }.isFailure)
        }
        check(fixture.calls.get() == 2)
        defaults(first)
        stage("switched")

        begin(thread, 2)
        queue(thread, first)
        suspend fun limit(models: List<String>) = withContext(agentStorageIo) {
            profiles.changeAccess(first.id, mapOf("modelAccess" to mapOf("CODEX" to models)))
        }
        limit(listOf(NEXT))
        withContext(Dispatchers.Main) { pool.refreshChannels() }
        fixture.release[2].complete(Unit)
        await { it === thread && it.live && !it.running && it.models.blocked && it.models.pending == null }
        withContext(Dispatchers.Main) {
            check(thread.activeModel == NEXT && thread.latest == fixture.answers[2])
            check(runCatching { pool.send(thread, fixture.rejected) }.isFailure)
            val frame = checkNotNull(thread.models.frame())
            check((frame.getValue("issue") as String).isNotBlank())
            pool.cancelModel(thread.id, frame.getValue("ticket") as String)
            check(thread.continuation.isNotBlank())
            fixture.earlier += thread.continuation
        }
        check(fixture.calls.get() == 3)
        limit(listOf(FIRST, NEXT))
        defaults(first)
        stage("revoked")

        // 上一轮没有思考签名，明确请求高强度应在本机拒绝，且不能恢复带被拒消息的旧 CLI 线程。
        send(thread, fixture.rejected, "high")
        await { it === thread && !it.running && (it.frame()["contextMarker"] as String).isNotEmpty() }
        check(fixture.calls.get() == 3)
        withContext(Dispatchers.Main) {
            check(thread.draft == fixture.rejected && thread.archiveSession.isEmpty())
            check(thread.history.none { it["text"] == fixture.rejected })
            pool.archive(thread)
        }
        close()
        stage("rejected")
        open()
        withContext(Dispatchers.Main) {
            pool.changes.first { pool.threads.any { it.id == thread.id } }
            val restored = pool.threads.single()
            check(restored.draft == fixture.rejected && restored.continuation.isEmpty())
            check(restored.models.pinned?.pick == next && restored.history.size == 6)
            pool.connect(restored)
        }
        val restored = await { it.live && it.id == thread.id && it.activeModel == NEXT }
        begin(restored, 3)
        fixture.release[3].complete(Unit)
        await { it === restored && !it.running && it.latest == fixture.answers[3] }
        defaults(first)
        stage("restored")

        withContext(Dispatchers.Main) {
            val choice = CliSelection.launched(other)
            val ticket = restored.models.ticket
            check(runCatching { pool.chooseModel(restored.id, ticket, choice, true) }.isFailure)
            pool.chooseModel(restored.id, ticket, choice, false)
        }
        val blank = await { it.id != restored.id && it.live && it.channel?.id == other.id }
        withContext(Dispatchers.Main) {
            check(blank.history.isEmpty() && blank.draft.isEmpty() && blank.continuation.isEmpty())
            check(restored.archived && restored.history.size == 8)
        }
        check(fixture.calls.get() == 4)
        begin(blank, 4)
        fixture.release[4].complete(Unit)
        await { it === blank && !it.running && it.latest == fixture.answers[4] }
        defaults(first)
        check(fixture.calls.get() == 5 && fixture.invalid.get() == 0)
        stage("separate")
    }

    @Test fun codexSwitchesAfterReplyWithoutRetryingOrChangingDefaults(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "clean-base" && args.getString("liveModel") == "yes")
        check(instrumentation.targetContext.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        val homes = Homes(runtime)
        try {
            withTimeout(260_000) {
                isolated()
                val service = PlanBroker(memory, DisabledPlan, deepSeekApi = fixture)
                suspend fun account(token: String): AgentModelChoice {
                    val id = service.deepSeek.connect(token)
                    return withContext(agentStorageIo) {
                        val row = profiles.changeAccess(id, mapOf("visible" to listOf(codex.name)))
                        AgentModelChoice(id, row.getString("revision"), FIRST)
                    }
                }
                val first = account(fixture.primary)
                val next = first.copy(model = NEXT)
                val other = account(fixture.alternate)
                withContext(agentStorageIo) { profiles.assign(codex, first.id, FIRST) }
                stage("ready")
                PlanPort.attach(runtime, service)
                try {
                    homes.create(listOf(first, next, other))
                    exercise(first, next, other)
                } finally {
                    withContext(NonCancellable) {
                        fixture.release.forEach { it.complete(Unit) }
                        try {
                            withTimeout(30_000) { close(); homes.clear() }
                        } finally {
                            PlanPort.attach(runtime, app.planAccounts.broker)
                            ChannelHost.refreshPlans()
                        }
                    }
                }
                isolated()
                stage("released")
            }
        } catch (error: Throwable) {
            val line = error.stackTrace.firstOrNull { it.fileName == "LiveModelDeviceTest.kt" }?.lineNumber
            throw AssertionError("合成选模失败 $phase line=$line calls=${fixture.calls.get()} invalid=${fixture.invalid.get()} ${error.javaClass.simpleName}")
        }
    }
}
