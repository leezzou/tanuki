// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.web.*
import com.tanuki.ui.DshComposerController
import com.tanuki.ui.DshSendMode
import com.tanuki.ui.MemoryDshDraftStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DshSubmissionGateTest {
    private class Source : DshTransport, DshChatSource {
        val submitted = mutableListOf<String>()
        var delay: suspend () -> Unit = {}
        override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
        override fun reset() = Unit
        override fun live(sessionId: String) = emptyFlow<DshLiveEvent>()
        override suspend fun sessions() = Result.success(emptyList<DshSession>())
        override suspend fun messages(sessionId: String) = error("不读取历史")
        override suspend fun messagesBefore(sessionId: String, beforeSeq: Int, maxMessages: Int) = error("不读取历史")
        override suspend fun send(sessionId: String, text: String): Result<Unit> {
            submitted += "send"
            delay()
            return Result.success(Unit)
        }
        override suspend fun cancel(sessionId: String): Result<Unit> {
            submitted += "cancel"
            return Result.success(Unit)
        }
        override suspend fun call(method: String, args: JSONObject): Any {
            submitted += method
            delay()
            return JSONObject().put("accepted", true)
        }
    }

    @Test fun activeTeamBlocksEveryDshSubmissionButAllowsStopApprovalAndRead() = runBlocking {
        val original = Source()
        var active = false
        val gate = DshSubmissionGate(Dispatchers.Unconfined) { active }
        val client = gate.bind(original)
        val composer = DshComposerClient(DshNativeComposerRemote(client))
        gate.checkAvailable()
        active = true // 模拟选模、附件编码或等待语音期间启动协作。
        for (mode in listOf("queue", "steer")) {
            val sent = composer.sendPrompt("session1", java.util.UUID.randomUUID().toString(), mode,
                listOf(DshOutgoingPart.Text("test")), null)
            assertTrue(sent.exceptionOrNull() is DshSubmissionConflict)
        }
        assertTrue(client.send("session1", "voice").exceptionOrNull() is DshSubmissionConflict)
        assertTrue(runCatching { branchDsh("session1", 5, call = client::call) }
            .exceptionOrNull() is DshSubmissionConflict)
        for (method in listOf("session/prompt","commands/execute","session/fork","subagents/prompt")) {
            assertTrue(runCatching { client.call(method, JSONObject()) }.exceptionOrNull() is DshSubmissionConflict)
        }
        assertTrue(original.submitted.isEmpty())
        assertTrue(client.cancel("session1").isSuccess)
        val allowed = listOf("session/cancel", "subagents/interruptByUser", "session/projections", "session/page",
            "session/updateQueue", "approvals/respond")
        for (method in allowed) client.call(method, JSONObject())
        assertEquals(listOf("cancel") + allowed, original.submitted)
        active = false
        assertTrue(client.send("session1", "retry").isSuccess)
        assertEquals("send", original.submitted.last())
        gate.checkTeamStart()
    }

    @Test fun composerRetainsDraftAndNeverReplaysWhenTeamFinishes() = runBlocking {
        val original = Source()
        var active = true
        val gate = DshSubmissionGate(Dispatchers.Unconfined) { active }
        val drafts = MemoryDshDraftStore()
        val composer = DshComposerController(
            DshComposerClient(DshNativeComposerRemote(gate.bind(original))), drafts, this,
        )
        try {
            composer.setSession("session1")
            composer.submitText("draft", 1, DshSendMode.QUEUE)
            val failed = withTimeout(3000) { composer.state.first { !it.sending } }
            assertTrue(failed.sendFailed)
            assertEquals("draft", failed.text)
            assertTrue(failed.error.orEmpty().contains("协作"))
            active = false
            yield()
            assertFalse("session/prompt" in original.submitted)
            composer.send()
            val sent = withTimeout(3000) { composer.state.first { !it.sending } }
            assertFalse(sent.sendFailed)
            assertEquals("", sent.text)
            assertEquals(1, original.submitted.count { it == "session/prompt" })
        } finally {
            composer.close()
        }
    }

    @Test fun teamCannotStartDuringDispatchAndReleaseSurvivesCancellationAndFailure() = runBlocking {
        val original = Source()
        val gate = DshSubmissionGate(Dispatchers.Unconfined) { false }
        val client = gate.bind(original)
        val release = CompletableDeferred<Unit>()
        original.delay = { release.await() }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { client.call("session/prompt", JSONObject()) }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { client.send("session1", "retry") }
        assertThrows(DshSubmissionConflict::class.java) { gate.checkTeamStart() }
        first.cancelAndJoin()
        assertThrows(DshSubmissionConflict::class.java) { gate.checkTeamStart() }
        release.complete(Unit)
        second.join()
        gate.checkTeamStart()
        original.delay = { error("模拟连接失败") }
        assertTrue(runCatching { client.call("session/fork", JSONObject()) }.isFailure)
        gate.checkTeamStart()
    }
}
