package com.tanuki.chat

import com.tanuki.agents.CliSession
import com.tanuki.host.PipeHost
import com.tanuki.host.SshHost
import com.tanuki.host.HostKey
import java.lang.ref.WeakReference
import com.tanuki.agents.DeviceTools
import com.tanuki.storage.DataSnapshots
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

/** 只改变列表顺序。活动会话放在归档前面，同一组内最近连接或关闭的排在前面。 */
internal fun orderedThreads(threads: Collection<AgentThread>): List<AgentThread> =
    threads.sortedWith(compareBy<AgentThread> { it.archived }.thenByDescending { it.lastUsed })

// 服务端拒绝只触发复核。账号层确认退出且已轮换授权版本后，旧版本的窗口才需要提示。
internal fun ChannelBinding.confirmedDeepSeekLogout(row: JSONObject?): Boolean =
    hosted && !plan && row?.isDeepSeek() == true && row.opt("id") == id && row.opt("signedIn") == false &&
        (row.opt("revision") as? String)?.let { it.isNotBlank() && it != revision } == true

private const val THREAD_TEXT_LIMIT = 262144
private const val TRUNCATED_REPLY = "\n\n［回复过长，已截断显示］"

// 会话列表、协作摘要和正文的长度限制不同。截取时保留完整的 UTF-16 字符。
private fun CharSequence.textPrefix(limit: Int, suffix: String = ""): String {
    if (length <= limit) return toString()
    val count = limit - suffix.length
    val end = if (count > 0 && this[count - 1].isHighSurrogate()) count - 1 else count
    return substring(0, end) + suffix
}

/** 每个 CLI 独享进程、对话和通知。只在主线程修改界面投影。 */
internal class AgentThread(val program: AgentProgram, val id: String = "cli-" + UUID.randomUUID()) {
    var pulse: com.tanuki.tasks.TaskPulse? = null
        private set
    // 只有原会话也承认这个回合，才可从协作历史跳转。回执不含任务正文或模型决策。
    val teamReceipts = TeamReceipts()
    private fun finishPulse(state: String) {
        pulse?.takeIf { it.active }?.let {
            pulse = it.copy(state = state, time = System.currentTimeMillis())
            if (teamTurn == it.id) teamReceipts.record(it.id,state)
        }
    }

    var connection = ""
    val marker get() = "$connection:$attempt"
    var continuation = ""
    // 脚本身份单独绑定，不因切换模型而清除。只在第一次启动时接受选择器返回的当前版本。
    var customIdentity: String? = null
    var customRevision: String? = null
    val models = CliModelSwitch(this)
    // 首次连接失败后重试仍需核对原选择。中途保存草稿只记录未完成标记，恢复时不得沿用新默认值。
    var pendingSelection: CliSelection? = null
        private set
    var pendingLaunch: AgentModelChoice? = null
        private set
    var route = ""
        set(value) { field = value; pendingSelection = null; pendingLaunch = null }

    fun pinSelection(selection: CliSelection, fromPicker: Boolean = false) {
        check(route.isEmpty())
        route = "pending"
        pendingSelection = selection
        // 首次失败后重试仍按选择器允许的渠道类型核对。
        if (fromPicker) pendingLaunch = checkNotNull(selection.pick)
    }

    // 异常退出可能只留下草稿或未完成标记。没有已核对的渠道时只能查看，不能按新默认值重连。
    fun requireLocalSelection() {
        if (pendingSelection == null && models.pinned == null && !resolvedCliRoute(route)) throw CliSelectionChanged()
    }

    var activeModel = ""
    var channel: ChannelBinding? = null
    var channelIssue = ""
    var effortSupported = false
    private var contextMarker = ""
    private val effortMarker get() = if (effortSupported && program == AgentProgram.CODEX &&
        channel != null && connection.isNotEmpty() && live && !loading && !running && !models.blocked && channelIssue.isEmpty()) marker else ""

    // 不按模型或助手名称匹配，避免漏掉共享同一旧授权的窗口，也不能影响刚重新登录的版本。
    // 返回值只表示归档中的续聊授权记录是否需要撤回，界面状态由本次错误事件统一刷新。
    fun showDeepSeekLogout(source: ChannelBinding): Boolean {
        val bound = channel ?: return false
        if (!bound.hosted || bound.plan || bound.id != source.id || bound.revision != source.revision) return false
        channelIssue = "请重新登录 DeepSeek"
        return models.checkAccess(null)
    }

    fun effortFor(expected: String, name: String): String {
        require(expected.isNotEmpty() && expected == effortMarker && name in setOf("none","low","high","max"))
        return name
    }

    fun recoveryChannel(expected: String): ChannelBinding {
        check(expected.isNotEmpty() && expected == contextMarker && expected == effortMarker && error.isNotEmpty())
        return checkNotNull(channel)
    }

    // 主线程只复制当前可见消息，重建 CLI 的 JSON 放在连接协程。重启不发送草稿、工具或审批。
    fun restoreCliContext(): (JSONObject) -> Unit {
        val messages = history.toList()
        val session = continuation
        return { config ->
            if (session.isNotBlank()) config.put("sessionId", session)
            if (messages.isNotEmpty()) config.put("history", AgentArchive.transcript(messages, CliModelSwitch.MAX_TEXT))
        }
    }

    // 首次渠道授权之前只画临时消息。草稿仍留在输入记录，不能把未发出的提问写进历史。
    private class Pending(val row: Frame, val composerEdit: Int?, var dispatched: Boolean = false)
    private var pending: Pending? = null
    val checkingAccess get() = pending?.dispatched == false
    val archiveSession get() = if (pending?.dispatched == true) "" else continuation
    val archived get() = !live && !loading && !emptyFailure()
    var workspace = ""
        private set
    var title = program.title
    var live = false
    var loading = true
    @Volatile var running = false
    private var cliReselect = false
    private var errorBrowser = false
    private var errorAccounts = false
    var error = ""
        set(value) {
            field = value
            cliReselect = false
            errorBrowser = false
            errorAccounts = false
        }
    var draft = ""
    var lastUsed = 0L
    // 仅在无消息、未命名的归档中显示草稿第一行，用于在侧栏区分同名助手。
    val draftHint: String? get() {
        if (!archived || history.isNotEmpty() || title != program.title) return null
        val line = draft.trimStart().lineSequence().first().trimEnd().ifEmpty { return null }
        return line.substring(0, line.offsetByCodePoints(0, minOf(36, line.codePointCount(0, line.length))))
    }
    @Volatile var attempt = 0
    var trustMarker = ""
        private set
    var response = 0
    var latest = ""
    // 已归档且末轮没有回复时，预览回退到历史正文。协作不会读取预览来生成汇总。
    val preview: String? get() = latest.textPrefix(180).ifBlank {
        if (archived) history.lastOrNull { it["user"] != true && it["text"] is String }
            ?.get("text")?.toString()?.textPrefix(180) else null
    }
    var edit = 0
    private var seq = 0
    val history = ArrayList<Frame>()
    val stream = StringBuilder()
    private var truncated = false
    @Volatile var session: CliSession? = null
    @Volatile var job: Job? = null

    fun emptyFailure() = !loading && !live && history.isEmpty() && draft.isEmpty() && error.isNotEmpty()

    private fun append(fields: Frame) {
        models.record(fields, seq + 1)
        history += fields + ("seq" to ++seq)
        if (history.size > AgentArchive.HISTORY_LIMIT) {
            // 先清理重开的只读摘要，避免它们挤掉原来可用于续聊和分支的正文。
            val archivedStep = history.indexOfFirst { "steps" in it && "call" !in it }
            history.removeAt(archivedStep.coerceAtLeast(0))
        }
    }
    // 还原归档或新分支时沿用消息原时间。没有时间的旧记录不冒充刚刚发送。
    fun restoreMessage(row: JSONObject) {
        if (row.has("step")) {
            // 本地重新编号，不为历史工具生成可供新请求匹配的调用标识。
            append(mapOf("steps" to listOf(AgentArchive.restoredStep(row))))
            return
        }
        // 归档和分支只重建消息。不能触发发送、工具审批或完成事件，历史任务由任务簿恢复。
        val user = row.optBoolean("user")
        val text = row.getString("text")
        if (!user && text.isEmpty()) return
        // 分支仍需显示上一条回复摘要，但不能增加实际回复计数。
        latest = if (user) "" else text.textPrefix(THREAD_TEXT_LIMIT, TRUNCATED_REPLY)
        append(buildMap {
            if (user) put("user", true)
            put("text", if (user) text else latest)
            row.optLong("time").takeIf { it > 0 }?.let { put("time", it) }
            if (row.optBoolean("partial")) {
                put("partial", true)
                if (!user && row.optBoolean("interrupted")) put("interrupted", true)
            }
        })
    }

    fun begin(text: String) {
        if (history.isEmpty()) title = text.lineSequence().first().take(60)
        append(mapOf("user" to true, "text" to text, "time" to System.currentTimeMillis()))
        startTurn()
    }
    fun stageSend(message: String, clearDraft: Boolean = true) {
        val text = message.trim()
        if (channel == null) {
            begin(text)
            if (clearDraft && draft == message) draft = ""
            return
        }
        startTurn()
        if (clearDraft && draft.isEmpty()) draft = message
        val row = mapOf("user" to true, "text" to text, "time" to System.currentTimeMillis(), "seq" to seq + 1)
        pending = Pending(row, edit.takeIf { clearDraft && draft == message })
    }

    private var teamTurn = ""
    private var teamText = ""
    fun stageTeam(turn: String, text: String) {
        require(turn.isNotBlank() && turn != pulse?.id)
        stageSend(text, false)
        pulse = checkNotNull(pulse).copy(id = turn)
        teamTurn = turn
        teamReceipts.record(turn,"running")
    }
    fun teamAnswer(turn: String): String {
        check(teamTurn == turn && pulse?.id == turn && pulse?.state == "completed")
        return teamText
    }

    fun dispatchPrompt() { pending?.dispatched = true }

    private fun commitPrompt() {
        val request = pending ?: return
        pending = null
        if (history.isEmpty()) title = (request.row.getValue("text") as String).lineSequence().first().take(60)
        append(request.row)
        if (request.composerEdit == edit) draft = ""
    }

    private fun discardPrompt() {
        // 厂商 CLI 可能在请求渠道授权之前就写入了本地对话，不能再用它的恢复标识。
        if (pending?.dispatched == true) continuation = ""
        pending = null
    }

    fun failSend(issue: String, original: String? = null, revision: Int = edit) {
        if (pending?.dispatched == true) models.loseContext()
        discardPrompt()
        if (channel == null && original != null && draft.isEmpty() && revision == edit) draft = original
        finishPulse("failed")
        running = false
        models.fail("本轮未发出，未切换模型")
        channelIssue = issue
        error = if (issue.isEmpty()) "未能发送，请检查 Agent 连接" else ""
    }

    fun stopChecking(): Boolean {
        if (!checkingAccess) return false
        models.fail("本轮已停止，未切换模型")
        discardPrompt()
        finishPulse("interrupted")
        running = false
        return true
    }

    private fun startTurn() {
        teamTurn = ""
        teamText = ""
        contextMarker = ""
        trustMarker = ""
        error = ""
        running = true
        pulse = com.tanuki.tasks.TaskPulse(UUID.randomUUID().toString(),"running",System.currentTimeMillis())
        latest = ""
        attempt++
    }

    fun trustRetry(request: String): String {
        require(request.isNotBlank() && request == trustMarker && request == marker &&
            live && !loading && !running && program == AgentProgram.GEMINI && error.isNotEmpty())
        val text = history.last().takeIf { it["user"] == true }?.get("text") as? String
        require(!text.isNullOrBlank())
        startTurn()
        return text
    }
    private fun commit(partial: Boolean = false, interrupted: Boolean = false) {
        if (stream.isEmpty()) return
        latest = stream.toString()
        append(buildMap {
            put("text", latest)
            put("time", System.currentTimeMillis())
            if (partial || truncated) put("partial", true)
            // 工具前的文字也是分段，只有真正中断的输出需要显示提示。
            if (interrupted) put("interrupted", true)
        })
        stream.clear()
        truncated = false
    }
    fun update(event: Frame) {
        if (pending != null) when (event["type"]) {
            "authorized", "chunk", "tool", "session" -> commitPrompt()
            "done" -> if (event["reason"] == "cancelled") discardPrompt() else commitPrompt()
            "error" -> if (event["reason"] == "workspaceTrust") commitPrompt() else discardPrompt()
        }
        when (event["type"]) {
            "authorized" -> if (running) models.authorized()
            "ready" -> {
                workspace = event["cwd"] as? String ?: ""
                loading = false
                live = true
            }
            "chunk" -> {
                val text = event["text"] as? String ?: return
                if (truncated) return
                val room = THREAD_TEXT_LIMIT - stream.length
                if (text.length <= room) stream.append(text) else {
                    // 先按预算追加，再留出提示空间。之后的分片一律忽略，直到本段提交。
                    stream.append(text, 0, room)
                    val end = THREAD_TEXT_LIMIT - TRUNCATED_REPLY.length
                    stream.setLength(if (stream[end - 1].isHighSurrogate()) end - 1 else end)
                    stream.append(TRUNCATED_REPLY)
                    truncated = true
                    models.loseContext(CliCarryIssue.LIMIT)
                }
            }
            "tool" -> {
                models.loseContext(CliCarryIssue.TOOLS)
                val call = event["callId"] as? String ?: return
                val index = history.indexOfLast { it["call"] == call }
                val command = program == AgentProgram.CODEX && event["name"] == CliSession.CODEX_COMMAND
                val step = if (command) {
                    val status = event["status"] as? String ?: return
                    if (status !in setOf("RUNNING", "SUCCESS", "DENIED", "FAILED", "NONZERO", "CANCELLED", "UNCONFIRMED")) return
                    mapOf("name" to CliSession.CODEX_COMMAND, "status" to status)
                } else mapOf("name" to (event["name"] ?: "工具"), "status" to when (event["status"]) {
                    "completed", "SUCCESS" -> "SUCCESS"
                    "failed", "FAILED" -> "FAILED"
                    "denied", "DENIED" -> "DENIED"
                    else -> "RUNNING"
                }, "output" to event["output"])
                if (index >= 0) history[index] = history[index] + ("steps" to listOf(step))
                else {
                    commit(partial = true)
                    append(mapOf("call" to call, "steps" to listOf(step)))
                }
            }
            "session" -> continuation = event["id"] as String
            "done", "error" -> {
                val interrupted = event["type"] == "error" || event["reason"] == "cancelled"
                if (interrupted) {
                    models.loseContext()
                    models.fail("本轮已中断，未切换模型")
                }
                // 桥进程自身异常退出也要关闭卡片。助手回复结束不代表其命令获得了终态。
                if (interrupted || program == AgentProgram.CODEX) {
                    for (i in history.indices.reversed()) {
                        val row = history[i]
                        if (row["user"] == true) break
                        val step = (row["steps"] as? List<*>)?.singleOrNull() as? Map<*, *> ?: continue
                        if (step["status"] == "RUNNING" && (interrupted || step["name"] == CliSession.CODEX_COMMAND)) {
                            val status = if (interrupted) "CANCELLED" else "UNCONFIRMED"
                            val ended = step.entries.associate { it.key to it.value } + ("status" to status)
                            history[i] = row + ("steps" to listOf(ended))
                        }
                    }
                }
                if (running && !interrupted && teamTurn.isNotEmpty() && teamTurn == pulse?.id) {
                    teamText = stream.textPrefix(64000, TRUNCATED_REPLY)
                }
                commit(partial = interrupted, interrupted = interrupted)
                contextMarker = if (running && event["type"] == "error" &&
                    event["reason"] == "reasoningContext" && effortSupported) marker else ""
                trustMarker = if (running && event["type"] == "error" && event["reason"] == "workspaceTrust" &&
                    program == AgentProgram.GEMINI && history.lastOrNull()?.get("user") == true) marker else ""
                if (running) finishPulse(when {
                    event["reason"] == "cancelled" -> "interrupted"
                    interrupted -> "failed"
                    else -> "completed"
                })
                models.finishTurn(!interrupted, event["historyKind"])
                if (event["type"] == "error") {
                    error = event["message"] as? String ?: "Agent 未完成本轮"
                    errorBrowser = event["errorBrowser"] == true
                    errorAccounts = event["errorAccounts"] == true
                }
                if (event["reason"] != "cancelled") response++
            }
        }
    }
    fun receive(event: Frame, rounds: ParallelRounds, persist: () -> Unit) {
        val kind = event["type"]
        // 末段正文在提交历史时会清空，不能拿上一个工具前的文字或之前轮次的答案填补。
        val answer = if (kind == "done" && rounds.active) stream.toString() else ""
        update(event)
        if (kind == "authorized") persist()
        if (kind == "done" || kind == "error") {
            persist()
            val state = when {
                event["reason"] == "cancelled" -> "cancelled"
                kind == "done" -> "done"
                else -> "error"
            }
            rounds.finish(id, connection, attempt, state, answer)
        } else if (kind == "tool") {
            // Codex 可以并行执行多条命令，其中一条先结束不代表整组已结束。
            val busy = if (program == AgentProgram.CODEX) history.asReversed().asSequence()
                .takeWhile { it["user"] != true }.any { row ->
                    val step = (row["steps"] as? List<*>)?.singleOrNull() as? Map<*, *>
                    step?.get("status") == "RUNNING"
                } else event["status"] !in setOf("completed", "failed", "denied", "SUCCESS", "FAILED", "DENIED")
            rounds.tool(id, connection, attempt, busy)
        }
    }

    private fun interruptTurn() {
        if (running || stream.isNotEmpty()) {
            // CLI 可能已把问题写入自己的会话。续聊只带可见历史，不再恢复该进程的半轮状态。
            if (!checkingAccess) continuation = ""
            update(mapOf("type" to "done", "reason" to "cancelled"))
        } else discardPrompt()
    }

    // 手动关闭保留已经可见的回复。先撤销本轮标识，避免迟到的按钮作用于续聊后的进程。
    fun endConnection(keepText: Boolean = false) {
        if (!keepText && models.archiveAccess() == null) models.loseContext()
        models.leave()
        lastUsed = System.currentTimeMillis()
        interruptTurn()
        connection = UUID.randomUUID().toString()
        trustMarker = ""
        live = false
        loading = false
        channel = null
        contextMarker = ""
        effortSupported = false
        channelIssue = ""
        session = null
        job?.cancel()
    }

    // 旧连接取消和管道退出是异步的，不能把旧连接的清理结果写到刚刚恢复的会话里。
    fun finishConnection(
        owner: Job, failure: String?, remote: Boolean = false, browserInterrupted: Boolean = false,
        reselect: Boolean = false, onDisconnected: () -> Unit = {}
    ): Boolean {
        if (job !== owner) return false
        val connected = live
        // 显式关闭已经在 endConnection 核过完整性。取消后的异步收尾不能使内存和磁盘结果分叉。
        if (connected || loading || !owner.isCancelled) models.loseContext()
        models.leave()
        interruptTurn()
        channelIssue = ""
        loading = false
        channel = null
        contextMarker = ""
        effortSupported = false
        trustMarker = ""
        session = null
        // 本轮已有的安全提示优先。新消息开始时会清空它，退出时不展示进程输出。
        when {
            owner.isCancelled -> error = ""
            connected && error.isNotEmpty() -> Unit
            connected && !remote && browserInterrupted -> {
                error = CliSession.interruptedPage(program)
                errorBrowser = true
            }
            connected -> error = "进程已断开，可点按继续对话"
            else -> error = failure ?: "无法启动 ${program.title}。请在「选择 Agent」中检测或安装 ${program.argv.first()}，并在${if (remote) "远程主机" else "这台手机上"}登录。"
        }
        cliReselect = reselect && !remote && !connected && !owner.isCancelled
        live = false
        if (connected) onDisconnected()
        return true
    }

    fun frame(): Frame {
        val staged = pending?.takeIf { it.dispatched }
        return mapOf(
            "id" to id, "title" to title, "agent" to program.title, "cli" to true, "archived" to archived,
            "program" to program.name, "cwd" to workspace, "currentModel" to activeModel.takeIf { channelIssue.isBlank() }.orEmpty(),
            "modelStatus" to channelIssue, "agentChannelBlocked" to channelIssue.isNotEmpty(),
            "usingPlan" to (channel?.plan == true),
            "currentChannelId" to channel?.id.orEmpty(),
            "modelTicket" to models.ticket, "modelSwitch" to models.frame(), "carryRevision" to models.carryRevision,
            "carryIssue" to models.carryIssue,
            "completedModelTicket" to models.completedTicket,
            "effortAvailable" to (effortSupported && channel != null && live && !models.blocked && channelIssue.isEmpty()),
            "effortMarker" to effortMarker,
            "contextMarker" to contextMarker.takeIf { it == effortMarker && error.isNotEmpty() }.orEmpty(),
            "live" to live, "loading" to loading, "running" to running, "attempt" to attempt,
            "draft" to if (staged?.composerEdit == edit) "" else draft,
            "edit" to edit, "stream" to stream.toString(),
            "history" to if (staged == null) history.toList() else history + staged.row,
            "errorBrowser" to errorBrowser, "errorAccounts" to errorAccounts,
            "approval" to "", "error" to error, "trustMarker" to trustMarker, "cliReselect" to cliReselect
        )
    }
}

/** 先核对整组再关闭。弹窗打开之后新接入、重连或开始新任务的成员不属于旧确认。 */
internal fun checkedClosures(threads: Collection<AgentThread>, expected: Map<String, String>, all: Boolean): List<AgentThread> {
    require(expected.isNotEmpty() && expected.size <= 5)
    val targets = threads.filter { it.id in expected }
    require(targets.size == expected.size && targets.all { !it.archived && expected[it.id] == it.marker })
    if (all) require(threads.filter { it.live || it.loading }.map { it.id }.toSet() == expected.keys)
    return targets
}

/** 归档索引与同一份凭据存储共同交付，避免一份账号库意外枚举另一目录的历史。 */
internal class AgentSessionStore(val vault: SecretVault, val names: (String) -> List<String>) {
    constructor(files: AgentFiles) : this(AndroidKeystoreVault(files, "douya.cli.v1"), files::names)
}

internal class AgentPool(
    private val runtime: RuntimeManager, private val connectionId: Int?, val relayOnly: Boolean = false,
    store: AgentSessionStore = AgentSessionStore(AgentFiles(runtime.context)),
    customFactory: (RuntimeManager, () -> Long, () -> Boolean) -> CustomCli = ::localCustomCli,
    private val host: PipeHost? = null,
    private val device: (AgentProgram, () -> Boolean) -> DeviceTools? = { program, active ->
        runtime.deviceTools.forAgent(program, active)
    },
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val all = linkedMapOf<String, AgentThread>()
    // 每个主机连接有独立的界面身份，不向 Flutter 传递 SSH 或认证信息。
    @Volatile var scopeId = UUID.randomUUID().toString()
        private set
    val changes = MutableStateFlow(0L)
    var current: AgentThread? = null
        private set
    val remote get() = connectionId != null || relayOnly
    val threads get() = all.values
    fun changed() { changes.value++ }
    var teamBusy: (AgentThread) -> Boolean = { false }

    fun sendTeam(thread: AgentThread, turn: String, message: String) {
        check(taskOwner() && all[thread.id] === thread && !rounds.active && !thread.models.blocked &&
            thread.live && !thread.loading && !thread.running && thread.trustMarker.isEmpty())
        val session = checkNotNull(thread.session)
        val text = message.trim()
        require(text.length in 1..64000 && text.toByteArray().size <= 65536)
        thread.models.checkSend(thread.models.ticket)
        thread.stageTeam(turn,text)
        submit(thread,session,text,trustWorkspace = false)
    }

    private val originalHost = if (host == null) runtime.state.value.remote else null
    init {
        require(host == null || !relayOnly && host.key.connectionId == connectionId)
    }

    /** 工作归属不随前台选择变化。手势和新授权另行检查当前页面。 */
    private fun taskOwner(): Boolean = scope.isActive && (host?.connected() ?: sameHost())

    private val draftJobs = mutableMapOf<AgentThread, Job>()

    fun editDraft(thread: AgentThread, revision: Int, text: String) {
        check(current === thread && all[thread.id] === thread && sameHost())
        thread.edit = revision
        thread.draft = text
        draftJobs.remove(thread)?.cancel()
        draftJobs[thread] = scope.launch {
            delay(550)
            if (draftJobs[thread] === coroutineContext.job) {
                draftJobs.remove(thread)
                if (thread.edit == revision) save(thread)
            }
        }
        changed()
    }

    // 只快照仍未持久化的编辑。清空也必须写入，避免重启后复活旧草稿。
    internal fun flushDrafts() {
        draftJobs.keys.toList().forEach { thread ->
            draftJobs.remove(thread)?.cancel()
            save(thread)
        }
    }

    internal fun leavePage() {
        flushDrafts()
        scopeId = UUID.randomUUID().toString()
        customWindow++
        current?.models?.leave()
        projectReview.invalidate()
        startReview.invalidate()
        changed()
    }

    /** 在发起本轮请求的主线程取一次。切到电脑后手机任务仍在，但原审批不能重新生效。 */
    internal fun captureRuntimePage(): (() -> Boolean)? {
        if (remote || !sameHost() || runtime.hosts.desktops?.current != null) return null
        val page = scopeId
        return { scopeId == page }
    }

    private fun sameHost(): Boolean {
        if (host != null) return scope.isActive && host.selected()
        val host = runtime.state.value.remote
        return !relayOnly && scope.isActive && if (!remote) host.usingPhone else
            host.sshConnected && host.agentConnectionId == connectionId &&
                host.agentScope == originalHost?.agentScope && host.fingerprint == originalHost.fingerprint
    }
    internal fun sshTerminalOwner(pageScope: String): Int? = connectionId?.takeIf {
        pageScope == scopeId && (host?.kind == "ssh" || originalHost?.phase == RemotePhase.SSH_ONLY) &&
            runtime.state.value.remote.phase == RemotePhase.SSH_ONLY && sameHost()
    }

    val rounds = ParallelRounds(
        hostCurrent = ::taskOwner,
        peer = { id ->
            all[id]?.let { member ->
                val peers = all.values.filter {
                    !it.archived && it.program == member.program && it.title == member.title
                }
                val ordinal = if (peers.size > 1) peers.indexOf(member) + 1 else 0
                ParallelPeer(member.id, member.connection, member.attempt, member.program.title,
                    member.title, member.activeModel, member.live && !member.running && !member.models.blocked &&
                        member.session != null && member.job?.isActive == true, ordinal)
            }
        },
        send = { id, text -> send(all.getValue(id), text, clearDraft = false) },
        cancel = ::stopMember
    )

    private fun stopMember(id: String) {
        val thread = all.getValue(id)
        if (stopChecking(thread)) return
        val session = thread.session ?: return
        val attempt = thread.attempt
        val connection = thread.connection
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { session.cancel() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                rounds.finish(id, connection, attempt, "cancelFailed")
                changed()
            }
        }
    }

    fun addMember(program: AgentProgram, choice: AgentModelChoice? = null, confirmed: CliSelection? = null,
                  customRevision: String? = null, permission: DshStartPermission? = null) {
        check(sameHost() && !rounds.active)
        start(program, selectNew = false, choice = choice, confirmed = confirmed, customRevision = customRevision, permission = permission)
    }

    // 即使从 A 切到 B 再回到 A，也要重新预览，不能带回旧页面的导入票据。
    @Volatile private var customWindow = 0L
    internal fun browserWindow(): () -> Boolean {
        val window = customWindow
        return { window == customWindow && sameHost() }
    }
    private val custom by lazy { customFactory(runtime, { customWindow }) { !remote && sameHost() } }

    suspend fun customScripts(args: Map<*, *>): Frame {
        check(!remote && sameHost() && args["scope"] == scopeId)
        val op = args["op"]
        val mutate = op is String && op in CustomCli.mutations
        val window = customWindow
        val job = currentCoroutineContext().job
        return try {
            suspend fun run() = withContext(Dispatchers.IO) {
                custom.perform(args) { job.isActive && customWindow == window }
            }
            if (mutate) runtime.changeCustom { run() } else run()
        } catch (e: CancellationException) {
            throw e
        } catch (_: AgentBusy) {
            mapOf("error" to "请先关闭本机自定义 CLI 会话，等待检测或安装结束")
        } catch (_: LinkageError) {
            mapOf("error" to "文件预览暂不可用，请检查应用安装")
        } catch (_: Exception) {
            // 不把脚本原文、文件系统路径或密钥库异常回传给界面。
            mapOf("error" to when (op) {
                "projects", "list" -> "无法读取项目，请检查运行环境和目录"
                "preview" -> "请选择不超过 64 KiB 的可读 UTF-8 脚本，或刷新后重试"
                "import" -> "文件或授权已变化，或副本保存失败。请重新预览后确认"
                "state" -> "无法读取脚本设置，已阻止启动"
                else -> "脚本状态已变化或保存失败，请刷新后重试"
            })
        }
    }

    val accounts = if (remote) AccountProfiles(store.vault) else AccountProfiles(store.vault, runtime.paths)
    private val archive = AgentArchive(store.names, store.vault, host?.key?.archive ?: if (remote) runtime.state.value.remote.let {
        "ssh:${it.agentScope}:${it.fingerprint}"
    } else "phone")
    init {
        if (!relayOnly) scope.launch {
            val saved = withContext(agentStorageIo) { archive.load() }
            saved.forEach { all.putIfAbsent(it.id, it) }
            changed()
        }
    }

    private fun issue(binding: ChannelBinding) =
        if (binding.agent == AgentProgram.ANTIGRAVITY && !setup.verifiedAgy(!remote && taskOwner())) CliSession.AGY_VERSION
        else binding.issue(accounts)

    private suspend fun recheckDeepSeekLogin(source: ChannelBinding) {
        if (remote || !sameHost()) return
        val signedOut = withContext(agentStorageIo) {
            try { source.confirmedDeepSeekLogout(accounts.find(source.id)) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
        }
        if (!signedOut || !sameHost()) return
        // 账号层已中断该授权的在途请求。这里只同步界面和归档，不再发停止指令覆盖真实失败回执。
        for (thread in all.values) if (thread.showDeepSeekLogout(source)) save(thread)
    }

    // 对同一账号的所有活动窗口同步提示。授权仍逐次检查，不从界面状态推断权限。
    suspend fun refreshChannels() {
        if (remote || !sameHost()) return
        val active = all.values.mapNotNull { thread ->
            thread.channel?.let { Triple(thread, thread.connection, it) }
        }
        if (active.isEmpty()) return
        val bindings = active.map { it.third }.distinct()
        val issues = withContext(agentStorageIo) {
            bindings.associateWith { binding ->
                try {
                    val row = accounts.find(binding.id)
                    val issue = setup.activeChannelIssue(binding.agent, !remote && sameHost()) { binding.issue(row) }
                    issue to CliHistoryAccess.read(binding, row)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { "渠道不可用" to null }
            }
        }
        if (!sameHost()) return
        for ((thread, connection, binding) in active) {
            // 查账号期间同一路由可能已经重连。旧授权结果只属于发起检查的连接。
            if (all[thread.id] !== thread || thread.connection != connection || thread.channel != binding) continue
            val (channelIssue, access) = issues.getValue(binding)
            val firstUse = thread.models.firstUse
            val issue = if (firstUse != null && firstUse != access) CliHistoryAccess.CHANGED else channelIssue
            if (thread.models.checkAccess(access)) {
                save(thread)
                changed()
            }
            if (issue != thread.channelIssue) {
                thread.channelIssue = issue
                if (issue.isNotEmpty() && thread.running) {
                    // 不能等到下一轮才停止计费。只取消仍使用失效渠道的当前回合。
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try { cancel(thread) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* 保留失效提示，后续授权仍须重新核对。 */ }
                    }
                }
                changed()
            }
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
        check(!relayOnly)
        check(runtime.state.value.remote.usingPhone)
        check(!remote && loginJob == null && setup.active == null && !setup.checking)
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
            } catch (_: AgentMaintenanceBusy) {
                codexLogin = AgentMaintenanceBusy.CODE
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

    val managedAntigravityReady get() = setup.verifiedAgy(!remote && sameHost())

    // 新一轮、下一次模型授权和工具调用都不能沿用上次检测。遇到暂时忙时只补查一次。
    private suspend fun recheckAgyIfNeeded() {
        if (!remote && setup.awaitingAgyVerification) withContext(Dispatchers.Main.immediate) {
            setup.awaitAgyAdmission()
            if (sameHost() && setup.awaitingAgyVerification) refreshPrograms()
        }
    }

    val setup: AgentSetup = AgentSetup(scope, ::changed, recheckAgy = {
        if (!remote && sameHost()) refreshPrograms()
    }) { program, install ->
        host?.prepare(program, install) ?: runtime.openAgentSetup(program, install, connectionId)
    }

    suspend fun refreshPrograms(online: Boolean = false, only: AgentProgram? = null) {
        check(sameHost())
        setup.refresh(online) { host?.inventory(online, only) ?: runtime.openAgentInventory(connectionId, online, only) }
        if (all.values.any { it.channel?.agent == AgentProgram.ANTIGRAVITY }) refreshChannels()
    }

    fun upgrade(program: AgentProgram, version: AgentUpgrade, scope: String) {
        check(sameHost() && scope == scopeId && loginJob == null)
        setup.upgrade(program, version) { host?.upgrade(program, version) ?: runtime.openAgentUpdate(program, version, connectionId) }
    }

    fun prepare(program: AgentProgram, install: Boolean) {
        check(sameHost())
        if (install) check(all.values.none { it.program == program && (it.live || it.loading) })
        setup.begin(program, install)
    }

    private val projectReview = ProjectReviewGate()
    private val startReview = CliStartReview()

    fun select(id: String?) {
        if (current?.id != id) {
            startReview.invalidate()
            customWindow++
            current?.models?.leave()
            projectReview.invalidate()
        }
        current = id?.let { all.getValue(it) }
        changed()
    }

    suspend fun startIndependent(source: AgentThread, review: String? = null) {
        check(current === source && sameHost())
        val customIdentity = source.customIdentity
        if (remote) {
            if (review != null) throw CliSelectionChanged()
            if (source.program.requiresModelChannel &&
                source.route != setup.sshRevision(source.program)?.let { "ssh-key|$it" }) throw CliSelectionChanged()
            return start(source.program, customIdentity = customIdentity)
        }
        val window = customWindow
        val previous = source.models.pinned
        val route = source.route
        val ticket = source.models.ticket
        val (selected, target) = try {
            withContext(agentStorageIo) {
                val selection = accounts.independentSelection(source.program, previous, route)
                selection to accounts.conversationRoute(source.program, selection)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw CliSelectionChanged()
        }
        if (current !== source || window != customWindow || !sameHost() || source.route != route ||
            source.customIdentity != customIdentity || previous !== source.models.pinned ||
            source.models.ticket != ticket) throw CliSelectionChanged()
        val generation = if (target.binding?.needsLocalDsh == true) {
            val engine = runtime.boundDshState()
            if (!engine.usable && !engine.canStart) throw CliServiceUnavailable()
            engine.generation.takeUnless { engine.usable }
        } else null
        val permission = startReview.authorize(NewCliRoute(source.id, scopeId, ticket, source.program,
            previous?.pick, selected.pick, target.label, generation), review)
        // 确认只针对本次选择，不能写回默认项或传给稍后重连的进程。
        if (selected.pick != null) startPinned(source.program, selected, customIdentity = customIdentity, permission = permission)
        else start(source.program, confirmed = selected, customIdentity = customIdentity)
    }

    fun start(program: AgentProgram, initialDraft: String = "", selectNew: Boolean = true,
              choice: AgentModelChoice? = null, confirmed: CliSelection? = null,
              customRevision: String? = null, customIdentity: String? = null, permission: DshStartPermission? = null) {
        check(sameHost())
        check(if (remote) choice == null && confirmed == null else (choice != null) xor (confirmed != null))
        val sshRoute = if (remote && program.requiresModelChannel)
            setup.sshRevision(program)?.let { "ssh-key|$it" } ?: throw CliSelectionChanged()
        else null
        if (program.requiresModelChannel && !remote && choice == null && confirmed?.pick == null)
            throw CliSelectionChanged()
        check(!relayOnly)
        check(setup.active != program)
        all.values.filter { it.emptyFailure() }.forEach(::remove)
        check(all.values.count { it.live || it.loading } < 5) { "请先关闭一个外部会话" }
        val thread = AgentThread(program).apply {
            draft = initialDraft
            if (sshRoute != null) route = sshRoute
            this.customRevision = customRevision
            this.customIdentity = customIdentity
            val selected = confirmed ?: choice?.let(CliSelection::launched)
            if (selected != null) pinSelection(selected, fromPicker = choice != null)
        }
        all[thread.id] = thread
        connect(thread, selectNew, permission)
    }

    /** 提交须回传本次审阅编号，不接收路径、版本或替换文本。停止本对话的空闲进程后才能申请独占提交。 */
    suspend fun reviewEdit(method: String, id: String, draftId: String, preview: String?): Any = withContext(Dispatchers.Main.immediate) {
        val source = current?.takeIf { !remote && sameHost() && it.id == id && !it.archived }
            ?: return@withContext "draft_expired"
        val tools = runtime.extensions.projectTools
        val draft = tools.state.value[id]?.takeIf { it.id == draftId && it.program == source.program.name }
            ?: return@withContext "draft_expired"
        if (source.running || source.loading || !source.live || projectReview.busy || source.models.pending != null)
            return@withContext "project_busy"
        when (method) {
            "hubExtEditDismiss" -> if (tools.dismiss(id,draftId)) "dismissed" else "draft_expired"
            "hubExtEditReview" -> mapOf("id" to draftId, "original" to draft.original, "text" to draft.text,
                "preview" to projectReview.issue(id, draftId))
            "hubExtEditApply" -> {
                if (!projectReview.matches(id, draftId, preview)) return@withContext "draft_expired"
                if (rounds.active || runtime.busyForSwitch() || runtime.localAgentCount != 1 ||
                    runtime.fileTransfers.state.value.isNotEmpty() || setup.active != null ||
                    all.values.any { it !== source && (it.live || it.running || it.loading) })
                    return@withContext "project_busy"
                val connection = source.job?.takeIf { it.isActive } ?: return@withContext "draft_expired"
                projectReview.apply(
                    pause = {
                        source.endConnection()
                        // 旧子任务的 finally 不能覆盖此次暂停，也不把临时暂停发布成用户归档。
                        source.job = null
                        source.loading = true
                        save(source)
                        changed()
                        // 最后一条标准输出早于子进程和租约回收。二者都完成才尝试申请独占访问。
                        withTimeoutOrNull(15_000) {
                            connection.join()
                            runtime.localAgentCounts.first { it == 0 }
                        } != null
                    },
                    write = { active ->
                        tools.commit(id,draftId) { active() && sameHost() }
                    },
                    restore = {
                        if (all[id] === source && source.job == null && source.loading) {
                            source.loading = false
                            if (sameHost() && current === source && connection.isCompleted) {
                                // connect 会重新核对原路由和模型，不能把恢复对话当成重发上轮消息。
                                runCatching { connect(source, selectNew = false) }.onFailure {
                                    source.error = "进程已断开，可点按继续对话"
                                }
                            }
                            changed()
                        }
                    }
                )
            }
            else -> "draft_expired"
        }
    }

    fun openBranch(thread: AgentThread, seq: Int) {
        check(thread === current && thread.live && !thread.running && !thread.models.blocked && setup.active != thread.program)
        check(all.values.count { it.live || it.loading } < 5)
        val child = thread.forkReply(seq)
        child.models.inheritFirstUse(thread.models)
        all[child.id] = child
        save(child)
        connect(child)
    }

    fun connect(thread: AgentThread, selectNew: Boolean = true, permission: DshStartPermission? = null) {
        check(!relayOnly)
        val program = thread.program
        check(all[thread.id] === thread && !thread.live && thread.job?.isActive != true && setup.active != program)
        if (!remote) thread.requireLocalSelection()
        check(all.values.count { it !== thread && (it.live || it.loading) } < 5)
        thread.loading = true
        thread.lastUsed = System.currentTimeMillis()
        thread.error = ""
        thread.connection = UUID.randomUUID().toString()
        if (selectNew) select(thread.id) else changed()
        val restore = thread.restoreCliContext()
        val confirmed = thread.pendingSelection
        val choice = thread.pendingLaunch
        val pinned = thread.models.pinned
        val firstUse = thread.models.firstUse
        check(pinned == null || !remote && confirmed == null && choice == null)
        val previous = if (confirmed != null || pinned != null && thread.route == "pending") "" else thread.route
        val closing = thread.job
        val customRevision = thread.customRevision
        val customIdentity = thread.customIdentity
        val workspace = if (remote) null else runtime.backends.workspaceGeneration.value
        val next = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            var failure: String? = null
            var reselect = false
            var reserved: AgentPipe? = null
            var browserInterrupted = false
            try {
                closing?.join()
                ensureActive()
                // 应用进程重建后恢复受管会话，先补齐本机安装清单。
                if (!remote && program == AgentProgram.ANTIGRAVITY && (previous.startsWith("managed|") || pinned?.pick != null) && !managedAntigravityReady) {
                    withContext(Dispatchers.Main) {
                        if (sameHost() && thread.job === owner && !managedAntigravityReady) refreshPrograms()
                    }
                }
                // 先取得同一程序的本机租约，再校验脚本身份。此时只有固定的桥在等待 init，
                // 脚本尚未运行，也没有绑定渠道。直到整个会话退出都禁止更换这份副本。
                val customProgram = if (program != AgentProgram.CUSTOM || remote) null else {
                    check(sameHost())
                    reserved = host?.launch(program) ?: runtime.openProgram(program, null)
                    val value = try { custom.load() } catch (_: Exception) {
                        throw CliSession.Failure("无法读取自定义 CLI，请检查脚本设置")
                    }
                    if (!value.enabled) throw CliSession.Failure("自定义 CLI 已停用，请先在助手列表中启用")
                    if (!value.accepts(customRevision, customIdentity))
                        throw CliSession.Failure("程序已更换，历史仅供查看。请重新选择自定义 CLI")
                    value
                }
                // 旧归档和 SSH 重连同样不能恢复个人登录。保留历史和草稿，不自动切换计费账号。
                val (route, config, channel) = if (remote) {
                    if (program.requiresModelChannel) {
                        if ((host !is SshHost && originalHost?.sshConnected != true) ||
                            !previous.matches(Regex("ssh-key[|][A-F0-9]{32}")) || thread.continuation.isNotBlank())
                            throw CliSession.Failure("请在 SSH 主机配置豆芽专用 API 渠道并新建对话")
                        Triple(previous, JSONObject().put("sshRevision", previous.substringAfter('|')), null)
                    } else Triple("ssh", JSONObject(), null)
                } else withContext(agentStorageIo) {
                    if (program == AgentProgram.ANTIGRAVITY && (choice != null || pinned?.pick != null || confirmed?.pick != null ||
                            previous.startsWith("managed|")) && !managedAntigravityReady)
                        throw CliSession.Failure(CliSession.AGY_VERSION)
                    val bound = try {
                        if (pinned != null) accounts.conversationRoute(program, pinned).binding
                        else if (choice == null) accounts.binding(program, confirmed) else {
                            check(sameHost() && owner.isActive && previous.isEmpty())
                            accounts.launchBinding(program, choice)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: LegacyDshChanged) {
                        reselect = true
                        throw CliSession.Failure("本机 DSH 的登录可能已变化，原对话仅供查看。请重新选择助手和模型")
                    } catch (_: Exception) {
                        throw CliSession.Failure("渠道已变更、暂停或不再可用，请重新选择助手和模型")
                    }
                    if (program == AgentProgram.ANTIGRAVITY && bound != null && !managedAntigravityReady)
                        throw CliSession.Failure(CliSession.AGY_VERSION)
                    if (bound != null) Triple("managed|${bound.revision}|${bound.model}", bound.config(), bound)
                    else {
                        if (program.requiresModelChannel) {
                            reselect = true
                            throw CliSession.Failure("请在「账号与模型」选择已授权的模型后新建对话")
                        }
                        val fixed = pinned ?: confirmed ?: choice?.let(CliSelection::launched)
                        val (binding, settings, guard) = accounts.directConnection(program,fixed)
                        val login = runtime.context.getSharedPreferences("douya-login", 0).getString(program.name, "")
                        val currentLogin = if (settings.optString("baseUrl").isEmpty())
                            DataSnapshots.cliSessionLogin(runtime.paths, login.orEmpty()) else login
                        Triple(cliRoute(binding, settings, currentLogin),settings,guard)
                    }
                }
                if (previous.isNotEmpty() && previous != route) {
                    // 旧归档没有固定模型时仍须核对原路由。个人登录、SSH 和临时断连保持原重试入口。
                    reselect = previous.startsWith("managed|") && channel?.needsLocalDsh == true
                    failure = "登录或渠道已变更，历史仅供查看。请新建对话"
                    return@launch
                }
                if (channel != null && !channel.ensureEngine(runtime, permission)) {
                    failure = if (channel.needsLocalDsh) DSH_SIGN_IN_NEEDED else "当前主机已变化，请重新选择助手"
                    return@launch
                }
                val (effort, access) = if (channel == null) false to null else withContext(agentStorageIo) {
                    val row = accounts.find(channel.id)
                    (program == AgentProgram.CODEX && channel.canChooseEffort(row)) to CliHistoryAccess.read(channel, row)
                }
                if (firstUse != null && firstUse != access) {
                    reselect = true
                    throw CliSession.Failure(CliHistoryAccess.CHANGED)
                }
                customProgram?.attach(config)
                restore(config)
                withContext(Dispatchers.Main) {
                    if (thread.job !== owner || !owner.isActive) throw CancellationException()
                    if (customProgram != null) {
                        thread.customIdentity = customProgram.identity
                        thread.customRevision = null
                    }
                    thread.route = route
                    thread.channel = channel
                    if (channel != null) thread.models.pinned = CliSelection.launched(
                        AgentModelChoice(channel.id, channel.revision, channel.model)
                    )
                    else if (confirmed != null) thread.models.pinned = confirmed
                    thread.activeModel = config.optString("model")
                    thread.effortSupported = effort
                    thread.models.connected(access)
                }
                (reserved ?: host?.launch(program) ?: runtime.openProgram(program, connectionId)).use { pipe ->
                    reserved = null
                    ensureActive()
                    // 读取登录代次与拿到进程租约之间可能已完成快照恢复。此时不能把历史发给替换后的主目录。
                    if (workspace != null && runtime.backends.workspaceGeneration.value != workspace)
                        throw CliSession.Failure("本机环境已变化，请重新打开对话")
                    val authorize: (suspend () -> JSONObject)? = channel?.takeUnless { it.direct }?.let { source ->
                        suspend {
                            if (program == AgentProgram.ANTIGRAVITY) recheckAgyIfNeeded()
                            val attempt = thread.attempt
                            check(taskOwner() && !remote && owner.isActive && thread.job === owner && thread.running)
                            check(program != AgentProgram.ANTIGRAVITY || setup.verifiedAgy(true))
                            val bound = if (host?.key == HostKey.Phone) phoneTurn(thread, owner, attempt) else null
                            source.authorize(accounts, thread.models.firstUse, bound)
                        }
                    }
                    val agy = program == AgentProgram.ANTIGRAVITY
                    val tools = if (remote || program == AgentProgram.CUSTOM || agy && channel == null) null else {
                        val live = { sameHost() && owner.isActive }
                        runtime.extensions.bind(program,thread.id,device(program, live),live,::captureRuntimePage)
                    }
                    val verifyTools: (suspend () -> Boolean)? = if (channel == null) null else {
                        suspend {
                            if (agy) recheckAgyIfNeeded()
                            taskOwner() && owner.isActive && (!agy || setup.verifiedAgy(!remote)) &&
                                withContext(agentStorageIo) { channel.issue(accounts).isEmpty() }
                        }
                    }
                    CliSession(program, pipe, connectionId != null, authorize, tools, verifyTools) { event ->
                        withContext(Dispatchers.Main) {
                            if (thread.job !== owner || !owner.isActive) throw CancellationException()
                            thread.receive(event, rounds) { save(thread) }
                            if (event["type"] == "done") thread.models.pending?.let { validateModel(thread, it) }
                            if (channel != null && event["checkDeepSeekLogin"] == true) recheckDeepSeekLogin(channel)
                            if (event["reason"] == "agyVersion") setup.invalidateAntigravity()
                            if (event["reason"] == "channel" || event["reason"] == "agyVersion") refreshChannels()
                            changed()
                        }
                    }.use { session ->
                        withContext(Dispatchers.Main) {
                            if (thread.job !== owner || !owner.isActive) throw CancellationException()
                            thread.session = session
                        }
                        session.run(config, includeDirectory = host != null)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AgentBusy) {
                failure = e.message
            } catch (e: CliSession.Failure) {
                failure = e.message
                browserInterrupted = e.browserInterrupted
                if (!remote && program == AgentProgram.ANTIGRAVITY && e.message == CliSession.AGY_VERSION) {
                    withContext(Dispatchers.Main) {
                        // 新窗口在授权检查处被拦截时尚无会话。只有实际桥接握手的否决才撤销其他窗口。
                        if (sameHost() && thread.job === owner && thread.session != null) {
                            setup.invalidateAntigravity()
                            refreshChannels()
                        }
                    }
                }
            } catch (_: Exception) {
                // 外部程序报错可能包含环境变量、登录链接或主机路径，只展示固定提示。
            } finally {
                runCatching { reserved?.close() }
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    val finished = thread.finishConnection(owner, failure, remote, browserInterrupted, reselect) {
                        // 仅原连接仍在使用时收尾。重新打开后须重新审阅，不恢复旧连接的确认权限。
                        if (current === thread) projectReview.invalidate()
                        save(thread)
                    }
                    if (finished) {
                        rounds.finish(thread.id, thread.connection, thread.attempt, "changed")
                        changed()
                    }
                }
            }
        }
        thread.job = next
        next.start()
    }

    private fun startPinned(program: AgentProgram, selection: CliSelection, draft: String = "", closing: Job? = null,
                            customIdentity: String? = null, permission: DshStartPermission? = null) {
        check(!remote && sameHost() && setup.active != program)
        check(all.values.count { it.live || it.loading } < 5)
        val next = AgentThread(program).also {
            it.loading = false
            it.customIdentity = customIdentity
            it.models.pin(selection)
            it.draft = draft
            it.job = closing
        }
        all[next.id] = next
        connect(next, permission = permission)
    }

    fun chooseModel(id: String, ticket: String, selection: CliSelection, keep: Boolean) {
        val source = checkNotNull(current)
        check(!remote && sameHost() && source.id == id && !projectReview.busy && !rounds.active)
        if (source.program.requiresModelChannel && selection.pick == null) throw CliSelectionChanged()
        val request = source.models.begin(ticket, selection, keep)
        // 先阻止并发提交到旧渠道。正式切换前的快照也不包含未来指令或新渠道凭据。
        save(source)
        changed()
        validateModel(source, request)
    }

    fun cancelModel(id: String, ticket: String) {
        val source = checkNotNull(current)
        check(!remote && sameHost() && source.id == id)
        source.models.cancel(ticket)
        save(source)
        changed()
    }

    // 首次核对给用户及时反馈；正常结束后仍完整重验。迟到的结果不能替换新选择或恢复已撤销的权限。
    private fun validateModel(source: AgentThread, request: CliModelSwitch.Request) {
        val duringTurn = source.running
        val original = source.channel
        scope.launch {
            val (sourceValid, target) = withContext(agentStorageIo) {
                var verified = !request.keep
                val route = try {
                    if (request.keep) request.verify(checkNotNull(original), accounts.get(original.id))
                    verified = true
                    accounts.conversationRoute(source.program, request.selection)
                }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
                verified to route
            }
            val models = source.models
            if (models.pending !== request || source.running != duringTurn) return@launch
            if (!sourceValid && source.marker == request.marker && source.channel == original && sameHost()) {
                // 其他窗口或登录回调可能在确认期间修改来源。即使尚未收到刷新也立即停止携带。
                models.invalidateAccess(request)
                save(source)
                changed()
                return@launch
            }
            val reason = when {
                current !== source || !sameHost() || source.marker != request.marker ||
                    source.loading || setup.active == source.program || rounds.active || projectReview.busy ->
                    "会话已变化，未切换模型"
                target == null -> "渠道或授权已变更，请重新选择模型"
                target.binding?.needsLocalDsh == true && !runtime.boundDshState().usable -> DSH_SIGN_IN_NEEDED
                request.keep && (original == null || source.channel != original ||
                    target.binding?.copy(model = original.model) != original) ->
                    "当前渠道已变化，请重新选择模型"
                source.program == AgentProgram.ANTIGRAVITY && request.selection.pick != null && !managedAntigravityReady ->
                    "请先更新 Antigravity，再切换模型"
                duringTurn -> {
                    request.label = target.label
                    changed()
                    return@launch
                }
                source.id in runtime.extensions.projectTools.state.value -> "请先处理项目修改，再切换模型"
                all.values.count { it !== source && (it.live || it.loading) } >= 5 -> "请先关闭一个会话，再切换模型"
                else -> null
            }
            if (reason != null) models.fail(reason)
            if (reason != null || !models.consume(request)) {
                save(source)
                changed()
                return@launch
            }
            // 主线程无挂起点。关闭原进程时撤回这一会话的临时项目权限，连接协程等它释放后再启动。
            val closing = source.job
            projectReview.invalidate()
            if (request.keep) {
                runtime.extensions.projectTools.revoke(source.id)
                source.endConnection(keepText = true)
                models.pin(request.selection)
                save(source)
                connect(source, selectNew = false)
            } else {
                preserve(source)
                startPinned(source.program, request.selection, closing = closing, customIdentity = source.customIdentity)
            }
        }
    }

    suspend fun recoverContext(source: AgentThread, marker: String) {
        check(!remote && sameHost() && current === source && !rounds.active)
        val bound = source.recoveryChannel(marker)
        val selected = CliSelection.launched(AgentModelChoice(bound.id, bound.revision, bound.model))
        withContext(agentStorageIo) {
            check(accounts.conversationRoute(source.program, selected).binding == bound)
            bound.requireAvailable(accounts)
        }
        check(current === source && sameHost() && !rounds.active && source.recoveryChannel(marker) == bound)
        // 保留原有历史，带入未发出的草稿。仅由用户再次点击发送才会发起新的推理请求。
        check(!source.models.blocked)
        startPinned(source.program, selected, source.draft, customIdentity = source.customIdentity)
    }

    fun send(thread: AgentThread, message: String, clearDraft: Boolean = true, effort: String? = null): Job {
        val text = message.trim()
        val session = checkNotNull(thread.session) { "Agent 未连接" }
        check(!thread.models.blocked && thread.live && !thread.running && text.length in 1..64000) { "请等待 Agent 就绪，消息最多 64000 字" }
        check(!teamBusy(thread)) { "协作正在使用这个工作区" }
        thread.stageSend(message, clearDraft)
        return submit(thread, session, text, trustWorkspace = false, original = message.takeIf { clearDraft }, effort = effort)
    }

    fun trustGemini(thread: AgentThread, marker: String) {
        check(!remote && sameHost() && current === thread && !rounds.active)
        val session = checkNotNull(thread.session)
        check(!thread.models.blocked)
        check(!teamBusy(thread)) { "协作正在使用这个工作区" }
        val text = thread.trustRetry(marker)
        submit(thread, session, text, trustWorkspace = true)
    }

    // 请求只绑定原始回合。弱引用避免短命票据延长整个会话和工作区的生命周期。
    private fun phoneTurn(thread: AgentThread, owner: Job, attempt: Int): () -> Boolean {
        val target = WeakReference(thread)
        val prior = WeakReference(owner)
        return {
            val live = target.get()
            val job = prior.get()
            live != null && job != null && job.isActive && live.job === job &&
                live.running && live.attempt == attempt
        }
    }

    private fun submit(
        thread: AgentThread, session: CliSession, text: String, trustWorkspace: Boolean,
        original: String? = null, effort: String? = null,
    ): Job {
        val attempt = thread.attempt
        val revision = thread.edit
        save(thread)
        val sending = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                thread.channel?.let { source ->
                    if (source.agent == AgentProgram.ANTIGRAVITY) recheckAgyIfNeeded()
                    val issue = withContext(agentStorageIo) { issue(source) }
                    if (thread.session !== session || thread.attempt != attempt || !thread.running) return@launch
                    check(taskOwner())
                    thread.channelIssue = issue
                    if (issue.isNotEmpty()) {
                        thread.failSend(issue)
                        rounds.finish(thread.id, thread.connection, attempt, "error")
                        save(thread)
                        changed()
                        return@launch
                    }
                    thread.dispatchPrompt()
                    save(thread)
                    changed()
                }
                session.prompt(text, trustWorkspace, effort)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (thread.session !== session || thread.attempt != attempt) return@launch
                thread.failSend("", original, revision)
                rounds.finish(thread.id, thread.connection, attempt, "error")
                save(thread)
                changed()
            }
        }
        changed()
        return sending
    }
    private fun stopChecking(thread: AgentThread): Boolean {
        if (!thread.stopChecking()) return false
        rounds.finish(thread.id, thread.connection, thread.attempt, "cancelled")
        save(thread)
        changed()
        return true
    }

    suspend fun cancel(thread: AgentThread) {
        thread.models.fail("本轮已停止，未切换模型")
        if (stopChecking(thread)) return
        val attempt = thread.attempt
        val connection = thread.connection
        rounds.cancelling(thread.id, connection, attempt)
        changed()
        try { thread.session?.cancel() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            rounds.finish(thread.id, connection, attempt, "cancelFailed")
            changed()
            throw e
        }
    }
    fun closeSessions(targets: Map<String,String>, allRunning: Boolean = false) {
        check(sameHost())
        val selected = checkedClosures(all.values, targets, allRunning)
        rounds.closing(targets.keys)
        selected.forEach { thread ->
            rounds.finish(thread.id, thread.connection, thread.attempt, "cancelled")
            preserve(thread)
        }
    }

    fun archive(thread: AgentThread) {
        check(!thread.running)
        preserve(thread)
    }

    private fun preserve(thread: AgentThread) {
        if (!remote) runtime.extensions.projectTools.revoke(thread.id)
        thread.endConnection()
        save(thread)
        if (current === thread) select(null)
        if (thread.history.isEmpty() && thread.draft.isEmpty()) remove(thread)
        changed()
    }
    fun deleteArchive(id: String, marker: String) {
        check(sameHost())
        val thread = all.getValue(id)
        require(thread.archived && thread.marker == marker)
        remove(thread)
    }

    fun remove(thread: AgentThread) {
        if (!remote) runtime.extensions.projectTools.revoke(thread.id)
        if (current === thread) {
            customWindow++
            projectReview.invalidate()
            current = null
        }
        rounds.forget(thread.id)
        draftJobs.remove(thread)?.cancel()
        all.remove(thread.id)
        thread.job?.cancel()
        runtime.scope.launch(agentStorageIo) { archive.delete(thread.id) }
        changed()
    }
    override fun close() {
        flushDrafts()
        startReview.invalidate()
        projectReview.invalidate()
        if (!remote) all.keys.forEach { runtime.extensions.projectTools.revoke(it) }
        // 在旧连接的异步清理之前截取最后可见文本，避免随后覆盖已重开的同一会话。
        all.values.filter { it.live || it.running || it.draft.isNotEmpty() || it.history.isEmpty() }.forEach {
            if (it.live || it.running) it.endConnection()
            save(it)
        }
        scope.cancel()
    }
}
