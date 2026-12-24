package com.tanuki.chat

import com.tanuki.ui.*
import com.tanuki.web.*

/** 投影仅包含展示字段，不序列化附件原文、连接信息或 RPC 对象。 */
internal fun chatHistory(
    state: DshNativeState, settled: SettledQuestions = SettledQuestions(),
): List<Frame> {
    val tools = state.tools.sortedBy { it.seq }.iterator()
    var step = if (tools.hasNext()) tools.next() else null
    val rows = ArrayList<Frame>()
    fun steps(until: Int?) {
        val initial = step ?: return
        val first = initial.seq
        val group = ArrayList<Frame>()
        val receipts = ArrayList<Frame>()
        while (true) {
            val t = step ?: break
            if (until != null && t.seq > until) break
            receipts.addAll(t.questionReceipts(state.selectedId, settled))
            group += mapOf(
                "name" to t.name, "status" to t.status.name, "command" to t.command,
                "args" to t.arguments, "error" to t.error, "output" to t.output,
                "cut" to t.outputTruncated, "ms" to t.durationMs,
                "diffs" to t.diffs.map { mapOf("path" to it.path, "old" to it.oldText, "new" to it.newText) }
            )
            step = if (tools.hasNext()) tools.next() else null
        }
        if (group.isNotEmpty()) rows += buildMap<String, Any?> {
            put("seq", first)
            put("steps", group)
            put("stepKey", initial.callSeq)
            if (receipts.isNotEmpty()) put("receipts", receipts)
        }
    }
    state.messages.sortedBy { if (it.pending) Int.MAX_VALUE else it.seq }.forEach {
        steps(if (it.pending) null else it.seq)
        rows += buildMap<String, Any?> {
            put("seq", it.seq)
            put("text", it.text)
            put("user", it.role == DshMessageRole.USER)
            if (it.time > 0 && !it.pending) put("time", it.time)
            if (it.partial) put("partial", true)
            if (!it.textOnly) put("textOnly", false)
            it.usage?.let { data -> put("usage", data) }
        }
    }
    steps(null)
    return rows
}

private fun DshComposerState.hints(): List<Frame> {
    val query = mentionQuery
    if (query != null) return mentionCandidates.take(12).map {
        mapOf("name" to it.title, "detail" to it.subtitle, "value" to (it.insertion + " "),
            "from" to query.start, "to" to query.end)
    }
    return commandCandidates.take(12).map {
        mapOf("name" to ("/" + it.name), "detail" to it.description, "value" to ("/" + it.name + " "),
            "from" to 0, "to" to text.takeWhile { c -> !c.isWhitespace() }.length)
    }
}

internal fun dshFrame(s: DshNativeState, composer: DshComposerState, approval: DshApprovalState,
                      history: List<Frame>): Frame {
    // 切换和草稿绑定由不同的状态流提交，交界帧不能显示上个会话的草稿。
    val c = composer.takeIf { it.sessionId == s.selectedId } ?: DshComposerState()
    return mapOf(
        "id" to s.selectedId.orEmpty(), "title" to s.selectedSession?.displayTitle,
        "cwd" to s.selectedSession?.cwd, "agent" to "DSH", "cli" to false,
        "loading" to s.loading, "live" to s.live, "creating" to s.creating,
        "error" to (s.unavailableReason ?: s.error ?: s.liveError ?: s.olderError),
        "older" to s.hasMore, "loadingOlder" to s.loadingOlder,
        "running" to (s.running || c.generationRunning), "sending" to (s.sending || c.sending),
        "stopping" to (s.stopping || c.stopping), "attempt" to c.sendAttempt, "sendFailed" to c.sendFailed,
        "stream" to s.streamingText, "thinking" to s.thinking, "history" to history,
        "draftReady" to (s.selectedId != null && composer.sessionId == s.selectedId),
        "draft" to c.text, "edit" to c.inputRevision, "hints" to c.hints(),
        "approval" to DshApprovalEntry.of(approval, s.selectedId).label,
        "todo" to listOfNotNull(s.goal?.summary, s.todos?.summary).joinToString(" · "),
        "goal" to s.goal?.oneLineSummary.orEmpty(), "goalStatus" to s.goal?.statusLabel.orEmpty(),
        "goalDetail" to s.goal?.detail.orEmpty(),
        "tasks" to s.todos?.items.orEmpty().map { mapOf("text" to it.oneLineText, "status" to it.status.name) },
        "attachments" to c.attachments.map {
            mapOf("id" to it.id, "name" to it.name, "failed" to (it.status == DshAttachmentStatus.FAILED))
        },
        "uploading" to c.uploadBusy, "composeError" to (c.error ?: c.mentionError ?: s.sendError ?: s.actionError),
        "notice" to (c.notice ?: s.notice?.takeUnless { it == "已创建并进入新对话" })
    )
}

/** 高频输出只发变化的字段。会话切换后发送完整快照，包括相同的空草稿。 */
internal class ChatDeltas {
    private var previous: Frame? = null
    val initial get() = previous == null
    fun next(frame: Frame): Frame {
        val old = previous
        previous = frame
        if (old == null || old["id"] != frame["id"]) return frame
        return frame.filter { (key, value) ->
            old[key] != value || (key == "draft" && old["edit"] != frame["edit"])
        }
    }
}
