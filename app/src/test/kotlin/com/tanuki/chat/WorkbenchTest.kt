package com.tanuki.chat

import com.tanuki.web.DshMessage
import com.tanuki.web.DshMessageRole
import com.tanuki.ui.DshNativeState
import com.tanuki.runtime.AgentProgram
import org.junit.Assert.*
import org.junit.Test

class WorkbenchTest {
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

    @Test fun denialIsNeverSynthesizedAsAcceptance() {
        val agent = AgentThread(AgentProgram.GEMINI)
        agent.update(mapOf("type" to "permission", "request" to "7", "title" to "write",
            "options" to listOf(mapOf("id" to "once", "kind" to "allow_once"))))
        assertEquals("7", agent.permissions.keys.single())
        agent.update(mapOf("type" to "done", "reason" to "cancelled"))
        assertTrue(agent.permissions.isEmpty())
        assertFalse(agent.running)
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

    @Test fun draftIsNotProjectedIntoAnotherSession() {
        val frame = dshFrame(DshNativeState(selectedId = "new"),
            com.tanuki.ui.DshComposerState(sessionId = "old", text = "其他项目草稿"),
            com.tanuki.ui.DshApprovalState(), emptyList(), 0)
        assertEquals("",frame["draft"])
    }
}
