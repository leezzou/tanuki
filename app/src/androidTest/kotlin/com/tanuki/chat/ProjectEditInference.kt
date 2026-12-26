package com.tanuki.chat

import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/** 代替账号后端的唯一部分。修改令牌从下一次模型请求取得，不能从宿主草稿或测试侧信道填入。 */
internal class ProjectEditInference(private val fixture: ProjectEditFixture, private val stage: (String) -> Unit) : DeepSeekApi {
    val calls = AtomicInteger()
    val token = "fixture-" + UUID.randomUUID()
    val model = "deepseek-test-code"

    override fun initialize(data: JSONObject): JSONObject = error("无真实登录")
    override fun exchange(data: JSONObject): JSONObject = error("无真实登录")
    override fun cancel(data: JSONObject) = Unit
    override fun logout(token: String) = Unit
    override fun list(token: String): JSONObject {
        check(token == this.token)
        return JSONObject().put("data", JSONArray().put(JSONObject().put("id", model)))
    }

    override suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: OutputStream) {
        val turn = calls.incrementAndGet()
        stage("request-$turn")
        val body = data.body.toString(Charsets.UTF_8)
        check(token == this.token && token !in body && turn in 1..3)
        val input = JSONObject(body)
        check(input.getString("model") == model && input.getBoolean("stream"))
        val blocks = input.getJSONArray("messages").objects().flatMap {
            it.optJSONArray("content")?.objects().orEmpty()
        }
        fun previous(): JSONObject {
            val last = blocks.last { it.optString("type") == "tool_result" }
            val call = blocks.last { it.optString("type") == "tool_use" }
            check(!last.optBoolean("is_error") && last.optString("tool_use_id") == call.getString("id"))
            check(call.optString("name").endsWith(ProjectEditFixture.names[turn - 2]))
            stage("paired-$turn")
            return fixture.upstream(turn - 2, last.get("content"))
        }
        val args = when (turn) {
            1 -> JSONObject().put("action", "read").put("path", ProjectEditFixture.FILE)
            2 -> JSONObject().put("action", "propose_edit").put("path", ProjectEditFixture.FILE)
                .put("expectedVersion", previous().getString("version")).put("text", ProjectEditFixture.AFTER)
            else -> { previous(); null }
        }
        fun event(type: String, fields: String) {
            val record = JSONObject(fields).put("type", type)
            output.write("event: $type\ndata: $record\n\n".toByteArray())
            output.flush()
        }
        started()
        event("message_start", """{"message":{"type":"message","role":"assistant","id":"msg_$turn",
            "model":"$model","content":[],"usage":{"input_tokens":5,"output_tokens":0}}}""")
        if (args != null) {
            val name = input.getJSONArray("tools").objects().map { it.getString("name") }
                .single { it.endsWith(ProjectEditFixture.names[turn - 1]) }
            event("content_block_start", """{"index":0,"content_block":{"type":"tool_use",
                "id":"call_edit_$turn","name":${JSONObject.quote(name)},"input":{}}}""")
            event("content_block_delta", """{"index":0,"delta":{"type":"input_json_delta",
                "partial_json":${JSONObject.quote(args.toString())}}}""")
        } else {
            event("content_block_start", """{"index":0,"content_block":{"type":"text","text":""}}""")
            event("content_block_delta", """{"index":0,"delta":{"type":"text_delta","text":"PENDING_REVIEW"}}""")
        }
        event("content_block_stop", """{"index":0}""")
        val reason = if (args == null) "end_turn" else "tool_use"
        event("message_delta", """{"delta":{"stop_reason":"$reason"},"usage":{"output_tokens":2}}""")
        event("message_stop", "{}")
    }
}
