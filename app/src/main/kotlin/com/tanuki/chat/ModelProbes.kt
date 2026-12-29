package com.tanuki.chat

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** 测试只接收用户确认的已保存选项。请求正文、地址、协议和凭据不能由界面指定。 */
internal class ModelProbePick private constructor(
    val lookup: String, val scope: String, val id: String, val revision: String,
    val editRevision: String, val model: String, val agent: String
) {
    companion object {
        fun read(data: Map<*, *>): ModelProbePick {
            require(data.keys == setOf("id", "scope", "lookup", "profileId", "revision", "editRevision",
                "model", "agent", "confirmed") && data["confirmed"] == true)
            fun field(name: String) = requireNotNull(data[name] as? String).also {
                require(it.length <= 180 && (name == "agent" || it.isNotBlank()))
            }
            return ModelProbePick(field("lookup"), field("scope"), field("profileId"), field("revision"),
                field("editRevision"), field("model"), field("agent")).also { require(ChannelAccess.valid(it.model)) }
        }
    }

    fun matches(row: JSONObject): Boolean {
        if (row.optString("id") != id || row.optString("revision") != revision ||
            ChannelAccess.editRevision(row) != editRevision || !ChannelAccess.enabled(row) ||
            !ChannelAccess.available(row) || model !in ChannelAccess.catalog(row)) return false
        // 手动密钥由本人直接测试，不分配助手、不开通权限，也不把模型回文交给任何助手。
        if (!row.optBoolean("account")) return agent.isEmpty() &&
            (row.optBoolean("noAuth") || row.optString("apiKey").isNotBlank())
        // 本机 DeepSeek 的目录由账号自己授权。空助手只允许下面的固定测试，不能成为桥的通用消费方。
        if (agent.isEmpty()) return row.isDeepSeek() && row.optBoolean("signedIn") &&
            row.optJSONArray("models") != null
        // 指名助手的测试始终复用已分配的同一个助手和模型。
        return row.isHosted() && agent in ChannelAccess.clients && agent != ChannelAccess.agy &&
            agent in row.getJSONArray("agents").strings() && ChannelAccess.allowed(row, agent, model) &&
            runCatching { ChannelAccess.selected(row, agent) }.getOrNull() == model
    }
}

internal class ModelProbes(
    private val store: AccountProfiles,
    private val accounts: () -> PlanBroker,
    private val timeout: Long = 35_000,
    private val prepare: suspend (String, String, String, Boolean, ByteArray) -> MagpieCodec.Wire = MagpieCodec::prepare
) {
    private class Pending(val lookup: String, val task: Job) {
        @Volatile var cancelled = false
    }
    private val pending = AtomicReference<Pending?>(null)

    companion object {
        private val running = ConcurrentHashMap<Job, ModelProbePick>()
        private const val CHANGED = "渠道、模型或使用权限已变化，请重新确认。"
        private const val CODEC = "本机协议转换失败，未向模型服务发送请求。"
        private const val TIMEOUT = "测试超时，未自动重试。"
        private const val NOT_MODEL = "收到网页或非模型响应，请核对 API 地址和协议。"

        // 本人测试独立登记，不造助手身份或对话票据。401 导致账号失效前应先退出登记。
        suspend fun <T> asOwner(pick: ModelProbePick, block: suspend () -> T): T {
            require(pick.agent.isEmpty())
            val job = currentCoroutineContext().job
            check(running.putIfAbsent(job, pick) == null)
            return try {
                block()
            } finally {
                running.remove(job)
            }
        }

        // 与账号写入串行。换密钥、撤权、暂停和删除都要中止已发出的网络请求。
        fun changed(rows: List<JSONObject>, removed: JSONObject?) {
            for ((job, pick) in running) {
                val row = rows.firstOrNull { it.optString("id") == pick.id }
                if (removed?.optString("id") == pick.id && removed.optString("revision") == pick.revision ||
                    row != null && !pick.matches(row)) job.cancel()
            }
        }

        private fun result(message: String, ok: Boolean = false): Frame = mapOf("ok" to ok, "message" to message)

        private fun denied(code: Int) = result(when (code) {
            401 -> "模型服务未通过认证（401），请核对账号或密钥。"
            403 -> "模型服务拒绝访问（403），请确认此渠道有权使用该模型。"
            402, 429 -> "模型服务额度不足或请求受限（$code）。"
            404, 405 -> "未找到模型或推理接口（$code），请核对模型 ID 和 API 地址。"
            400, 422 -> "模型服务不接受该请求（$code），请核对协议和模型。"
            in 300..399 -> "模型服务要求跳转（$code），请填写最终 API 地址。"
            in 500..599 -> "上游模型服务暂时不可用（$code）。"
            else -> "模型服务返回异常状态（$code）。"
        })

        fun prompt(model: String, responses: Boolean): ByteArray {
            val message = JSONObject().put("role", "user").put("content", "Reply with OK only.")
            val body = JSONObject().put("model", model).put("stream", true)
            if (responses) body.put("store", false).put("instructions", "Answer briefly.")
                .put("input", JSONArray().put(message))
            else body.put("max_tokens", 96).put("messages", JSONArray().put(message))
            return body.toString().toByteArray()
        }
    }

    fun cancel(lookup: String) {
        val current = pending.get()?.takeIf { it.lookup == lookup } ?: return
        current.cancelled = true
        current.task.cancel()
    }

    suspend fun test(pick: ModelProbePick, owner: () -> Boolean): Frame = supervisorScope {
        val task = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            withTimeoutOrNull(timeout) { send(pick, owner) } ?: result(TIMEOUT)
        }
        val slot = Pending(pick.lookup, task)
        if (!pending.compareAndSet(null, slot)) {
            task.cancel()
            return@supervisorScope result("已有测试在进行中。")
        }
        try {
            task.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            result(if (slot.cancelled) "已取消测试。" else CHANGED)
        } finally {
            pending.compareAndSet(slot, null)
        }
    }

    private suspend fun send(pick: ModelProbePick, owner: () -> Boolean): Frame {
        val job = currentCoroutineContext().job
        suspend fun checked() = withContext(agentStorageIo) {
            check(owner())
            store.get(pick.id).also { check(pick.matches(it)) }
        }
        val output = ProbeReply()
        var failure = CHANGED
        var status = 0
        var sse = false
        try {
            val row = checked()
            val protocol = if (row.isHosted()) {
                failure = "账号服务未能完成请求，请检查授权或模型权限。"
                val started = { status = 200; sse = true }
                if (pick.agent.isEmpty()) {
                    accounts().deepSeek.probe(pick, owner, started, output)
                } else {
                    val selection = PlanSelection(pick.id, pick.revision, pick.model, pick.agent)
                    accounts().stream(selection, prompt(pick.model, row.isPlan()), started, output)
                }
                if (row.isPlan()) "responses" else "messages"
            } else asOwner(pick) {
                failure = "本机渠道配置不可用，请核对地址和协议。"
                val mode = keyMode(row)
                failure = CODEC
                // 官方 OpenAI 和明确指定的 Responses 地址使用原协议，其余渠道沿用聊天请求转换。
                val responses = mode == "openai" || mode == "responses"
                val from = if (responses) "responses" else "chat"
                val payload = prompt(pick.model, responses)
                val cap = withContext(agentStorageIo) { store.specs.outputCap(checked(), pick.model) }
                val wire = if (cap == null) prepare(mode, pick.model, from, true, payload)
                    else MagpieCodec.prepare(mode, pick.model, from, true, payload, cap)
                failure = CHANGED
                val current = checked()
                job.ensureActive()
                failure = "本机渠道未通过请求校验，请核对模型、协议和地址。"
                val probe = PlanSelection(pick.id, pick.revision, pick.model, "PROBE")
                store.streamMeasuredKey(probe, current, wire,
                    { code, events -> status = code; sse = events }, output)
                wire.protocol
            }
            failure = CHANGED
            checked()
            if (status == 0) return result("没有收到模型服务的响应。")
            if (status != 200) return denied(status)
            failure = NOT_MODEL
            return when (output.check(protocol, sse)) {
                ProbeReply.State.OK -> result("测试成功，模型已返回文字。", true)
                ProbeReply.State.EMPTY -> result("模型没有返回可用文字，请核对模型能力。")
                ProbeReply.State.ERROR -> result("模型服务返回错误或回复中断。")
                ProbeReply.State.REFUSAL -> result("模型拒绝回答测试请求。可以改用其他模型。")
                ProbeReply.State.DENIED -> result("模型服务拒绝请求，请检查此渠道的模型调用权限。")
                ProbeReply.State.AUTH -> result("模型服务拒绝认证，请核对账号或密钥。")
                ProbeReply.State.LIMIT -> result("模型服务额度不足或请求频率受限。")
                ProbeReply.State.BUSY -> result("模型服务暂时不可用，请稍后重试。")
                ProbeReply.State.FORMAT -> result("模型服务不接受该请求，请核对协议和模型。")
                ProbeReply.State.INVALID -> result(NOT_MODEL)
            }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            return result(TIMEOUT)
        } catch (e: CancellationException) {
            throw e
        } catch (_: MagpieCodec.OutputCapConflict) {
            return result("本次请求未发送，请核对模型输出上限和思考预算。")
        } catch (_: ModelSpecStore.Unavailable) {
            return result("本机模型设置不可用，请打开模型详情检查。")
        } catch (e: PlanApiFailure) {
            return if (e.limited) result("账号额度不足或请求受限（${e.status}）。") else denied(e.status)
        } catch (_: KeyTransport.NonModelContent) {
            return result(NOT_MODEL)
        } catch (_: SocketTimeoutException) {
            return result(TIMEOUT)
        } catch (_: IOException) {
            return result(when {
                output.exceeded -> "模型响应超出测试上限。"
                status == 200 -> "模型回复中断。"
                failure == CODEC -> CODEC
                else -> "连接模型服务失败，请核对地址和网络。"
            })
        } catch (_: Exception) {
            return result(failure)
        } finally {
            output.clear()
        }
    }
}

/** 只核验完整的助手文字回复，不采信状态码、推理内容、工具参数或错误页。 */
internal class ProbeReply : ByteArrayOutputStream() {
    enum class State { OK, EMPTY, ERROR, INVALID, REFUSAL, DENIED, AUTH, LIMIT, BUSY, FORMAT }

    // 与对话桥一致，错误的自由文本可能含凭据和误导性的数字。只看服务定义的分类字段。
    private fun reason(detail: JSONObject): State {
        for (key in listOf("code", "status", "type")) {
            val value = detail.opt(key) as? String ?: continue
            if (value.length > 64) continue
            when (value.lowercase()) {
                "permission_denied", "permission_error" -> return State.DENIED
                "invalid_api_key", "unauthenticated", "authentication_error" -> return State.AUTH
                "insufficient_quota", "resource_exhausted", "rate_limit_exceeded", "rate_limit_error" -> return State.LIMIT
                "overloaded_error", "api_error" -> return State.BUSY
                "invalid_request_error" -> return State.FORMAT
            }
        }
        return State.ERROR
    }
    var exceeded = false
        private set

    private fun limit(size: Int) {
        if (size > 256 * 1024 - count) {
            exceeded = true
            throw IOException()
        }
    }

    override fun write(bytes: ByteArray, off: Int, len: Int) { limit(len); super.write(bytes, off, len) }
    override fun write(one: Int) { limit(1); super.write(one) }
    // 复用流式解析器的结构化结论。测试弹窗不解析或转述供应商的拒答正文。
    private var refused = false
    fun markRefused() { refused = true }
    fun clear() { buf.fill(0); reset(); refused = false }

    fun check(protocol: String, events: Boolean): State {
        if (refused) return State.REFUSAL
        val raw = toString("UTF-8")
        val body = raw.trim()
        if (body.isEmpty()) return State.EMPTY
        // 部分兼容网关用 text/plain 发送 SSE。完成条件要与实际推理所用的协议一致。
        val stream = events || body.startsWith("data:") || body.startsWith("event:") || body.startsWith(":")
        var ended = false
        var recognized = false
        var text = false
        var done = false
        var error = false
        var failure: State? = null
        fun string(item: Any?) = item is String && item.isNotBlank()
        fun objectList(root: JSONObject, name: String) = root.optJSONArray(name)?.objects().orEmpty()
        fun read(json: String, errorEvent: Boolean = false) {
            if (ended) { error = true; return }
            // [DONE] 只表示传输停止。模型仍须按自身协议结束，不能用后续帧补齐截断的回复。
            if (json == "[DONE]") {
                ended = true
                if (!done) error = true
                return
            }
            ModelChannel.checkDepth(json)
            val item = JSONObject(json)
            val type = item.optString("type")
            val nested = item.optJSONObject("response")
            if (errorEvent || !item.isNull("error") || nested?.isNull("error") == false ||
                type in setOf("error", "response.failed")) {
                failure = failure ?: reason(item.optJSONObject("error") ?: nested?.optJSONObject("error") ?: item)
            }
            if (type == "response.incomplete") error = true
            when (protocol) {
                "chat" -> for (choice in objectList(item, "choices")) {
                    val message = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
                    recognized = true
                    if (message != null && message.optString("role", "assistant") == "assistant" &&
                        string(message.opt("content"))) text = true
                    if (done || choice.optInt("index", 0) != 0 || string(message?.opt("refusal"))) error = true
                    if (!choice.isNull("finish_reason")) {
                        if (choice.optString("finish_reason") == "stop") done = true else error = true
                    }
                }
                "messages" -> {
                    if (done && type != "ping") error = true
                    val meta = if (type == "message_delta") item.optJSONObject("delta") else item
                    if (meta != null && !meta.isNull("stop_reason") &&
                        meta.optString("stop_reason") !in setOf("end_turn", "stop_sequence")) error = true
                    if (type == "message_stop") done = true
                    if (type == "content_block_start") {
                        val block = item.getJSONObject("content_block")
                        recognized = true
                        if (block.optString("type") == "text" && string(block.opt("text"))) text = true
                    }
                    if (type == "content_block_delta") {
                        recognized = true
                        val delta = item.getJSONObject("delta")
                        if (delta.optString("type") == "text_delta" && string(delta.opt("text"))) text = true
                    }
                    if (item.optString("role") == "assistant" && item.has("content")) {
                        recognized = true
                        if (objectList(item, "content").any { it.optString("type") == "text" && string(it.opt("text")) }) text = true
                    }
                }
                "responses" -> {
                    if (done || type == "response.cancelled" || type.startsWith("response.refusal.")) error = true
                    if (type == "response.output_text.delta") {
                        recognized = true
                        if (string(item.opt("delta"))) text = true
                    }
                    val response = nested ?: item
                    if (type == "response.completed") done = true
                    if (response.optString("status") in setOf("failed", "incomplete", "cancelled") ||
                        (done && !response.isNull("status") && response.optString("status") != "completed")) error = true
                    for (out in objectList(response, "output")) {
                        if (out.optString("role") != "assistant") continue
                        recognized = true
                        if (objectList(out, "content").any { it.optString("type") == "output_text" && string(it.opt("text")) }) text = true
                    }
                }
                "gemini" -> {
                    if (string(item.optJSONObject("promptFeedback")?.opt("blockReason"))) error = true
                    for (candidate in objectList(item, "candidates")) {
                        recognized = true
                        if (done || candidate.optInt("index", 0) != 0 ||
                            objectList(candidate, "safetyRatings").any { it.optBoolean("blocked") }) error = true
                        // 结束事件可能只有 finishReason，没有 content。
                        if (!candidate.isNull("finishReason")) {
                            if (candidate.optString("finishReason") == "STOP") done = true else error = true
                        }
                        val content = candidate.optJSONObject("content") ?: continue
                        if (content.optString("role", "model") == "model" &&
                            objectList(content, "parts").any { !it.optBoolean("thought") && string(it.opt("text")) }) text = true
                    }
                }
            }
        }
        if (stream) {
            val frame = StringBuilder()
            var errorEvent = false
            // 与聊天桥相同，只有实际收到的空行才能封口。单个换行和 EOF 不能代替空行。
            val wire = raw.replace("\r\n", "\n").replace('\r', '\n')
            var from = 0
            var eventLine = false
            while (from < wire.length) {
                val end = wire.indexOf('\n', from)
                if (end < 0) {
                    if (wire.startsWith("data:", from) || wire.startsWith("event:", from)) error = true
                    break
                }
                val line = wire.substring(from, end)
                from = end + 1
                if (line.isEmpty()) {
                    if (frame.isNotEmpty()) read(frame.toString().trim(), errorEvent)
                    frame.clear()
                    errorEvent = false
                    eventLine = false
                } else if (line.startsWith("data:")) frame.appendLine(line.removePrefix("data:").trimStart())
                else if (line.startsWith("event:")) {
                    eventLine = true
                    if (line.removePrefix("event:").trim() == "error") {
                        errorEvent = true
                        error = true
                    }
                }
            }
            if (eventLine || frame.isNotEmpty()) error = true
        } else read(body)
        return failure ?: when {
            error -> State.ERROR
            !recognized -> State.INVALID
            !text -> State.EMPTY
            stream && !done -> State.ERROR
            else -> State.OK
        }
    }
}
