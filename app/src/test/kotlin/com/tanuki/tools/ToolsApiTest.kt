package com.tanuki.tools

import com.tanuki.web.DshMuxSocket
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolsApiTest {
    private val approved: TeamPromptGrant = { _, _, submit -> submit(); true }

    @Test fun teamModeRequiresCurrentHealthyProjectionAndReadsBackOfficialState() = runBlocking {
        var flag = false
        val calls = mutableListOf<String>()
        val api = ToolsApi { method, args ->
            calls += method
            when (method) {
                "session/projections" -> {
                    assertEquals("main", args.getJSONObject("request").getString("sessionId"))
                    JSONObject("""{"kind":"sequenced","values":{"agentTeam":{"enabled":$flag,"tasks":[]}}}""")
                }
                "agentTeams/setEnabled" -> {
                    assertEquals(setOf("enabled", "agentId"), args.keys().asSequence().toSet())
                    assertEquals("main", args.getString("agentId"))
                    flag = args.getBoolean("enabled")
                    null
                }
                else -> error("意外调用")
            }
        }
        val result = api.setTeamMode("main", previous = false)
        assertEquals(true, result["teamAvailable"])
        assertEquals(true, result["teamEnabled"])
        assertEquals(listOf("session/projections", "agentTeams/setEnabled", "session/projections"), calls)
        assertTrue(runCatching { api.setTeamMode("main", previous = false) }.isFailure)
        assertEquals(1, calls.count { it == "agentTeams/setEnabled" })
        assertEquals(false, api.setTeamMode("main", previous = true)["teamEnabled"])
    }

    @Test fun unavailableOrIncompleteTeamsNeverReceiveWrites() = runBlocking {
        for (team in listOf("null", "{}", """{"enabled":"false"}""", """{"failure":"bad","enabled":false}""")) {
            var writes = 0
            val api = ToolsApi { method, _ ->
                if (method != "session/projections") writes++
                JSONObject("""{"kind":"sequenced","values":{"agentTeam":$team}}""")
            }
            assertEquals(false, api.team("main")["teamAvailable"])
            assertTrue(runCatching { api.setTeamMode("main", previous = false) }.isFailure)
            assertEquals(0, writes)
        }
    }

    @Test fun unchangedTeamAfterAcknowledgmentIsNotSuccessOrRetried() = runBlocking {
        var writes = 0
        val api = ToolsApi { method, _ ->
            if (method == "agentTeams/setEnabled") { writes++; null }
            else JSONObject("""{"kind":"sequenced","values":{"agentTeam":{"enabled":false}}}""")
        }
        assertTrue(runCatching { api.setTeamMode("main", previous = false) }.isFailure)
        assertEquals(1, writes)
    }

    @Test fun teamReflectsRealCatalogAndTaskBoard() = runBlocking {
        val api = ToolsApi { method, _ ->
            when (method) {
                "session/projections" -> JSONObject("""{"kind":"sequenced","values":{
                    "subagentCatalog":[{"id":"a","mode":"continuable","label":"reader","name":"reviewer"},{"id":"b","mode":"one-shot"}],
                    "agentTeam":{"enabled":true,
                    "tasks":[{"id":"T1","subject":"检查","status":"pending","ownerName":"reviewer","blockedBy":["T0"]}]}
                }}""")
                "session/list" -> JSONObject("""{"items":[{"sessionId":"a","parentSessionId":"parent","running":true},{"sessionId":"b","parentSessionId":"other","running":true}]}""")
                else -> error("意外调用")
            }
        }
        val team = api.team("parent")
        val members = (team["members"] as List<*>).map { it as Map<*, *> }
        assertEquals(true, team["teamEnabled"])
        assertEquals(2, members.size)
        assertEquals("reviewer", members[0]["name"])
        assertEquals("continuable", members[0]["mode"])
        assertEquals(true, members[0]["running"])
        assertNull(members[1]["running"])
        assertEquals(1, ((team["tasks"] as List<*>).single() as Map<*, *>)["blocked"])
    }

    @Test fun promptsUseTheRightAddressAndRequireAReceipt() = runBlocking {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val api = ToolsApi { method, args ->
            if (method == "session/projections") {
                assertEquals("parent", args.getJSONObject("request").getString("sessionId"))
                return@ToolsApi JSONObject("""{"kind":"sequenced","values":{"subagentCatalog":[
                  {"id":"child","mode":"continuable"},{"id":"once","mode":"one-shot"}]}}""")
            }
            calls.add(method to args)
            if (method == "subagents/prompt") JSONObject().put("messageId", "m1")
            else JSONObject().put("accepted", true)
        }
        api.prompt("parent", null, "queue", "分工", approved)
        api.prompt("parent", "child", "steer", "检查", approved)
        api.interrupt("parent", "child")
        assertEquals(listOf("session/prompt", "subagents/prompt", "subagents/interruptByUser"), calls.map { it.first })
        val args = calls[1].second.getJSONObject("request")
        assertEquals("child", args.getString("childSessionId"))
        assertEquals(setOf("requestId", "childSessionId", "delivery", "content"), args.keys().asSequence().toSet())
        assertEquals("steer", args.getString("delivery"))
        assertEquals("检查", args.getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(setOf("childSessionId"), calls.last().second.keys().asSequence().toSet())
        assertEquals("child", calls.last().second.getString("childSessionId"))
        assertTrue(runCatching { api.interrupt("parent", "unknown") }.isFailure)
        assertTrue(runCatching { api.prompt("parent", "once", "queue", "abc", approved) }.isFailure)
        assertEquals(3, calls.size)
        assertTrue(runCatching { api.prompt("parent", "parent", "queue", "abc", approved) }.isFailure)
        val refused = ToolsApi { _, _ -> JSONObject().put("accepted", false) }
        assertTrue(runCatching { refused.prompt("parent", null, "queue", "abc", approved) }.isFailure)
    }

    @Test fun childHistoryUsesDirectParentAndExactCut() = runBlocking {
        val api = ToolsApi { method, args ->
            if (method == "session/projections") JSONObject().put("kind", "sequenced").put("asOfSeq", 17)
            else {
                val request = args.getJSONObject("request")
                val address = request.getJSONObject("address")
                assertEquals("subagent", address.getString("kind"))
                assertEquals("a", address.getString("parentSessionId"))
                assertEquals("b", address.getString("childSessionId"))
                assertEquals(17, request.getInt("throughSeq"))
                JSONObject().put("records", JSONArray())
            }
        }
        assertTrue(api.history("a", "b", "one-shot").isEmpty())
        assertTrue(runCatching { api.history("a", "b", "external") }.isFailure)
    }

    @Test fun terminalFlowControlsInputAndDoesNotReplay() = runBlocking {
        withTimeout(3000) {
            val sent = Channel<JSONObject>(8)
            val incoming = Channel<String>(8)
            val events = Channel<Map<String, Any?>>(8)
            val socket = object : DshMuxSocket {
                override suspend fun connect(origin: String, cookie: String) {}
                override suspend fun send(text: String) { sent.send(JSONObject(text)) }
                override fun incoming() = incoming.receiveAsFlow()
                override fun close() { incoming.close() }
            }
            val client = TerminalConnection("a","t1", socket, { true }, events::send)
            val job = launch { client.run("http://127.0.0.1:1234", "synthetic") }
            val start = sent.receive()
            assertEquals("terminal/attach", start.getString("endpoint"))
            assertEquals("a", start.getJSONObject("payload").getJSONObject("args").getString("agentId"))
            assertTrue(runCatching { client.write("x") }.isFailure)
            fun deliver(value: JSONObject) {
                check(incoming.trySend(JSONObject().put("type", "item")
                    .put("streamId", start.getString("streamId")).put("value", value).toString()).isSuccess)
            }
            val info = JSONObject("""{"id":"t1","state":"running","cols":80,"rows":24}""")
            deliver(JSONObject().put("type","snapshot").put("sequence",4).put("info",info)
                .put("screen","初始化").put("writable",true))
            assertEquals("初始化",events.receive()["screen"])
            client.write("echo 1\r")
            client.resize(88, 31)
            val legacy = sent.receive().getJSONObject("value")
            assertEquals(1, legacy.getInt("sequence"))
            assertFalse(legacy.has("typed"))
            assertTrue(sent.tryReceive().isFailure)
            deliver(JSONObject().put("type","ack").put("sequence",1))
            val resize = sent.receive().getJSONObject("value")
            assertEquals("resize",resize.getString("type"))
            assertEquals(2,resize.getInt("sequence"))
            deliver(JSONObject().put("type","output").put("sequence",5).put("data","1\r\n"))
            assertEquals("1\r\n", events.receive()["data"])
            deliver(JSONObject().put("type","ack").put("sequence",2))
            deliver(JSONObject().put("type","state").put("info",info.put("control","agent")).put("writable",true))
            assertEquals("state",events.receive()["type"])
            client.write("\u001b[1;2R", typed = false)
            assertFalse(sent.receive().getJSONObject("value").has("typed"))
            deliver(JSONObject().put("type","ack").put("sequence",3))
            client.write("\u0003", typed = true)
            assertTrue(sent.receive().getJSONObject("value").getBoolean("typed"))
            deliver(JSONObject().put("type","ack").put("sequence",4).put("refusal","read-only"))
            assertEquals("refused", events.receive()["type"])
            assertTrue(runCatching { client.write("x") }.isFailure)
            incoming.close()
            job.join()
        }
    }
}
