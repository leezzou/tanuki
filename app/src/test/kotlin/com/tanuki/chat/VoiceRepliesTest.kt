package com.tanuki.chat

import com.tanuki.ui.DshNativeState
import com.tanuki.web.DshMessage
import com.tanuki.web.DshMessageRole
import com.tanuki.web.DshSession
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class VoiceRepliesTest {
    @Test fun delayedHistoryAndUnconfirmedPromptCannotSupplySpeech() {
        val initial = DshNativeState(selectedId = "A", sessions = listOf(
            DshSession("A", "语音", 0L, false, false, true, 12)
        ))
        val reply = DshVoiceReply(initial, "再说一遍")
        val spoken = mutableListOf<String>()
        val delayed = initial.copy(messages = listOf(
            DshMessage(10, DshMessageRole.USER, "再说一遍", 1),
            DshMessage(11, DshMessageRole.ASSISTANT, "旧历史", 2),
            DshMessage(13, DshMessageRole.ASSISTANT, "已打断的尾句", 3),
            DshMessage(-1, DshMessageRole.USER, "再说一遍", 4, pending = true)
        ))
        assertFalse(reply.observe(delayed) { spoken += it })
        val stale = delayed.copy(running = true, streamingText = "上一轮。")
        assertFalse(reply.observe(stale) { spoken += it })
        val echoed = stale.copy(messages = stale.messages.dropLast(1) +
            DshMessage(14, DshMessageRole.USER, "再说一遍", 5))
        assertFalse(reply.observe(echoed) { spoken += it })
        assertFalse(reply.observe(echoed.copy(running = false)) { spoken += it })
        assertNull(reply.answer)
        assertTrue(spoken.isEmpty())
        assertFalse(reply.observe(echoed.copy(streamingText = "新回答。")) { spoken += it })
        val done = echoed.copy(running = false, streamingText = "", messages = echoed.messages +
            DshMessage(15, DshMessageRole.ASSISTANT, "新回答。", 6))
        assertTrue(reply.observe(done) { spoken += it })
        assertEquals(listOf("新回答。"), spoken)
        assertEquals("新回答。", reply.answer)
    }

    @Test fun voiceDoesNotReadOrCancelAnInterveningPromptEvenWhenTextRepeats() {
        val state = DshNativeState(selectedId = "A")
        val reply = DshVoiceReply(state, "继续")
        val next = state.copy(messages = listOf(
            DshMessage(0, DshMessageRole.USER, "继续", 1),
            DshMessage(1, DshMessageRole.USER, "继续", 2),
            DshMessage(2, DshMessageRole.ASSISTANT, "另一轮的回答", 3)
        ))
        assertTrue(reply.superseded(next))
        assertTrue(reply.observe(next) { fail("读出了别的回答") })
        assertNull(reply.answer)
    }

    @Test fun interruptsOnceAndOnlySubmitsNewestSentenceAfterStopAcknowledgement() = runBlocking {
        val calls = mutableListOf<String>()
        val ack = CompletableDeferred<Unit>()
        val replies = VoiceReplies(this)
        replies.start(1, { fail() }) {
            stop = { calls += "stop"; ack.await() }
            calls += "first"
            awaitCancellation()
        }
        yield()
        replies.interrupt(99)
        yield()
        assertEquals(listOf("first"), calls)
        replies.interrupt(1)
        replies.interrupt(1)
        replies.start(2, { fail() }) { calls += "second" }
        yield()
        replies.interrupt(2)
        replies.start(3, { fail() }) { calls += "third" }
        yield()
        assertEquals(listOf("first", "stop"), calls)
        ack.complete(Unit)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf("first", "stop", "third"), calls)
    }

    @Test fun failedCancellationPreventsOverlappingPrompts() = runBlocking {
        val replies = VoiceReplies(this)
        replies.start(1, { fail() }) {
            stop = { error("offline") }
            awaitCancellation()
        }
        yield()
        replies.interrupt(1)
        var blocked = false
        replies.start(2, { blocked = true }) { fail("未收到取消确认") }
        coroutineContext.job.children.toList().joinAll()
        assertTrue(blocked)
    }

    @Test fun leavingWhileStopPendingDropsUnsentSpeech() = runBlocking {
        val replies = VoiceReplies(this)
        val ack = CompletableDeferred<Unit>()
        replies.start(1, { fail() }) { stop = { ack.await() }; awaitCancellation() }
        yield()
        replies.interrupt(1)
        replies.start(2, { fail() }) { fail("已挂断") }
        yield()
        replies.detach()
        ack.complete(Unit)
        coroutineContext.job.children.toList().joinAll()
    }

    @Test fun finishedTurnCannotStopUnrelatedWorkWhileTtsStillPlays() = runBlocking {
        val replies = VoiceReplies(this)
        replies.start(1, { fail() }) { stop = { fail("已结束") } }
        yield()
        replies.interrupt(1)
        coroutineContext.job.children.toList().joinAll()
    }
}
