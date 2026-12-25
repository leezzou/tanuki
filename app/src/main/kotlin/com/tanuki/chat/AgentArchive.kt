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
                loading = false
                draft = obj.optString("draft")
                lastUsed = obj.optLong("lastUsed")
                continuation = obj.optString("sessionId")
                route = obj.optString("route")
                activeModel = obj.optString("model")
                obj.getJSONArray("history").objects().forEach(::restoreMessage)
                title = obj.getString("title")
                running = false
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
        val session = thread.continuation
        val route = thread.route
        val model = thread.activeModel
        return {
            val rows = transcript(history, 262144, archive = true)
            val value = JSONObject().put("scope", prefix).put("id", id).put("title", name)
                .put("program", program).put("draft", draft).put("sessionId", session).put("lastUsed", lastUsed)
                .put("route", route).put("model", model).put("history", rows)
            vault.put(prefix + id, value.toString())
            files.names(prefix).drop(40).forEach(vault::remove)
        }
    }
    fun delete(id: String) = vault.remove(prefix + id)

    companion object {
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
