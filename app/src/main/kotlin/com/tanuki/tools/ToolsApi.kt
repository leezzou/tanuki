package com.tanuki.tools

import com.tanuki.web.DshApiProtocol
import com.tanuki.web.DshComposerProtocol
import com.tanuki.web.DshOutgoingPart
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 只有授权方可以执行实际投递。主会话与可续聊子会话分别核对，未授权的输入留在弹窗。 */
internal typealias TeamPromptGrant = suspend (String, String?, suspend () -> Unit) -> Boolean
internal class TeamPromptDenied(val child: Boolean) : IllegalStateException()

/** 仅开放本页实际使用的官方方法。参数来源为受信任的 Flutter 页面，不接受任意 RPC 名称。 */
internal class ToolsApi(private val call: suspend (String, JSONObject) -> Any?) {
    private fun agent(session: String) = JSONObject().put("agentId", session)
    private fun target(session: String, id: String) = agent(session).put("id", terminalId(id))

    suspend fun terminals(session: String): List<Map<String, Any?>> {
        val items = call("terminal/list", JSONObject().put("sessionId", session)) as JSONArray
        return items.objects().map(::terminalInfo)
    }

    suspend fun create(session: String, cols: Int, rows: Int): Map<String, Any?> {
        val request = dimensions(cols, rows).put("id", UUID.randomUUID().toString())
        val info = call("terminal/create", agent(session).put("request", request)) as JSONObject
        check(info.getString("id") == request.getString("id"))
        return terminalInfo(info)
    }

    suspend fun close(session: String, id: String) {
        call("terminal/close", target(session, id))
    }

    suspend fun rename(session: String, id: String, title: String) {
        require(title.isNotBlank() && title.length <= 120 && !title.any(Char::isISOControl))
        call("terminal/rename", target(session, id).put("title", title))
    }

    private suspend fun projections(session: String): JSONObject {
        val args = JSONObject().put("request", JSONObject().put("sessionId", session))
        return call("session/projections", args) as JSONObject
    }

    private fun teamMode(board: JSONObject?): Boolean? {
        if (board == null || board.has("failure")) return null
        return board.opt("enabled") as? Boolean
    }

    /** 仅在主对话的任务板状态没有变化时提交。断线或缺少回执时不自行重发。 */
    suspend fun setTeamMode(session: String, previous: Boolean): Map<String, Any> {
        require(DshComposerProtocol.validSessionId(session))
        val before = projections(session)
        check(before.optString("kind") == "sequenced")
        check(teamMode(before.getJSONObject("values").optJSONObject("agentTeam")) == previous)
        call("agentTeams/setEnabled", agent(session).put("enabled", !previous))
        val updated = team(session)
        check(updated["teamAvailable"] == true && updated["teamEnabled"] == !previous)
        return updated
    }

    /** 以父会话的直接子项为权威；不同插件、历史版本可能只有成员或只有子代理目录。 */
    suspend fun team(session: String): Map<String, Any> {
        val snapshot = projections(session)
        check(snapshot.optString("kind") == "sequenced")
        val values = snapshot.getJSONObject("values")
        val board = values.optJSONObject("agentTeam")
        val catalog = values.optJSONArray("subagentCatalog").objects().associateBy { it.getString("id") }
        val ids = catalog.keys
        val sessions = if (ids.isEmpty()) emptyMap() else {
            val response = call("session/list", JSONObject().put("_request", JSONObject())) as JSONObject
            response.optJSONArray("items").objects().filter { it.optString("parentSessionId") == session }
                .associateBy { it.getString("sessionId") }
        }
        val children = ids.filter { it != session && DshComposerProtocol.validSessionId(it) }.map { id ->
            val child = catalog.getValue(id)
            val info = sessions[id]
            mapOf(
                "id" to id,
                "name" to child.optString("name").ifBlank { child.optString("label").ifBlank { id.take(12) } }.take(200),
                "mode" to child.optString("mode", "unknown"),
                "running" to info?.optBoolean("running"),
            )
        }
        val tasks = board?.optJSONArray("tasks").objects().map {
            mapOf(
                "id" to it.getString("id"),
                "subject" to it.optString("subject").take(500),
                "description" to it.optString("description").take(4000),
                "owner" to it.optString("ownerName"),
                "status" to it.optString("status"),
                "ready" to it.optBoolean("ready"),
                "blocked" to (it.optJSONArray("blockedBy")?.length() ?: 0),
            )
        }
        return mapOf(
            "members" to children, "tasks" to tasks,
            "teamAvailable" to (teamMode(board) != null), "teamEnabled" to (board?.opt("enabled") == true),
            "incomplete" to (board?.has("failure") == true),
        )
    }

    /** 子代理的历史必须带上父子地址；不能用普通 session 地址冒充。 */
    suspend fun history(session: String, child: String, mode: String): List<Map<String, String>> {
        require(mode in setOf("continuable", "one-shot", "unknown"))
        require(DshComposerProtocol.validSessionId(child) && child != session)
        val cut = projections(child)
        check(cut.optString("kind") == "sequenced")
        val latest = cut.getLong("asOfSeq")
        if (latest < 0) return emptyList()
        val address = JSONObject().put("parentSessionId", session).put("childSessionId", child)
            .put("mode", mode).put("kind", "subagent")
        val request = JSONObject().put("address", address).put("throughSeq", latest).put("maxMessages", 30)
        val page = call("session/page", JSONObject().put("request", request)) as JSONObject
        return DshApiProtocol.parseRecords(page.getJSONArray("records")).map {
            mapOf("role" to it.role.name, "text" to it.text)
        }
    }

    /** 新版写接口仅收子会话 ID，操作前必须先用当前父会话的投影核对归属和模式。 */
    private suspend fun childTarget(session: String, child: String): JSONObject {
        require(DshComposerProtocol.validSessionId(child) && child != session)
        val current = projections(session)
        check(current.optString("kind") == "sequenced")
        val values = current.getJSONObject("values")
        check(!current.has("sessionId") || current.opt("sessionId") == session)
        check(!values.has("sessionId") || values.opt("sessionId") == session)
        val catalog = values.optJSONArray("subagentCatalog").objects()
        check(catalog.singleOrNull { it.opt("id") == child }?.opt("mode") == "continuable") {
            "当前会话没有这个可继续对话的子代理"
        }
        return JSONObject().put("childSessionId", child)
    }

    suspend fun interrupt(session: String, child: String) {
        val receipt = call("subagents/interruptByUser", childTarget(session, child)) as JSONObject
        check(receipt.optBoolean("accepted"))
    }

    /** 只有主会话的真实 inbox 接受请求才返回；是否新建成员由官方 Agent 工具与用户审批决定。 */
    suspend fun prompt(session: String, child: String?, delivery: String, text: String, grant: TeamPromptGrant) {
        require(delivery in setOf("queue", "steer") && text.isNotBlank() && text.length <= 16000)
        val requestId = UUID.randomUUID().toString()
        val part = DshOutgoingPart.Text(text)
        // 先校验父子归属，避免向与本页无关的会话查询模型。最终写入仍受主机与页面身份检查。
        val target = child?.let { childTarget(session, it) }
        val accepted = grant(session, child) {
            if (target == null) {
                val args = DshComposerProtocol.promptArgs(requestId, session, delivery, listOf(part), null)
                val receipt = call("session/prompt", args) as JSONObject
                check(receipt.optBoolean("accepted"))
            } else {
                val request = target.put("delivery", delivery)
                    .put("requestId", requestId).put("content", JSONArray().put(part.toJson()))
                val receipt = call("subagents/prompt", JSONObject().put("request", request)) as JSONObject
                check(receipt.getString("messageId").isNotBlank())
            }
        }
        if (!accepted) throw TeamPromptDenied(child != null)
    }
}

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else List(length()) { getJSONObject(it) }

internal fun terminalId(id: String) = id.also { require(it.matches(Regex("[A-Za-z0-9_-]{1,128}"))) }

internal fun dimensions(cols: Int, rows: Int): JSONObject = JSONObject()
    .put("cols", cols.coerceIn(2, 500)).put("rows", rows.coerceIn(1, 200))

internal fun terminalInfo(info: JSONObject): Map<String, Any?> = mapOf(
    "id" to terminalId(info.getString("id")), "title" to info.optString("title").take(120),
    "state" to info.getString("state"), "cwd" to info.optString("cwd").take(512),
    "cols" to info.getInt("cols"), "rows" to info.getInt("rows"),
    "exitCode" to if (info.isNull("exitCode")) null else info.optInt("exitCode")
)
