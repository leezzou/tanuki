package com.tanuki.chat

import org.json.JSONArray
import org.json.JSONObject

/** 只允许用户文字、已提供的图片字节及本地函数调用，不允许远端工具或引用任意 URL 的内容。 */
internal fun deepSeekRequest(expected: String, bytes: ByteArray): ByteArray {
    require(bytes.size in 1..8*1024*1024 && ChannelAccess.valid(expected))
    val text = bytes.toString(Charsets.UTF_8)
    ModelChannel.checkDepth(text)
    val input = JSONObject(text)
    require(input.getString("model") == expected)

    fun validate(content: Any, role: String) {
        if (content is String) return
        require(content is JSONArray && content.length() <= 4096)
        for (block in content.objects()) {
            when (block.getString("type")) {
                "text" -> require(block.get("text") is String)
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
        // 其他 CLI 的历史不含 DeepSeek 签发的推理块，不能把工具历史当成可续接的思考链。
        .put("thinking",JSONObject().put("type","disabled"))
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
