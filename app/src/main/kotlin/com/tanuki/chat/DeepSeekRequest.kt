package com.tanuki.chat

import org.json.JSONArray
import org.json.JSONObject

/** 仅受管 Codex 支持回传同一账号签发的思考块。禁止远端工具和外部资源引用。 */
internal fun deepSeekRequest(expected: String, bytes: ByteArray, allowThinking: Boolean): ByteArray {
    require(bytes.size in 1..8*1024*1024 && ChannelAccess.valid(expected))
    val text = bytes.toString(Charsets.UTF_8)
    ModelChannel.checkDepth(text)
    val input = JSONObject(text)
    require(input.getString("model") == expected)
    val thinking = input.optJSONObject("thinking")?.optString("type") == "enabled"
    require(!thinking || allowThinking)

    // 引用只允许加载同一请求声明的客户端工具，不能夹带内联定义、服务端工具或地址。
    val names = mutableSetOf<String>()
    val tools = if (input.isNull("tools")) null else input.getJSONArray("tools")
    if (tools != null) {
        require(tools.length() <= 1024)
        for (tool in tools.objects()) {
            val name = tool.opt("name") as? String
            require(!name.isNullOrBlank() && name == name.trim() && names.add(name))
            require(tool.optString("type","custom") == "custom" && tool.get("input_schema") is JSONObject)
            require(!tool.has("defer_loading") || tool.get("defer_loading") is Boolean)
            require(name != "DeferredToolPlaceholder" || !tool.optBoolean("defer_loading"))
            // DeepSeek 的客户端工具省略 type，带 type 的定义会被解释为服务端工具。
            tool.remove("type")
        }
    }
    val pending = mutableSetOf<String>()
    var paired = true
    var referenced = false
    fun validate(content: Any, role: String, allowReference: Boolean = false) {
        if (content is String) return
        require(content is JSONArray && content.length() <= 4096)
        for (block in content.objects()) {
            when (block.getString("type")) {
                "text" -> require(block.get("text") is String)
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
                    val id = block.opt("id") as? String
                    if (id.isNullOrBlank() || !pending.add(id)) paired = false
                }
                "tool_result" -> {
                    require(role == "user")
                    val id = block.opt("tool_use_id") as? String
                    if (id.isNullOrBlank() || !pending.remove(id)) paired = false
                    if (block.has("content")) validate(block.get("content"),"tool",
                        !block.has("is_error") || block.opt("is_error") == false)
                }
                "tool_reference" -> {
                    require(allowReference && role == "tool" && block.length() == 2 &&
                        (block.opt("tool_name") as? String) in names)
                    referenced = true
                }
                else -> error("不支持的内容类型")
            }
        }
    }

    val messages = input.getJSONArray("messages")
    require(messages.length() in 1..4096)
    for (message in messages.objects()) {
        val role = message.getString("role")
        require(role in setOf("user","assistant"))
        if (role == "assistant" && pending.isNotEmpty()) paired = false
        validate(message.get("content"),role)
        if (role == "user" && pending.isNotEmpty()) paired = false
    }
    if (referenced) require(paired && pending.isEmpty() &&
        tools?.objects()?.any { !it.optBoolean("defer_loading") } == true)
    val result = JSONObject().put("model",expected).put("messages",messages)
        .put("stream",true).put("max_tokens",input.optInt("max_tokens",8192).coerceIn(1,131072))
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
    return result.toString().toByteArray()
}
