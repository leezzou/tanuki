package com.tanuki.chat

import java.io.OutputStream
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** 仅适配本机匿名测试模型。账号和 CLI 始终走正式 Messages 协议，不把设备上下文交给测试服务。 */
internal object AccountBrowserProtocol {
    const val MODEL = "deepseek-flash"

    // 只抽取工具声明、受控任务和工具链供 BrowserLoopbackRelay 再次核对并重建白名单请求。
    fun request(body: JSONObject, relay: BrowserLoopbackRelay): JSONObject {
        check(body.opt("model") == MODEL && body.opt("stream") == true)
        check(relay.model == "deepseek/$MODEL")
        val tools = JSONArray()
        for (tool in body.getJSONArray("tools").objects()) {
            val name = tool.getString("name")
            if (relay.names.none { name.endsWith(it) }) continue
            val fn = JSONObject().put("name", name).put("parameters", tool.getJSONObject("input_schema"))
            tools.put(JSONObject().put("type", "function").put("function", fn))
        }
        val messages = JSONArray()
        var prompts = 0
        var receipts = 0
        fun user(text: String) {
            if (relay.task !in text) return
            check(++prompts == 1)
            messages.put(JSONObject().put("role", "user").put("content", relay.task))
        }
        for (message in body.getJSONArray("messages").objects()) {
            val role = message.getString("role")
            val content = message.get("content")
            if (content is String) {
                if (role == "user") user(content)
                continue
            }
            for (block in (content as JSONArray).objects()) {
                when (block.getString("type")) {
                    "text" -> if (role == "user") user(block.getString("text"))
                    "tool_use" -> {
                        check(role == "assistant" && prompts == 1)
                        val fn = JSONObject().put("name", block.getString("name"))
                            .put("arguments", block.getJSONObject("input").toString())
                        val call = JSONObject().put("type", "function").put("id", block.getString("id")).put("function", fn)
                        messages.put(JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(call)))
                    }
                    "tool_result" -> {
                        check(role == "user" && !block.optBoolean("is_error") && receipts < 2)
                        val result = toolReceipt(block.get("content"), if (receipts++ == 0) "accepted" else "scope")
                        messages.put(JSONObject().put("role", "tool").put("tool_call_id", block.getString("tool_use_id"))
                            .put("content", result.toString()))
                    }
                    "tool_addition" -> check(role == "system")
                    else -> error("本场景没有其他输入")
                }
            }
        }
        check(prompts == 1)
        return JSONObject().put("model", relay.model).put("stream", true).put("messages", messages).put("tools", tools)
    }

    // 只封装上游真实返回的调用 ID、参数或最终文本。缺失的用量不补数值，不产生候选回复。
    fun stream(result: JSONObject, started: () -> Unit, output: OutputStream) {
        val message = result.getJSONArray("choices").objects().single().getJSONObject("message")
        val calls = message.optJSONArray("tool_calls")?.objects().orEmpty()
        val block = JSONObject()
        val delta = JSONObject()
        if (calls.isEmpty()) {
            block.put("type", "text").put("text", "")
            delta.put("type", "text_delta").put("text", message.getString("content"))
        } else {
            val call = calls.single()
            val fn = call.getJSONObject("function")
            block.put("type", "tool_use").put("id", call.getString("id")).put("name", fn.getString("name"))
                .put("input", JSONObject())
            delta.put("type", "input_json_delta").put("partial_json", fn.getString("arguments"))
        }
        val initial = JSONObject().put("id", "msg_" + UUID.randomUUID()).put("type", "message")
            .put("role", "assistant").put("model", MODEL).put("content", JSONArray())
        val end = JSONObject().put("delta", JSONObject().put("stop_reason", if (calls.isEmpty()) "end_turn" else "tool_use"))
        result.optJSONObject("usage")?.let { usage ->
            (usage.opt("prompt_tokens") as? Number)?.let { initial.put("usage", JSONObject().put("input_tokens", it)) }
            (usage.opt("completion_tokens") as? Number)?.let { end.put("usage", JSONObject().put("output_tokens", it)) }
        }
        fun send(type: String, packet: JSONObject) {
            packet.put("type", type)
            output.write("event: $type\ndata: $packet\n\n".toByteArray())
            output.flush()
        }
        started()
        send("message_start", JSONObject().put("message", initial))
        send("content_block_start", JSONObject().put("index", 0).put("content_block", block))
        send("content_block_delta", JSONObject().put("index", 0).put("delta", delta))
        send("content_block_stop", JSONObject().put("index", 0))
        send("message_delta", end)
        send("message_stop", JSONObject())
    }
}
