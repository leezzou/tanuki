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

    fun validate(content: Any, role: String) {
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
                "tool_use" -> require(role == "assistant" && block.get("input") is JSONObject)
                "tool_result" -> {
                    require(role == "user")
                    if (block.has("content")) validate(block.get("content"),"tool")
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
        validate(message.get("content"),role)
    }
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
    if (!input.isNull("tools")) {
        val tools = input.getJSONArray("tools")
        require(tools.length() <= 1024)
        for (tool in tools.objects()) {
            require(tool.optString("type","custom") == "custom" && tool.get("input_schema") is JSONObject)
        }
        result.put("tools",tools)
    }
    for (field in listOf("temperature","stop_sequences","top_p")) {
        if (!input.isNull(field)) result.put(field,input.get(field))
    }
    return result.toString().toByteArray()
}
