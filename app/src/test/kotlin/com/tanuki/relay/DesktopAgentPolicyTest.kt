package com.tanuki.relay

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopAgentPolicyTest {
    private val agent = DesktopAgent.CODEX
    private val cwd = "/workspace/test"
    private val session = "56999d55-2e91-4e65-b06f-df00e2a7d7c3"

    private fun attachment() = JSONObject("""{
        "key":"codex/$session","backendId":"codex","sessionId":"$session","cwd":"$cwd",
        "instanceId":"5bd45a38-b926-496a-a35d-39b63cf60ead","activeTurn":null,"status":"idle",
        "events":[],"submissions":[],"capabilities":{"permissions":true,"modes":{"current":"read-only"},
        "models":{"current":"test-model"}}}""")

    @Test fun snapshotMustBeNewIdleAndBoundToThatDirectoryAndNativeAdapter() {
        assertEquals(cwd,DesktopAgentPolicy.identity(agent,cwd,attachment()).cwd)
        for ((field,value) in listOf("key" to "claude/$session","instanceId" to "other",
            "backendId" to "acp:codex","cwd" to "/elsewhere","status" to "running",
            "activeTurn" to JSONObject(),"submissions" to JSONArray().put(JSONObject()),
            "events" to JSONArray().put(JSONObject().put("type","user.message")))) {
            assertThrows(Exception::class.java) {
                DesktopAgentPolicy.identity(agent,cwd,attachment().put(field,value))
            }
        }
    }

    @Test fun explicitDirectoryAndOrdinaryPromptsOnly() {
        for (path in listOf("~","/workspace/test","/tmp/测试 目录","C:\\Users\\Test\\project")) {
            DesktopAgentPolicy.directory(path)
        }
        for (path in listOf("","/","~user","~/tmp","..","/tmp/../a","/tmp//a","/tmp\nprivate",
            "\\\\server\\share","C:","C:\\..\\windows","/tmp/abc\u202eg","/tmp/abc\u0000def")) {
            assertThrows(PairProblem::class.java) { DesktopAgentPolicy.directory(path) }
        }
        DesktopAgentPolicy.input("请说明项目中的 /tmp 路径\n不要改文件")
        for (value in listOf("","   "," /plan off","\ufeff/login","!fixture","\u0000x","x".repeat(65537))) {
            assertThrows(PairProblem::class.java) { DesktopAgentPolicy.input(value) }
        }
    }

    @Test fun unknownSyntheticAndUnsafeModesNeverEnableSubmit() {
        fun caps() = attachment().getJSONObject("capabilities")
        assertEquals("read-only",DesktopAgentPolicy.mode(agent,caps()))
        for (mode in listOf("auto","default","plan","bypassPermissions","full-access","custom","")) {
            val bad = caps().put("modes",JSONObject().put("current",mode))
            assertThrows(PairProblem::class.java) { DesktopAgentPolicy.mode(agent,bad) }
        }
        for (bad in listOf(caps().put("syntheticBypass",true),caps().put("permissions",false),
            caps().put("modes",JSONObject()),caps().put("syntheticBypass","false"))) {
            assertThrows(PairProblem::class.java) { DesktopAgentPolicy.mode(agent,bad) }
        }
        for (mode in listOf("default","plan")) {
            val good = caps().put("modes",JSONObject().put("current",mode))
            assertEquals(mode,DesktopAgentPolicy.mode(DesktopAgent.CLAUDE,good))
        }
    }

    @Test fun approveOnlyTheExactReadRequestWithNoHiddenArguments() {
        val file = "$cwd/main.kt"
        fun read() = JSONObject("""{"toolName":"Read","callId":"$session","requestId":"$session",
            "input":{"file_path":"$file"},"options":[{"id":"allow-once","kind":"allow-once"},
            {"id":"reject","kind":"reject"}]}""")
        fun check(req: JSONObject) = DesktopAgentPolicy.prompt(DesktopAgent.CLAUDE,cwd,req,false)
        assertEquals(file,check(read()).detail)
        assertTrue(check(read()).canAllow)
        assertFalse(DesktopAgentPolicy.prompt(agent,cwd,read(),false).canAllow)
        assertFalse(DesktopAgentPolicy.prompt(agent,cwd,read(),true).canAllow)
        for (req in listOf(read().put("toolName","shell"),read().put("agentId","child"),
            read().put("input",JSONObject().put("file_path",file).put("command","private")),
            read().put("mcpServer",JSONObject()),read().put("options",JSONArray()),
            read().put("unknown","x"))) assertFalse(check(req).canAllow)
        for (path in listOf("/tmp/other","$cwd/../other","$cwd/.env","$cwd/.ssh/id_rsa",
            "$cwd/\u202eabc","$cwd//a","$cwd/../test/src/file","$cwd/private\nfile")) {
            val req = read().put("input",JSONObject().put("file_path",path))
            assertFalse(check(req).canAllow)
        }
    }

    @Test fun openingRechecksOnlyTheSelectedProgramAndRejectsExistingSessions() {
        val path = DesktopAgents.path(true,agent)
        assertTrue(path.contains("only=%5B%22codex%22%5D"))
        assertFalse(path.contains("claude"))
        fun check(live:String,auth:String="ok") {
            val reply = DesktopHttp.Reply(200,emptyList(),"""{"v":1,"live":$live,"backends":[
                {"id":"codex","kind":"native","cliFound":true,"status":"ready","installed":true,"auth":"$auth"}]}""")
            DesktopAgents.beforeOpen(reply,agent)
        }
        check("[]")
        assertThrows(PairProblem::class.java) { check("[]","missing") }
        assertThrows(PairProblem::class.java) { check("null") }
        assertThrows(PairProblem::class.java) { check("""[{"key":"private"}]""") }
    }
}
