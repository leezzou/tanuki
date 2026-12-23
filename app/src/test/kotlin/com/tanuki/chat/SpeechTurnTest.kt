package com.tanuki.chat

import org.junit.Assert.*
import org.junit.Test

class SpeechTurnTest {
    private fun connected() = SpeechTurn().apply {
        start()
        assertEquals("starting", phase.key)
        assertTrue(ready(token))
    }

    @Test fun partialIsOnlyCaptionAndOneFinalCanBeSent() {
        val call = connected()
        val id = call.token
        assertTrue(call.hearing(id, "天气"))
        assertEquals("listening", call.phase.key)
        assertEquals("天气", call.caption)
        assertNull(call.finish(id, "  "))
        assertEquals("今天天气", call.finish(id, " 今天天气 "))
        assertEquals("waiting", call.phase.key)
        assertNull(call.finish(id, "重复"))
        assertFalse(call.hearing(id, "过期"))
        assertEquals("今天天气", call.caption)
        assertTrue(call.speak("晴天"))
        assertEquals("speaking", call.phase.key)
        assertFalse(call.speak("重复"))
        val reading = call.token
        assertTrue(call.resume())
        assertFalse(call.resume())
        assertFalse(call.accepts(id))
        assertFalse(call.accepts(reading))
        assertTrue(call.accepts(call.token))
    }

    @Test fun muteAndHangupInvalidateOldCallbacksAcrossNewTurnsAndCalls() {
        val call = connected()
        val first = call.token
        call.mute()
        assertTrue(call.muted)
        assertEquals("muted", call.phase.key)
        assertNull(call.finish(first, "静音后回调"))
        call.mute()
        val next = call.token
        assertFalse(call.muted)
        assertNull(call.finish(first, "恢复后回调"))
        call.end()
        assertEquals("", call.phase.key)
        assertEquals("", call.caption)
        assertNull(call.finish(next, "挂断后回调"))
        call.start()
        assertFalse(call.ready(first))
        assertTrue(call.ready(call.token))
        assertNull(call.finish(next, "上一通"))
    }

    @Test fun mutedMicrophoneNeverReopensDuringStartupWaitingOrReading() {
        val call = SpeechTurn()
        call.start()
        val startup = call.token
        call.mute()
        assertTrue(call.ready(startup))
        assertEquals("muted", call.phase.key)
        call.mute()
        assertEquals("甲", call.finish(call.token, "甲"))
        call.mute()
        assertEquals("waiting", call.phase.key)
        assertTrue(call.speak("乙"))
        val speech = call.token
        call.mute()
        call.mute()
        assertEquals(speech, call.token)
        assertTrue(call.resume())
        assertEquals("muted", call.phase.key)
        assertFalse(call.accepts(call.token))
    }

    @Test fun interruptedAndFailedTurnsRejectLateReplies() {
        val call = connected()
        call.finish(call.token, "甲")
        assertTrue(call.resume())
        assertFalse(call.speak("打断后的旧回复"))
        val current = call.token
        call.end("设备没有语音服务")
        assertNull(call.finish(current, "晚到"))
        assertFalse(call.speak("已失败"))
        assertEquals("error", call.phase.key)
        assertFalse(call.muted)
        call.mute()
        assertFalse(call.muted)
    }

    @Test fun audioConflictRetriesAreBoundedAndRequireNewRecognizer() {
        val call = connected()
        val input = call.input
        repeat(2) {
            val old = input.open()
            assertTrue(input.retry(old))
            assertFalse(input.retry(old))
            assertNull(input.receive(old, "迟到", true, 100))
        }
        assertFalse(input.retry(input.open()))
        assertEquals("恢复", input.receive(input.open(), "恢复", true, 100)?.sentence)
        call.resume()
        assertTrue(input.retry(input.open()))
    }

    @Test fun speechChunksRespectLengthAndSurrogatePairsWithoutLosingText() {
        val text = "汉字中文🙂你好。\n" + "hello ".repeat(400) + "🦝".repeat(200)
        for (limit in listOf(2, 5, 32, 320)) {
            val pieces = speechChunks(text, limit).toList()
            assertEquals(text, pieces.joinToString(""))
            for (piece in pieces) {
                assertTrue(piece.length in 1..limit)
                assertFalse(piece.last().isHighSurrogate())
                assertFalse(piece.first().isLowSurrogate())
            }
        }
        assertTrue(speechChunks("", 10).none())
    }
}

class SpeechStreamTest {
    private val call = SpeechTurn().apply {
        start()
        check(ready(token))
        check(finish(token, "问题") != null)
    }
    private val id = requireNotNull(call.responseId)
    private fun push(text: String, final: Boolean = false) = call.offer(id, text, final)
    private fun read(limit: Int = 320) = call.advance(limit)

    @Test fun onlyCompleteSentencesStartBeforeTheFinalSignal() {
        assertTrue(push("第一"))
        assertEquals(SpeechStep.Waiting, read())
        assertTrue(push("第一句。第二"))
        assertEquals(SpeechStep.Read("第一句。"), read())
        assertEquals("speaking", call.phase.key)
        assertEquals(SpeechStep.Waiting, read())
        assertEquals("waiting", call.phase.key)
        assertFalse(call.accepts(call.token))
        assertFalse(push("第一句。第二"))
        assertTrue(push("第一句。第二句！尾巴"))
        assertEquals(SpeechStep.Read("第二句！"), read())
        assertTrue(push("第一句。第二句！尾巴", final = true))
        assertFalse(push("迟到的改写。"))
        assertEquals(SpeechStep.Read("尾巴"), read())
        assertEquals(SpeechStep.Resume, read())
        assertTrue(call.accepts(call.token))
        assertFalse(push("迟到的终稿", final = true))
    }

    @Test fun finalCanMatchAnAlreadySpokenSentenceExactly() {
        assertTrue(push("好了。"))
        assertEquals(SpeechStep.Read("好了。"), read())
        assertEquals(SpeechStep.Waiting, read())
        assertTrue(push("好了。", final = true))
        assertEquals(SpeechStep.Resume, read())
        assertEquals(SpeechStep.Inactive, read())
    }

    @Test fun revisionsDiscardUnspokenTextAndRespectToolBoundaries() {
        assertTrue(push("先检查。待丢弃。错误的半句"))
        assertEquals(SpeechStep.Read("先检查。"), read())
        assertTrue(push(""))
        assertEquals(SpeechStep.Waiting, read())
        assertFalse(call.accepts(call.token))
        assertTrue(push("先检"))
        assertEquals(SpeechStep.Waiting, read())
        assertTrue(push("先检查。新版结论。剩下"))
        assertEquals(SpeechStep.Read("新版结论。"), read())
        assertTrue(push("新版结论。最终补充", final = true))
        assertEquals(SpeechStep.Read("最终补充"), read())
        assertEquals(SpeechStep.Resume, read())
    }

    @Test fun muteAndInterruptNeverReplayOldStreams() {
        assertTrue(push("一。二。"))
        assertEquals(SpeechStep.Read("一。"), read())
        call.mute()
        assertTrue(call.resume())
        assertEquals("muted", call.phase.key)
        assertEquals(SpeechStep.Inactive, read())
        call.mute()
        assertNotNull(call.finish(call.token, "新问题"))
        assertFalse(push("旧回复。", final = true))
        assertFalse(push("旧快照。"))
        assertTrue(call.offer(call.responseId!!, "新回复。", true))
        assertEquals(SpeechStep.Read("新回复。"), read())
        call.mute()
        assertEquals(SpeechStep.Resume, read())
        assertEquals("muted", call.phase.key)
        call.end()
        assertNull(call.responseId)
        assertEquals(SpeechStep.Inactive, read())
    }

    @Test fun finalOnlyAndConsecutiveRepeatsStillWork() {
        assertTrue(push("可以。可以。", final = true))
        repeat(2) { assertEquals(SpeechStep.Read("可以。"), read()) }
        assertEquals(SpeechStep.Resume, read())
    }

    @Test fun longSentenceDoesNotSplitEmojiAndDecimalIsNotTheEnd() {
        assertTrue(push("浓度 0."))
        assertEquals(SpeechStep.Waiting, read())
        val sentence = "浓度 0.25。" + "🦝".repeat(17) + "！"
        assertTrue(push(sentence, final = true))
        val spoken = StringBuilder()
        while (true) {
            val item = read(5)
            if (item == SpeechStep.Resume) break
            val text = (item as SpeechStep.Read).text
            assertTrue(text.length <= 5)
            assertFalse(text.first().isLowSurrogate())
            assertFalse(text.last().isHighSurrogate())
            spoken.append(text)
        }
        assertEquals(sentence, spoken.toString())
    }

    @Test fun appendingWhileReadingKeepsLongSentenceCursorAndConsumesTheFinalOnlyOnce() {
        val original = "0123456789abcdefghijk。"
        assertTrue(push(original))
        assertEquals(SpeechStep.Read("012345"), read(6))
        assertTrue(push(original + "新"))
        assertTrue(push(original + "新句！"))
        assertEquals(SpeechStep.Read("6789ab"), read(6))
        assertTrue(push(original + "新句！", final = true))
        assertFalse(push(original, final = true))
        assertEquals(SpeechStep.Read("cdefgh"), read(6))
        assertEquals(SpeechStep.Read("ijk。"), read(6))
        assertEquals(SpeechStep.Read("新句！"), read(6))
        assertEquals(SpeechStep.Resume, read())
    }

    @Test fun nonFinalPeriodsInDomainsAndTrailingQuotesDoNotProduceExtraUtterances() {
        assertTrue(push("Visit example.org"))
        assertEquals(SpeechStep.Waiting, read())
        assertTrue(push("Visit example.org."))
        assertEquals(SpeechStep.Read("Visit example.org."), read())
        assertTrue(push("Visit example.org.”", final = true))
        assertEquals(SpeechStep.Resume, read())
    }

    @Test fun failureAndBlankFinalClearTheReplyAndDenyStaleCallbacks() {
        assertTrue(push("未确认的片段"))
        assertTrue(push("", final = true))
        assertEquals(SpeechStep.Empty, read())
        call.end("等待回复超时")
        assertEquals("error", call.phase.key)
        assertNull(call.responseId)
        assertFalse(push("迟到的终稿", final = true))
        assertEquals(SpeechStep.Inactive, read())
    }
}
