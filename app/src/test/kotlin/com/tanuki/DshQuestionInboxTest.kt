package com.tanuki

import com.tanuki.web.*
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DshQuestionInboxTest {
    private class Link : DshApprovalTransport {
        var choices = 0
        var signed = 0
        var fail = false
        override fun connect() = Unit
        override fun close() = Unit
        override fun answer(eventId: String, outcome: DshApprovalOutcome): Result<Unit> {
            signed++
            return Result.success(Unit)
        }
        override fun answerNext(eventId: String) = error("不得自动跳过已接管的提问")
        override fun answerQuestion(eventId: String, answer: DshUserAnswer): Result<Unit> {
            choices++
            return if (fail) Result.failure(IOException()) else Result.success(Unit)
        }
    }

    private val inbox = DshQuestionInbox(Dispatchers.Unconfined)
    private val link = Link()
    private val answers = listOf(mapOf("checked" to emptyList<Int>(), "custom" to "合成回答"))
    private fun row(label: String = "测试", state: String = "continued") =
        """{"state":"$state","callId":"task-1","questions":[{"id":"q","question":"$label"}]}"""
    private fun projection(label: String = "测试", state: String = "continued") = JSONObject(
        """{"kind":"sequenced","values":{"userQuestions":{"active":[${row(label,state)}]}}}""")
    private val live = DshUserQuestions.continued("s",projection()).single().copy(event="event-1")
    private val rpc: suspend (String, JSONObject) -> Any? = { _, _ -> error("意外调用") }
    private val id get() = inbox.state.value.pending.single().key

    @Test fun currentConnectionAndVisibleSessionAreRequiredEvenWhenHostReusesEventId() = runBlocking {
        inbox.open(1, link)
        inbox.offer(1, live)
        val old = id
        inbox.offer(1, live)
        assertEquals(old, id)
        assertTrue(runCatching { inbox.reply("other",old,answers,false,false,rpc) }.isFailure)
        assertTrue(runCatching { inbox.reply("s",old,answers,false,false,rpc) { false } }.isFailure)
        inbox.close(1)
        assertTrue(inbox.state.value.pending.isEmpty())
        inbox.open(2, link)
        inbox.offer(2, live)
        val fresh = id
        assertNotEquals(old, fresh)
        inbox.remove(1, "event-1")
        assertEquals(fresh, id)
        assertTrue(runCatching { inbox.reply("s",old,answers,false,false,rpc) }.isFailure)
        inbox.reply("s",fresh,answers,false,false,rpc)
        assertTrue(runCatching { inbox.reply("s",fresh,answers,false,false,rpc) }.isFailure)
        assertEquals(1, link.choices)
        assertEquals(0, link.signed)
    }

    @Test fun networkFailureDoesNotReplayOrReportSuccess() = runBlocking {
        inbox.open(1, link)
        inbox.offer(1,live)
        link.fail = true
        val key = id
        assertTrue(runCatching { inbox.reply("s",key,answers,false,false,rpc) }.isFailure)
        assertEquals(1,link.choices)
        assertEquals(key,id)
        val row = inbox.state.value.pending.single()
        assertFalse(row.sending)
        assertTrue(row.error.isNotEmpty())
        inbox.remove(1,requireNotNull(live.event))
        assertTrue(inbox.state.value.pending.isEmpty())
    }

    @Test fun lateAnswersAreRevalidatedAndReadAsBooleans() = runBlocking {
        var snapshot = projection(state="open")
        var writes = 0
        var receipt = false
        val peer: suspend (String, JSONObject) -> Any? = { method, args ->
            when(method) {
                "session/projections" -> {
                    assertEquals("s", args.getJSONObject("request").getString("sessionId"))
                    snapshot
                }
                "userQuestions/answer" -> {
                    assertEquals("s",args.getString("agentId"))
                    assertEquals("task-1",args.getString("callId"))
                    assertEquals("合成回答",args.getJSONObject("answer").getJSONArray("answers")
                        .getJSONObject(0).getString("custom"))
                    writes++
                    receipt
                }
                else -> error("意外调用")
            }
        }
        inbox.open(1,link)
        inbox.refresh("s",peer)
        assertTrue(inbox.state.value.pending.isEmpty())
        snapshot = projection()
        inbox.refresh("s",peer)
        val key = id
        snapshot = projection("另一个问题")
        assertTrue(runCatching { inbox.reply("s",key,answers,false,false,peer) }.isFailure)
        assertEquals(0,writes)
        inbox.refresh("s",peer)
        assertNotEquals(key,id)
        assertTrue(runCatching { inbox.reply("s",id,emptyList<Any>(),true,true,peer) }.isFailure)
        assertTrue(runCatching { inbox.reply("s",id,answers,false,false,peer) }.isFailure)
        assertEquals(1,writes)
        assertEquals(0, link.choices)
        inbox.refresh("s",peer)
        receipt = true
        inbox.reply("s",id,answers,false,false,peer)
        assertEquals(2,writes)
        assertTrue(inbox.state.value.pending.isEmpty())
    }

    @Test fun cancelledOrReplacedRequestsCannotBeResurrectedByLateReadOrWrite() = runBlocking {
        inbox.open(1,link)
        inbox.refresh("s") { _, _ ->
            inbox.open(2,link)
            projection()
        }
        assertTrue(inbox.state.value.pending.isEmpty())
        inbox.offer(2,live)
        inbox.refresh("s") { _, _ -> projection() }
        assertFalse(inbox.state.value.pending.single().request.continued)
        inbox.remove(2, requireNotNull(live.event))
        inbox.refresh("s") { _, _ -> projection() }
        assertTrue(inbox.state.value.pending.single().request.continued)
        val key = id
        assertTrue(runCatching {
            inbox.reply("s",key,answers,false,false,{ method, _ ->
                assertEquals("session/projections",method)
                inbox.open(3,link)
                inbox.offer(3,live)
                projection()
            })
        }.isFailure)
        assertNotEquals(key,id)
        assertFalse(inbox.state.value.pending.single().request.continued)
    }
}
