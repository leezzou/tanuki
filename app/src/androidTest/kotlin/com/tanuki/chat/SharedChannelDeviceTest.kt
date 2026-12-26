package com.tanuki.chat

import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.runtime.*
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 仅在专用离线测试盘运行。已安装的正式 CLI 只调用本进程的回环服务。 */
class SharedChannelDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as TanukiApp
    private val runtime get() = app.runtime
    private val codex = AgentProgram.CODEX
    private val claude = AgentProgram.CLAUDE
    private val started = SystemClock.elapsedRealtime()
    private val calls = AtomicInteger()
    private var phase = "guard"
    private val rejectedAt = AtomicInteger()
    private fun sourceLine(failure: Throwable) =
        failure.stackTrace.firstOrNull { it.fileName == "SharedChannelDeviceTest.kt" }?.lineNumber ?: -1

    private fun stage(name: String) {
        phase = name
        instrumentation.sendStatus(2, Bundle().apply {
            putString("sharedChannel", "$name calls=${calls.get()} ms=${SystemClock.elapsedRealtime() - started}")
        })
    }

    private suspend fun isolated(codexOnly: Boolean) {
        check(runtime.awaitInitialized() && runtime.components.baseReady())
        val state = runtime.state.value
        check(state.remote.usingPhone && !state.remote.connected && state.environment == EnvironmentState.READY)
        check(state.service == ServiceState.STOPPED && !state.operationActive && !runtime.hasActiveOperation)
        check(!runtime.hasLiveChild && runtime.localAgentCount == 0 && runtime.terminals.list().isEmpty())
        check(!runtime.components.state.value.dshInstalled && !File(runtime.paths.state, "installed.json").exists())
        check(DshVersions.installedVersions(runtime.paths.engines).isEmpty())
        val backend = runtime.backends.current
        check(!runtime.backends.stopped && !backend.getCapabilities().privileged)
        runtime.backends.requireIdle()

        // 不打开已有项目。拒绝会被 CLI 自动读取的项目根配置、指令和插件入口。
        val workspace = backend.workspace.projectsRoot()
        check(workspace == runtime.paths.workspaces && workspace.canonicalFile == workspace)
        for (name in listOf(".claude", ".codex", ".mcp.json", ".git", "CLAUDE.md", "CLAUDE.local.md",
            "AGENTS.md", "AGENTS.override.md", ".agents")) {
            check(Files.notExists(File(workspace, name).toPath(), NOFOLLOW_LINKS))
        }
        for (program in if (codexOnly) listOf(codex) else listOf(codex, claude)) {
            val root = File(runtime.paths.home, ".local/share/douya-cli/${program.name}")
            check(root.canonicalFile == root)
            val version = Os.readlink(File(root, "current").absolutePath)
            check(AgentUpgrade.valid(version))
            val modules = File(root, "$version/node_modules")
            val entry = File(modules, ".bin/${program.argv.single()}").canonicalFile
            val target = if (program == codex) "@openai/codex/vendor/aarch64-unknown-linux-musl/bin/codex"
                else "@anthropic-ai/claude-code-linux-arm64/claude"
            check(modules.canonicalFile == modules && entry == File(modules, target) && entry.isFile)
        }
    }

    private class Memory : SecretVault {
        private val rows = ConcurrentHashMap<String, String>()
        override fun get(name: String) = rows[name]
        override fun put(name: String, value: String) { rows[name] = value }
        override fun remove(name: String) { rows.remove(name) }
        fun names(prefix: String) = rows.keys.filter { it.startsWith(prefix) }
        fun clear() = rows.clear()
    }

    /** 仅使用本次随机渠道派生的新 HOME。拒绝已有目录，清理前再次核对文件身份。 */
    private class Homes(private val runtime: RuntimeManager) {
        private val parent = File(runtime.paths.home, ".local/share/douya-cli/profiles")
        private val owned = linkedMapOf<File, Pair<Long, Long>>()
        private var madeParent: Pair<Long, Long>? = null
        private fun identity(dir: File) = Os.lstat(dir.absolutePath).let { it.st_dev to it.st_ino }
        private fun matches(dir: File, expected: Pair<Long, Long>) =
            dir.canonicalFile == dir && Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) && identity(dir) == expected

        suspend fun reserve(routes: List<ChannelBinding>, testLogin: String? = null) = runtime.mutation.withLock {
            runtime.backends.changes.commit {
                check(!runtime.hasLiveChild && parent.canonicalFile == parent)
                if (!parent.isDirectory) {
                    check(parent.mkdir())
                    madeParent = identity(parent)
                    Os.chmod(parent.absolutePath, 448)
                }
                for (route in routes) {
                    val provider = when (route.agent) {
                        AgentProgram.CODEX -> "openai"
                        AgentProgram.CLAUDE -> "anthropic"
                        else -> error("不支持的测试助手")
                    }
                    val config = route.config()
                    if (testLogin != null && route.id == testLogin) {
                        check(validDeepSeekId(testLogin) && route.account && route.hosted && !route.plan)
                    } else check(!route.account && !route.hosted)
                    check(!config.has("apiKey") && !config.has("baseUrl"))
                    val scope = JSONArray(listOf(route.agent.name, provider, "managed",
                        config.getString("profileRevision"), route.model)).toString()
                    val hash = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray())
                        .joinToString("") { "%02x".format(it) }
                    val dir = File(parent, hash)
                    check(dir.mkdir())
                    owned[dir] = identity(dir)
                    Os.chmod(dir.absolutePath, 448)
                }
            }
        }

        suspend fun clear(expectUsed: Boolean) = runtime.mutation.withLock {
            if (owned.isEmpty() && madeParent == null) return@withLock
            runtime.backends.changes.commit {
                check(!runtime.hasLiveChild && runtime.localAgentCount == 0)
                var used = true
                for ((dir, expected) in owned) {
                    check(matches(dir, expected))
                    if (expectUsed && dir.list()?.isNotEmpty() != true) used = false
                    BrowserLoopbackHome.removeDirectory(dir)
                }
                madeParent?.let {
                    check(matches(parent, it))
                    Files.delete(parent.toPath())
                }
                check(used)
            }
        }
    }

    private class Turn(val model: String, val prior: Turn? = null) {
        val question = "Q" + UUID.randomUUID()
        val start = "A" + UUID.randomUUID() + "_"
        val end = UUID.randomUUID().toString() + "。"
        val answer = start + end
        val expected = AtomicBoolean()
        val claimed = AtomicBoolean()
        val flushed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()

        // 首段已刷入回环连接后暂停。末段和结束标志只在测试显式放行后发送。
        suspend fun reply(socket: Socket) {
            val id = "chatcmpl-" + UUID.randomUUID()
            val created = System.currentTimeMillis() / 1000
            fun chunk(delta: JSONObject, stop: Boolean = false): String {
                val choice = JSONObject().put("index", 0).put("delta", delta)
                    .put("finish_reason", if (stop) "stop" else JSONObject.NULL)
                val value = JSONObject().put("id", id).put("model", model).put("object", "chat.completion.chunk")
                    .put("created", created).put("choices", JSONArray().put(choice))
                return "data: $value\n\n"
            }
            val first = chunk(JSONObject().put("role", "assistant").put("content", start)).toByteArray()
            val last = (chunk(JSONObject().put("content", end)) + chunk(JSONObject(), true) + "data: [DONE]\n\n").toByteArray()
            val out = socket.getOutputStream()
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n" +
                "Content-Length: ${first.size + last.size}\r\n\r\n").toByteArray())
            out.write(first)
            out.flush()
            flushed.complete(Unit)
            withTimeout(85_000) { release.await() }
            out.write(last)
            out.flush()
            finished.complete(Unit)
        }
    }

    private val a = Turn("deepseek-test-code")
    private val b = Turn("deepseek-flash")
    private val follow = Turn(a.model, a)
    private val c = Turn("deepseek-test-next")
    private val switched = Turn(c.model, a)
    private val turns = listOf(a, b, follow, c)
    private val rejected = "BLOCK" + UUID.randomUUID()

    /** 不做代理。仅接收携带同一合成凭据的本地请求，禁止跨对话复用正文和同一轮重发。 */
    private inner class Loopback(private val scheduled: List<Turn>) : Closeable {
        private val local = InetAddress.getByName("127.0.0.1")
        private val listener = ServerSocket(0, 4, local)
        private val clients = ConcurrentHashMap.newKeySet<Socket>()
        val key = UUID.randomUUID().toString()
        val url = "http://127.0.0.1:${listener.localPort}/v1"
        @Volatile var originalSession = ""

        private fun DataInputStream.header(): String = buildString {
            while (length < 4096) {
                val next = readUnsignedByte()
                if (next == 13) {
                    check(readUnsignedByte() == 10)
                    return@buildString
                }
                check(next in 32..126)
                append(next.toChar())
            }
            error("无效请求头")
        }

        private fun read(socket: Socket): Turn {
            check(socket.inetAddress == local)
            socket.soTimeout = 10_000
            socket.tcpNoDelay = true
            val input = DataInputStream(socket.getInputStream().buffered())
            check(input.header() == "POST /v1/chat/completions HTTP/1.1")
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = input.header()
                if (line.isEmpty()) break
                check(headers.size < 32 && ':' in line)
                check(headers.put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim()) == null)
            }
            check(headers["host"] == "127.0.0.1:${listener.localPort}")
            check(headers["authorization"] == "Bearer $key" && "x-api-key" !in headers && "cookie" !in headers)
            check(headers["content-type"] == "application/json" && "transfer-encoding" !in headers)
            val size = headers.getValue("content-length").toInt()
            check(size in 1..8 * 1024 * 1024)
            val text = ByteArray(size).also(input::readFully).toString(Charsets.UTF_8)
            check(key !in text && rejected !in text)
            val session = originalSession
            check(session.isEmpty() || session !in text)
            val payload = JSONObject(text)
            check(payload.getBoolean("stream") && !payload.has("models"))
            val messages = payload.getJSONArray("messages")
            val last = messages.getJSONObject(messages.length() - 1)
            check(last.getString("role") == "user")
            // 新模型收到的最后一问同时含有已确认的历史，之前已经消费的请求不能再次匹配。
            val currentInput = last.toString()
            val turn = scheduled.single { !it.claimed.get() && it.question in currentInput }
            check(turn.expected.get() && turn.claimed.compareAndSet(false, true))
            check(payload.getString("model") == turn.model)
            val history = messages.toString()
            for (known in scheduled) {
                check((known.question in history) == (known === turn || known === turn.prior))
                check((known.answer in history) == (known === turn.prior))
            }
            check(history.indexOf(turn.question) == history.lastIndexOf(turn.question))
            if (turn === switched) {
                check(session.isNotBlank() && calls.get() == 2)
                check(history.indexOf(a.question) < history.indexOf(a.answer))
                check(history.indexOf(a.answer) < history.indexOf(turn.question))
                for (part in listOf(a.question, a.answer))
                    check(history.indexOf(part) == history.lastIndexOf(part))
            }
            return turn
        }

        fun serve(scope: CoroutineScope) = scope.launch(Dispatchers.IO) {
            while (isActive && !listener.isClosed) {
                val socket = try { listener.accept() } catch (_: Exception) {
                    if (!listener.isClosed) scope.cancel("回环监听失败")
                    break
                }
                clients.add(socket)
                if (listener.isClosed) {
                    socket.close()
                    clients.remove(socket)
                    break
                }
                launch {
                    try {
                        socket.use {
                            calls.incrementAndGet()
                            read(it).reply(it)
                        }
                    } catch (failure: Exception) {
                        if (!listener.isClosed) {
                            rejectedAt.compareAndSet(0, sourceLine(failure))
                            scope.cancel("回环校验失败")
                        }
                    } finally {
                        clients.remove(socket)
                    }
                }
            }
        }

        override fun close() {
            listener.close()
            clients.forEach { runCatching { it.close() } }
        }
    }

    private val memory = Memory()
    private val profiles = AccountProfiles(memory)
    private val homes by lazy { Homes(runtime) }
    private var active: AgentPool? = null
    private val pool get() = checkNotNull(active)

    private fun editor(api: Loopback, model: String) = mapOf(
        "name" to "合成共享渠道", "baseUrl" to api.url, "provider" to "openai",
        "model" to model, "models" to listOf(a.model, b.model, c.model),
        "agents" to listOf(codex.name, claude.name)
    )

    private suspend fun configure(api: Loopback): List<ChannelBinding> = withContext(agentStorageIo) {
        val id = profiles.saveFromEditor(editor(api, a.model) + ("apiKey" to api.key), false)
        profiles.assign(claude, id, b.model)
        val projection = profiles.list().single()
        check(api.key !in projection.toString())
        check(ChannelAccess.visible(profiles.get(id)) == listOf(codex.name, claude.name))
        val first = checkNotNull(profiles.binding(codex))
        val second = checkNotNull(profiles.binding(claude))
        check(first.id == id && second.id == id && first.revision == second.revision)
        check(first.model == a.model && second.model == b.model)
        check(first.issue(profiles).isEmpty() && second.issue(profiles).isEmpty())
        listOf(first, second, first.copy(model = c.model))
    }

    private suspend fun changeDefault(api: Loopback, routes: List<ChannelBinding>) = withContext(agentStorageIo) {
        val (first, second, next) = routes
        val before = profiles.list().single()
        val revision = before.getValue("editRevision") as String
        val form = editor(api, next.model) + mapOf("id" to first.id, "revision" to revision, "apiKey" to "")
        check(profiles.saveFromEditor(form, false) == first.id)
        val after = profiles.list().single()
        check(after["revision"] == first.revision && after["editRevision"] != revision)
        check(api.key !in after.toString())
        check(runCatching { profiles.saveFromEditor(form + ("model" to a.model), false) }.isFailure)
        check(profiles.binding(codex) == next && profiles.binding(claude) == second)
        check(first.issue(profiles).isEmpty() && second.issue(profiles).isEmpty())
    }

    private class Window(val thread: AgentThread, val route: ChannelBinding) {
        private val connection = thread.connection
        fun verify(denied: Boolean = false) {
            check(thread.connection == connection && thread.live && !thread.loading && thread.error.isEmpty())
            check(thread.program == route.agent && thread.channel == route && thread.activeModel == route.model)
            check(thread.models.pinned?.pick == AgentModelChoice(route.id, route.revision, route.model))
            check(thread.channelIssue == if (denied) "渠道未开放" else "")
        }

        fun pending(turn: Turn) {
            verify()
            check(thread.running && thread.history.last()["text"] == turn.question)
            check(turn.flushed.isCompleted && !turn.release.isCompleted && !turn.finished.isCompleted)
        }
    }

    private suspend fun connect(route: ChannelBinding): Window {
        val selection = withContext(agentStorageIo) { profiles.freshSelection(route.agent) }
        check(selection.pick == AgentModelChoice(route.id, route.revision, route.model))
        return withContext(Dispatchers.Main) {
            pool.start(route.agent, confirmed = selection)
            val window = Window(checkNotNull(pool.current), route)
            withTimeout(55_000) { pool.changes.first { !window.thread.loading } }
            window.verify()
            check(window.thread.history.isEmpty() && window.thread.continuation.isEmpty())
            window
        }
    }

    private suspend fun send(window: Window, text: String) {
        withContext(Dispatchers.Main) {
            val thread = window.thread
            pool.select(thread.id)
            check(pool.current === thread)
            thread.models.checkSend(thread.frame().getValue("modelTicket") as String)
            thread.edit++
            thread.draft = text
            pool.send(thread, text)
        }.join()
    }

    private suspend fun begin(window: Window, turn: Turn) {
        check(window.route.model == turn.model && turn.expected.compareAndSet(false, true))
        send(window, turn.question)
    }

    private suspend fun streaming(window: Window, turn: Turn) = withTimeout(75_000) {
        withContext(Dispatchers.Main) {
            pool.changes.first {
                window.verify()
                check(window.thread.running)
                window.thread.history.lastOrNull()?.get("text") == turn.question
            }
        }
        turn.flushed.await()
        withContext(Dispatchers.Main) { window.pending(turn) }
    }

    private suspend fun completed(window: Window, turn: Turn) = withTimeout(65_000) {
        turn.finished.await()
        withContext(Dispatchers.Main) {
            val thread = window.thread
            pool.changes.first { !thread.running }
            window.verify()
            check(thread.latest == turn.answer && thread.stream.isEmpty() && thread.draft.isEmpty())
            val history = listOfNotNull(turn.prior, turn).flatMap { listOf(it.question, it.answer) }
            check(thread.history.map { it["text"] } == history)
            check(thread.history.none { it["partial"] == true || it["interrupted"] == true })
        }
    }

    private suspend fun revokeClaude(window: Window) {
        withContext(agentStorageIo) {
            val ticket = profiles.list().single().getValue("editRevision") as String
            profiles.changeAccess(window.route.id, mapOf("visible" to listOf(codex.name)), ticket)
            check(window.route.issue(profiles) == "渠道未开放")
            check(runCatching { window.route.requireAvailable(profiles) }.isFailure)
        }
        val before = withContext(Dispatchers.Main) {
            pool.refreshChannels()
            window.verify(denied = true)
            window.thread.response to window.thread.continuation
        }
        send(window, rejected)
        withContext(Dispatchers.Main) {
            window.verify(denied = true)
            check(!window.thread.running && window.thread.draft == rejected)
            check(before == (window.thread.response to window.thread.continuation))
            check(window.thread.history.map { it["text"] } == listOf(b.question, b.answer))
        }
    }

    private suspend fun openPool() = withContext(Dispatchers.Main) {
        check(active == null)
        active = AgentPool(runtime, null, store = AgentSessionStore(memory, memory::names),
            device = { _, _ -> null })
    }

    /** 同一独立授权供两个官方 CLI 选择不同模型。第三个窗口经独立渠道保持流式请求。 */
    private suspend fun exerciseLoginFailure(api: Loopback) {
        val control = configure(api).first()
        val forbidden = "F" + UUID.randomUUID()
        val expired = "X" + UUID.randomUUID()
        val attempts = AtomicInteger()
        val hideFirst = AtomicBoolean()
        val fixture = object : DeepSeekApi {
            override fun initialize(data: JSONObject): JSONObject = error("不应联网")
            override fun exchange(data: JSONObject): JSONObject = error("不应联网")
            override fun cancel(data: JSONObject) = Unit
            override fun logout(token: String) = Unit
            override fun list(token: String): JSONObject {
                val data = JSONArray()
                if (!hideFirst.get()) data.put(JSONObject().put("id", a.model))
                data.put(JSONObject().put("id", b.model))
                return JSONObject().put("data", data)
            }
            override suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: java.io.OutputStream) {
                val n = attempts.incrementAndGet()
                val request = JSONObject(String(data.body, Charsets.UTF_8))
                val messages = request.getJSONArray("messages").toString()
                check(token == "fixture-deepseek" && token !in messages && a.question !in messages && rejected !in messages)
                check(request.getBoolean("stream") && n in 1..2)
                check(request.getString("model") == if (n == 1) a.model else b.model)
                check((forbidden in messages) == (n == 1) && (expired in messages) == (n == 2))
                throw PlanApiFailure(if (n == 1) 403 else 401)
            }
        }
        val service = PlanBroker(memory, OpenAiPlanApi, deepSeekApi = fixture)
        val id = service.deepSeek.connect("fixture-deepseek")
        val routes = withContext(agentStorageIo) {
            val row = profiles.changeAccess(id, mapOf("visible" to listOf(codex.name, claude.name)))
            listOf(claude to a.model, codex to b.model).map { (program, model) ->
                checkNotNull(profiles.launchBinding(program, AgentModelChoice(id, row.getString("revision"), model)))
            }
        }
        homes.reserve(routes + control, testLogin = id)
        PlanPort.attach(runtime, service)
        openPool()
        val independent = connect(control)
        withContext(agentStorageIo) {
            for (route in routes) {
                check(profiles.bindChoice(route.agent, AgentModelChoice(id, route.revision, route.model)) == route)
            }
        }
        // 通过正式的目录刷新入口移除首项。另一个助手必须继续使用原选择，不能触发推理请求。
        hideFirst.set(true)
        check(service.deepSeek.refresh(id).isEmpty())
        withContext(agentStorageIo) {
            check(runCatching { profiles.freshSelection(claude) }.exceptionOrNull() is IllegalStateException)
            check(profiles.binding(codex) == routes[1])
            val view = profiles.launchOptions().single { it["id"] == id }
            check(view["needsChoice"] == listOf(claude.name))
            check(a.model !in view["models"].toString())
            check(attempts.get() == 0 && calls.get() == 0)
        }
        hideFirst.set(false)
        check(service.deepSeek.refresh(id).isEmpty())
        withContext(agentStorageIo) {
            check(profiles.binding(claude) == routes[0] && profiles.binding(codex) == routes[1])
        }
        stage("login-catalog-restored")
        val first = connect(routes[0])
        val second = connect(routes[1])
        stage("login-403")
        send(first, forbidden)
        val refusal = withContext(Dispatchers.Main) {
            withTimeout(65_000) { pool.changes.first { !first.thread.running } }
            check(first.thread.live && first.thread.channelIssue.isEmpty() && attempts.get() == 1)
            check("DeepSeek" in first.thread.error && "403" in first.thread.error)
            check(first.thread.frame()["errorAccounts"] == true && first.thread.frame()["errorBrowser"] != true)
            second.verify()
            first.thread.edit++
            first.thread.draft = rejected
            first.thread.error
        }
        check(withContext(agentStorageIo) { profiles.get(id).getBoolean("signedIn") })
        stage("login-401")
        begin(independent, a)
        streaming(independent, a)
        send(second, expired)
        withContext(Dispatchers.Main) {
            withTimeout(65_000) {
                pool.changes.first { !second.thread.running && second.thread.channelIssue.isNotEmpty() &&
                    first.thread.channelIssue.isNotEmpty() }
            }
            check("DeepSeek" in second.thread.error && "401" in second.thread.error)
            check(first.thread.error == refusal && first.thread.draft == rejected)
            check(second.thread.frame()["errorAccounts"] == true && second.thread.frame()["errorBrowser"] != true)
            for (window in listOf(first, second)) {
                val frame = window.thread.frame()
                check(window.thread.live && window.thread.channel == window.route)
                check(frame["agentChannelBlocked"] == true && frame["currentModel"] == "")
                check("重新登录" in window.thread.channelIssue)
            }
            independent.pending(a)
        }
        check(withContext(agentStorageIo) { !profiles.get(id).getBoolean("signedIn") })
        a.release.complete(Unit)
        completed(independent, a)
        check(attempts.get() == 2 && calls.get() == 1)
        stage("login-isolated")
    }

    private suspend fun exercise(api: Loopback) {
        val routes = configure(api)
        homes.reserve(routes)
        openPool()
        stage("connect")
        val first = connect(routes[0])
        val second = connect(routes[1])
        stage("overlap")
        begin(first, a)
        begin(second, b)
        streaming(first, a)
        streaming(second, b)
        // Codex 到 item.completed 才提交正文。以两条已授权的 SSE 都刷出首段、均未封口为准。
        check(calls.get() == 2)
        withContext(Dispatchers.Main) { first.pending(a); second.pending(b) }
        stage("edit")
        changeDefault(api, routes)
        withContext(Dispatchers.Main) {
            pool.refreshChannels()
            first.pending(a)
            second.pending(b)
        }
        a.release.complete(Unit)
        b.release.complete(Unit)
        completed(first, a)
        completed(second, b)
        check(calls.get() == 2)

        stage("continue")
        begin(first, follow)
        streaming(first, follow)
        stage("revoke")
        revokeClaude(second)
        withContext(Dispatchers.Main) { first.pending(follow) }
        check(calls.get() == 3)
        follow.release.complete(Unit)
        completed(first, follow)

        stage("fresh")
        val fresh = connect(routes[2])
        check(first.thread !== fresh.thread)
        begin(fresh, c)
        streaming(fresh, c)
        c.release.complete(Unit)
        completed(fresh, c)
        withContext(Dispatchers.Main) {
            first.verify()
            second.verify(denied = true)
            check(first.thread.latest == follow.answer && second.thread.draft == rejected)
        }
        check(calls.get() == turns.size && turns.all { it.finished.isCompleted })
    }

    // 用第一轮的内存归档还原旧格式，并让正式归档器生成一条含工具卡片的合成记录。
    // 两条负例都用禁止送出的标记，不执行工具、不复用官方 CLI 的原生会话。
    private suspend fun blockedArchives(api: Loopback, id: String, route: ChannelBinding): Map<String, CliCarryIssue> {
        val archive = AgentArchive(memory::names, memory, "phone")
        val (toolId, saveTool) = withContext(Dispatchers.Main) {
            val tool = AgentThread(codex).apply {
                this.route = "managed|${route.revision}|${route.model}"
                activeModel = route.model
                models.pinned = CliSelection.launched(AgentModelChoice(route.id, route.revision, route.model))
                loading = false
                begin(rejected)
                update(mapOf("type" to "tool", "callId" to "synthetic", "status" to "completed"))
                update(mapOf("type" to "chunk", "text" to "合成工具回执"))
                update(mapOf("type" to "done", "historyKind" to "tool"))
            }
            tool.id to archive.snapshot(tool)
        }
        return withContext(agentStorageIo) {
            val name = memory.names("threads_").single()
            val raw = checkNotNull(memory.get(name))
            check(api.key !in raw)
            val saved = JSONObject(raw)
            check(name == saved.getString("scope") + id && saved.getString("id") == id)
            check(saved.getInt("deliveryVersion") == 2 && saved.getJSONObject("plainHistory").getInt("rows") == 2)
            check(saved.getString("sessionId") == api.originalSession && saved.getString("draft") == rejected)
            val oldId = "cli-" + UUID.randomUUID()
            saved.remove("plainHistory")
            saved.put("id", oldId).put("deliveryVersion", 1).put("sessionId", "").put("draft", "")
            saved.getJSONArray("history").getJSONObject(0).put("text", rejected)
            memory.put(saved.getString("scope") + oldId, saved.toString())
            saveTool()
            mapOf(oldId to CliCarryIssue.LEGACY, toolId to CliCarryIssue.TOOLS)
        }
    }

    private suspend fun reopenWindow(id: String, route: ChannelBinding): Window = withTimeout(55_000) {
        withContext(Dispatchers.Main) {
            val thread = pool.threads.single { it.id == id }
            check(thread.archived && thread.models.carryRevision.isEmpty())
            pool.connect(thread)
            pool.changes.first { !thread.loading }
            check(pool.current === thread && !thread.running)
            Window(thread, route).also { it.verify() }
        }
    }

    private fun requirePlain(window: Window) {
        window.verify()
        val frame = window.thread.frame()
        if (frame["carryRevision"] != window.route.revision || frame["carryIssue"] != "") {
            // 诊断仅带固定枚举，不包含正文、会话标识或渠道身份。
            val reason = CliCarryIssue.entries.firstOrNull { it.text == frame["carryIssue"] }
            phase += "-" + (reason?.name ?: "UNKNOWN")
            error("未取得完整文字证明")
        }
    }

    private suspend fun exerciseReopen(api: Loopback) {
        val first = withContext(agentStorageIo) {
            val form = editor(api, a.model) + mapOf("apiKey" to api.key,
                "models" to listOf(a.model, switched.model), "agents" to listOf(codex.name))
            val id = profiles.saveFromEditor(form, false)
            checkNotNull(profiles.binding(codex)).also { check(it.id == id && it.model == a.model) }
        }
        val target = first.copy(model = switched.model)
        val choice = CliSelection.launched(AgentModelChoice(target.id, target.revision, target.model))
        homes.reserve(listOf(first, target))
        stage("reopen-first")
        openPool()
        val original = connect(first)
        begin(original, a)
        streaming(original, a)
        a.release.complete(Unit)
        completed(original, a)
        val id = withContext(Dispatchers.Main) {
            requirePlain(original)
            val thread = original.thread
            api.originalSession = thread.continuation.also { check(it.isNotBlank()) }
            thread.edit++
            thread.draft = rejected
            pool.archive(thread)
            check(thread.archived && pool.current == null)
            thread.id
        }
        stage("reopen-archive")
        withTimeout(35_000) { closePool(clear = false) }
        val blocked = blockedArchives(api, id, first)
        openPool()
        withContext(Dispatchers.Main) {
            withTimeout(10_000) { pool.changes.first { pool.threads.isNotEmpty() } }
            check(pool.threads.size == 3 && pool.current == null)
        }
        for ((key, issue) in blocked) {
            stage("reopen-reject-" + issue.name)
            val denied = reopenWindow(key, first)
            val closing = withContext(Dispatchers.Main) {
                val thread = denied.thread
                val frame = thread.frame()
                check(frame["carryRevision"] == "" && frame["carryIssue"] == issue.text)
                check(thread.history.first()["text"] == rejected)
                if (issue == CliCarryIssue.TOOLS) check(thread.history.any { "steps" in it })
                val failed = runCatching { pool.chooseModel(key, frame["modelTicket"] as String, choice, keep = true) }
                check(failed.exceptionOrNull() is IllegalStateException && !thread.models.blocked)
                check(pool.current === thread && pool.threads.size == 3)
                denied.verify()
                pool.archive(thread)
                checkNotNull(thread.job)
            }
            withTimeout(35_000) {
                closing.join()
                runtime.localAgentCounts.first { it == 0 }
            }
            check(calls.get() == 1)
        }
        stage("reopen-restore")
        val restored = reopenWindow(id, first)
        val next = withTimeout(65_000) {
            withContext(Dispatchers.Main) {
                val thread = restored.thread
                requirePlain(restored)
                check(thread !== original.thread && thread.continuation == api.originalSession)
                check(thread.draft == rejected && thread.history.map { it["text"] } == listOf(a.question, a.answer))
                val before = thread.connection
                val ticket = thread.frame()["modelTicket"] as String
                stage("reopen-choose")
                pool.chooseModel(id, ticket, choice, keep = true)
                pool.changes.first { thread.models.pending == null && !thread.loading }
                check(pool.current === thread && thread.connection != before && !thread.models.blocked)
                check(thread.continuation.isEmpty() && thread.draft == rejected && thread.models.firstUse != null)
                check(runCatching { thread.models.checkSend(ticket) }.isFailure)
                Window(thread, target).also { requirePlain(it) }
            }
        }
        withContext(agentStorageIo) { check(profiles.binding(codex) == first) }
        check(calls.get() == 1)
        stage("reopen-second")
        begin(next, switched)
        streaming(next, switched)
        switched.release.complete(Unit)
        completed(next, switched)
        withContext(Dispatchers.Main) {
            requirePlain(next)
            check(next.thread.models.firstUse == null)
            check(next.thread.continuation.isNotEmpty() && next.thread.continuation != api.originalSession)
        }
        withContext(agentStorageIo) { check(profiles.binding(codex) == first) }
        check(calls.get() == 2)
    }

    private suspend fun closePool(clear: Boolean = true) {
        val jobs = withContext(Dispatchers.Main) {
            val previous = active ?: return@withContext emptyList<Job>()
            active = null
            val jobs = previous.threads.mapNotNull { it.job }
            previous.close()
            jobs
        }
        jobs.joinAll()
        runtime.localAgentCounts.first { it == 0 }
        // 和归档写入串行。重建时只继承本次合成渠道和归档，不复用旧会话或进程。
        withContext(agentStorageIo) { if (clear) memory.clear() }
    }

    private suspend fun runOffline(reopen: Boolean, loginFailure: Boolean) = coroutineScope {
        val network = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val owner = coroutineContext.job
        val watch = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { owner.cancel(CancellationException("测试盘已联网")) }
        }
        check(network.activeNetwork == null)
        network.registerDefaultNetworkCallback(watch)
        try {
            check(network.activeNetwork == null)
            isolated(reopen)
            stage("isolated")
            val scheduled = when {
                loginFailure -> listOf(a)
                reopen -> listOf(a, switched)
                else -> turns
            }
            val api = Loopback(scheduled)
            val listener = api.serve(this)
            var done = false
            try {
                when {
                    loginFailure -> exerciseLoginFailure(api)
                    reopen -> exerciseReopen(api)
                    else -> exercise(api)
                }
                done = true
            } finally {
                withContext(NonCancellable) {
                    try {
                        api.close()
                        withTimeout(5_000) { listener.cancelAndJoin() }
                    } finally {
                        try {
                            withTimeout(35_000) { closePool() }
                        } finally {
                            if (loginFailure) {
                                PlanPort.attach(runtime, app.planAccounts.broker)
                                ChannelHost.refreshPlans()
                            }
                            withTimeout(10_000) { homes.clear(done) }
                        }
                    }
                }
            }
            check(network.activeNetwork == null && calls.get() == scheduled.size)
            check(scheduled.all { it.finished.isCompleted })
            isolated(reopen)
            stage("released")
        } finally {
            network.unregisterNetworkCallback(watch)
        }
    }

    @Test fun codexAndClaudeKeepPinnedModels() = verifyOffline("sharedChannel", reopen = false)

    @Test fun codexReopensAndSwitchesWithVerifiedText() = verifyOffline("reopenCodex", reopen = true)

    @Test fun deepSeekUnauthorizedOnlyBlocksSharedLogin() =
        verifyOffline("sharedLoginFailure", reopen = false, loginFailure = true)

    private fun verifyOffline(flag: String, reopen: Boolean, loginFailure: Boolean = false): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "clean-base" && args.getString(flag) == "yes")
        try {
            check(instrumentation.targetContext.packageName == "com.tanuki.modern.rewrite.workspacecheck")
            withTimeout(300_000) { runOffline(reopen, loginFailure) }
        } catch (failure: Throwable) {
            // 异常可能含路径或请求内容。仅报告阶段、行号和类型。
            val line = rejectedAt.get().takeIf { it != 0 } ?: sourceLine(failure)
            throw AssertionError("共享渠道验收失败 $phase line=$line calls=${calls.get()} ${failure.javaClass.simpleName}")
        }
    }
}
