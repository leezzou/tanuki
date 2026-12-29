package com.tanuki.chat

import org.json.JSONArray
import org.json.JSONObject

private val deferredToolName = Regex("[A-Za-z0-9_-]{1,128}")
private val deferredToolFields = setOf("name","input_schema","description","defer_loading")

/** 只用于交给官方接口前的本机格式检查，不带请求内容。 */
internal class LocalDeepSeekFormat : IllegalArgumentException()

/** 正文与本次校验得到的协议标记一起传给官方接口，不重复解析整段历史。 */
internal class DeepSeekMessages(
    val model: String, val body: ByteArray, val hasToolAddition: Boolean, val outputCap: Int? = null
) {
    fun withLimit(cap: Int?) = if (cap == null) this else DeepSeekMessages(model, body, hasToolAddition, cap)
}

/** 仅受管 Codex 支持回传同一账号签发的思考块。禁止远端工具和外部资源引用。 */
internal fun deepSeekRequest(
    expected: String, bytes: ByteArray, allowThinking: Boolean, allowToolAddition: Boolean = false
): DeepSeekMessages = try {
    checkedRequest(expected,bytes,allowThinking,allowToolAddition)
} catch (e: Exception) {
    when (e) {
        is java.util.concurrent.CancellationException -> throw e
        is IllegalStateException, is IllegalArgumentException, is org.json.JSONException, is ClassCastException ->
            throw LocalDeepSeekFormat()
        else -> throw e
    }
}

private fun checkedRequest(
    expected: String, bytes: ByteArray, allowThinking: Boolean, allowToolAddition: Boolean
): DeepSeekMessages {
    require(bytes.size in 1..8*1024*1024 && ChannelAccess.valid(expected))
    val text = bytes.toString(Charsets.UTF_8)
    ModelChannel.checkDepth(text)
    val input = JSONObject(text)
    require(input.getString("model") == expected)
    val thinking = input.optJSONObject("thinking")?.optString("type") == "enabled"
    require(!thinking || allowThinking)

    // 引用只允许加载同一请求声明的客户端工具，不能夹带内联定义、服务端工具或地址。
    val names = mutableSetOf<String>()
    val deferred = mutableMapOf<String, JSONObject>()
    val tools = if (input.isNull("tools")) null else input.getJSONArray("tools")
    if (tools != null) {
        require(tools.length() <= 1024)
        for (tool in tools.objects()) {
            val name = tool.opt("name") as? String
            require(!name.isNullOrBlank() && name == name.trim() && names.add(name))
            require(tool.optString("type","custom") == "custom" && tool.get("input_schema") is JSONObject)
            require(!tool.has("defer_loading") || tool.get("defer_loading") is Boolean)
            require(name != "DeferredToolPlaceholder" || !tool.optBoolean("defer_loading"))
            if (tool.optBoolean("defer_loading")) deferred[name] = tool
            // DeepSeek 的客户端工具省略 type，带 type 的定义会被解释为服务端工具。
            tool.remove("type")
        }
    }
    val pending = mutableSetOf<String>()
    val loaded = mutableSetOf<String>()
    val early = mutableSetOf<String>()
    var inHistory = false
    var added = false
    fun validate(content: Any, role: String, allowReference: Boolean = false) {
        if (content is String) return
        require(content is JSONArray && content.length() <= 4096)
        for (block in content.objects()) {
            val type = block.getString("type")
            // 同一组调用的所有回执都应先于该用户消息的文字和图片，组内返回顺序不限。
            if (role == "user" && type != "tool_result") require(pending.isEmpty())
            when (type) {
                "text" -> require(block.get("text") is String && (role != "update" || block.length() == 2))
                // 中途加载使用 name；回执引用使用 tool_name。两者都不能携带新定义或地址。
                "tool_addition" -> {
                    require(role == "update" && block.length() == 2)
                    val ref = block.getJSONObject("tool")
                    require(ref.length() == 2 && ref.opt("type") == "tool_reference")
                    val name = ref.get("name") as String
                    require(name in deferred)
                    loaded.add(name)
                    added = true
                }
                "thinking" -> require(thinking && role == "assistant" && block.length() == 3 &&
                    block.get("thinking") is String && (block.get("signature") as? String)?.isNotBlank() == true)
                "image" -> {
                    val source = block.getJSONObject("source")
                    require(role in setOf("user","tool") && source.optString("type") == "base64" &&
                        source.optString("media_type") in setOf("image/png","image/jpeg","image/gif","image/webp") &&
                        source.get("data") is String && !source.has("url"))
                }
                "tool_use" -> {
                    require(role == "assistant" && block.get("input") is JSONObject)
                    val name = block.opt("name") as? String
                    if (name != null && name in deferred && name !in loaded) early.add(name)
                    val id = block.opt("id") as? String
                    require(!id.isNullOrBlank() && pending.add(id))
                }
                "tool_result" -> {
                    require(role == "user")
                    val id = block.opt("tool_use_id") as? String
                    require(!id.isNullOrBlank() && pending.remove(id))
                    if (block.has("content")) validate(block.get("content"),"tool",
                        !block.has("is_error") || block.opt("is_error") == false)
                }
                "tool_reference" -> {
                    require(allowReference && role == "tool" && block.length() == 2 &&
                        (block.opt("tool_name") as? String) in names)
                    loaded.add(block.getString("tool_name"))
                }
                else -> error("不支持的内容类型")
            }
        }
    }

    val messages = input.getJSONArray("messages")
    require(messages.length() in 1..4096)
    for (message in messages.objects()) {
        val role = message.getString("role")
        if (role == "system") {
            // 只接受受管 Claude 在 Flash 已有会话中的原位加载，不能越过尚未回复的工具调用。
            require(allowToolAddition && expected == "deepseek-flash" && !thinking && pending.isEmpty())
            require(message.length() == 2 && messages.getJSONObject(0).opt("role") == "user")
            require(message.getJSONArray("content").length() > 0)
            validate(message.get("content"),"update")
            inHistory = true
            continue
        }
        require(role in setOf("user","assistant"))
        if (role == "assistant") require(pending.isEmpty())
        validate(message.get("content"),role)
        if (role == "user") require(pending.isEmpty())
    }
    require(pending.isEmpty())
    if (inHistory) {
        require(added && early.isEmpty() && !input.has("tool_choice") &&
            !input.has("toolConfig") && !input.has("tool_config"))
        require("deepseek_web_search" !in names && "deepseek_read_url" !in names)
        for (name in loaded) {
            val tool = requireNotNull(deferred[name])
            require(name.matches(deferredToolName) && tool.keys().asSequence().all { it in deferredToolFields })
            require(!tool.has("description") || tool.opt("description") is String)
            val schema = tool.getJSONObject("input_schema")
            require(schema.opt("type") == "object" && (!schema.has("properties") || schema.opt("properties") is JSONObject))
            if (schema.has("required")) {
                val keys = schema.getJSONArray("required")
                require((0 until keys.length()).all { keys.get(it) is String })
            }
        }
    }
    if (loaded.isNotEmpty()) require(names.size > deferred.size)
    // 不使用 optInt 的隐式字符串、浮点转换，保留调用方明确指定的较小上限。
    val requested = if (input.isNull("max_tokens")) 8192 else requireNotNull(modelSpecPositive(input.opt("max_tokens")))
    val result = JSONObject().put("model",expected).put("messages",messages)
        .put("stream",true).put("max_tokens",requested.coerceAtMost(131072))
        .put("thinking", JSONObject().put("type", if (thinking) "enabled" else "disabled"))
    if (thinking) {
        val effort = input.getJSONObject("output_config").getString("effort")
        require(effort in setOf("low", "high", "max"))
        result.put("output_config", JSONObject().put("effort", effort))
    }
    if (!input.isNull("system")) {
        validate(input.get("system"),"system")
        result.put("system",input.get("system"))
    }
    if (tools != null) result.put("tools",tools)
    for (field in listOf("temperature","stop_sequences","top_p")) {
        if (!input.isNull(field)) result.put(field,input.get(field))
    }
    return DeepSeekMessages(expected, result.toString().toByteArray(),added)
}
