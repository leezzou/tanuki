package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 仅供指定测试。上游通过原有 ProjectEditHttp 固定匿名访问本机 3425，不带请求头、不跟随跳转。
 * 不转发 CLI 的系统上下文、设备信息、文件或未核对的工具。模型自己给出调用参数和最终回答。
 */
internal class BrowserLoopbackRelay(
    private val stage: (String) -> Unit, private val agent: AgentProgram = AgentProgram.CLAUDE,
    private val synthetic: Boolean = false,
) : Closeable {
    private val http = ProjectEditHttp()
    val endpoint get() = http.url
    val capability get() = http.capability
    val model = "deepseek/deepseek-flash"
    val marker = "PAGE" + UUID.randomUUID().toString().replace("-","").take(16)
    val url = "https://127.0.0.1/fixture/" + UUID.randomUUID()
    val names = listOf("browser_action","browser_view")
    private val methods = listOf("navigate","snapshot")
    private val aliases = mutableListOf<String>()
    private val prefix = if (agent == AgentProgram.CLAUDE) "mcp__douya__" else ""
    val task = "Use douya browser tools only. First call ${prefix}browser_action once with action navigate " +
        "and url $url . After its accepted receipt call ${prefix}browser_view once with action snapshot " +
        "and no other fields. Then reply with just the exact single visible word on the page. " +
        "Do not output any other text. Do not repeat calls or use other tools."
    private val ids = mutableListOf<String>()
    private val sequence = AtomicInteger()
    private val calls = AtomicInteger()
    private val handled = AtomicInteger()
    private val rejected = AtomicBoolean()
    private val refused = AtomicBoolean()
    private val attempts = AtomicInteger()
    @Volatile private var phase = "request"

    fun serve() = http.serve({ input ->
        try {
            exchange(input)
        } catch (e: Exception) {
            // 只公开失败位置和固定分类。原始正文、参数、地址和登录状态不写日志。
            val frame = e.stackTrace.firstOrNull { it.fileName in setOf("ProjectEditFixture.kt", "BrowserLoopbackRelay.kt") }
            stage("rule-" + frame?.lineNumber)
            throw e
        }
    }) {
        rejected.set(true)
        stage("rejected-$phase")
    }
    override fun close() = http.close()

    private fun advance(n: Int) {
        check(!rejected.get() && sequence.compareAndSet(n,n + 1))
    }

    private fun validate(index: Int, name: String, method: String, params: JSONObject) {
        check(index in 0..1 && name == names[index] && method == methods[index])
        if (index == 0) check(params.length() == 1 && params.opt("url") == url)
        else check(params.length() == 0)
    }

    fun beforeTool(name: String, method: String, params: JSONObject): Int {
        val index = handled.getAndIncrement()
        validate(index,name,method,params)
        advance(index * 4 + 2)
        stage("begin-$method")
        return index
    }

    fun afterTool(index: Int, result: JSONObject) {
        validateResult(index,result)
        advance(index * 4 + 3)
        stage("verified-" + methods[index])
    }

    private fun validateResult(index: Int, data: JSONObject): JSONObject {
        if (index == 0) {
            check(data.length() == 1 && data.opt("accepted") == true)
            return data
        }
        val text = data.getString("text").trim()
        check(data.opt("scope") == "full_document" && text == marker)
        // 视口、页面内部 ID 和其他元数据只在本机核对，不发送给模型。
        return JSONObject().put("text",text)
    }

    private fun parse(text: String): JSONObject {
        check(text.length in 2..16384)
        val reader = JSONTokener(text)
        val item = reader.nextValue() as JSONObject
        check(reader.nextClean().code == 0)
        return item
    }

    private fun toolCall(index: Int, message: JSONObject): JSONObject {
        val call = message.getJSONArray("tool_calls").objects().single()
        check(call.opt("type") == "function")
        val id = call.getString("id")
        check(id.matches(Regex("[a-zA-Z0-9_.:-]{1,160}")))
        val fn = call.getJSONObject("function")
        val name = fn.getString("name")
        check(name == aliases[index])
        val args = fn.getString("arguments")
        val params = parse(args)
        validate(index,names[index],params.remove("action") as String,params)
        return JSONObject().put("id",id).put("type","function")
            .put("function",JSONObject().put("name",name).put("arguments",args))
    }

    // 仅从实际 CLI 工具目录取已授权的方法，缩小参数集合，不替模型填入实际地址。
    private fun definition(index: Int, tools: List<JSONObject>): JSONObject {
        val fn = tools.single {
            val name = it.optJSONObject("function")?.optString("name").orEmpty()
            it.opt("type") == "function" && when (agent) {
                AgentProgram.CLAUDE -> name == "mcp__douya__" + names[index]
                AgentProgram.CODEX, AgentProgram.GEMINI, AgentProgram.OPENCODE ->
                    name.endsWith(names[index]) && name.matches(Regex("[a-zA-Z0-9_-]{1,64}"))
                else -> false
            }
        }.getJSONObject("function")
        val name = fn.getString("name")
        check(aliases.size == index)
        aliases.add(name)
        val offered = fn.getJSONObject("parameters").getJSONObject("properties")
        val action = methods[index]
        val choices = offered.getJSONObject("action").getJSONArray("enum")
        check((0 until choices.length()).any { choices.getString(it) == action })
        val fields = JSONObject().put("action",JSONObject().put("type","string").put("enum",JSONArray().put(action)))
        val required = JSONArray().put("action")
        if (index == 0) {
            check(offered.getJSONObject("url").optString("type").equals("string", ignoreCase = true))
            fields.put("url",JSONObject().put("type","string"))
            required.put("url")
        }
        val schema = JSONObject().put("type","object").put("properties",fields)
            .put("required",required).put("additionalProperties",false)
        return JSONObject().put("type","function").put("function",JSONObject()
            .put("name",name).put("description",if (index == 0) "Navigate once" else "Read the current page")
            .put("parameters",schema))
    }

    // 账号的 Messages 已由 Android 正式入口核验。复用同一工具、回执和上行白名单。
    fun accountExchange(input: JSONObject, refuseAfterRead: Boolean, outputLimit: Int): JSONObject {
        check(!synthetic && agent in setOf(AgentProgram.CLAUDE,AgentProgram.CODEX))
        check(outputLimit in 1..768)
        return try {
            exchange(input, refuseAfterRead, outputLimit)
        } catch (error: PlanApiFailure) {
            throw error
        } catch (error: Exception) {
            // 只记录预设步骤、状态码和测试断言行，不回显请求、工具结果或服务端错误文本。
            val kind = when (error) {
                is ProjectEditHttp.Status -> "http-" + error.code
                is java.net.SocketTimeoutException -> "timeout"
                is java.io.IOException -> "connection"
                else -> "rule-" + error.stackTrace.firstOrNull {
                    it.fileName in setOf("BrowserLoopbackRelay.kt", "ProjectEditHttp.kt")
                }?.lineNumber
            }
            stage("account-rejected-$phase-$kind")
            throw error
        }
    }

    private fun exchange(input: JSONObject, refuseAfterRead: Boolean = false, outputLimit: Int? = null): JSONObject {
        val step = calls.getAndIncrement()
        phase = "request"
        check(step in 0..2 && input.opt("model") == model && input.opt("stream") == true)
        val messages = input.getJSONArray("messages").objects()
        if (step > 0 && sequence.get() != step * 4) {
            val value = messages.lastOrNull { it.opt("role") == "tool" }?.optString("content")
            val reason = when {
                value == null -> {
                    val original = messages.any { it.opt("role") == "user" && task in it.optString("content") }
                    val count = input.optJSONArray("tools")?.length() ?: 0
                    val calls = messages.count { it.has("tool_calls") }
                    "absent-$original-$count-$calls"
                }
                "permission" in value.lowercase() -> "permission"
                "denied" in value.lowercase() -> "denied"
                "schema" in value.lowercase() || "invalid" in value.lowercase() -> "schema"
                "not found" in value.lowercase() || "unknown tool" in value.lowercase() -> "missing"
                "timeout" in value.lowercase() -> "timeout"
                "connect" in value.lowercase() -> "connection"
                else -> "other"
            }
            phase = "order-" + sequence.get() + "-" + reason
        }
        advance(step * 4)
        check(messages.any { it.opt("role") == "user" && task in it.optString("content") })
        if (step < 2) check(marker !in input.toString())
        val safe = JSONArray().put(JSONObject().put("role","user").put("content",task))
        val chain = messages.filter { it.opt("role") == "tool" || it.has("tool_calls") }
        check(chain.size == step * 2)
        val paired = mutableSetOf<String>()
        for (i in 0 until step) {
            phase = "receipt-" + methods[i]
            val prior = chain[i * 2]
            val receipt = chain[i * 2 + 1]
            check(prior.opt("role") == "assistant" && receipt.opt("role") == "tool")
            val tool = toolCall(i,prior)
            // Gemini 原生函数回包允许省略 ID。网关按本次请求配对，转发仍用模型最初签发的 ID。
            val actual = tool.getString("id")
            check(paired.add(actual) && receipt.opt("tool_call_id") == actual)
            check(agent == AgentProgram.GEMINI || actual == ids[i])
            tool.put("id",ids[i])
            val raw = receipt.getString("content")
            val wrapper = runCatching { JSONObject(raw) }.getOrNull()
            phase = when {
                wrapper == null -> "text"
                wrapper.has("output") -> "output"
                wrapper.has("result") -> "result"
                wrapper.has("content") -> "content"
                wrapper.has("accepted") || wrapper.has("scope") -> "plain"
                else -> "other"
            }
            val result = validateResult(i, if (agent == AgentProgram.CLAUDE) parse(raw)
                else toolReceipt(raw, if (i == 0) "accepted" else "scope", gemini = agent == AgentProgram.GEMINI))
            safe.put(JSONObject().put("role","assistant").put("content",JSONObject.NULL)
                .put("tool_calls",JSONArray().put(tool)))
            safe.put(JSONObject().put("role","tool").put("tool_call_id",ids[i]).put("content",result.toString()))
        }
        phase = "tools"
        val tools = input.getJSONArray("tools").objects()
        val safeRequest = JSONObject().put("model",model).put("stream",false).put("messages",safe)
        if (outputLimit != null) safeRequest.put("max_tokens", outputLimit)
        if (step < 2) safeRequest.put("tools",JSONArray().put(definition(step,tools)))
        check((marker in safeRequest.toString()) == (step == 2))
        if (step == 2 && refuseAfterRead) {
            // 此时已实读页面，也已核验两次工具回包。第三次请求仅本机注入拒绝，不消耗推理额度。
            check(!synthetic && attempts.get() == 2 && refused.compareAndSet(false,true))
            stage("fixture-403-after-snapshot")
            throw PlanApiFailure(403)
        }
        phase = "model"
        stage((if (synthetic) "fixture-" else "request-") + (step + 1))
        val result = if (synthetic) fixture(step) else {
            check(attempts.incrementAndGet() <= if (refuseAfterRead) 2 else 3)
            http.ask(safeRequest)
        }
        phase = "reply"
        val choice = result.getJSONArray("choices").objects().single()
        check(!choice.has("delta") && !result.has("error"))
        val message = choice.getJSONObject("message")
        check(message.opt("role") == "assistant" && !message.has("function_call"))
        if (step < 2) {
            check(choice.opt("finish_reason") == "tool_calls")
            val call = toolCall(step,message)
            val id = call.getString("id")
            check(id !in ids)
            ids += id
        } else {
            check(choice.opt("finish_reason") == "stop" && message.optJSONArray("tool_calls")?.length() in listOf(null,0))
            check(message.getString("content").trim() == marker)
        }
        advance(step * 4 + 1)
        stage("reply-" + (step + 1))
        return result
    }

    // 契约测试只在模拟器内产生固定的三轮响应。不存在真实请求失败后回退到合成响应的路径。
    private fun fixture(step: Int): JSONObject {
        val message = JSONObject().put("role", "assistant")
        if (step == 2) {
            message.put("content", marker)
        } else {
            val args = JSONObject().put("action", methods[step])
            if (step == 0) args.put("url", url)
            val fn = JSONObject().put("name", aliases[step]).put("arguments", args.toString())
            val tool = JSONObject().put("id", "call_" + UUID.randomUUID()).put("type", "function").put("function", fn)
            message.put("content", JSONObject.NULL).put("tool_calls", JSONArray().put(tool))
        }
        val choice = JSONObject().put("index", 0).put("message", message)
            .put("finish_reason", if (step == 2) "stop" else "tool_calls")
        return JSONObject().put("id","test_$step").put("object", "chat.completion")
            .put("created", 1).put("model", model).put("choices", JSONArray().put(choice))
    }

    fun verify(refuseAfterRead: Boolean = false) {
        check(!rejected.get() && calls.get() == 3 && handled.get() == 2)
        check(refused.get() == refuseAfterRead && sequence.get() == if (refuseAfterRead) 9 else 10)
        check(attempts.get() == if (synthetic) 0 else if (refuseAfterRead) 2 else 3)
    }
}
