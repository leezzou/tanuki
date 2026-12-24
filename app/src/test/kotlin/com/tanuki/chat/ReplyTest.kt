package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.ui.DshNativeState
import com.tanuki.web.DshApiProtocol
import com.tanuki.web.DshMessage
import com.tanuki.web.DshMessageRole
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReplyTest {
    @Test fun projectionKeepsOnlyActualTokenAndTimeData() {
        val event = JSONObject("""{"type":"assistant/message","seq":9,"surfaceOp":"append","time":1740044401000,
            "data":{"usage":{"inputTokens":158,"outputTokens":27,"cacheReadTokens":0,"reasoningTokens":-1,"totalTokens":"not a count"},
            "message":{"content":[{"type":"text","text":"看看"}]}}}""")
        val message = requireNotNull(DshApiProtocol.parseMessage(event))
        val rows = chatHistory(DshNativeState(messages = listOf(
            DshMessage(4, DshMessageRole.USER, "问题", 1740044400000), message
        )))
        assertEquals(1740044401000L, rows[1]["time"])
        assertEquals(mapOf("inputTokens" to 158L, "outputTokens" to 27L, "cacheReadTokens" to 0L), rows[1]["usage"])
        assertNull(rows[0]["usage"])
        assertNull(chatHistory(DshNativeState(messages = listOf(message.copy(time = 0)))).single()["time"])
    }

    @Test fun cliBranchIsAnIndependentHistoryPrefix() {
        val thread = AgentThread(AgentProgram.CODEX).apply {
            continuation = "source"
            draft = "原有草稿"
            activeModel = "model"
            route = "route"
            begin("一")
            update(mapOf("type" to "chunk", "text" to "二"))
            update(mapOf("type" to "done"))
            begin("三")
            update(mapOf("type" to "chunk", "text" to "四"))
            update(mapOf("type" to "done"))
        }
        val branch = thread.forkReply(2)
        assertNotEquals(thread.id, branch.id)
        assertEquals("route", branch.route)
        assertEquals("", branch.continuation)
        assertEquals("", branch.draft)
        assertEquals(listOf("一", "二"), branch.history.map { it["text"] })
        assertEquals("原有草稿",thread.draft)
        assertEquals("source", thread.continuation)
        assertTrue(runCatching { thread.forkReply(1) }.isFailure)
        assertTrue(runCatching { thread.forkReply(7) }.isFailure)
        assertTrue(runCatching { thread.history.retryPrompt(2) }.isFailure)
        assertEquals("三",thread.history.retryPrompt(4))
        val archived = AgentArchive.transcript(thread.history, 30000)
        assertTrue(archived.getJSONObject(0).getLong("time") > 0)
        assertEquals(archived.getJSONObject(1).getLong("time"), branch.history[1]["time"])
    }

    @Test fun dshForkCleansOnlyTheChildAndChecksItsInbox() = runBlocking {
        val methods = mutableListOf<String>()
        val result = branchDsh("original", 34, "原题") { method, args ->
            methods += method
            val request = args.getJSONObject("request")
            if (method == "session/fork") {
                assertEquals("original", request.getString("sessionId"))
                assertEquals(34, request.getInt("atSeq"))
                JSONObject().put("sessionId", "fork")
            } else if (method == "session/page") {
                assertEquals("fork", request.getJSONObject("address").getString("sessionId"))
                assertEquals(37, request.getInt("throughSeq"))
                JSONObject("""{"records":[{"event":{"seq":35,"type":"session/end-seed"}},
                  {"event":{"seq":36,"type":"step/end"}},{"event":{"seq":37,"type":"turn/end"}}]}""")
            } else {
                assertEquals("fork", request.getString("sessionId"))
                when (method) {
                    "session/projections" -> if (methods.size == 2)
                        JSONObject("""{"kind":"sequenced","asOfSeq":37,"values":{"inbox":{"next-turn":[{"id":"q"}],"next-step":[]}}}""")
                    else JSONObject("""{"kind":"sequenced","asOfSeq":37,"values":{"inbox":{"next-turn":[],"next-step":[]}}}""")
                    "session/rename" -> {
                        assertEquals("分支 · 原题", request.getString("title"))
                        JSONObject().put("title", "分支 · 原题")
                    }
                    "session/updateQueue" -> {
                        assertEquals("q", request.getString("itemId"))
                        assertEquals("remove", request.getJSONObject("action").getString("kind"))
                        JSONObject().put("accepted",true)
                    }
                    else -> error("意外请求")
                }
            }
        }
        assertEquals("fork", result.id)
        assertTrue(result.ready)
        assertEquals(listOf("session/fork","session/projections","session/page","session/updateQueue","session/projections","session/rename"), methods)
    }

    @Test fun childWithNewInputOrMigrationIsNeverEdited() = runBlocking {
        for (kind in listOf("sequenced", "migration-required")) {
            val calls = mutableListOf<String>()
            val child = branchDsh("original", 1, "题目") { method, _ ->
                calls += method
                when (method) {
                    "session/fork" -> JSONObject().put("sessionId", "fork")
                    "session/projections" -> JSONObject("""{"kind":"$kind","asOfSeq":3,
                        "values":{"inbox":{"next-turn":[{"id":"new"}],"next-step":[]}}}""")
                    "session/page" -> JSONObject("""{"records":[{"event":{"seq":2,"type":"session/end-seed"}},
                        {"event":{"seq":3,"type":"agent/inbox/spliced"}}]}""")
                    else -> error("不允许写入")
                }
            }
            assertFalse(child.ready)
            assertTrue(calls.none { it == "session/updateQueue" || it == "session/rename" })
        }
    }

    @Test fun intermediateOrInterruptedMessagesAreForReadingOnly() {
        for (part in listOf("""{"type":"tool-call"}""", """{"type":"text","text":"打断"}""")) {
            val interrupted = !part.contains("tool-call")
            val event = JSONObject("""{"type":"assistant/message","seq":3,"surfaceOp":"append",
                "data":{"interrupted":$interrupted,"message":{"content":[{"type":"text","text":"执行中"},$part]}}}""")
            val message = requireNotNull(DshApiProtocol.parseMessage(event))
            assertTrue(message.partial)
            val history = chatHistory(DshNativeState(messages = listOf(
                DshMessage(1, DshMessageRole.USER, "问题", 1000), message
            )))
            assertEquals(true, history.last()["partial"])
            assertTrue(runCatching { history.retryPrompt(3) }.isFailure)
        }
        val thread = AgentThread(AgentProgram.CODEX).apply {
            route = "route"
            begin("问题")
            update(mapOf("type" to "chunk", "text" to "未完成"))
            update(mapOf("type" to "done", "reason" to "cancelled"))
        }
        assertTrue(runCatching { thread.forkReply(2) }.isFailure)
        assertTrue(AgentArchive.transcript(thread.history, 30).getJSONObject(1).getBoolean("partial"))
    }

    @Test fun failedReadsAndRepeatedIdsDoNotTriggerWritesOrPrompts() = runBlocking {
        val calls = mutableListOf<String>()
        assertTrue(runCatching {
            branchDsh("a", 4) { method, _ -> calls += method; JSONObject().put("sessionId","a") }
        }.isFailure)
        assertEquals(listOf("session/fork"), calls)
        val failed = branchDsh("a",4) { method,_ ->
            calls += method
            if (method == "session/fork") JSONObject().put("sessionId","b") else error("断线")
        }
        assertFalse(failed.ready)
        assertEquals("b",failed.id)
        assertEquals("session/projections",calls.last())
    }
}
