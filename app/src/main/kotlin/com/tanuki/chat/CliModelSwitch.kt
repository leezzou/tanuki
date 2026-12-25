package com.tanuki.chat

import org.json.JSONObject
import java.util.UUID

/**
 * 对话内的选模只属于本会话。待切换项不保存凭据、不持有协程，更不保存要重发的消息。
 * 只在主线程推进。离开或重连后旧确认立即失效。仅同一授权、同一轮完整回复可在结束时继续确认。
 */
internal class CliModelSwitch(private val source: AgentThread) {
    class Request(val selection: CliSelection, val keep: Boolean, val marker: String) {
        var label = ""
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

    fun finishTurn(success: Boolean) {
        val before = ticket
        val normal = success && source.running && !blocked && source.latest.isNotBlank()
        source.running = false
        val binding = source.channel
        completed = if (normal && binding != null && carryRevision.isNotEmpty())
            Completed(before, ticket, binding, source.history.size) else null
    }

    // 仅记录实际连接对应的选择。新对话的默认渠道可以独立修改。
    var pinned: CliSelection? = null
    private var complete = true
    private var characters = 0

    fun loseContext() { complete = false }

    // 与 AgentArchive.transcript 的重连预算一致。任何摘要、工具或历史裁剪都不冒充完整对话。
    fun record(row: Frame, seq: Int) {
        if (!complete) return
        val text = row["text"] as? String
        if (text.isNullOrBlank() || seq > AgentArchive.HISTORY_LIMIT ||
            row.keys.any { it !in plain } || (row["user"] == true) != (seq % 2 == 1)) {
            loseContext()
            return
        }
        characters += text.length
        if (characters > MAX_TEXT) loseContext()
    }

    val carryRevision: String get() {
        val binding = source.channel ?: return ""
        // 旧版 DSH 登录按供应商共用同一个标识，无法据此证明前后是同一位用户。
        if (binding.account && !binding.hosted) return ""
        return binding.revision.takeIf {
            complete && source.live && !source.loading && source.channelIssue.isEmpty() &&
                source.error.isEmpty() && binding.model == source.activeModel &&
                (source.running || source.history.size % 2 == 0) &&
                characters + source.stream.length <= MAX_TEXT
        }.orEmpty()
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
        return Request(selection, keep, source.marker).also { pending = it }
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
        source.continuation = ""
        source.route = "pending"
        source.activeModel = selection.pick?.model.orEmpty()
        pinned = selection
    }

    // 只在加密归档内保存当前选择。预约跨进程后只保留阻止误发的提示，绝不自动应用或补发。
    fun restore(obj: JSONObject) {
        loseContext()
        if (obj.optBoolean("modelPending")) {
            problem = "上次切换中断，请重新选择模型"
            queueId = UUID.randomUUID().toString()
        }
        if (!obj.has("modelPin")) return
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
