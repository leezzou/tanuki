package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AgentReconnectTest {
    @Test fun trustOnlyRetriesExactFailedGeminiTurnAndKeepsDraft() {
        val thread = AgentThread(AgentProgram.GEMINI)
        val error = mapOf("type" to "error", "reason" to "workspaceTrust", "message" to "确认")
        thread.connection = "fixture"
        thread.update(mapOf("type" to "ready"))
        thread.begin("第一轮")
        thread.draft = "新草稿"
        assertTrue(runCatching { thread.trustRetry("") }.isFailure)
        thread.update(error)
        val request = thread.trustMarker
        assertEquals("fixture:1", request)
        assertTrue(runCatching { thread.trustRetry("other:1") }.isFailure)
        assertEquals("第一轮", thread.trustRetry(request))
        assertEquals(1, thread.history.size)
        assertEquals("新草稿", thread.draft)
        assertEquals(2, thread.attempt)
        assertTrue(thread.trustMarker.isEmpty() && thread.running && thread.error.isEmpty())
        assertTrue(runCatching { thread.trustRetry(request) }.isFailure)
        thread.update(error)
        val next = thread.trustMarker
        thread.begin("下一轮")
        assertTrue(runCatching { thread.trustRetry(next) }.isFailure)
        thread.update(mapOf("type" to "chunk", "text" to "部分回答"))
        thread.update(error)
        assertEquals("", thread.trustMarker)
        val other = AgentThread(AgentProgram.CODEX)
        other.begin("第一轮")
        other.update(error)
        assertEquals("", other.trustMarker)
    }

    @Test fun cancelledOwnerCannotClearOrPublishToReplacement() = runBlocking {
        val thread = AgentThread(AgentProgram.CODEX)
        val closing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val previous = launch(start = CoroutineStart.UNDISPATCHED) {
            val owner = coroutineContext.job
            try { awaitCancellation() } finally {
                withContext(NonCancellable) {
                    closing.complete(Unit)
                    finish.await()
                    assertFalse(thread.finishConnection(owner, "旧连接失败") { fail("旧连接不能改写归档") })
                }
            }
        }
        thread.job = previous
        previous.cancel()
        closing.await()
        assertFalse(previous.isActive)
        assertFalse(previous.isCompleted)
        val current = Job()
        thread.job = current
        thread.live = true
        thread.loading = false
        thread.running = true
        thread.stream.append("新回复")
        finish.complete(Unit)
        previous.join()
        assertTrue(thread.live && thread.running)
        assertEquals("新回复", thread.stream.toString())
        assertEquals("", thread.error)
        var saved = 0
        val gate = ProjectReviewGate()
        val token = gate.issue(thread.id, "draft")
        assertTrue(thread.finishConnection(current, null) {
            assertTrue(thread.archived)
            assertEquals("新回复", thread.history.single()["text"])
            assertEquals(true, thread.history.single()["interrupted"])
            saved++
            gate.invalidate()
        })
        assertEquals(1, saved)
        assertFalse(gate.matches(thread.id, "draft", token))
        assertFalse(thread.live || thread.running)
        assertTrue(thread.stream.isEmpty())
        assertTrue(thread.error.isNotBlank())
        current.complete()
        Unit
    }

    @Test fun intentionalPauseAndFailedStartupCannotRewriteAnActiveReview() {
        for (manual in listOf(true, false)) {
            val thread = AgentThread(AgentProgram.CODEX)
            val owner = Job()
            thread.job = owner
            val gate = ProjectReviewGate()
            val token = gate.issue(thread.id, "draft")
            if (manual) {
                thread.update(mapOf("type" to "ready"))
                thread.endConnection()
            }
            thread.finishConnection(owner, null) { gate.invalidate() }
            assertTrue(gate.matches(thread.id, "draft", token))
            owner.complete()
        }
    }
}
