package com.tanuki.chat

import com.tanuki.agents.AcpSession
import com.tanuki.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.io.Closeable
import java.util.UUID

internal typealias Frame = Map<String, Any?>

/** 每个适配器独享进程、对话、通知与授权请求。只在主线程修改界面投影。 */
internal class AgentThread(val program: AgentProgram) {
    val id = "acp-" + UUID.randomUUID()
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
    val permissions = linkedMapOf<String, Frame>()
    @Volatile var session: AcpSession? = null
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
            "permission" -> permissions[event["request"] as String] = event
            "done", "error" -> {
                commit()
                running = false
                permissions.clear()
                if (event["type"] == "error") error = event["message"] as? String ?: "Agent 未完成本轮"
                if (event["reason"] != "cancelled") response++
            }
        }
    }
    fun frame() = mapOf(
        "id" to id, "title" to title, "agent" to program.title, "acp" to true,
        "live" to live, "loading" to loading, "running" to running, "attempt" to attempt,
        "draft" to draft, "edit" to edit, "stream" to stream.toString(), "history" to history.toList(),
        "approval" to if (permissions.isEmpty()) "" else "待确认 · ${permissions.size} 项",
        "permission" to permissions.values.firstOrNull(), "error" to error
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

    var codexLogin = "idle"
        private set
    private var loginJob: Job? = null

    fun loginCodex(activity: androidx.activity.ComponentActivity) {
        check(runtime.state.value.remote.usingPhone)
        check(!remote && loginJob == null && setup.active == null)
        check(all.values.none { it.program == AgentProgram.CODEX && (it.loading || it.live) })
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
                withTimeout(300_000) {
                    authenticateCodex(runtime::openCodexLogin) { url ->
                        check(!activity.isFinishing && !activity.isDestroyed && runtime.state.value.remote.usingPhone)
                        activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                            .addCategory(android.content.Intent.CATEGORY_BROWSABLE))
                    }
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
        check(all.size < 5) { "请先关闭一个外部会话" }
        val thread = AgentThread(program).apply { draft = initialDraft }
        all[thread.id] = thread
        select(thread.id)
        thread.job = scope.launch(Dispatchers.IO) {
            var failure: String? = null
            try {
                runtime.openProgram(program, connectionId).use { pipe ->
                    ensureActive()
                    AcpSession(program, pipe, connectionId != null) { event ->
                        scope.launch { thread.update(event); changed() }
                    }.use { session ->
                        thread.session = session
                        session.run()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AgentBusy) {
                failure = e.message
            } catch (e: AcpSession.Failure) {
                failure = e.message
            } catch (_: Exception) {
                // 外部程序报错可能包含环境变量、登录链接或主机路径，只展示固定提示。
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    thread.loading = false
                    thread.session = null
                    thread.running = false
                    thread.permissions.clear()
                    thread.error = if (thread.live) "Agent 进程已断开，可新建对话重新连接"
                        else failure ?: "无法启动 ${program.title}。请在「选择 Agent」中检测或安装 ${program.argv.first()}，并在${if (remote) "远程主机" else "这台手机上"}登录。"
                    thread.live = false
                    changed()
                }
            }
        }
    }

    fun send(thread: AgentThread, message: String, clearDraft: Boolean = true): Job {
        val text = message.trim()
        val session = checkNotNull(thread.session) { "Agent 未连接" }
        check(thread.live && !thread.running && text.length in 1..64000) { "请等待 Agent 就绪，消息最多 64000 字" }
        thread.begin(text)
        if (clearDraft && thread.draft == message) thread.draft = ""
        changed()
        return scope.launch {
            try {
                withContext(Dispatchers.IO) { session.prompt(text) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                thread.running = false
                thread.error = "未能发送，请检查 Agent 连接"
                if (clearDraft && thread.draft.isBlank()) thread.draft = text
                changed()
            }
        }
    }
    suspend fun cancel(thread: AgentThread) {
        withContext(Dispatchers.IO) { thread.session?.cancel() }
    }
    suspend fun answer(thread: AgentThread, request: String, option: String?) {
        check(thread.permissions.containsKey(request)) { "授权已过期" }
        withContext(Dispatchers.IO) { thread.session?.permission(request, option) }
        thread.permissions.remove(request)
        changed()
    }
    fun remove(thread: AgentThread) {
        if (current === thread) current = null
        all.remove(thread.id)
        thread.job?.cancel()
        runtime.scope.launch(Dispatchers.IO) { thread.session?.close() }
        changed()
    }
    override fun close() {
        all.values.toList().forEach(::remove)
        scope.cancel()
    }
}
