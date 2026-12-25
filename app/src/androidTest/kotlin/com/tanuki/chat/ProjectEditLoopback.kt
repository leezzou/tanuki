package com.tanuki.chat

import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/**
 * 真实模型的限定工具测试，不能作为自由工具场景的验收。仅发合成任务、两项正式工具、
 * 已核对的调用和对应结果。既不发送 CLI 系统上下文，也不给模型补路径、版本或正文。
 */
internal class ProjectEditLoopback(
    private val fixture: ProjectEditFixture, private val stage: (String) -> Unit
) : Closeable {
    private val http = ProjectEditHttp()
    val url get() = http.url
    val capability get() = http.capability
    val model = "deepseek/deepseek-flash"
    val calls = AtomicInteger()
    private var phase = "input"

    fun serve() = http.serve(::exchange) { stage("rejected-$phase-${calls.get()}") }
    override fun close() = http.close()

    private fun exchange(input: JSONObject): JSONObject {
        phase = "input"
        val step = calls.getAndIncrement()
        check(step in 0..2 && input.optString("model") == model && input.optBoolean("stream"))
        val tools = input.getJSONArray("tools").objects().filter { it.optString("type") == "function" }
        val visible = ProjectEditFixture.names.map { suffix ->
            tools.single { it.getJSONObject("function").getString("name").endsWith(suffix) }
        }
        val names = visible.map { it.getJSONObject("function").getString("name") }
        val messages = input.getJSONArray("messages").objects()
        val task = ProjectEditFixture.TASK
        check(messages.any { it.optString("role") == "user" && task in it.optString("content") })
        val safe = JSONArray().put(JSONObject().put("role", "user").put("content", task))
        val assistants = messages.filter { it.optString("role") == "assistant" && it.has("tool_calls") }
        val results = messages.filter { it.optString("role") == "tool" }
        check(assistants.size == step && results.size == step)

        phase = "history"
        for (i in 0 until step) {
            val original = assistants[i]
            val tool = validated(original, i, names)
            val key = results[i].getString("tool_call_id")
            check(key == tool.getString("id"))
            val assistant = JSONObject().put("role", "assistant")
                .put("content", JSONObject.NULL).put("tool_calls", JSONArray().put(tool))
            (original.opt("reasoning_content") as? String)?.let { assistant.put("reasoning_content", it) }
            val content = results[i].getString("content")
            if (i == step - 1) fixture.upstream(i, content)
            safe.put(assistant).put(JSONObject().put("role", "tool")
                .put("tool_call_id", key).put("content", content))
        }

        phase = "model"
        stage("request-${step + 1}")
        val request = JSONObject().put("model", model).put("stream", false)
            .put("messages", safe).put("tools", JSONArray(visible))
        val result = http.ask(request)
        phase = "reply"
        val choice = result.getJSONArray("choices").objects().single()
        check(!choice.has("delta") && !result.has("error"))
        val message = choice.getJSONObject("message")
        check(message.opt("role") == "assistant" && !message.has("function_call"))
        if (step < 2) {
            check(choice.opt("finish_reason") == "tool_calls")
            validated(message, step, names)
        } else {
            check(choice.opt("finish_reason") == "stop" && message.optJSONArray("tool_calls")?.length() in listOf(null, 0))
            check((message.opt("content") as? String)?.isNotBlank() == true)
        }
        stage("reply-${step + 1}")
        return result
    }

    private fun validated(message: JSONObject, index: Int, names: List<String>): JSONObject {
        val call = message.getJSONArray("tool_calls").objects().single()
        val function = call.getJSONObject("function")
        check(call.opt("type") == "function" && call.getString("id").isNotBlank())
        check(function.opt("name") == names[index])
        fixture.validateCall(index, function.getString("arguments"))
        return call
    }
}
