package com.tanuki.chat

import org.json.JSONObject

/** 仅接受选择器已授权的模型。对话无状态传递，不能透传会话、远端工具服务或额外头。 */
internal fun planRequest(expected: String, body: ByteArray): ByteArray {
    require(body.size in 1..(8 * 1024 * 1024) && ChannelAccess.valid(expected))
    val text = body.toString(Charsets.UTF_8)
    ModelChannel.checkDepth(text)
    val source = JSONObject(text)
    require(source.getString("model") == expected)
    val result = JSONObject().put("model", expected).put("store", false).put("stream", true)
    for (field in
        listOf(
            "instructions",
            "input",
            "tool_choice",
            "parallel_tool_calls",
            "tools",
            "reasoning",
            "text",
            "max_output_tokens",
            "truncation",
            "include",
        )) {
        if (source.has(field) && !source.isNull(field)) result.put(field, source.get(field))
    }
    require(result.has("input"))
    if (result.has("tools")) {
        // 只允许客户端函数与官方内置搜索。MCP 应由本机已有的工具授权流程调用。
        val tools = result.getJSONArray("tools")
        require(tools.length() <= 1024)
        for (tool in tools.objects()) {
            val type = tool.getString("type")
            require(
                type in
                    setOf(
                        "function",
                        "custom",
                        "web_search",
                        "web_search_preview",
                        "namespace",
                        "tool_search",
                    )
            )
            if (type == "namespace") {
                require(
                    tool.getJSONArray("tools").objects().all {
                        it.optString("type") in setOf("function", "custom")
                    }
                )
            }
        }
    }
    if (result.has("include"))
        require(
            result.getJSONArray("include").strings().all {
                it in setOf("reasoning.encrypted_content", "web_search_call.action.sources")
            }
        )
    return result.toString().toByteArray()
}

internal fun JSONObject.isPlan() =
    optBoolean("account") && optString("provider") == PLAN_PROVIDER && validPlanId(optString("id"))
