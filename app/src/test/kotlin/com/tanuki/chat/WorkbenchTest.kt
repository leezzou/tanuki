package com.tanuki.chat

import com.tanuki.web.DshMessage
import com.tanuki.web.DshMessageRole
import com.tanuki.ui.DshNativeState
import com.tanuki.runtime.AgentProgram
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkbenchTest {
    @Test fun stoppingOverridesPreviousStartupLabel() {
        val ready = com.tanuki.runtime.Snapshot(service = com.tanuki.runtime.ServiceState.RUNNING,
            stage = "DSH 本机服务已就绪")
        assertEquals(ready.stage, currentLocalStage(ready))
        assertEquals("正在停止本机服务", currentLocalStage(ready.copy(service = com.tanuki.runtime.ServiceState.STOPPING)))
    }

    @Test fun loginChangeDoesNotInvalidateAnIsolatedCustomProvider() {
        val isolated = JSONObject().put("baseUrl", "https://example.org/v1")
        assertEquals(cliRoute("account", isolated, "login-a"), cliRoute("account", isolated, "login-b"))
        assertNotEquals(cliRoute("account", isolated, "login-a"), cliRoute("other", isolated, "login-a"))
        assertNotEquals(cliRoute("default", JSONObject(), "login-a"), cliRoute("default", JSONObject(), "login-b"))
    }

    @Test fun cliFrameReflectsOnlyItsActiveModel() {
        val thread = AgentThread(AgentProgram.CODEX)
        assertEquals("", thread.frame()["currentModel"])
        thread.activeModel = "test/model"
        assertEquals("test/model", thread.frame()["currentModel"])
        assertEquals("", thread.frame()["currentChannelId"])
        thread.channel = ChannelBinding("a-channel", "example", "test/model", AgentProgram.CODEX, false)
        assertEquals("a-channel", thread.frame()["currentChannelId"])
        assertFalse(thread.frame().containsKey("revision"))
        assertEquals("CODEX", thread.frame()["program"])
        assertEquals("", AgentThread(AgentProgram.CLAUDE).frame()["currentModel"])
    }

    @Test fun assistantOutputStaysInItsOwnAgent() {
        val first = AgentThread(AgentProgram.CODEX)
        val second = AgentThread(AgentProgram.CLAUDE)
        first.update(mapOf("type" to "chunk", "text" to "第"))
        first.update(mapOf("type" to "chunk", "text" to "一"))
        first.update(mapOf("type" to "done", "reason" to "end_turn"))
        assertEquals("第一", first.history.single()["text"])
        assertTrue(second.history.isEmpty())
        assertTrue(first.stream.isEmpty())
    }

    @Test fun archivesOnlyBoundedTextAndNoTools() {
        val rows = AgentArchive.transcript(listOf(mapOf("text" to "older"), mapOf("call" to "sensitive"),
            mapOf("user" to true, "text" to "new")), 3)
        assertEquals(1, rows.length())
        assertEquals("user", rows.getJSONObject(0).getString("role"))
        assertEquals("new", rows.getJSONObject(0).getString("text"))
    }

    @Test fun pendingMessagesStayBelowHistory() {
        val rows = chatHistory(DshNativeState(messages = listOf(
            DshMessage(7,DshMessageRole.ASSISTANT,"first",23),
            DshMessage(-1,DshMessageRole.USER,"pending",24,true)
        )))
        assertEquals(listOf("first","pending"), rows.map { it["text"] })
    }

    @Test fun rapidSendAcknowledgesTheFinalDraftEvenWhenStillEmpty() {
        val changes = ChatDeltas()
        val initial = mapOf("id" to "a", "edit" to 0, "draft" to "", "history" to emptyList<Any>())
        assertEquals(initial, changes.next(initial))
        val updated = changes.next(initial + ("edit" to 7))
        assertEquals("", updated["draft"])
        assertFalse(updated.containsKey("history"))
        val second = initial + ("id" to "b")
        assertEquals(second, changes.next(second))
    }

    @Test fun newVoiceTurnCannotReadPreviousAnswer() {
        val thread = AgentThread(AgentProgram.CUSTOM)
        thread.begin("第一轮")
        thread.update(mapOf("type" to "chunk", "text" to "昨天的答复"))
        thread.update(mapOf("type" to "done", "reason" to "end_turn"))
        thread.begin("第二轮")
        thread.update(mapOf("type" to "done", "reason" to "end_turn"))
        assertTrue(thread.latest.isEmpty())
    }

    @Test fun projectedRevisionAlwaysBelongsToTheSameDraftSnapshot() {
        val session = DshNativeState(selectedId = "s")
        val composer = com.tanuki.ui.DshComposerState(sessionId = "s")
        val deltas = ChatDeltas()
        for (i in 0..80) {
            val snapshot = composer.copy(text = "字".repeat(i), inputRevision = i)
            val data = deltas.next(dshFrame(session, snapshot, com.tanuki.ui.DshApprovalState(), emptyList()))
            assertEquals(i, data["edit"])
            assertEquals(snapshot.text, data["draft"])
        }
    }

    @Test fun draftIsNotProjectedIntoAnotherSession() {
        val frame = dshFrame(DshNativeState(selectedId = "new"),
            com.tanuki.ui.DshComposerState(sessionId = "old", text = "其他项目草稿", inputRevision = 42),
            com.tanuki.ui.DshApprovalState(), emptyList())
        assertEquals("", frame["draft"])
        assertEquals(0, frame["edit"])
    }
}
