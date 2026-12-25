package com.tanuki.chat

import com.tanuki.runtime.*
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** 文件名不含主机或账号；加密内容也绑定主机身份和会话，避免跨主机恢复。 */
internal class AgentArchive(private val files: AgentFiles, private val vault: SecretVault, identity: String) {
    private val prefix = "threads_" + MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
        .joinToString("") { "%02x".format(it) } + "_"

    fun load(): List<AgentThread> = files.names(prefix).take(40).mapNotNull { file ->
        runCatching {
            val obj = JSONObject(checkNotNull(vault.get(file)))
            val id = obj.getString("id")
            require(file == prefix + id && obj.getString("scope") == prefix)
            AgentThread(AgentProgram.valueOf(obj.getString("program")), id).apply {
                lastUsed = obj.optLong("lastUsed")
                activeModel = obj.optString("model")
                restoreHistory(this, obj)
            }
        }.getOrNull()
    }

    /** 主线程只复制不可变消息的引用，截断、编码和写盘由串行后台任务处理。 */
    fun snapshot(thread: AgentThread): () -> Unit {
        val id = thread.id
        val name = thread.title
        val program = thread.program.name
        val history = thread.history.toList()
        val draft = thread.draft
        val lastUsed = thread.lastUsed
        val session = thread.archiveSession
        val route = thread.route
        val model = thread.activeModel
        return {
            val rows = transcript(history, 262144, archive = true)
            val value = JSONObject().put("scope", prefix).put("id", id).put("title", name)
                .put("program", program).put("draft", draft).put("sessionId", session).put("lastUsed", lastUsed)
                .put("route", route).put("model", model).put("history", rows).put("deliveryVersion", 1)
            vault.put(prefix + id, value.toString())
            files.names(prefix).drop(40).forEach(vault::remove)
        }
    }
    fun delete(id: String) = vault.remove(prefix + id)

    companion object {
        fun restoreHistory(thread: AgentThread, obj: JSONObject) {
            thread.loading = false
            thread.route = obj.optString("route")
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
            val result = ArrayList<JSONObject>()
            for (item in history.asReversed()) {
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
