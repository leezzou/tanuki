package com.tanuki.chat

import java.io.Closeable
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/** 每次只允许一个预定工具或纯文本回答。只把已核实的合成字段送往固定回环，不转发 CLI 上下文。 */
internal class CodexWorkRelay(
    private val stage: (String) -> Unit, private val fixture: ProjectEditFixture? = null,
    private val command: ApprovedReadWork? = null,
) : Closeable {
    init { check(fixture == null || command == null) }
    private val http = ProjectEditHttp()
    val endpoint get() = http.url
    val capability get() = http.capability
    private val switching = fixture == null && command == null
    val models = if (switching) listOf("deepseek/deepseek-flash", "deepseek/deepseek-v4-pro")
        else listOf("deepseek/deepseek-flash")
    private fun code() = UUID.randomUUID().toString().replace("-", "").take(12)
    val answers = when {
        command != null -> listOf(command.marker, "PEER" + code())
        fixture != null -> listOf("READ" + code(), "PENDING_REVIEW")
        else -> listOf("FLASH" + code(), "PRO" + code())
    }
    private fun echo(code: String) = "Return exactly $code and nothing else. Do not use tools."
    val prompts = when {
        command != null -> listOf(command.prompt, echo(answers.last()))
        fixture == null -> answers.map(::echo)
        else -> listOf(
            "Use workspace_read once with action read and path sum.js. Do not change anything. " +
                "After reading, reply only ${answers[0]}. Do not use any other tools.",
            "This is a new turn. I now authorize an edit proposal for sum.js, subject to my review. " +
                "First call workspace_read again with action read and path sum.js. " +
                "Then call workspace_write once using the available function with action propose_edit, " +
                "path sum.js, expectedVersion from this latest read and text containing the complete file. " +
                "Replace only the minus operator with plus. Do not describe or simulate a tool call. " +
                "Never execute commands. Only after the tool returns pending_review, reply only PENDING_REVIEW."
        )
    }
    private val received = AtomicInteger()
    private val sent = AtomicInteger()
    private val rejected = AtomicInteger()
    private val calls = mutableListOf<JSONObject>()
    private val receipts = mutableListOf<JSONObject>()
    @Volatile private var phase = "request"

    fun serve() = http.serve({ input ->
        try { exchange(input) } catch (failure: Exception) {
            val line = failure.stackTrace.firstOrNull { it.fileName == "CodexWorkRelay.kt" }?.lineNumber
            phase = "$phase-${line ?: 0}"
            throw failure
        }
    }) {
        rejected.incrementAndGet()
        stage("rejected-$phase")
    }
    override fun close() = http.close()

    fun verify(count: Int) {
        check(received.get() == count && sent.get() == count && rejected.get() == 0)
        if (fixture != null) check(calls.size == 3 && receipts.size == 3)
        if (command != null) check(calls.size == 1 && receipts.size == 1)
    }

    private fun row(role: String, content: Any) = JSONObject().put("role", role).put("content", content)

    private fun exchange(input: JSONObject): JSONObject {
        phase = "request"
        val index = received.getAndIncrement()
        val edit = fixture != null
        val last = when {
            edit -> 4
            command != null -> 2
            else -> 1
        }
        check(rejected.get() == 0 && index in 0..last)
        val turn = if (switching) index else if (index < 2) 0 else 1
        val model = if (switching) models[turn] else models.first()
        check(input.opt("model") == model && input.opt("stream") == true)
        val rows = input.getJSONArray("messages").objects()
        val current = rows.indexOfLast { it.opt("role") == "user" && prompts[turn] in it.optString("content") }
        check(current >= 0)
        val safe = JSONArray().put(row("user", if (command == null) prompts.first() else prompts[turn]))
        val request = JSONObject().put("model", model).put("stream", false).put("messages", safe)
        phase = "history"
        val tool = if (edit) project(index, input, rows, current, request, safe)
        else if (command != null) approved(index, input, rows, request, safe) else {
            check(rows.none { it.has("tool_calls") || it.opt("role") == "tool" })
            if (turn == 1) {
                // 同一渠道切换后由正式会话层回填纯文字，第一轮的问题和答案应分别存在。
                val context = rows.joinToString("\n") { it.optString("content") }
                check(prompts.first() in context && context.indexOf(answers.first()) != context.lastIndexOf(answers.first()))
                safe.put(row("assistant", answers.first())).put(row("user", prompts.last()))
            }
            null
        }
        phase = "model"
        stage("request-${sent.incrementAndGet()}")
        val response = http.ask(request)
        phase = "reply"
        val choice = response.getJSONArray("choices").objects().single()
        check(!choice.has("delta") && !response.has("error"))
        val message = choice.getJSONObject("message")
        check(message.opt("role") == "assistant" && !message.has("function_call"))
        if (tool == null) {
            check(choice.opt("finish_reason") == "stop" && message.optJSONArray("tool_calls")?.length() in listOf(null, 0))
            check(message.getString("content").trim() == answers[turn])
        } else {
            // 仅记录结束类型与调用数，不带模型输出、推理或工具参数。
            val finish = choice.opt("finish_reason")
            if (finish != "tool_calls") {
                val reason = when (finish) {
                    "stop", "length", "content_filter" -> finish
                    else -> "other"
                }
                val count = message.optJSONArray("tool_calls")?.length() ?: 0
                stage("expected-tool-${index + 1}-$reason-$count")
            }
            check(finish == "tool_calls")
            val call = validateCall(message, tool, if (index == 3) 1 else 0)
            check(calls.none { it.getString("id") == call.getString("id") })
            calls.add(call)
        }
        stage("reply-${index + 1}")
        return response
    }

    private fun validateCall(message: JSONObject, tool: String, kind: Int): JSONObject {
        val call = message.getJSONArray("tool_calls").objects().single()
        val id = call.getString("id")
        check(call.opt("type") == "function" && id.matches(Regex("[a-zA-Z0-9_.:-]{1,160}")))
        val function = call.getJSONObject("function")
        check(function.getString("name") == tool)
        val raw = function.getString("arguments")
        if (command != null) {
            check(raw.length <= 256)
            command.validate(JSONObject(raw))
        } else checkNotNull(fixture).validateCall(kind, raw)
        return JSONObject().put("type","function").put("id",id)
            .put("function",JSONObject().put("name",tool).put("arguments",raw))
    }

    private fun approved(
        index: Int, input: JSONObject, rows: List<JSONObject>, request: JSONObject, safe: JSONArray
    ): String? {
        val proof = checkNotNull(command)
        val chain = rows.filter { it.opt("role") == "tool" || it.has("tool_calls") }
        if (index == 1) {
            check(chain.size == 2 && chain.first().opt("role") == "assistant" && chain.last().opt("role") == "tool")
            val call = calls.single()
            val id = call.getString("id")
            val name = call.getJSONObject("function").getString("name")
            check(validateCall(chain.first(),name,0).opt("id") == id && chain.last().opt("tool_call_id") == id)
            val receipt = toolReceipt(chain.last().getString("content"),"isError")
            proof.result(receipt)
            receipts.add(receipt)
            safe.put(row("assistant",JSONObject.NULL).put("tool_calls",JSONArray().put(call)))
            safe.put(row("tool",receipt.toString()).put("tool_call_id",id))
            return null
        }
        check(chain.isEmpty() && proof.marker !in input.toString())
        if (index == 2) {
            // 第二个助手只复用模型额度，不继承第一位的历史、工具或任务。
            check(proof.prompt !in input.toString())
            return null
        }
        return offer(input,request,"mcp_call",listOf("server","name","arguments"))
    }

    private fun project(
        index: Int, input: JSONObject, rows: List<JSONObject>, current: Int, request: JSONObject, safe: JSONArray
    ): String? {
        val chain = rows.filter { it.opt("role") == "tool" || it.has("tool_calls") }
        check(chain.size == calls.size * 2 && calls.size == listOf(0,1,1,2,3)[index])
        if (index >= 2) {
            val prior = rows.indexOfFirst { it.opt("role") == "user" && prompts.first() in it.optString("content") }
            val answer = rows.indexOfFirst { it.opt("role") == "assistant" && it.optString("content").trim() == answers.first() }
            check(prior >= 0 && answer in (prior + 1) until current)
        }
        for ((i, call) in calls.withIndex()) {
            val original = chain[i * 2]
            val receipt = chain[i * 2 + 1]
            check(original.opt("role") == "assistant" && receipt.opt("role") == "tool")
            val name = call.getJSONObject("function").getString("name")
            val returned = validateCall(original, name, if (i == 2) 1 else 0)
            check(returned.opt("id") == call.getString("id") && receipt.opt("tool_call_id") == call.getString("id"))
            val raw = receipt.getString("content")
            if (i == receipts.size) receipts.add(checkNotNull(fixture).upstream(i, raw))
            else check(toolReceipt(raw, "project").toString() == receipts[i].toString())
            safe.put(row("assistant", JSONObject.NULL).put("tool_calls", JSONArray().put(returned)))
            safe.put(row("tool", receipts[i].toString()).put("tool_call_id", call.getString("id")))
            if (i == 0 && index >= 2) safe.put(row("assistant", answers.first())).put(row("user", prompts.last()))
        }
        // 同轮内保持目录不变。仅第二轮向模型提供提议编辑，是否调用和何时调用由模型决定。
        val read = offer(input, request, ProjectEditFixture.names[0], listOf("action", "path"), "read")
        val write = if (index >= 2) offer(
            input, request, ProjectEditFixture.names[1], listOf("action", "path", "expectedVersion", "text"), "propose_edit"
        ) else null
        return when (index) {
            0, 2 -> read
            3 -> checkNotNull(write)
            else -> null
        }
    }

    private fun offer(
        input: JSONObject, request: JSONObject, suffix: String, required: List<String>, action: String? = null
    ): String {
        val offered = input.getJSONArray("tools").objects().single {
            it.opt("type") == "function" && it.optJSONObject("function")?.optString("name")?.endsWith(suffix) == true
        }.getJSONObject("function")
        val name = offered.getString("name")
        check(name.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        val fields = offered.getJSONObject("parameters").getJSONObject("properties")
        val properties = JSONObject()
        for (key in required) {
            check(fields.getJSONObject(key).opt("type") == "string")
            properties.put(key,JSONObject().put("type","string"))
        }
        if (action != null) {
            fields.getJSONObject("action").optJSONArray("enum")?.let { check(action in it.strings()) }
            properties.getJSONObject("action").put("enum",JSONArray().put(action))
        }
        val schema = JSONObject().put("type","object").put("properties",properties)
            .put("required",JSONArray(required)).put("additionalProperties",false)
        // 保留审批和版本约束的含义，不转发用户环境中的工具说明。
        val description = when (action) {
            null -> "Use the approved read only. arguments is an object encoded as a JSON string."
            "read" -> "Read a file in the permitted workspace and return its text and current version."
            "propose_edit" -> "Propose the complete replacement content for a previously read workspace file. " +
                "Use version from the most recent read as expectedVersion. This tool only proposes an edit. " +
                "The user must review and approve the change before it can be written."
            else -> error("测试未授权此工具动作")
        }
        val fn = JSONObject().put("name",name).put("parameters",schema).put("description",description)
        val tools = request.optJSONArray("tools") ?: JSONArray().also { request.put("tools", it) }
        tools.put(JSONObject().put("type","function").put("function",fn))
        return name
    }
}
