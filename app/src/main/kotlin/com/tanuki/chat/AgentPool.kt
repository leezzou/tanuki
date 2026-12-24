package com.tanuki.chat

import com.tanuki.agents.CliSession
import com.tanuki.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.io.Closeable
import java.util.UUID
import org.json.JSONObject

internal typealias Frame = Map<String, Any?>

internal fun RuntimeManager.rotateLogin(program: AgentProgram) {
    context.getSharedPreferences("douya-login", 0).edit().putString(program.name, UUID.randomUUID().toString()).apply()
}

// 自定义地址使用独立 HOME，不依赖默认 CLI 登录。凭据变化仍由配置自身的版本隔离。
internal fun cliRoute(binding: String, config: JSONObject, login: String?) =
    if (config.optString("baseUrl").isNotEmpty()) binding else "$binding|${login.orEmpty()}"

/** 每个 CLI 独享进程、对话和通知。只在主线程修改界面投影。 */
internal class AgentThread(val program: AgentProgram, val id: String = "cli-" + UUID.randomUUID()) {
    var continuation = ""
    var route = ""
    var activeModel = ""
    val archived get() = !live && !loading && !emptyFailure()
    var title = program.title
    var live = false
    var loading = true
    var running = false
    var error = ""
    var draft = ""
    var attempt = 0
    var response = 0
    var latest = ""
    var edit = 0
    private var seq = 0
    val history = ArrayList<Frame>()
    val stream = StringBuilder()
    @Volatile var session: CliSession? = null
    var job: Job? = null

    fun emptyFailure() = !loading && !live && history.isEmpty() && draft.isEmpty() && error.isNotEmpty()

    private fun append(fields: Frame) {
        history += fields + ("seq" to ++seq)
        if (history.size > 250) history.removeAt(0)
    }
    fun begin(text: String) {
        if (history.isEmpty()) title = text.lineSequence().first().take(60)
        append(mapOf("user" to true, "text" to text))
        error = ""
        running = true
        latest = ""
        attempt++
    }
    private fun commit() {
        if (stream.isEmpty()) return
        latest = stream.toString()
        append(mapOf("text" to latest))
        stream.clear()
    }
    fun update(event: Frame) {
        when (event["type"]) {
            "ready" -> { loading = false; live = true }
            "chunk" -> {
                val text = event["text"] as? String ?: return
                stream.append(text.take(262144 - stream.length))
            }
            "tool" -> {
                val call = event["callId"] as? String ?: return
                val index = history.indexOfLast { it["call"] == call }
                val step = mapOf("name" to (event["name"] ?: "工具"), "status" to when (event["status"]) {
                    "completed", "SUCCESS" -> "SUCCESS"
                    "failed", "FAILED" -> "FAILED"
                    else -> "RUNNING"
                }, "output" to event["output"])
                if (index >= 0) history[index] = history[index] + ("steps" to listOf(step))
                else {
                    commit()
                    append(mapOf("call" to call, "steps" to listOf(step)))
                }
            }
            "session" -> continuation = event["id"] as String
            "done", "error" -> {
                commit()
                running = false
                if (event["type"] == "error") error = event["message"] as? String ?: "Agent 未完成本轮"
                if (event["reason"] != "cancelled") response++
            }
        }
    }
    // 旧连接取消和管道退出是异步的，不能把旧连接的清理结果写到刚刚恢复的会话里。
    fun finishConnection(owner: Job, failure: String?, remote: Boolean = false): Boolean {
        if (job !== owner) return false
        loading = false
        session = null
        stream.clear()
        running = false
        error = if (owner.isCancelled) ""
            else if (live) "进程已断开，可点按继续对话"
            else failure ?: "无法启动 ${program.title}。请在「选择 Agent」中检测或安装 ${program.argv.first()}，并在${if (remote) "远程主机" else "这台手机上"}登录。"
        live = false
        return true
    }

    fun frame() = mapOf(
        "id" to id, "title" to title, "agent" to program.title, "cli" to true, "archived" to archived,
        "program" to program.name, "currentModel" to activeModel,
        "live" to live, "loading" to loading, "running" to running, "attempt" to attempt,
        "draft" to draft, "edit" to edit, "stream" to stream.toString(), "history" to history.toList(),
        "approval" to "", "error" to error
    )
}

internal class AgentPool(private val runtime: RuntimeManager, private val connectionId: Int?) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val all = linkedMapOf<String, AgentThread>()
    val changes = MutableStateFlow(0L)
    var current: AgentThread? = null
        private set
    val remote get() = connectionId != null
    val threads get() = all.values
    fun changed() { changes.value++ }

    private val files = AgentFiles(runtime.context)
    private val vault = AndroidKeystoreVault(files, "douya.cli.v1")
    val accounts = AccountProfiles(vault)
    private val archive = AgentArchive(files, vault, if (remote) runtime.state.value.remote.let {
        "ssh:${it.agentScope}:${it.fingerprint}"
    } else "phone")
    init {
        scope.launch {
            val saved = withContext(agentStorageIo) { archive.load() }
            saved.forEach { all.putIfAbsent(it.id, it) }
            changed()
        }
    }

    fun save(thread: AgentThread) {
        if (all[thread.id] !== thread) return
        val write = if (thread.history.isEmpty() && thread.draft.isBlank()) {
            { archive.delete(thread.id) }
        } else archive.snapshot(thread)
        runtime.scope.launch(agentStorageIo) {
            try { write() } catch (_: Exception) {
                withContext(Dispatchers.Main) { thread.error = "未能保存本次历史"; changed() }
            }
        }
    }
    var codexDeviceCode = ""
        private set
    var codexLogin = "idle"
        private set
    private var loginJob: Job? = null

    val codexInUse get() = all.values.any { it.program == AgentProgram.CODEX && (it.loading || it.live) }

    fun loginCodex() {
        check(runtime.state.value.remote.usingPhone)
        check(!remote && loginJob == null && setup.active == null)
        check(!codexInUse)
        codexLogin = "pending"
        changed()
        loginJob = scope.launch(start = CoroutineStart.LAZY) {
            val login = coroutineContext.job
            // 开始连接另一台主机即取消，不能等到 SSH 分配连接编号才关闭本机回调。
            val watchHost = launch(start = CoroutineStart.UNDISPATCHED) {
                runtime.state.first { !it.remote.usingPhone }
                login.cancel()
            }
            try {
                withTimeout(900_000) {
                    var rotated = false
                    authenticateCodex(runtime::openCodexLogin) { code ->
                        check(runtime.state.value.remote.usingPhone)
                        // 拿到租约并确认已安装后才可能展示设备码。展示前隔离归档，覆盖授权期间应用退出的情况。
                        runtime.rotateLogin(AgentProgram.CODEX)
                        rotated = true
                        codexDeviceCode = code
                        changed()
                    }
                    if (!rotated) runtime.rotateLogin(AgentProgram.CODEX)
                }
                codexLogin = "success"
            } catch (_: TimeoutCancellationException) {
                codexLogin = "failed"
            } catch (e: CancellationException) {
                codexLogin = "idle"
                throw e
            } catch (_: Exception) {
                codexLogin = "failed"
            } finally {
                watchHost.cancel()
                codexDeviceCode = ""
                loginJob = null
                changed()
            }
        }
        loginJob?.start()
    }

    fun cancelCodexLogin() { loginJob?.cancel() }

    val setup = AgentSetup(scope, ::changed) { program, install ->
        runtime.openAgentSetup(program, install, connectionId)
    }

    fun prepare(program: AgentProgram, install: Boolean) {
        if (install) check(all.values.none { it.program == program && (it.live || it.loading) })
        setup.begin(program, install)
    }

    fun select(id: String?) {
        current = id?.let { all.getValue(it) }
        changed()
    }

    fun start(program: AgentProgram, initialDraft: String = "") {
        check(setup.active != program)
        all.values.filter { it.emptyFailure() }.forEach(::remove)
        check(all.values.count { it.live || it.loading } < 5) { "请先关闭一个外部会话" }
        val thread = AgentThread(program).apply { draft = initialDraft }
        all[thread.id] = thread
        connect(thread)
    }

    fun connect(thread: AgentThread) {
        val program = thread.program
        check(all[thread.id] === thread && !thread.live && thread.job?.isActive != true && setup.active != program)
        check(all.values.count { it !== thread && (it.live || it.loading) } < 5)
        thread.loading = true
        thread.error = ""
        select(thread.id)
        val history = thread.history.toList()
        val previous = thread.route
        val sessionId = thread.continuation
        val closing = thread.job
        val next = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            var failure: String? = null
            try {
                closing?.join()
                ensureActive()
                val (route, config) = if (remote) "ssh" to JSONObject() else withContext(agentStorageIo) {
                    val (binding, settings) = accounts.connection(program)
                    val login = runtime.context.getSharedPreferences("douya-login", 0).getString(program.name, "")
                    cliRoute(binding, settings, login) to settings
                }
                if (previous.isNotEmpty() && previous != route) {
                    failure = "登录或渠道已变更，历史仅供查看。请新建对话"
                    return@launch
                }
                if (sessionId.isNotBlank()) config.put("sessionId", sessionId)
                if (history.isNotEmpty()) config.put("history", AgentArchive.transcript(history, 30000))
                withContext(Dispatchers.Main) {
                    if (thread.job !== owner) throw CancellationException()
                    thread.route = route
                    thread.activeModel = config.optString("model")
                }
                runtime.openProgram(program, connectionId).use { pipe ->
                    ensureActive()
                    CliSession(program, pipe, connectionId != null) { event ->
                        withContext(Dispatchers.Main) {
                            if (thread.job !== owner) throw CancellationException()
                            thread.update(event)
                            if (event["type"] in setOf("done", "error")) save(thread)
                            changed()
                        }
                    }.use { session ->
                        withContext(Dispatchers.Main) {
                            if (thread.job !== owner) throw CancellationException()
                            thread.session = session
                        }
                        session.run(config)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AgentBusy) {
                failure = e.message
            } catch (e: CliSession.Failure) {
                failure = e.message
            } catch (_: Exception) {
                // 外部程序报错可能包含环境变量、登录链接或主机路径，只展示固定提示。
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (thread.finishConnection(owner, failure, remote)) changed()
                }
            }
        }
        thread.job = next
        next.start()
    }

    fun send(thread: AgentThread, message: String, clearDraft: Boolean = true): Job {
        val text = message.trim()
        val session = checkNotNull(thread.session) { "Agent 未连接" }
        check(thread.live && !thread.running && text.length in 1..64000) { "请等待 Agent 就绪，消息最多 64000 字" }
        thread.begin(text)
        if (clearDraft && thread.draft == message) thread.draft = ""
        save(thread)
        val sending = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                session.prompt(text)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (thread.session !== session) return@launch
                thread.running = false
                thread.error = "未能发送，请检查 Agent 连接"
                if (clearDraft && thread.draft.isBlank()) thread.draft = text
                changed()
            }
        }
        changed()
        return sending
    }
    suspend fun cancel(thread: AgentThread) {
        thread.session?.cancel()
    }
    fun archive(thread: AgentThread) {
        check(!thread.running)
        save(thread)
        thread.job?.cancel()
        // 关闭后立即腾出会话名额，避免满五个会话时切换模型被旧进程阻挡。
        thread.live = false
        thread.loading = false
        thread.session = null
        thread.stream.clear()
        if (current === thread) select(null)
        if (thread.history.isEmpty() && thread.draft.isEmpty()) remove(thread)
        changed()
    }
    fun remove(thread: AgentThread) {
        if (current === thread) current = null
        all.remove(thread.id)
        thread.job?.cancel()
        runtime.scope.launch(agentStorageIo) { archive.delete(thread.id) }
        changed()
    }
    override fun close() {
        all.values.filter { it.live || it.running || it.draft.isNotEmpty() || it.history.isEmpty() }.forEach(::save)
        scope.cancel()
    }
}
