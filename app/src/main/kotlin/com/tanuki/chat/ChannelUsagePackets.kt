// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

/** 同一请求的多帧用量是累计快照。只更新本帧有值的字段，明确报告的 0 也是有效更新。 */
internal class ChannelUsagePackets {
    var failure: UsageOutcome? = null
        private set
    var complete = false
        private set
    private var messageStarted = false
    private var messageReason = false
    private var input: Long? = null
    private var output: Long? = null
    private var total: Long? = null
    private var reasoning: Long? = null
    private var cached: Long? = null
    private var creation: Long? = null
    private var shortCache: Long? = null
    private var longCache: Long? = null
    private var toolInput: Long? = null
    private var messages = false
    private var gemini = false
    private var estimatedInput = false
    private var estimatedOutput = false

    fun reject(reason: UsageOutcome) {
        if (failure == null) failure = reason
    }

    fun accept(protocol: String, sse: Boolean, event: String?, item: Map<String, Any>) {
        val type = item["type"] as? String
        val status = item["response.status"] ?: item["status"]
        if (event == "error" || type == "error" || "error" in item || "response.error" in item ||
            type == "response.failed" || status == "failed") {
            reject(errorType(item))
        }
        if (sse && !event.isNullOrEmpty() && event != "error" &&
            (protocol == "messages" || protocol == "responses") && event != type) {
            reject(UsageOutcome.PROTOCOL)
        }
        val oldInput = input
        val oldOutput = output
        val oldRead = cached
        val oldWrite = cacheWrites()
        val oldThinking = reasoning
        val oldTools = toolInput
        when (protocol) {
            "chat" -> {
                openAi(item, "usage", chat = true)
                if (item["chatRefusal"] == true) reject(UsageOutcome.REFUSAL)
                when (item["choices.finish_reason"]) {
                    null -> Unit
                    "stop", "tool_calls", "function_call" -> complete = true
                    "length" -> reject(UsageOutcome.INTERRUPTED)
                    "content_filter" -> reject(UsageOutcome.REFUSAL)
                    else -> reject(UsageOutcome.PROTOCOL)
                }
            }
            "responses" -> {
                if (item["responsesRefusal"] == true || type == "response.refusal.delta" ||
                    type == "response.refusal.done") reject(UsageOutcome.REFUSAL)
                openAi(item, "usage", chat = false)
                openAi(item, "response.usage", chat = false)
                when {
                    type == "response.incomplete" || type == "response.cancelled" ||
                        status == "incomplete" || status == "cancelled" -> reject(UsageOutcome.INTERRUPTED)
                    type == "response.completed" && (item["response"] != true || status != null && status != "completed") ->
                        reject(UsageOutcome.PROTOCOL)
                    type == "response.completed" || !sse && status == "completed" -> complete = true
                }
            }
            "messages" -> {
                messages = true
                if (type == "message_start") {
                    if (messageStarted || item["message"] != true) reject(UsageOutcome.PROTOCOL)
                    messageStarted = true
                    anthropic(item, "message.usage")
                }
                anthropic(item, "usage")
                when (item["delta.stop_reason"] ?: item["stop_reason"]) {
                    null -> Unit
                    "end_turn", "stop_sequence", "tool_use" -> messageReason = true
                    "refusal" -> reject(UsageOutcome.REFUSAL)
                    "max_tokens", "model_context_window_exceeded", "pause_turn" -> reject(UsageOutcome.INTERRUPTED)
                    else -> reject(UsageOutcome.PROTOCOL)
                }
                if (sse && type == "message_stop") {
                    if (messageStarted && messageReason) complete = true else reject(UsageOutcome.PROTOCOL)
                } else if (!sse && (type == null || type == "message") && messageReason) complete = true
            }
            "gemini" -> {
                gemini = true
                geminiCounts(item)
                if (item["geminiRefusal"] == true || "promptFeedback.blockReason" in item)
                    reject(UsageOutcome.REFUSAL)
                when (item["candidates.finishReason"]) {
                    null -> Unit
                    "STOP" -> complete = true
                    "SAFETY", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "RECITATION", "IMAGE_SAFETY" ->
                        reject(UsageOutcome.REFUSAL)
                    "MAX_TOKENS" -> reject(UsageOutcome.INTERRUPTED)
                    else -> reject(UsageOutcome.MODEL)
                }
            }
            else -> reject(UsageOutcome.PROTOCOL)
        }
        // 新快照修订某一分量却未重报总数时，不能沿用上页的旧总数。
        val changed = input != oldInput || output != oldOutput ||
            messages && (cached != oldRead || cacheWrites() != oldWrite) ||
            gemini && (reasoning != oldThinking || toolInput != oldTools)
        val supplied = when (protocol) {
            "responses" -> item["response.usage.total_tokens"] ?: item["usage.total_tokens"]
            "messages" -> item["usage.total_tokens"] ?: item["message.usage.total_tokens"]
            "gemini" -> item["usageMetadata.totalTokenCount"]
            else -> item["usage.total_tokens"]
        }
        if (supplied is Long) total = supplied else if (changed) total = null
    }

    private fun openAi(row: Map<String, Any>, prefix: String, chat: Boolean) {
        if (row[prefix] != true) return
        val prompt = if (chat) "prompt_tokens" else "input_tokens"
        val completion = if (chat) "completion_tokens" else "output_tokens"
        val inDetail = if (chat) "prompt_tokens_details" else "input_tokens_details"
        val outDetail = if (chat) "completion_tokens_details" else "output_tokens_details"
        fun n(field: String) = row["$prefix.$field"] as? Long
        input = n(prompt) ?: input
        output = n(completion) ?: output
        cached = n("$inDetail.cached_tokens") ?: n("prompt_cache_hit_tokens") ?: n("cached_tokens")
            ?: n("cache_read_input_tokens") ?: cached
        creation = n("$inDetail.cache_write_tokens") ?: n("cache_creation_input_tokens") ?: creation
        reasoning = n("$outDetail.reasoning_tokens") ?: n("reasoning_tokens") ?: reasoning
        if (row["$prefix.magpie_cache_unknown"] == true) { cached = null; creation = null }
        // 外部网关为上下文展示附带的估算值不属于供应商实报。
        if ((n("magpie_estimated.prompt_tokens") ?: 0) > 0) estimatedInput = true
        if ((n("magpie_estimated.completion_tokens") ?: 0) > 0) estimatedOutput = true
    }

    private fun anthropic(row: Map<String, Any>, prefix: String) {
        if (row[prefix] != true) return
        fun n(field: String) = row["$prefix.$field"] as? Long
        input = n("input_tokens") ?: input
        output = n("output_tokens") ?: output
        reasoning = n("output_tokens_details.reasoning_tokens") ?: n("reasoning_tokens") ?: reasoning
        cached = n("cache_read_input_tokens") ?: cached
        creation = n("cache_creation_input_tokens") ?: creation
        shortCache = n("cache_creation.ephemeral_5m_input_tokens") ?: shortCache
        longCache = n("cache_creation.ephemeral_1h_input_tokens") ?: longCache
        if (row["$prefix.magpie_cache_unknown"] == true) {
            cached = null
            creation = null
            shortCache = null
            longCache = null
        }
    }

    private fun geminiCounts(row: Map<String, Any>) {
        if (row["usageMetadata"] != true) return
        fun n(field: String) = row["usageMetadata.$field"] as? Long
        input = n("promptTokenCount") ?: input
        output = n("candidatesTokenCount") ?: output
        toolInput = n("toolUsePromptTokenCount") ?: toolInput
        reasoning = n("thoughtsTokenCount") ?: reasoning
        cached = n("cachedContentTokenCount") ?: cached
    }

    // 供应商可以只报告一种缓存寿命。总项存在时优先，分项完全缺失时保留未知。
    private fun cacheWrites(): Long? {
        creation?.let { return it }
        if (shortCache == null && longCache == null) return null
        return sum(shortCache ?: 0L, longCache ?: 0L)
    }

    fun result(outcome: UsageOutcome, http: Int?, test: Boolean): ChannelUsage {
        val write = cacheWrites()
        // Messages 将缓存读写与普通输入分列。Gemini 的提示已含缓存，思考与候选输出分列。
        val prompt = when {
            estimatedInput -> null
            messages && write == null && shortCache != null && longCache != null -> null
            messages -> sum(sum(input, cached ?: 0), write ?: 0)
            gemini -> sum(input, toolInput ?: 0)
            else -> input
        }
        val generated = when {
            estimatedOutput -> null
            gemini -> sum(output, reasoning ?: 0)
            else -> output
        }
        val all = if (estimatedInput || estimatedOutput) null else total ?: sum(prompt, generated)
        return ChannelUsage(outcome, http, test, prompt, generated, all, reasoning, cached, write)
    }

    private fun sum(a: Long?, b: Long?): Long? =
        if (a == null || b == null || a > Long.MAX_VALUE - b) null else a + b

    // 只识别预定义的结构化字段。不根据自由文本猜 HTTP 码，也不保留上游错误说明。
    private fun errorType(row: Map<String, Any>): UsageOutcome {
        for (key in errorKeys) {
            val value = row[key] ?: continue
            if (value is Long && value in 400L..599L) return usageHttpFailure(value.toInt())
            if (value !is String) continue
            when (value.lowercase()) {
                "invalid_api_key", "authentication_error", "unauthenticated", "unauthorized" -> return UsageOutcome.AUTH
                "permission_denied", "permission_error", "forbidden" -> return UsageOutcome.FORBIDDEN
                "insufficient_quota", "resource_exhausted", "rate_limit_error", "rate_limit_exceeded" ->
                    return UsageOutcome.RATE_LIMIT
                "invalid_request_error", "invalid_argument", "model_not_found", "not_found", "not_found_error",
                "context_length_exceeded", "invalid_model" -> return UsageOutcome.MODEL
                "api_error", "overloaded_error", "server_error", "unavailable", "internal" -> return UsageOutcome.UPSTREAM
            }
        }
        return UsageOutcome.UPSTREAM
    }

    private companion object {
        val errorKeys = listOf("error.code", "error.status", "error.type",
            "response.error.code", "response.error.status", "response.error.type", "code", "status", "type")
    }
}
