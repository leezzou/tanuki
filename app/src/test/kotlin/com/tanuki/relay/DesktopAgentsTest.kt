package com.tanuki.relay

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopAgentsTest {
    private val ready = """{"id":"codex","kind":"native","status":"ready","installed":true,"cliFound":true,"auth":"ok"}"""

    private fun result(rows: String, full: Boolean = true): List<DesktopAgentStatus> =
        DesktopAgents.read(DesktopHttp.Reply(200,emptyList(),"""{"v":1,"backends":[$rows],
            "live":[{"key":"private","title":"private","session":"private"}]}"""),full)

    @Test fun queryIsFixedToTwoNativeAdaptersWithoutWslOrDsh() {
        val path = "/dsh-go/v1/agent-backends?lang=zh&wsl=0&only=%5B%22codex%22%2C%22claude%22%5D"
        assertEquals("$path&mode=fast",DesktopAgents.path(false))
        assertEquals("$path&mode=full&refresh=1",DesktopAgents.path(true))
    }

    @Test fun serverTextPathsAndLiveSessionsStayOutOfTheStatus() {
        val row = JSONObject(ready).put("version","1.2.3-private")
            .put("label","private").put("diagnostic","private").put("executablePath","/private")
            .put("activeChannel",JSONObject().put("name","private").put("baseUrl","private"))
            .put("drift",JSONObject().put("message","private"))
        val result = result("""{"id":"acp:codex","kind":"acp"},$row,{"id":"private","kind":"native"}""")
        assertEquals(listOf(DesktopAgent.CODEX,DesktopAgent.CLAUDE),result.map { it.agent })
        assertTrue(result.first().versionMismatch)
        assertTrue(result.first().configuredChannel)
        assertNull(result.first().version)
        assertEquals(DesktopAgentState.UNKNOWN,result.last().state)
        assertFalse(result.toString().contains("private"))
    }

    @Test fun cachedDetectionNeverSubstitutesForFullCheckOrActiveAuthorization() {
        assertEquals(DesktopAgentAuth.UNKNOWN,result(ready,full = false).first().auth)
        assertEquals(DesktopAgentAuth.DETECTED,result(ready).first().auth)
        val missing = JSONObject(ready).put("auth","missing").put("oauth","ok")
            .put("apiKey",JSONObject().put("name","private"))
        val status = result(missing.toString()).first()
        assertTrue(status.configuredChannel)
        assertEquals(DesktopAgentAuth.MISSING,status.auth)
        assertFalse(status.toString().contains("private"))
        for ((field,value) in listOf("installed" to "true","cliFound" to "false","stale" to 0,
            "unknown" to true,"cliFound" to false,"status" to "ok","stale" to true)) {
            val bad = result(JSONObject(ready).put(field,value).toString()).first()
            assertNotEquals(DesktopAgentState.READY,bad.state)
            assertEquals(DesktopAgentAuth.UNKNOWN,bad.auth)
        }
    }

    @Test fun installOffersAreOnlyRecognizedForTheirOwnBackend() {
        val row = JSONObject(ready).put("installed",false).put("status","broken")
            .put("stale",true).put("version","0.1.2-rc.4")
            .put("install",JSONObject().put("kind","npm-global").put("command","private"))
        val codex = result(row.toString()).first()
        assertEquals(DesktopAgentState.STALE,codex.state)
        assertEquals("0.1.2-rc.4",codex.version)
        assertTrue(codex.installOffered)
        val missing = row.put("id","claude").put("status","not-installed").put("stale",false).put("cliFound",false)
        val claude = result(missing.toString()).last()
        assertEquals(DesktopAgentState.NOT_INSTALLED,claude.state)
        assertFalse(claude.installOffered)
        val sdk = missing.put("install",JSONObject().put("kind","claude-sdk"))
        assertTrue(result(sdk.toString()).last().installOffered)
    }

    @Test fun ambiguousOrOversizedRepliesAndFailuresNeverReturnDetails() {
        fun reject(code: Int, data: String) {
            val failure = runCatching {
                DesktopAgents.read(DesktopHttp.Reply(code,listOf("private"),data),true)
            }.exceptionOrNull()
            assertTrue(failure is PairProblem)
            assertFalse(failure.toString().contains("private"))
        }
        for (code in listOf(302,401,403,404,429,500)) reject(code,"private")
        for (data in listOf("""{"v":2,"backends":[]}""","""{"v":1,"v":1,"backends":[]}""",
            """{"v":1,"backends":[$ready,$ready]}""","""{"v":1,"backends":[{"id":"codex","kind":"acp"}]}""",
            """{"v":1,"backends":[${List(257) { "{}" }.joinToString(",")}]}""",
            """{"v":1,"backends":[],"live":"${"a".repeat(524288)}"}""")) reject(200,data)
    }
}
