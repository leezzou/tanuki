package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CustomCliArchiveTest {
    private val vault = object : SecretVault {
        val records = mutableMapOf<String, String>()
        override fun get(name: String) = records[name]
        override fun put(name: String, value: String) { records[name] = value }
        override fun remove(name: String) { records.remove(name) }
    }

    @Test fun identitySurvivesArchiveBranchAndModelSwitchWithoutCopyingScript() {
        val archive = AgentArchive({ prefix -> vault.records.keys.filter { it.startsWith(prefix) } }, vault, "phone")
        val imported = CustomProgram("r1", "first", true, CustomScript("demo.py", "print(input())".toByteArray()))
        val next = CustomProgram("r2", "second", true, imported.script)
        val thread = AgentThread(AgentProgram.CUSTOM).apply {
            customIdentity = imported.identity
            route = "test"
            begin("问题")
            update(mapOf("type" to "chunk", "text" to "回答"))
            update(mapOf("type" to "done"))
        }
        archive.snapshot(thread)()
        val raw = vault.records.values.single()
        assertFalse(raw.contains("demo.py") || raw.contains("print(input())") || raw.contains(imported.script!!.encoded))
        val loaded = archive.load().single()
        val fork = loaded.forkReply(2)
        loaded.models.pin(CliSelection.personal())
        for (session in listOf(loaded, fork)) {
            assertEquals("回答", session.preview)
            assertTrue(imported.accepts(null, session.customIdentity))
            assertFalse(next.accepts(null, session.customIdentity))
        }
    }

    @Test fun oldArchivesAreBoundOnlyToOriginalPath() {
        val thread = AgentThread(AgentProgram.CUSTOM)
        val obj = JSONObject().put("title", "上次对话").put("history", JSONArray()).put("route", "default")
        AgentArchive.restoreHistory(thread, obj)
        assertTrue(CustomProgram().accepts(null, thread.customIdentity))
        assertFalse(CustomProgram("r2", "new", true).accepts(null, thread.customIdentity))
    }
}
