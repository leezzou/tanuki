package com.tanuki.chat

import org.junit.Assert.*
import org.junit.Test

class ChannelPassesTest {
    private var time = 1L
    private val passes = ChannelPasses { time }
    private fun ticket() = passes.issue("host","deepseek-account","vendor/model")

    @Test fun useOnceAndBindToBothEndpointAndModel() {
        val key = ticket()
        assertEquals("deepseek-account",passes.consume("host",key,"vendor/model"))
        assertNull(passes.consume("host",key,"vendor/model"))
        assertNull(passes.consume("foreign",ticket(),"vendor/model"))
        assertNull(passes.consume("host",ticket(),"vendor/secret"))
    }

    @Test fun staleOrFloodedRequestsFailClosed() {
        val key = ticket()
        repeat(127) { ticket() }
        assertTrue(runCatching { ticket() }.isFailure)
        time += 15_000
        assertNull(passes.consume("host",key,"vendor/model"))
        assertNotNull(ticket())
        assertTrue(runCatching { passes.issue("host","any","../model") }.isFailure)
    }
}
