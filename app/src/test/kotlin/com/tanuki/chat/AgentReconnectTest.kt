package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AgentReconnectTest {
    @Test fun safeTurnFailureSurvivesAgentExitWithoutPublishingRawDiagnostics() {
        val notice = "浏览器已接收打开指令。随后 DeepSeek（403）模型请求被拒绝"
        for (case in listOf("navigation", "model", "unknown", "cancel", "next")) {
            val thread = AgentThread(AgentProgram.CLAUDE)
            val owner = Job()
            thread.job = owner
            thread.update(mapOf("type" to "ready"))
            thread.begin("测试")
            if (case in listOf("model", "cancel", "next"))
                thread.update(mapOf("type" to "error", "reason" to "modelRequest", "message" to notice,
                    "errorBrowser" to true, "errorAccounts" to true))
            if (case == "next") thread.begin("新的任务")
            if (case == "cancel") owner.cancel()
            assertTrue(thread.finishConnection(owner, "private details", browserInterrupted = case == "navigation"))
            val error = thread.frame()["error"].toString()
            assertEquals(case in setOf("navigation","model"), thread.frame()["errorBrowser"] == true)
            assertEquals(case == "model", thread.frame()["errorAccounts"] == true)
            assertFalse(thread.live || thread.running || "private" in error)
            when (case) {
                "navigation" -> assertTrue("浏览器已接收" in error && "重复" in error && "登录" !in error)
                "model" -> assertEquals(notice, error)
                "cancel" -> assertEquals("", error)
                else -> assertTrue("断开" in error && "403" !in error && "浏览器" !in error)
            }
            owner.complete()
        }
    }

    @Test fun failureActionsCannotLeakToAnotherMessageOrArchive() {
        val thread = AgentThread(AgentProgram.CLAUDE)
        thread.update(mapOf("type" to "ready"))
        val notice = "浏览器已接收打开指令。随后 DeepSeek（403）模型请求被拒绝"
        thread.begin("确认后再操作")
        thread.update(mapOf("type" to "error", "message" to notice))
        fun cleared() {
            assertFalse(thread.frame()["errorBrowser"] == true || thread.frame()["errorAccounts"] == true)
        }
        cleared()
        for (replacement in listOf("", "其他提示", notice)) {
            thread.begin("继续这一轮")
            cleared()
            thread.update(mapOf("type" to "error", "message" to notice, "errorBrowser" to true, "errorAccounts" to true))
            assertTrue(thread.frame()["errorBrowser"] == true && thread.frame()["errorAccounts"] == true)
            assertTrue(thread.history.none { "errorBrowser" in it || "errorAccounts" in it })
            thread.error = replacement
            cleared()
        }
    }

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
