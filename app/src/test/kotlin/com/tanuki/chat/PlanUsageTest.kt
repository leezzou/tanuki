package com.tanuki.chat

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class PlanUsageTest {
    @Test
    fun sseLimitsAfterSuccessfulHeadersReachOnlyTheRelevantPlan() {
        val observed = mutableListOf<Boolean>()
        val output = ByteArrayOutputStream()
        val relay = PlanUsageStream(output, observed::add)
        fun emit(text: String) =
            text.toByteArray().toList().chunked(5).forEach {
                relay.write(it.toByteArray(), 0, it.size)
            }
        val code = "subscription_sharing_usage_limit_exceeded"
        val failed = """{"type":"response.failed","response":{"error":{"code":"$code"}}}"""
        val normal = """{"type":"response.output_text.delta","delta":"$code"}"""
        val line = "data: $normal\n\nevent: response.failed\r\ndata: $failed\r\n\r\n"
        emit(line)
        assertEquals(listOf(true), observed)
        assertEquals(line, output.toString("UTF-8"))
        emit("data: " + failed.replace(code, "subscription_sharing_usage_unavailable") + "\n\n")
        emit("data: " + failed.replace(code, "other") + "\n\n")
        assertEquals(listOf(true, true), observed)
        emit("data: {\"type\":\"response.completed\"}\n\n")
        assertEquals(listOf(true, true, false), observed)
    }

    @Test
    fun malformedAndNestedTextNeverBecomesAnAccountNotice() {
        val events = mutableListOf<Boolean>()
        val relay = PlanUsageStream(ByteArrayOutputStream(), events::add)
        val code = "subscription_sharing_usage_limit_exceeded"
        relay.write(("data: " + "[".repeat(1024) + code + "\n").toByteArray())
        relay.write(("data: " + "x".repeat(90000) + code + "\n\n").toByteArray())
        relay.write("data: {\"type\":\"error\",\"message\":\"$code\"}\n\n".toByteArray())
        assertTrue(events.isEmpty())
        assertTrue(planUsageError("""{"error":{"code":"$code"}}"""))
        assertFalse(planUsageError("""{"error":{"message":"$code"}}"""))
    }
}
