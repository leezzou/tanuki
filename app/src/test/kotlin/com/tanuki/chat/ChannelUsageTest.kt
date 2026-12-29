// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.*
import org.junit.Test

class ChannelUsageTest {
    private fun parse(protocol: String, body: String, sse: Boolean = false, step: Int = 7): ChannelUsage {
        val sink = ByteArrayOutputStream()
        val capture = UsageCapture(sink)
        capture.begin(protocol, 200, sse)
        val bytes = body.toByteArray()
        var start = 0
        while (start < bytes.size) {
            val n = minOf(step, bytes.size - start)
            if (n == 1) capture.write(bytes[start].toInt())
            else capture.write(bytes, start, n)
            start += n
        }
        val result = requireNotNull(capture.finish())
        assertArrayEquals(bytes, sink.toByteArray())
        assertNull(capture.finish())
        assertFalse(result.test)
        assertEquals(200, result.httpStatus)
        return result
    }

    private fun counts(row: ChannelUsage, input: Long?, output: Long?, total: Long?,
                       reasoning: Long? = null, read: Long? = null, write: Long? = null) {
        assertEquals(listOf(input, output, total, reasoning, read, write), listOf(row.inputTokens,
            row.outputTokens, row.totalTokens, row.reasoningTokens, row.cachedTokens, row.cacheWriteTokens))
    }

    private val chatEnd = """{"choices":[{"index":0,"finish_reason":"stop"}]}"""
    private val total = """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":21,"total_tokens":31,"prompt_tokens_details":{"cached_tokens":8},"completion_tokens_details":{"reasoning_tokens":13}}}"""
    private fun data(value: String) = "data: $value\n\n"
    private val done = data("[DONE]")

    @Test fun finalPageAndBlankLinesAcrossEveryBoundary() {
        val first = """{"choices":[{"delta":{"content":"分片中文🌱和转义\"内容","usage":{"prompt_tokens":4000}}}]}"""
        val stream = "\uFEFF: 保活\n\n" + data(first) + data(chatEnd) + data(total) + data(total) + done
        for (eol in listOf("\n", "\r", "\r\n")) {
            for (step in 1..18) {
                val result = parse("chat", stream.replace("\n", eol), true, step)
                assertEquals(UsageOutcome.SUCCESS, result.outcome)
                counts(result, 10, 21, 31, 13, 8)
            }
        }
    }

    @Test fun noTokensAndRealZeroAreDifferent() {
        counts(parse("chat", chatEnd), null, null, null)
        counts(parse("chat", """{"choices":[{"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":0,"completion_tokens":2,"prompt_cache_hit_tokens":0}}"""), 0, 2, 2, read = 0)
        counts(parse("chat", """{"choices":[{"finish_reason":"stop"}],"usage":{"total_tokens":72}}"""), null, null, 72)
        counts(parse("chat", """{"choices":[{"finish_reason":"stop"}],"usage":{"prompt_tokens":"8","completion_tokens":-1,"total_tokens":1.5}}"""), null, null, null)
        counts(parse("chat", """{"choices":[{"finish_reason":"stop"}],"usage":{"prompt_tokens":9223372036854775809,"completion_tokens":7}}"""), null, 7, null)
    }

    @Test fun responseCompletedAndRepeatedFinalStayOneSnapshot() {
        val payload = """{"status":"completed","usage":{"input_tokens":17,"output_tokens":8,"input_tokens_details":{"cached_tokens":2},"output_tokens_details":{"reasoning_tokens":6}}}"""
        val frame = "event: response.completed\ndata: {\"type\":\"response.completed\",\ndata: \"response\":$payload}\n\n"
        for (row in listOf(parse("responses", payload), parse("responses", frame + frame, true, 1))) {
            assertEquals(UsageOutcome.SUCCESS, row.outcome)
            counts(row, 17, 8, 25, 6, 2)
        }
    }

    @Test fun anthropicAndDeepSeekUpdatesAreCumulative() {
        val start = data("""{"type":"message_start","message":{"usage":{"input_tokens":9,"cache_read_input_tokens":13,"cache_creation_input_tokens":5,"output_tokens":1}}}""")
        val delta = data("""{"type":"message_delta","usage":{"output_tokens":7}}""")
        val last = data("""{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":12}}""")
        val stop = data("""{"type":"message_stop"}""")
        val row = parse("messages", start + delta + last + last + stop + stop, true, 1)
        assertEquals(UsageOutcome.SUCCESS, row.outcome)
        counts(row, 27, 12, 39, read = 13, write = 5)
        counts(parse("messages", """{"type":"message","stop_reason":"end_turn","usage":{"input_tokens":2,"output_tokens":3,"cache_creation":{"ephemeral_5m_input_tokens":1,"ephemeral_1h_input_tokens":2}}}"""),
            5, 3, 8, write = 3)
        assertEquals(UsageOutcome.INTERRUPTED, parse("messages", start + delta + last, true).outcome)
    }

    @Test fun geminiPagesIncludeThoughtsToolsAndCacheExactlyOnce() {
        val head = """{"usageMetadata":{"promptTokenCount":7,"cachedContentTokenCount":3,"candidatesTokenCount":1}}"""
        val tail = """{"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":7,"cachedContentTokenCount":3,"candidatesTokenCount":11,"thoughtsTokenCount":4,"toolUsePromptTokenCount":2,"totalTokenCount":24}}"""
        for (row in listOf(parse("gemini", "[$head,$tail]"), parse("gemini", data(head) + data(tail) + data(tail), true))) {
            assertEquals(UsageOutcome.SUCCESS, row.outcome)
            counts(row, 9, 15, 24, 4, 3)
        }
    }

    @Test fun transportAndModelCompletionAreIndependent() {
        for (broken in listOf(done, data(total), data("""{"choices":[{"delta":{"content":"还在进行"}}]}""") + done,
            data(chatEnd) + "data: $total\n", data(chatEnd) + "event: error")) {
            assertEquals(UsageOutcome.INTERRUPTED, parse("chat", broken, true).outcome)
        }
        assertEquals(UsageOutcome.INTERRUPTED, parse("responses", data("""{"type":"response.incomplete","response":{"status":"incomplete","usage":{"output_tokens":4}}}"""), true).outcome)
        assertEquals(UsageOutcome.PROTOCOL, parse("chat", "<html>请登录</html>").outcome)
        assertEquals(UsageOutcome.PROTOCOL, parse("chat", data(chatEnd) + data("{broken"), true).outcome)
        assertEquals(UsageOutcome.PROTOCOL, parse("responses", """{"status":"completed"} garbage""").outcome)
        assertEquals(UsageOutcome.REFUSAL, parse("gemini", """{"promptFeedback":{"blockReason":"SAFETY"}}""").outcome)
    }

    @Test fun structuredFailureAfterCompletionDoesNotDiscloseTextOrInventStatus() {
        for ((code, kind) in mapOf("permission_denied" to UsageOutcome.FORBIDDEN, "authentication_error" to UsageOutcome.AUTH,
            "insufficient_quota" to UsageOutcome.RATE_LIMIT, "model_not_found" to UsageOutcome.MODEL, "api_error" to UsageOutcome.UPSTREAM)) {
            val error = """{"type":"response.failed","response":{"error":{"code":"$code","message":"不得保存的私密内容 401"}}}"""
            val rows = listOf(parse("responses", data(error), true), parse("chat", data(chatEnd) +
                "event: error\ndata: {\"code\":\"$code\"}\n\n", true))
            for (row in rows) {
                assertEquals(kind, row.outcome)
                assertEquals(200, row.httpStatus)
                assertFalse(row.toString().contains("私密"))
            }
        }
    }

    @Test fun finalizationDistinguishesErrorsAndCountsExactlyOnce() {
        for ((status, kind) in mapOf(401 to UsageOutcome.AUTH, 403 to UsageOutcome.FORBIDDEN,
            429 to UsageOutcome.RATE_LIMIT, 404 to UsageOutcome.MODEL, 503 to UsageOutcome.UPSTREAM)) {
            val capture = UsageCapture(ByteArrayOutputStream(), test = true)
            val row = capture.finish(status = status, failed = true)!!
            assertEquals(status, row.httpStatus)
            assertEquals(kind, row.outcome)
            assertTrue(row.test)
            assertNull(capture.finish(status = 200))
        }
        val empty = UsageCapture(ByteArrayOutputStream())
        assertEquals(UsageOutcome.NETWORK, empty.finish(failed = true)!!.outcome)
        val cancelled = UsageCapture(ByteArrayOutputStream())
        cancelled.begin("chat", 200, true)
        cancelled.write(data(total).toByteArray())
        val row = cancelled.finish(failed = true, cancelled = true)!!
        assertEquals(UsageOutcome.CANCELLED, row.outcome)
        counts(row, 10, 21, 31, 13, 8)
    }

    @Test fun excludesNestedTextDottedKeysAndWrongContainerShapes() {
        for (fake in listOf(
            """{"choices":{"finish_reason":"stop"}}""",
            """{"choices.finish_reason":"stop"}""",
            """{"choices":[{"delta":{"content":"支持中文","finish_reason":"stop"}}]}""",
            """{"choices":[{"finish_reason":["stop"]}]}""",
        )) assertNotEquals(UsageOutcome.SUCCESS, parse("chat", fake).outcome)
        val nested = """{"usage.prompt_tokens":15,"choices":[{"finish_reason":"stop","message":{"content":"绝不能记账","usage":{"prompt_tokens":20},"additional":{"usage":{"total_tokens":33}}}}],"usage":{"completion_tokens":[7]}}"""
        val row = parse("chat", nested)
        assertEquals(UsageOutcome.SUCCESS, row.outcome)
        counts(row, null, null, null)
        assertEquals(UsageOutcome.PROTOCOL, parse("responses", data("""{"type":"response.completed"}"""), true).outcome)
        assertNotEquals(UsageOutcome.SUCCESS, parse("messages", data("""{"type":"message_stop"}"""), true).outcome)
    }

    @Test fun badPayloadDoesNotAffectNextCaptureOrDownstream() {
        val malformed = data(chatEnd) + data("[".repeat(256) + "]".repeat(256))
        assertEquals(UsageOutcome.PROTOCOL, parse("chat", malformed, true).outcome)
        val nonUtf8 = data(chatEnd).toByteArray() + byteArrayOf(0xc3.toByte(), 0x28)
        val sink = ByteArrayOutputStream()
        val broken = UsageCapture(sink)
        broken.begin("chat", 200, true)
        broken.write(nonUtf8)
        assertEquals(UsageOutcome.PROTOCOL, broken.finish()!!.outcome)
        assertArrayEquals(nonUtf8, sink.toByteArray())
        val next = parse("chat", """{"\u0063hoices":[{"finish_reason":"stop"}],"usage":{"prompt_tokens":2,"completion_tokens":8}}""")
        assertEquals(UsageOutcome.SUCCESS, next.outcome)
        counts(next, 2, 8, 10)
    }

    @Test fun successRequiresUpstreamCompletionNotHttpOrPlainText() {
        assertEquals(UsageOutcome.PROTOCOL, parse("gemini", """{"usageMetadata":{"promptTokenCount":12}}""").outcome)
        assertEquals(UsageOutcome.PROTOCOL, parse("unknown", chatEnd).outcome)
        assertEquals(UsageOutcome.INTERRUPTED, parse("gemini", data("""{"candidates":[{"finishReason":"MAX_TOKENS"}]}"""), true).outcome)
        assertEquals(UsageOutcome.INTERRUPTED, parse("chat", data("""{"choices":[{"finish_reason":"length"}]}"""), true).outcome)
        val failed = UsageCapture(ByteArrayOutputStream())
        failed.begin("chat", 200, true)
        failed.write((data(chatEnd) + done).toByteArray())
        assertEquals(UsageOutcome.INTERRUPTED, failed.finish(failed = true)!!.outcome)
        val bad = UsageCapture(ByteArrayOutputStream())
        bad.begin("chat", 503, false)
        bad.write(total.toByteArray())
        val upstream = bad.finish()!!
        assertEquals(UsageOutcome.UPSTREAM, upstream.outcome)
        counts(upstream, null, null, null)
    }

    @Test fun numericErrorInsideEventDoesNotPretendAnHttpFailure() {
        val row = parse("gemini", data("""{"error":{"code":403,"message":"忽略 401"}}"""), true)
        assertEquals(200, row.httpStatus)
        assertEquals(UsageOutcome.FORBIDDEN, row.outcome)
        assertEquals(UsageOutcome.UPSTREAM, parse("chat", data("""{"error":{"message":"忽略 401"}}"""), true).outcome)
        assertEquals(UsageOutcome.RATE_LIMIT, parse("messages", "event:error\ndata:{\"error\":{\"type\":\"rate_limit_error\"}}\n\n", true).outcome)
    }

    @Test fun explicitCountsReplacePreviousPagesAndNeverDoubleCount() {
        val first = data("""{"usage":{"prompt_tokens":42,"completion_tokens":5,"total_tokens":47}}""")
        val last = data("""{"usage":{"prompt_tokens":0,"completion_tokens":10}}""")
        counts(parse("chat", first + last + data(chatEnd) + done, true), 0, 10, 10)
        val estimate = """{"choices":[{"finish_reason":"stop"}],"usage":{"prompt_tokens":55,"completion_tokens":12,"total_tokens":67,"magpie_estimated":{"prompt_tokens":55},"magpie_cache_unknown":true,"cached_tokens":0}}"""
        counts(parse("chat", estimate), null, 12, null)
        counts(parse("responses", """{"status":"completed","usage":{"input_tokens":9223372036854775807,"output_tokens":2}}"""),
            Long.MAX_VALUE, 2, null)
        val cache = """{"status":"completed","usage":{"input_tokens":100,"input_tokens_details":{"cached_tokens":30,"cache_write_tokens":25},"output_tokens":5,"output_tokens_details":{"reasoning_tokens":1}}}"""
        counts(parse("responses", cache), 100, 5, 105, 1, 30, 25)
    }

    @Test fun oneRequestCannotSettleTwiceEvenFromConcurrentCleanup() {
        val capture = UsageCapture(ByteArrayOutputStream())
        capture.begin("chat", 200, false)
        capture.write(chatEnd.toByteArray())
        val results = java.util.concurrent.ConcurrentLinkedQueue<ChannelUsage>()
        val latch = java.util.concurrent.CountDownLatch(1)
        val workers = List(8) { Thread {
            latch.await()
            capture.finish()?.let { results.add(it) }
        }.apply { start() } }
        latch.countDown()
        workers.forEach { it.join(3000) }
        assertEquals(UsageOutcome.SUCCESS, results.single().outcome)
    }

    @Test fun originalSinkIsNeverDelayedAndItsFailureIsNotSwallowed() {
        val sink = object : OutputStream() {
            var bytes = 0
            var flushes = 0
            var closed = false
            override fun write(value: Int) { bytes++ }
            override fun flush() { flushes++ }
            override fun close() { closed = true }
        }
        val capture = UsageCapture(sink)
        capture.begin("chat", 200, true)
        capture.write("data:{not-json}".toByteArray())
        capture.flush()
        assertEquals(15, sink.bytes)
        assertEquals(1, sink.flushes)
        assertFalse(sink.closed)
        capture.write(ByteArray(4098) { 65 })
        capture.write(10)
        assertEquals(4114, sink.bytes)
        capture.finish()
        assertFalse(sink.closed)
        capture.close()
        assertTrue(sink.closed)
        val error = IOException("仅用于测试宿主传输错误")
        val fault = UsageCapture(object : OutputStream() {
            override fun write(value: Int) { throw error }
        })
        fault.begin("chat", 200, true)
        assertSame(error, assertThrows(IOException::class.java) { fault.write(65) })
        assertEquals(UsageOutcome.INTERRUPTED, fault.finish(failed = true)!!.outcome)
    }

    @Test fun ignoresCountsAfterDoneAndRejectsFalseCompletionMarkers() {
        val stream = data(chatEnd) + data(total) + done + data("""{"usage":{"prompt_tokens":1200,"completion_tokens":800}}""")
        val row = parse("chat", stream, true)
        assertEquals(UsageOutcome.PROTOCOL, row.outcome)
        counts(row, 10, 21, 31, 13, 8)
        val malformed = data("""{"type":"response.completed","response":true}""")
        assertEquals(UsageOutcome.PROTOCOL, parse("responses", malformed, true).outcome)
        val falseError = """{"choices":[{"finish_reason":"stop"}],"error":false}"""
        assertEquals(UsageOutcome.SUCCESS, parse("chat", falseError).outcome)
    }

    @Test fun handlesMultibyteAndCrLfAtDecoderBoundary() {
        for (padding in 4085..4100) {
            val stream = ":" + "a".repeat(padding) + "🌱\r\n\r\n" + data(chatEnd) + data(total) + done
            val row = parse("chat", stream, true, 4096)
            assertEquals(UsageOutcome.SUCCESS, row.outcome)
            counts(row, 10, 21, 31, 13, 8)
        }
    }

    @Test fun invalidAndMissingHeadersAreNeverSuccess() {
        val noHeaders = UsageCapture(ByteArrayOutputStream())
        assertEquals(UsageOutcome.PROTOCOL, noHeaders.finish()!!.outcome)
        val repeated = UsageCapture(ByteArrayOutputStream())
        repeat(2) { repeated.begin("chat", 200, false) }
        repeated.write(chatEnd.toByteArray())
        assertEquals(UsageOutcome.PROTOCOL, repeated.finish()!!.outcome)
        for ((status, outcome) in mapOf(302 to UsageOutcome.PROTOCOL, 402 to UsageOutcome.RATE_LIMIT,
            408 to UsageOutcome.NETWORK, 502 to UsageOutcome.UPSTREAM, 599 to UsageOutcome.UPSTREAM)) {
            val capture = UsageCapture(ByteArrayOutputStream())
            capture.begin("responses", status, false)
            val result = capture.finish(failed = true)!!
            assertEquals(outcome, result.outcome)
            assertEquals(status, result.httpStatus)
        }
    }

    @Test fun hugeFinalDoesNotRequireASecondCopyOfReply() {
        var copied = 0L
        val sink = object : OutputStream() {
            override fun write(value: Int) { copied++ }
            override fun write(b: ByteArray, off: Int, len: Int) { copied += len }
        }
        val capture = UsageCapture(sink)
        capture.begin("responses", 200, true)
        val prefix = "data: {\"type\":\"response.completed\",\"response\":{\"output\":[{\"text\":\"".toByteArray()
        val chunk = "分片🌱".repeat(1024).toByteArray()
        val suffix = "\"}],\"status\":\"completed\",\"usage\":{\"input_tokens\":12,\"output_tokens\":17}}}\n\n".toByteArray()
        capture.write(prefix)
        repeat(4096) { capture.write(chunk) }
        capture.write(suffix)
        assertEquals(prefix.size + 4096L * chunk.size + suffix.size, copied)
        val row = capture.finish()!!
        assertEquals(UsageOutcome.SUCCESS, row.outcome)
        counts(row, 12, 17, 29)
    }

    @Test fun typedRefusalsBeatSuccessWithoutDiscardingTokenReceipts() {
        val long = "拒绝".repeat(90)
        val first = """{"choices":[{"delta":{"refusal":"$long"}}]}"""
        val reply = """{"choices":[{"message":{"refusal":"$long"},"finish_reason":"stop"}],"usage":{"total_tokens":31}}"""
        val items = """[{"type":"message","content":[{"type":"refusal","refusal":"不支持"},{"type":"output_text","text":"尾部"}]}]"""
        val full = """{"status":"completed","output":$items,"usage":{"total_tokens":31}}"""
        val end = """{"type":"response.completed","response":{"status":"completed","usage":{"total_tokens":31}}}"""
        val blocked = """{"candidates":[{"safetyRatings":[{"blocked":true},{"blocked":false}],"finishReason":"STOP"}],"usageMetadata":{"totalTokenCount":31}}"""
        val cases = listOf(
            parse("chat", reply),
            parse("chat", data(first) + data(chatEnd) + data(total) + done, true, 1),
            parse("responses", full),
            parse("responses", data("""{"type":"response.completed","response":$full}"""), true),
            parse("responses", data("""{"type":"response.content_part.done","part":{"type":"refusal"}}""") + data(end), true),
            parse("responses", data("""{"type":"response.output_item.done","item":{"content":[{"type":"refusal"}]}}""") + data(end), true),
            parse("responses", data("""{"type":"response.refusal.delta","delta":"$long"}""") + data(end), true),
            parse("responses", data("""{"type":"response.refusal.done"}""") + data(end), true),
            parse("gemini", blocked), parse("gemini", data(blocked), true),
        )
        for ((index, result) in cases.withIndex()) {
            assertEquals("case $index", "REFUSAL", result.outcome.name)
            assertEquals(31L, result.totalTokens)
        }
    }

    @Test fun unrelatedRefusalFieldsInsideToolArgumentsAndEmptyValuesAreNotDecisions() {
        val tool = """{"refusal":"无关","type":"refusal","blocked":true,"safetyRatings":[{"blocked":true}]}"""
        for (result in listOf(
            parse("chat", """{"choices":[{"message":{"refusal":null,"tool_calls":[$tool]},"delta":{"refusal":""},"finish_reason":"tool_calls"}]}"""),
            parse("responses", """{"status":"completed","output":[{"type":"function_call","arguments":$tool}]}"""),
            parse("gemini", """{"candidates":[{"safetyRatings":[{"blocked":false}],"content":{"parts":[$tool]},"finishReason":"STOP"}]}""")
        )) assertEquals(UsageOutcome.SUCCESS, result.outcome)
    }

    @Test fun messageCacheCanReportOneOrBothIntervalsOrAnExplicitTotal() {
        fun capture(detail: String) = parse("messages", """{"type":"message","stop_reason":"end_turn","usage":{"input_tokens":2,"output_tokens":3,$detail}}""")
        for (period in listOf("5m", "1h")) {
            val detail = """"cache_creation":{"ephemeral_${period}_input_tokens":7}"""
            counts(capture(detail), 9, 3, 12, write = 7)
            counts(capture(""""cache_creation_input_tokens":3,$detail"""), 5, 3, 8, write = 3)
        }
        counts(capture(""""cache_creation":{}"""), 2, 3, 5)
        counts(capture(""""cache_creation":{"ephemeral_5m_input_tokens":0}"""), 2, 3, 5, write = 0)
        counts(capture(""""cache_creation":{"ephemeral_5m_input_tokens":7,"ephemeral_1h_input_tokens":1}"""),
            10, 3, 13, write = 8)
    }
}
