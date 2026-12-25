package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CodexEffortTest {
    private val model = "deepseek-flash"
    private val codex = AgentProgram.CODEX
    private val key = ChannelBinding("key", "rev", model, codex, false)
    private fun fixture() = JSONObject().put("id", key.id).put("revision", "rev")
        .put("provider", "deepseek").put("apiKey", "synthetic-only").put("models", JSONArray(listOf(model, "deepseek-v4-pro", "other")))
        .put("visible", JSONArray(listOf(codex.name, "CLAUDE")))

    @Test fun onlyOfficialRoutesAndAllowedModelsCanSelectEffort() {
        assertTrue(key.canChooseEffort(fixture()))
        for (suffix in listOf("", "/", "/v1", "/v1/")) {
            assertTrue(key.copy(model = "deepseek-v4-pro").canChooseEffort(fixture().put("baseUrl", "https://api.deepseek.com$suffix")))
        }
        for (url in listOf("https://api.deepseek.com/v1//", "https://api.deepseek.com.alt.invalid/v1",
            "https://proxy.invalid/v1", "http://api.deepseek.com", "https://api.deepseek.com/v1?x=1")) {
            assertFalse(key.canChooseEffort(fixture().put("baseUrl", url)))
        }
        for (row in listOf(fixture().put("revision", "rev2"), fixture().put("enabled", false),
            fixture().put("visible", JSONArray()), fixture().put("provider", "openai"),
            fixture().put("noAuth", true), fixture().put("apiKey", ""), fixture().put("account", true))) {
            assertFalse(key.canChooseEffort(row))
        }
        assertFalse(key.canChooseEffort(null))
        assertFalse(key.copy(agent = AgentProgram.CLAUDE).canChooseEffort(fixture()))
        assertFalse(key.copy(model = "other").canChooseEffort(fixture()))
        val login = key.copy(id = "deepseek-" + "3".repeat(32), account = true)
        val row = fixture().put("id", login.id).put("provider", DEEPSEEK_PROVIDER)
            .put("account", true).put("signedIn", true).also { it.remove("apiKey") }
        assertTrue(login.canChooseEffort(row))
        assertFalse(login.canChooseEffort(row.put("signedIn", false)))
    }

    @Test fun requestedValueBelongsToExactlyOneReadyTurn() {
        val thread = AgentThread(codex).apply {
            connection = "connection-A"
            channel = key
            activeModel = key.model
            effortSupported = true
        }
        assertEquals("", thread.frame()["effortMarker"])
        thread.update(mapOf("type" to "ready"))
        val marker = thread.marker
        assertEquals(marker, thread.frame()["effortMarker"])
        for (name in listOf("none","low","high","max")) assertEquals(name, thread.effortFor(marker, name))
        for (name in listOf("", "disabled", "ultra", "medium", "HIGH", "xhigh")) {
            assertTrue(runCatching { thread.effortFor(marker, name) }.isFailure)
        }
        assertTrue(runCatching { thread.effortFor("other", "low") }.isFailure)
        assertFalse(thread.frame().toString().contains("synthetic-only"))
        thread.stageSend("继续")
        assertEquals("", thread.frame()["effortMarker"])
        thread.update(mapOf("type" to "error", "reason" to "reasoningContext", "message" to "请新建对话"))
        assertTrue(runCatching { thread.effortFor(marker, "low") }.isFailure)
        assertEquals(thread.marker, thread.frame()["contextMarker"])
        assertEquals(key, thread.recoveryChannel(thread.marker))
        thread.channelIssue = "暂停"
        assertEquals("", thread.frame()["contextMarker"])
        assertTrue(runCatching { thread.recoveryChannel(thread.marker) }.isFailure)
        thread.channelIssue = ""
        thread.stageSend("新一轮")
        thread.update(mapOf("type" to "done"))
        assertEquals("", thread.frame()["contextMarker"])
        thread.endConnection()
        assertEquals("", thread.frame()["effortMarker"])
        assertTrue(runCatching { thread.effortFor(thread.marker, "high") }.isFailure)
    }
}
