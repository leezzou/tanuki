package com.tanuki.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanRequestTest {
    private val fixture =
        JSONObject()
            .put("model", "model-a")
            .put("input", "prompt")
            .put("instructions", "system")
            .put("stream", false)
            .put("store", true)
            .put("previous_response_id", "unknown")
            .put("conversation", "unknown")
            .put("base_url", "https://example.invalid")
            .put("metadata", JSONObject().put("foo", "bar"))

    @Test
    fun noServerSessionOrUntrustedRouteCanBeSelectedByTheAssistant() {
        val body =
            JSONObject(
                planRequest("model-a", fixture.toString().toByteArray()).toString(Charsets.UTF_8)
            )
        assertEquals(
            setOf("model", "stream", "store", "input", "instructions"),
            body.keys().asSequence().toSet(),
        )
        assertTrue(body.getBoolean("stream"))
        assertFalse(body.getBoolean("store"))
        assertEquals("prompt", body.getString("input"))
        assertThrows(IllegalArgumentException::class.java) {
            planRequest("model-b", fixture.toString().toByteArray())
        }
    }

    @Test
    fun supportsLocalFunctionsAndRejectsNestedRemoteConnectors() {
        val tool = JSONObject().put("type", "function").put("name", "echo")
        val list = JSONArray().put(tool)
        val request = fixture.put("tools", list)
        fun checked() = planRequest("model-a", request.toString().toByteArray())
        assertTrue(checked().isNotEmpty())
        tool.put("type", "mcp")
        assertThrows(IllegalArgumentException::class.java) { checked() }
        fixture.put(
            "tools",
            JSONArray().put(JSONObject().put("type", "namespace").put("tools", list)),
        )
        assertThrows(IllegalArgumentException::class.java) { checked() }
    }
}
