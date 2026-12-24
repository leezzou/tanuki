package com.tanuki.web

import org.json.JSONArray
import org.json.JSONObject

/** 在线提问严格使用原始字段。旧版展示卡可以容忍缺项，但向主机回答时不补造题号或选项。 */
@ConsistentCopyVisibility
data class DshUserChoice internal constructor(val label: String, val description: String, val action: String)
@ConsistentCopyVisibility
data class DshUserItem internal constructor(
    val id: String, val title: String, val header: String, val detail: String,
    val intent: String, val multiple: Boolean, val choices: List<DshUserChoice>,
)
class DshUserAnswer internal constructor(internal val answers: JSONArray?) {
    internal fun outcome(): JSONObject = if (answers == null) {
        JSONObject().put("kind", "rejected").put("error", JSONObject()
            .put("name", "UserQuestionError").put("message", "declined"))
    } else {
        JSONObject().put("kind", "result").put("value", JSONObject().put("answers", answers))
    }
}

@ConsistentCopyVisibility
data class DshUserRequest internal constructor(
    val session: String, val event: String?, val call: String?, val items: List<DshUserItem>,
    val timed: Boolean = false,
) {
    val continued get() = event == null

    // 不传输会话外的主机事件标识或原始请求。选择索引只在当前已展示的题目内有效。
    internal fun view() = items.map { item ->
        mapOf(
            "title" to item.title, "header" to item.header, "detail" to item.detail, "intent" to item.intent,
            "type" to when { item.choices.isEmpty() -> "text"; item.multiple -> "multi"; else -> "single" },
            "choices" to item.choices.map {
                mapOf("label" to it.label, "description" to it.description, "action" to it.action)
            },
        )
    }

    internal fun answer(batch: List<*>, decline: Boolean, confirmed: Boolean): DshUserAnswer {
        if (decline) {
            require(confirmed && !continued && batch.isEmpty())
            return DshUserAnswer(null)
        }
        require(batch.size == items.size)
        val answers = JSONArray()
        items.forEachIndexed { index, item ->
            require(item.intent.isEmpty() || confirmed)
            val row = batch[index] as? Map<*, *> ?: throw IllegalArgumentException()
            val checked = row["checked"] as? List<*> ?: throw IllegalArgumentException()
            val raw = row["custom"] as? String ?: throw IllegalArgumentException()
            require(raw.length <= 8192 && '\u0000' !in raw && checked.size <= item.choices.size)
            val custom = raw.trim()
            val indices = checked.map { it as? Int ?: throw IllegalArgumentException() }
            require(indices.all { it in item.choices.indices } && indices.toSet().size == indices.size)
            // 只有多题普通问答允许显式跳过某一题。空白输入本身永远不代表同意或跳过。
            val skipped = if (row.containsKey("skipped")) row["skipped"] as? Boolean
                ?: throw IllegalArgumentException() else false
            if (skipped) {
                require(items.size > 1 && items.all { it.intent.isEmpty() })
                require(indices.isEmpty() && raw.isEmpty())
            } else require(indices.isNotEmpty() || custom.isNotBlank())
            require(item.multiple || (indices.size <= 1 && (custom.isEmpty() || indices.isEmpty())))
            require(item.intent != "approval" || custom.isEmpty())
            val selected = JSONArray()
            indices.sorted().forEach { selected.put(item.choices[it].label) }
            val answer = JSONObject().put("id", item.id).put("selected", selected)
            if (custom.isNotEmpty()) answer.put("custom", custom)
            answers.put(answer)
        }
        return DshUserAnswer(answers)
    }
}

internal object DshUserQuestions {
    private fun id(value: Any?) = (value as? String)?.takeIf { DshApprovalProtocol.safeId(it, 128) }

    fun live(event: String, value: JSONObject): DshUserRequest? {
        val session = id(value.opt("agentId"))?.takeIf(DshComposerProtocol::validSessionId) ?: return null
        val request = value.optJSONObject("request") ?: return null
        val call = if (request.has("wait")) {
            val wait = request.optJSONObject("wait") ?: return null
            if (wait.has("timed") && wait.opt("timed") !is Boolean) return null
            id(wait.opt("callId")) ?: return null
        } else null
        return parse(session, event, call, request)
    }

    /** 主机发布的是已超时并继续执行的普通问题。计划和授权不能通过这个路径补答。 */
    fun continued(session: String, snapshot: JSONObject): List<DshUserRequest> {
        if (!DshComposerProtocol.validSessionId(session) || snapshot.opt("kind") != "sequenced") return emptyList()
        val view = snapshot.optJSONObject("values")?.optJSONObject("userQuestions") ?: return emptyList()
        if (view.has("failure")) return emptyList()
        val active = view.optJSONArray("active") ?: return emptyList()
        if (active.length() > 128) return emptyList()
        val calls = HashSet<String>()
        val results = ArrayList<DshUserRequest>()
        for (index in 0 until active.length()) {
            val item = active.optJSONObject(index) ?: return emptyList()
            val call = id(item.opt("callId")) ?: return emptyList()
            if (!calls.add(call)) return emptyList()
            if (item.opt("state") == "continued") {
                parse(session, null, call, item)?.let { results.add(it) }
            }
        }
        return results
    }

    /** 工具调用使用下划线字段，在线问答事件使用驼峰字段。历史只展示普通问题。 */
    internal fun history(args: JSONObject): List<DshUserItem>? {
        val questions = args.optJSONArray("questions") ?: return null
        if (questions.length() !in 1..16) return null
        for (index in 0 until questions.length()) {
            val row = questions.optJSONObject(index) ?: return null
            if (row.has("intent") || row.has("multiSelect")) return null
            if (row.has("multi_select")) row.put("multiSelect", row.opt("multi_select") as? Boolean ?: return null)
        }
        return parse("", null, null, args)?.items
    }

    private fun parse(session: String, event: String?, call: String?, request: JSONObject): DshUserRequest? {
        val array = request.optJSONArray("questions") ?: return null
        if (array.length() !in 1..16) return null
        return try {
            val items = (0 until array.length()).map { index ->
                val row = array.optJSONObject(index) ?: return null
                parseItem(row)
            }
            require(items.distinctBy { it.id }.size == items.size)
            require(items.sumOf { it.title.length + it.header.length + it.detail.length +
                it.choices.sumOf { choice -> choice.label.length + choice.description.length } } <= 100_000)
            if (items.any { it.intent.isNotEmpty() }) require(event != null && call == null)
            if (items.any { it.intent == "approval" }) require(items.size == 1)
            val timed = event != null && request.optJSONObject("wait")?.opt("timed") == true
            DshUserRequest(session, event, call, items, timed)
        } catch (_: IllegalArgumentException) { null }
    }

    private fun parseItem(row: JSONObject): DshUserItem {
        val id = row.text("id", 256, required = true)
        val title = row.text("question", 4096, required = true)
        val header = row.text("header", 256)
        val detail = row.text("detail", 65_536)
        val multiple = if (!row.has("multiSelect")) false else row.opt("multiSelect") as? Boolean
            ?: throw IllegalArgumentException()
        val options = if (!row.has("options")) JSONArray() else requireNotNull(row.optJSONArray("options"))
        require(options.length() <= 32)
        val intent = if (row.has("intent")) requireNotNull(row.optJSONObject("intent")) else null
        val kind = intent?.text("kind", 32, required = true).orEmpty()
        val actions = HashMap<String, String>()
        if (intent != null) {
            require(kind in setOf("approval", "plan-review") && detail.isNotBlank() && !multiple)
            actions[intent.text("approve", 512, required = true)] = "approve"
            if (kind == "approval") {
                actions[intent.text("reject", 512, required = true)] = "reject"
                if (intent.has("remember")) {
                    val memory = requireNotNull(intent.optJSONObject("remember"))
                    actions[memory.text("approve", 512, required = true)] = "rememberApprove"
                    actions[memory.text("reject", 512, required = true)] = "rememberReject"
                }
                require(actions.size == (if (intent.has("remember")) 4 else 2))
                require(options.length() == actions.size)
            }
        }
        val choices = (0 until options.length()).map { index ->
            val option = requireNotNull(options.optJSONObject(index))
            val label = option.text("label", 512, required = true)
            DshUserChoice(label, option.text("description", 4096), actions[label].orEmpty())
        }
        require(choices.distinctBy { it.label.trim() }.size == choices.size)
        require(actions.keys.all { key -> choices.any { it.label == key } })
        return DshUserItem(id, title, header, detail, kind, multiple, choices)
    }

    private fun JSONObject.text(key: String, limit: Int, required: Boolean = false): String {
        if (!has(key) && !required) return ""
        val text = opt(key) as? String ?: throw IllegalArgumentException()
        require(text.length <= limit && (!required || text.isNotBlank()))
        require(text.none { it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' ||
            (it.isISOControl() && it !in "\n\r\t") })
        return text
    }
}
