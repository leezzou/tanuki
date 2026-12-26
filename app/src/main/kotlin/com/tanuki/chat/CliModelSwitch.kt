package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import org.json.JSONObject
import java.util.UUID

/** 只在加密归档中保留已使用渠道的身份和授权版本，不复制登录态或渠道设置。 */
internal data class CliHistoryAccess(
    val id: String, val revision: String, val editRevision: String, val program: AgentProgram
) {
    fun matches(choice: AgentModelChoice?) = choice?.id == id && choice.revision == revision

    // pending 仅在同一渠道已经获准换模、尚未重建进程时有效。普通启动待定和排队中的选择都不算。
    fun matchesRoute(route: String, session: String, choice: AgentModelChoice, firstUse: CliHistoryAccess?): Boolean {
        if (!matches(choice) || firstUse != null && (firstUse != this || session.isNotEmpty())) return false
        return route == "managed|$revision|${choice.model}" || route == "pending" && firstUse != null
    }

    companion object {
        const val CHANGED = "原渠道授权已变化，原对话和草稿已保留。请重新选择模型并新建对话"

        // 只接纳有明确身份的独立账号和密钥渠道。匿名地址、旧 DSH 登录和脚本不提供这种证明。
        fun read(binding: ChannelBinding?, row: JSONObject?): CliHistoryAccess? {
            if (binding == null || row == null || binding.direct || binding.agent == AgentProgram.CUSTOM ||
                binding.id != row.opt("id") || binding.revision != row.opt("revision") ||
                row.optJSONArray("models") == null || row.optBoolean("noAuth") || binding.issue(row).isNotEmpty()) return null
            if (binding.account) {
                if (!binding.hosted || !row.isHosted() || row.opt("signedIn") != true) return null
            } else if (row.optBoolean("account") || (row.opt("apiKey") as? String).isNullOrBlank()) return null
            val edit = ChannelAccess.editRevision(row)
            if (edit.isBlank() || binding.revision.isBlank() || binding.id.isBlank()) return null
            return CliHistoryAccess(binding.id, binding.revision, edit, binding.agent)
        }
    }
}

internal enum class CliCarryIssue(val text: String) {
    LEGACY("旧版归档无法确认文字记录是否完整。"),
    TOOLS("对话包含工具记录，无法完整带入新模型。"),
    UNVERIFIED("无法确认每轮回复都只包含文字，需新建对话。"),
    LIMIT("对话过长，无法完整带入新模型。"),
    INCOMPLETE("对话记录不完整，无法带入新模型。"),
    ACCESS("无法确认原渠道授权，不能带入对话记录。"),
    DISCONNECTED("请先重新连接原助手，再选择模型。")
}

/**
 * 对话内的选模只属于本会话。待切换项不保存凭据、不持有协程，更不保存要重发的消息。
 * 只在主线程推进。离开或重连后旧确认立即失效。仅同一授权、同一轮完整回复可在结束时继续确认。
 */
internal class CliModelSwitch(private val source: AgentThread) {
    class Request(val selection: CliSelection, val keep: Boolean, val marker: String, private val access: CliHistoryAccess?) {
        var label = ""

        // 和目标模型在同一轮串行读取时检查旧模型、账号和原授权。
        fun verify(original: ChannelBinding, row: JSONObject) {
            check(original.issue(row).isEmpty())
            check(access != null && access == CliHistoryAccess.read(original, row))
        }
    }

    private var epoch = UUID.randomUUID().toString()
    private var problem = ""
    private var queueId = ""
    var pending: Request? = null
        private set
    val blocked get() = queueId.isNotEmpty()
    val ticket get() = "$epoch:${source.marker}:${source.live}:${source.running}:${source.loading}"

    private data class Completed(val running: String, val idle: String, val binding: ChannelBinding, val rows: Int)
    private var completed: Completed? = null

    // 回执只用于原对话保留文字的选模。不能用于发送、跨账号、另开空白对话或恢复已结束的连接。
    val completedTicket: String get() {
        val done = completed ?: return ""
        if (source.running || blocked || done.idle != ticket || source.history.size != done.rows ||
            source.channel != done.binding || carryRevision.isEmpty()) return ""
        return done.running
    }

    fun finishTurn(success: Boolean, historyKind: Any?) {
        val before = ticket
        // 本机 CLI 的内置工具可能没有手机工具卡片，每轮都要由桥确认。旧记录不能靠后续成功轮次补证。
        if (success && historyKind == "tool") loseContext(CliCarryIssue.TOOLS)
        else if (success && access != null && historyKind != "text") loseContext(CliCarryIssue.UNVERIFIED)
        val normal = success && source.running && !blocked && source.latest.isNotBlank()
        source.running = false
        val binding = source.channel
        completed = if (normal && binding != null && carryRevision.isNotEmpty())
            Completed(before, ticket, binding, source.history.size) else null
    }

    // 仅记录实际连接对应的选择。新对话的默认渠道可以独立修改。
    var pinned: CliSelection? = null
    private var loss: CliCarryIssue? = null
    private var access: CliHistoryAccess? = null
    private var awaitingAccess = false
    // 先批准换模，再重建进程。到首次真实请求之前仍需核对同一授权，不能被关闭、重开或另建分支绕过。
    @Volatile var firstUse: CliHistoryAccess? = null
        private set
    private var characters = 0

    fun loseContext() = loseContext(CliCarryIssue.INCOMPLETE)

    fun loseContext(reason: CliCarryIssue) {
        if (loss == null) loss = reason
        access = null
    }

    fun connected(checked: CliHistoryAccess?) {
        if (loss != null) return
        if (checked == null || access != null && access != checked || access == null && source.history.isNotEmpty()) {
            loseContext(CliCarryIssue.ACCESS)
        } else {
            access = checked
            awaitingAccess = false
        }
    }

    fun checkAccess(checked: CliHistoryAccess?): Boolean {
        if (access == null || access == checked) return false
        invalidateAccess()
        return true
    }

    // 只撤销携带原文的申请，不能替用户改为另开对话。迟到的核验不得影响新请求。
    fun invalidateAccess(request: Request? = null) {
        if (request != null && (pending !== request || !request.keep || request.marker != source.marker)) return
        loseContext(CliCarryIssue.ACCESS)
        if (pending?.keep == true) fail(CliHistoryAccess.CHANGED)
    }

    fun inheritFirstUse(parent: CliModelSwitch) {
        firstUse = parent.firstUse
    }

    fun authorized() { firstUse = null }

    /** 已归档但尚未重连时只能原样保存，仍须在真实连接上再次核对权限。 */
    fun archiveAccess(): CliHistoryAccess? {
        val known = access ?: return null
        val choice = pinned?.pick ?: return null
        if (loss != null || known.program != source.program || source.activeModel != choice.model ||
            !known.matchesRoute(source.route, source.archiveSession, choice, firstUse) ||
            source.history.isEmpty() || source.history.size % 2 != 0 || source.loading || source.running ||
            source.error.isNotEmpty() || source.channelIssue.isNotEmpty() || blocked || source.stream.isNotEmpty() ||
            source.live && carryRevision.isEmpty()) return null
        return known
    }

    val archiveIssue get() = loss ?: if (access == null) CliCarryIssue.ACCESS else CliCarryIssue.INCOMPLETE
    val archiveLength get() = characters

    // 只供已校验归档的读取器调用。恢复时没有活动连接，不能生成可用于换模的票据。
    fun restorePlain(verified: CliHistoryAccess, size: Int) {
        check(!source.live && !source.running && !blocked && size in 1..MAX_TEXT)
        loss = null
        access = verified
        awaitingAccess = true
        characters = size
    }

    // 与 AgentArchive.transcript 的重连预算一致。任何摘要、工具或历史裁剪都不冒充完整对话。
    fun record(row: Frame, seq: Int) {
        if (loss != null) return
        val text = row["text"] as? String
        when {
            "steps" in row || "call" in row -> loseContext(CliCarryIssue.TOOLS)
            seq > AgentArchive.HISTORY_LIMIT -> loseContext(CliCarryIssue.LIMIT)
            text.isNullOrBlank() || row.keys.any { it !in plain } ||
                (row["user"] == true) != (seq % 2 == 1) -> loseContext()
            text.length > MAX_TEXT - characters -> loseContext(CliCarryIssue.LIMIT)
            else -> characters += text.length
        }
    }

    val carryRevision: String get() {
        val binding = source.channel ?: return ""
        val known = access
        // 旧版 DSH 登录按供应商共用同一个标识，无法据此证明前后是同一位用户。
        if (binding.account && !binding.hosted) return ""
        return binding.revision.takeIf {
            loss == null && !awaitingAccess && source.live && !source.loading && source.channelIssue.isEmpty() &&
                source.error.isEmpty() && binding.model == source.activeModel &&
                (known == null || known.id == binding.id && known.revision == binding.revision && known.program == binding.agent) &&
                (source.running || source.history.size % 2 == 0) &&
                characters + source.stream.length <= MAX_TEXT
        }.orEmpty()
    }

    val carryIssue: String get() {
        if (carryRevision.isNotEmpty()) return ""
        return when {
            source.channelIssue.isNotEmpty() -> CliCarryIssue.ACCESS
            loss != null -> checkNotNull(loss)
            !source.live || source.loading -> CliCarryIssue.DISCONNECTED
            awaitingAccess || source.channel == null || source.channel?.needsLocalDsh == true -> CliCarryIssue.ACCESS
            characters + source.stream.length > MAX_TEXT -> CliCarryIssue.LIMIT
            else -> CliCarryIssue.INCOMPLETE
        }.text
    }

    private fun canCarry(selection: CliSelection): Boolean {
        val pick = selection.pick ?: return false
        val channel = source.channel ?: return false
        return pick.id == channel.id && pick.revision.isNotBlank() && pick.revision == carryRevision &&
            channel.agent == source.program && channel.model != pick.model
    }

    fun frame(): Frame? = if (!blocked) null else mapOf(
        "ticket" to queueId, "issue" to problem, "keep" to (pending?.keep == true),
        "model" to pending?.selection?.pick?.model.orEmpty(), "channel" to pending?.label.orEmpty()
    )

    fun checkSend(expected: String) {
        check(ticket == expected && !blocked && source.live && !source.running && !source.loading)
    }

    fun begin(expected: String, selection: CliSelection, keep: Boolean): Request {
        val finishedHere = keep && expected.isNotEmpty() && completedTicket == expected
        check((ticket == expected || finishedHere) && pending == null && !source.loading)
        check(!source.running || source.live)
        check(!keep || canCarry(selection))
        completed = null
        epoch = UUID.randomUUID().toString()
        queueId = UUID.randomUUID().toString()
        problem = ""
        return Request(selection, keep, source.marker, access).also { pending = it }
    }

    fun cancel(id: String) {
        check(blocked && queueId == id)
        reset()
    }

    private fun reset() {
        pending = null
        problem = ""
        queueId = ""
        epoch = UUID.randomUUID().toString()
    }

    fun leave() {
        completed = null
        epoch = UUID.randomUUID().toString()
        fail("会话已变化，未切换模型")
    }

    fun fail(reason: String) {
        if (pending == null) return
        reset()
        problem = reason
        queueId = UUID.randomUUID().toString()
    }

    // 确认之后才出现工具、超长回复等情况，保留旧会话并重新询问，不擅自将原地切换改成另开会话。
    fun consume(request: Request): Boolean {
        check(pending === request && !source.running && !source.loading && source.marker == request.marker)
        if (request.keep && (!canCarry(request.selection) || source.history.size % 2 != 0 ||
                source.stream.isNotEmpty() || source.history.any { row -> row.keys.any { it !in plain } })) {
            fail("无法带入完整记录，请重新选模并新建对话")
            return false
        }
        reset()
        return true
    }

    /** 旧进程停止后才允许替换。厂商会话、推理和工具的恢复标识不跨模型复用。 */
    fun pin(selection: CliSelection) {
        check(!source.live && !source.running && !source.loading && !blocked)
        if (source.history.isNotEmpty()) access?.let {
            check(it.matches(selection.pick))
            firstUse = it
        }
        source.continuation = ""
        source.route = "pending"
        source.activeModel = selection.pick?.model.orEmpty()
        pinned = selection
    }

    // 只在加密归档内保存当前选择。预约跨进程后只保留阻止误发的提示，绝不自动应用或补发。
    fun restore(obj: JSONObject) {
        val reason = if (obj.opt("deliveryVersion") == 2)
            CliCarryIssue.entries.firstOrNull { it.name == obj.opt("carryIssue") } ?: CliCarryIssue.INCOMPLETE
            else CliCarryIssue.LEGACY
        loseContext(reason)
        if (obj.optBoolean("modelPending")) {
            problem = "上次切换中断，请重新选择模型"
            queueId = UUID.randomUUID().toString()
        }
        if (!obj.has("modelPin")) {
            if (obj.has("carryEditRevision")) source.route = "invalid"
            return
        }
        val data = obj.optJSONObject("modelPin")
        pinned = runCatching {
            checkNotNull(data)
            if (data.length() == 1 && data.opt("personal") == true) CliSelection.personal()
            else {
                val id = data.opt("id") as String
                val revision = data.opt("revision") as String
                val model = data.opt("model") as String
                check(data.length() == 3 && id.isNotBlank() && revision.isNotBlank() && ChannelAccess.valid(model))
                CliSelection.launched(AgentModelChoice(id, revision, model))
            }
        }.getOrNull()
        if (obj.has("carryEditRevision")) {
            val pick = pinned?.pick
            val edit = obj.opt("carryEditRevision") as? String
            if (pick == null || edit.isNullOrBlank() || obj.opt("deliveryVersion") != 2) pinned = null
            else firstUse = CliHistoryAccess(pick.id, pick.revision, edit, source.program)
        }
        if (pinned == null) source.route = "invalid"
    }

    companion object {
        const val MAX_TEXT = 30000
        private val plain = setOf("seq", "user", "text", "time")
        fun encode(selection: CliSelection): JSONObject = selection.pick?.let {
            JSONObject().put("id", it.id).put("revision", it.revision).put("model", it.model)
        } ?: JSONObject().put("personal", true)
    }
}
