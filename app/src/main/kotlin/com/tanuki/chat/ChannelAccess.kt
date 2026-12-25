package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import org.json.JSONArray
import org.json.JSONObject

/** enabled 控制整条渠道，visible 控制谁能选择，agents 和 choices 只记忆默认项。 */
internal object ChannelAccess {
    const val DSH = "DSH"
    const val DEEPSEEK = "deepseek-account"
    val agy = AgentProgram.ANTIGRAVITY.name
    val clients = AgentProgram.entries.map { it.name }
    val all = listOf(DSH) + clients
    private val defaults = all - agy
    val accounts = setOf(DEEPSEEK)
    private val modelId = Regex("[a-zA-Z0-9][a-zA-Z0-9_:./+@-]{0,179}")

    fun valid(model: String) = model.matches(modelId) && model.split('/').none { it.isEmpty() || it == "." || it == ".." }
    fun catalog(row: JSONObject): List<String> = row.optJSONArray("models")?.strings()
        ?: listOfNotNull(row.optString("model").takeIf(::valid))
    // 旧版“全部助手”和缺省可见范围均只覆盖原程序。新程序必须由用户单独授权。
    fun supportsAgy(row: JSONObject) = row.has("models") &&
        if (row.optBoolean("account")) row.isHosted() else row.optBoolean("noAuth") || row.has("apiKey")
    fun visible(row: JSONObject): List<String> {
        val declared = row.optJSONArray("visible")?.strings() ?: defaults
        return if (row.optBoolean("antigravity") && supportsAgy(row)) declared else declared - agy
    }
    fun enabled(row: JSONObject) = row.optBoolean("enabled", true)
    fun available(row: JSONObject) = !row.optBoolean("unverifiedDsh") && row.optBoolean("available", true) &&
        (!row.isHosted() || row.optBoolean("signedIn"))
    fun filter(row: JSONObject, agent: String): List<String> {
        if (agent !in all || agent !in visible(row)) return emptyList()
        val ids = catalog(row)
        val scope = row.optJSONObject("modelAccess")?.optJSONArray(agent)?.strings()?.toSet() ?: return ids
        return ids.filter { it in scope }
    }
    fun allowed(row: JSONObject, agent: String, model: String? = null): Boolean {
        if (!enabled(row) || !available(row) || agent !in all || agent !in visible(row)) return false
        if (!row.has("models") && row.optJSONObject("modelAccess")?.has(agent) != true) return model == null || valid(model)
        val choices = filter(row, agent)
        return if (model == null) choices.isNotEmpty() else model in choices
    }

    // 仅当本机 DSH 真正获准使用的模型集合变化时才重写其路由。
    fun dshScopeChanged(before: JSONObject, after: JSONObject): Boolean {
        fun offered(row: JSONObject) = if (allowed(row, DSH)) filter(row, DSH).toSet() else emptySet()
        return before.optBoolean("linked") && offered(before) != offered(after)
    }

    fun selected(row: JSONObject, agent: String): String {
        check(allowed(row,agent)) { "渠道已暂停、不可用或未对该助手开放" }
        val preferred = row.optJSONObject("choices")?.optString(agent).orEmpty()
        return listOf(preferred, row.optString("model")).firstOrNull { it.isNotEmpty() && allowed(row,agent,it) }
            ?: filter(row,agent).first()
    }

    private fun strings(value: Any?, max: Int): List<String> {
        require(value is List<*> && value.size <= max)
        return value.map { require(it is String); it.trim() }.distinct()
    }
    fun setModels(row: JSONObject, raw: Any?) {
        val ids = strings(raw, 1000)
        val key = row.optString("apiKey")
        fun clean(text: String) = key.isEmpty() || (text != key && (key.length < 8 || key !in text))
        require(ids.isNotEmpty() && row.getString("model") in ids && ids.all { valid(it) && clean(it) })
        require(clean(row.getString("name")) && clean(row.optString("baseUrl")))
        row.put("models", JSONArray(ids))
    }

    fun apply(row: JSONObject, values: Frame, old: JSONObject? = null) {
        val previous = old ?: row
        val on = if ("enabled" in values) requireNotNull(values["enabled"] as? Boolean) else enabled(previous)
        val visible = if ("visible" in values) strings(values["visible"], all.size) else visible(previous)
        require(visible.all { it in all })
        val policy = if ("modelAccess" in values) {
            val request = values["modelAccess"]
            require(request is Map<*, *> && request.size <= all.size)
            val ids = catalog(row).toSet()
            JSONObject().apply {
                for ((name,raw) in request) {
                    require(name is String && name in all)
                    val list = strings(raw, 1000)
                    require(list.all { it in ids })
                    put(name, JSONArray(list))
                }
            }
        } else previous.optJSONObject("modelAccess") ?: JSONObject()
        val granted = if ("antigravity" in values) requireNotNull(values["antigravity"] as? Boolean)
            else agy in ChannelAccess.visible(previous)
        val antigravity = granted && agy in visible && supportsAgy(row)
        row.put("enabled", on).put("visible", JSONArray(if (antigravity) visible else visible - agy))
            .put("modelAccess", policy).put("antigravity", antigravity)
    }

    // 编辑票据只用于设置提交。调用时继续以连接版本和已选模型为准，每轮重新核对权限。
    fun editRevision(row: JSONObject): String = row.optString("editRevision").ifEmpty { row.getString("revision") }

    fun projection(row: JSONObject): Frame {
        val names = row.optJSONObject("modelNames") ?: JSONObject()
        val choices = row.optJSONObject("choices") ?: JSONObject()
        val access = row.optJSONObject("modelAccess") ?: JSONObject()
        val models = catalog(row)
        return mapOf(
            "id" to row.getString("id"), "revision" to row.getString("revision"), "editRevision" to editRevision(row),
            "name" to row.getString("name"), "provider" to row.getString("provider"),
            "model" to row.optString("model"), "models" to models, "baseUrl" to row.optString("baseUrl"),
            "hasKey" to row.has("apiKey"), "noAuth" to row.optBoolean("noAuth"), "account" to row.optBoolean("account"),
            "awaitingDsh" to row.has("scopeRevision"),
            "linked" to row.optBoolean("linked"), "agents" to row.getJSONArray("agents").strings(),
            "choices" to choices.keys().asSequence().associateWith { choices.getString(it) },
            "modelAccess" to access.keys().asSequence().associateWith { access.getJSONArray(it).strings().filter(models::contains) },
            "visible" to visible(row), "enabled" to enabled(row), "available" to available(row),
            "antigravity" to (agy in visible(row)), "canGrantAntigravity" to supportsAgy(row),
            "issue" to row.optString("issue"), "shared" to row.has("models"),
            "signedIn" to row.optBoolean("signedIn",available(row)),
            "canRenew" to (row.isDeepSeek() && row.optString("subjectDigest").isNotEmpty()),
            "modelNames" to names.keys().asSequence().filter(models::contains).associateWith { names.getString(it) }
        )
    }

    // 服务器的自由文本可能含 URL、请求参数或内部错误。只返回已知类别。
    fun issue(message: String): String = when {
        Regex("401|403|signed.out|sign.in|credential|token.invalid|unauthori",RegexOption.IGNORE_CASE).containsMatchIn(message) ->
            "账号授权不可用，请重新登录"
        Regex("quota|429|rate.limit|402",RegexOption.IGNORE_CASE).containsMatchIn(message) -> "额度不足或请求过于频繁"
        Regex("network|timeout|timed.out|dns|connect|fetch.failed|tls",RegexOption.IGNORE_CASE).containsMatchIn(message) ->
            "连接模型服务失败，请检查网络后重试"
        else -> "未取得模型列表，请刷新重试"
    }
}
