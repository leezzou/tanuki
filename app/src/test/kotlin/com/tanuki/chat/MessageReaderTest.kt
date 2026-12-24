package com.tanuki.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageReaderTest {
    @Test fun speechChunksPreserveEmojiAndPunctuation() {
        val source = "这是第一行。继续读。abc🌱下一段".repeat(500)
        for (size in listOf(2, 4, 9, 17, 4000)) {
            val parts = readingParts(source, size)
            assertEquals(source, parts.joinToString(""))
            assertTrue(parts.all { it.length in 1..size && !it.last().isHighSurrogate() })
        }
        assertEquals("这是第一行。", readingParts(source, 9).first())
    }
}
