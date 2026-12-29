// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import org.json.JSONObject

/** 只有可信适配器上报的审批状态能接受操作。历史里的审批文本只是记录。 */
internal class DesktopEvent(
    val seq: Long, val id: String, val task: String, val at: Long, val type: String, val text: String, val note: String,
) {
    override fun toString() = "DesktopEvent(seq=$seq,type=$type)"

    fun frame(): DesktopFrame = mapOf(
        "id" to id, "task" to task, "seq" to seq, "at" to at, "type" to type, "text" to text, "note" to note,
    )
}

internal class DesktopBatch(val events: List<DesktopEvent>, val latest: Long, val more: Boolean)

internal fun HostCredential.batch(
    session: DesktopSession, after: Long, result: JSONObject,
): DesktopBatch {
    val latest = result.number("latest")
    val raw = result.rows("events", 256)
    val more = result.flag("more")
    validHost(latest >= after + raw.size && (latest > after + raw.size) == more && (!more || raw.isNotEmpty()))
    val events = raw.mapIndexed { i, row ->
        validHost(row.number("v") == 1L && row.atom("hostId") == hostId &&
            row.atom("agentId") == session.agent && row.atom("sessionId") == session.id)
        val next = row.number("seq")
        validHost(next == after + i + 1)
        val data = row.optJSONObject("data") ?: throw HostFailure("protocol")
        val type = row.atom("type")
        val (text, note) = when (type) {
            "user", "delta" -> data.literal("text", 65536, lines = true) to ""
            "progress" -> data.literal("label", 256) to ""
            "tool", "tool.result" -> data.literal("name", 128) to data.atom("status")
            "file" -> data.literal("path", 1024) to data.atom("action")
            "question", "approval" -> data.literal("title", 256) to ""
            "approval.result" -> "" to data.atom("decision").also { validHost(it == "allow" || it == "deny") }
            "error" -> desktopProblem(data.atom("code")) to ""
            "cancelled", "complete" -> "" to ""
            else -> throw HostFailure("protocol")
        }
        DesktopEvent(next, row.atom("id"), row.atom("taskId"), row.number("at"), type, text, note)
    }
    validHost(events.distinctBy { it.id }.size == events.size)
    return DesktopBatch(events, latest, more)
}

/**
 * 只保留一个前台窗口。切换后按真实序号补齐，完整历史以电脑为准。
 * 每次传输有固定上限；查看上一页时继续收取新事件，阅读位置留在原序号。
 */
internal class DesktopTimeline(val sessionId: String, floor: Long) {
    private val seen = HashSet<String>()
    private val items = ArrayDeque<DesktopEvent>()
    var seq = floor
        private set
    private var end: Long? = null
    private var beginning = floor
    private var chars = 0
    var stale = floor > 0L
        private set
    var latest = floor
        private set

    fun accept(page: DesktopBatch) {
        validHost(page.latest >= latest && page.events.size <= 256)
        if (page.events.isEmpty()) {
            validHost(page.latest == seq)
            return
        }
        validHost(page.events.first().seq == seq + 1 && page.events.none { it.id in seen })
        // 先核对整页再提交水位，坏数据不应让客户端跨过中间的一条消息。
        for (event in page.events) {
            items.addLast(event)
            seen += event.id
            chars += event.text.length
        }
        latest = page.latest
        seq = page.events.last().seq
        while (items.size > 4096 || chars > 2 * 1024 * 1024) {
            val old = items.removeFirst()
            seen -= old.id
            chars -= old.text.length
            beginning = old.seq
            stale = true
            if ((end ?: Long.MAX_VALUE) <= beginning) end = null
        }
    }

    fun older(first: Long) {
        check(first > beginning + 1 && first <= seq && first == visible().firstOrNull()?.seq)
        end = first - 1
    }

    fun newest() { end = null }

    // 同步水位可能已经到尾部，但用户还停在旧页。处理当前任务前需同时核对显示范围。
    val showingLatest get() = end == null && seq == latest

    private fun visible(): List<DesktopEvent> {
        val last = ((end ?: seq) - beginning).toInt().coerceIn(0, items.size)
        var start = last
        var size = 0
        while (start > 0 && last - start < 180) {
            val event = items[start - 1]
            if (size + event.text.length > 96 * 1024) break
            size += event.text.length
            start--
        }
        return items.subList(start, last)
    }

    fun frame(): DesktopFrame {
        val window = visible()
        val first = window.firstOrNull()?.seq ?: beginning + 1
        return mapOf(
            "events" to window.map { it.frame() }, "first" to first, "last" to (window.lastOrNull()?.seq ?: beginning),
            "seq" to seq, "older" to (first > beginning + 1), "latest" to (end == null), "trimmed" to stale,
        )
    }
}
