package com.tanuki

import com.tanuki.web.ChatSignal
import com.tanuki.web.ChatSignalKind
import com.tanuki.web.DshApprovalProtocol
import com.tanuki.web.DshEventFrame
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DshChatProtocolTest {
    private val signals = mutableListOf<ChatSignal>()

    private fun receive(value: JSONObject): DshEventFrame {
        val item = JSONObject().put("type", "item").put("streamId", "events").put("value", value)
        return DshApprovalProtocol.parseStreamItem(item.toString()) { signals += it }
    }

    private fun emit(name: String, vararg args: Any) = JSONObject()
        .put("type", "emit").put("event", name).put("args", JSONArray(args.toList()))

    private fun request(name: String, id: String) = JSONObject()
        .put("type", "waterfall").put("event", name).put("eventId", id).put("agentId", "s")
        .put("request", JSONObject().put("toolName", "bash").put("arguments", "private-text"))

    @Test fun nativeStreamOnlyExposesTurnStateAndIdentifiers() {
        receive(emit("api-session/status", "a", true))
        receive(emit("api-session/status", "a", false))
        receive(emit("api-session/error", "b", "private-text"))
        assertEquals(listOf(
            ChatSignal(ChatSignalKind.STATUS, "a", true),
            ChatSignal(ChatSignalKind.STATUS, "a", false),
            ChatSignal(ChatSignalKind.ERROR, "b")
        ), signals)
    }

    @Test fun approvalAndQuestionSignalsDoNotChangeAnswerRouting() {
        assertTrue(receive(request("approval/request", "e1")) is DshEventFrame.Approval)
        assertTrue(receive(request("user-questions/request", "e2")) is DshEventFrame.UnsupportedWaterfall)
        assertEquals(listOf(
            ChatSignal(ChatSignalKind.APPROVAL, "s", eventId = "e1"),
            ChatSignal(ChatSignalKind.QUESTION, "s", eventId = "e2")
        ), signals)
    }

    @Test fun ignoresMalformedFramesAndUnrelatedEvents() {
        listOf(null, "", "not json", emit("api-session/status", "s", true).toString()).forEach { raw ->
            DshApprovalProtocol.parseStreamItem(raw) { signals += it }
        }
        receive(emit("api-session/status", "a"))
        receive(emit("api-session/status", "a", "false"))
        receive(emit("api-session/error", JSONObject.NULL))
        receive(emit("api-session/error", "a".repeat(129)))
        receive(emit("api-session/error", "has space"))
        receive(emit("api-session/error", "s/1"))
        receive(request("approval/request", "e").put("agentId", "bad?target"))
        receive(emit("other/status", "a", false))
        receive(request("approval/request", ""))
        receive(request("approval/request", "e").put("request", JSONObject.NULL))
        receive(request("user-questions/request", "e").put("agentId", 123))
        receive(request("unknown/request", "e"))
        assertTrue(signals.isEmpty())
    }
}
