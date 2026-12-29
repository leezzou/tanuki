package com.tanuki.chat

import com.tanuki.agents.CliSession
import com.tanuki.runtime.*
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** 文件名不含主机或账号；加密内容也绑定主机身份和会话，避免跨主机恢复。 */
internal class AgentArchive(private val names: (String) -> List<String>, private val vault: SecretVault, identity: String) {
    constructor(files: AgentFiles, vault: SecretVault, identity: String) : this(files::names, vault, identity)

    private val prefix = "threads_" + MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
        .joinToString("") { "%02x".format(it) } + "_"
    private val local = identity == "phone"

    fun load(): List<AgentThread> = names(prefix).take(40).mapNotNull { file ->
        runCatching {
            val obj = JSONObject(checkNotNull(vault.get(file)))
            val id = obj.getString("id")
            require(file == prefix + id && obj.getString("scope") == prefix)
            AgentThread(AgentProgram.valueOf(obj.getString("program")), id).apply {
                lastUsed = obj.optLong("lastUsed")
                activeModel = obj.optString("model")
                restoreHistory(this, obj)
                // 旧存档、无法识别的回执不影响会话本身恢复。
                teamReceipts.restore(obj.optJSONArray("teamTurns"))
                if (local) restorePlainHistory(this, obj)
            }
        }.getOrNull()
    }

    /** 主线程只复制不可变消息的引用，截断、编码和写盘由串行后台任务处理。 */
    fun snapshot(thread: AgentThread): () -> Unit {
        val id = thread.id
        val name = thread.title
        val program = thread.program.name
        val history = thread.history.toList()
        val teamTurns = thread.teamReceipts.snapshot()
        val draft = thread.draft
        val lastUsed = thread.lastUsed
        val session = thread.archiveSession
        val route = thread.route
        val customIdentity = thread.customIdentity
        val model = thread.activeModel
        val pinned = thread.models.pinned
        val modelPending = thread.models.blocked
        val access = if (local) thread.models.archiveAccess() else null
        val firstUse = thread.models.firstUse.takeIf { local }
        val characters = thread.models.archiveLength
        val issue = thread.models.archiveIssue
        return {
            val rows = transcript(history, 262144, archive = true)
            val value = JSONObject().put("scope", prefix).put("id", id).put("title", name)
                .put("program", program).put("draft", draft).put("sessionId", session).put("lastUsed", lastUsed)
                .put("route", route).put("model", model).put("history", rows).put("deliveryVersion", 2)
            if (teamTurns.isNotEmpty()) value.put("teamTurns", TeamReceipts.encode(teamTurns))
            if (customIdentity != null) value.put("customIdentity", customIdentity)
            if (pinned != null) value.put("modelPin", CliModelSwitch.encode(pinned))
            if (modelPending) value.put("modelPending", true)
            if (firstUse != null) value.put("carryEditRevision", firstUse.editRevision)
            // 清单和原记录一并写入已有的加密文件。只接受未丢弃任何行、字段或字符的快照。
            if (access != null && customIdentity == null && plainSize(history, rows) == characters) {
                value.put("plainHistory", JSONObject().put("rows", history.size).put("characters", characters).put("program", program)
                    .put("id", access.id).put("revision", access.revision).put("editRevision", access.editRevision))
            } else value.put("carryIssue", issue.name)
            vault.put(prefix + id, value.toString())
            names(prefix).drop(40).forEach(vault::remove)
        }
    }
    fun delete(id: String) = vault.remove(prefix + id)

    companion object {
        const val HISTORY_LIMIT = 250

        // 写入前检查原始记录，读取后再检查还原结果。工具、半轮、角色错位、历史裁剪均不能通过。
        private fun plainSize(history: List<Frame>, rows: JSONArray): Int? {
            if (history.size !in 2..HISTORY_LIMIT || history.size % 2 != 0 || rows.length() != history.size) return null
            var size = 0
            val encoder = Charsets.UTF_8.newEncoder()
            for ((index, message) in history.withIndex()) {
                val row = rows.optJSONObject(index) ?: return null
                val text = message["text"] as? String ?: return null
                val time = message["time"] as? Long ?: return null
                val stored = row.opt("time")
                val user = index % 2 == 0
                if (message["seq"] != index + 1 || message.size != (if (user) 4 else 3) ||
                    message["user"] != (if (user) true else null) || time <= 0 ||
                    text.isBlank() || text.length > CliModelSwitch.MAX_TEXT - size || !encoder.canEncode(text) ||
                    row.length() != 4 || row.opt("user") != user || row.opt("text") != text ||
                    row.opt("role") != (if (user) "user" else "assistant") ||
                    stored != time && (stored !is Int || stored.toLong() != time)) return null
                size += text.length
            }
            return size
        }

        private fun restorePlainHistory(thread: AgentThread, obj: JSONObject) {
            if (obj.opt("deliveryVersion") != 2 || obj.has("carryIssue") || obj.has("modelPending") ||
                obj.has("customIdentity") || thread.program == AgentProgram.CUSTOM ||
                obj.opt("id") != thread.id || obj.opt("program") != thread.program.name) return
            val marker = obj.optJSONObject("plainHistory") ?: return
            val pick = thread.models.pinned?.pick ?: return
            val edit = marker.opt("editRevision") as? String ?: return
            val known = CliHistoryAccess(pick.id, pick.revision, edit, thread.program)
            if (marker.length() != 6 || marker.opt("program") != thread.program.name ||
                edit.isBlank() || marker.opt("id") != pick.id ||
                marker.opt("revision") != pick.revision || obj.opt("model") != pick.model ||
                obj.opt("route") != thread.route || obj.opt("sessionId") != thread.continuation ||
                !known.matchesRoute(thread.route, thread.continuation, pick, thread.models.firstUse) ||
                marker.opt("rows") != thread.history.size) return
            val size = plainSize(thread.history, obj.getJSONArray("history")) ?: return
            if (marker.opt("characters") != size) return
            thread.models.restorePlain(known, size)
        }

        // 仅保存宿主定义的固定中文动作。原始工具名、参数、输出和调用标识都不进入步骤摘要。
        private val safeActions = setOf(
            CliSession.CODEX_COMMAND,
            "查询 Node.js 版本", "查询 Python 版本", "查询 Git 版本",
            "浏览器权限", "查看标签页", "读取页面", "截取页面", "打开网页", "新建标签页",
            "切换标签", "关闭标签", "点击页面控件", "填写页面内容", "滚动页面", "后退",
            "前进", "刷新页面", "查找页面内容", "缩放页面", "浏览共享目录", "查看文件信息",
            "读取共享文件", "请求读取屏幕", "请求点击控件", "查看 MCP 工具", "调用 MCP 工具",
            "查看技能", "读取技能", "浏览项目", "读取项目文件", "新建项目文件", "提议修改项目文件",
        )

        private fun action(value: Any?) = (value as? String)?.takeIf { it in safeActions } ?: "工具"

        // 旧进程无法续接半途的工具。未收到终态的步骤只能按中断展示。
        private fun terminal(value: Any?, name: Any?) = when (value as? String) {
            "NONZERO", "UNCONFIRMED" -> if (name == CliSession.CODEX_COMMAND) value else "CANCELLED"
            "SUCCESS" -> "SUCCESS"
            "FAILED" -> "FAILED"
            "DENIED" -> "DENIED"
            else -> "CANCELLED"
        }

        fun restoredStep(row: JSONObject) = mapOf(
            "name" to action(row.opt("step")),
            "status" to terminal(row.opt("status"), row.opt("step")),
        )

        fun restoreHistory(thread: AgentThread, obj: JSONObject) {
            thread.loading = false
            thread.route = obj.optString("route")
            // 旧版的自定义会话只允许交给最初的 PATH 程序。换脚本后仍保留原始历史供查看。
            if (thread.program == AgentProgram.CUSTOM) thread.customIdentity = obj.optString("customIdentity")
            thread.models.restore(obj)
            thread.draft = obj.optString("draft")
            val title = obj.getString("title")
            val rows = obj.getJSONArray("history").objects()
            val draft = thread.draft.trim()
            // 老版本在渠道检查前就追加提问。只折叠末尾与草稿完全相同、没有回复的重复项。
            val restored = if (!obj.has("deliveryVersion") && thread.route.startsWith("managed|") && draft.isNotEmpty()) {
                rows.dropLastWhile { it.optBoolean("user") && it.optString("text") == draft }
            } else rows
            // 折叠重复项后只续接已确认的文字，旧的厂商会话里可能还带着最后一问。
            thread.continuation = if (restored.size == rows.size) obj.optString("sessionId") else ""
            restored.forEach(thread::restoreMessage)
            thread.title = if (restored.isEmpty() && rows.isNotEmpty() && title == draft.lineSequence().first().take(60))
                thread.program.title else title
            thread.running = false
        }

        fun transcript(history: List<Frame>, budget: Int, archive: Boolean = false): JSONArray {
            var remaining = budget
            var stepSlots = HISTORY_LIMIT
            val result = ArrayList<JSONObject>()
            for (item in history.asReversed()) {
                // 模型重连和对话分支只消费正文，不携带本机工具进度，也不为其削减上下文。
                if ("steps" in item || "call" in item) {
                    // 工具卡附带的预览或审批字段不能冒充对话正文进入模型和归档。
                    if (!archive) continue
                    val step = (item["steps"] as? List<*>)?.singleOrNull() as? Map<*, *> ?: continue
                    if (stepSlots == 0) continue
                    stepSlots--
                    result += JSONObject().put("step", action(step["name"])).put("status", terminal(step["status"], step["name"]))
                    continue
                }
                val text = item["text"] as? String ?: continue
                if (text.length > remaining) break
                remaining -= text.length
                val user = item["user"] == true
                result += JSONObject().put("user", user).put("role", if (user) "user" else "assistant").put("text", text)
                    .also { json ->
                        (item["time"] as? Long)?.let { json.put("time", it) }
                        if (item["partial"] == true) json.put("partial", true)
                        if (archive && item["interrupted"] == true) json.put("interrupted", true)
                    }
            }
            return JSONArray(result.asReversed())
        }
    }
}
