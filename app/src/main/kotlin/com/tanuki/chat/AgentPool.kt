package com.tanuki.chat

import com.tanuki.agents.AcpSession
import com.tanuki.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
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
    val threads get() = all.values
    fun changed() { changes.value++ }

    private suspend fun launch(program: AgentProgram): AgentPipe {
        if (connectionId != null) return runtime.remoteHost.openAgent(program.argv, connectionId)
        return runtime.openLocalAgent(program.argv)
    }

    fun select(id: String?) {
        current = id?.let { all.getValue(it) }
        changed()
    }

    fun start(program: AgentProgram, initialDraft: String = "") {
        check(all.size < 5) { "请先关闭一个外部会话" }
        val thread = AgentThread(program).apply { draft = initialDraft }
        all[thread.id] = thread
        select(thread.id)
        thread.job = scope.launch(Dispatchers.IO) {
            try {
                launch(program).use { pipe ->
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
            } catch (_: Exception) {
                // 外部程序报错可能包含环境变量、登录链接或主机路径，只展示固定提示。
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    thread.loading = false
                    thread.session = null
                    thread.running = false
                    thread.permissions.clear()
                    thread.error = if (thread.live) "Agent 进程已断开，可新建对话重新连接"
                        else "无法启动 ${program.title}。请检查目标主机上的 ${program.argv.joinToString(" ")} 是否可用并已登录。"
                    thread.live = false
                    changed()
                }
            }
        }
    }

    fun send(thread: AgentThread, message: String, clearDraft: Boolean = true) {
        val text = message.trim()
        val session = checkNotNull(thread.session) { "Agent 未连接" }
        check(thread.live && !thread.running && text.length in 1..64000) { "请等待 Agent 就绪，消息最多 64000 字" }
        thread.begin(text)
        if (clearDraft && thread.draft == message) thread.draft = ""
        changed()
        scope.launch {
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
