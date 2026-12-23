package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.bin
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AgentSetupTest {
    @Test fun failedStartsOnlyReclaimEmptyPlaceholders() {
        val entry = AgentThread(AgentProgram.CODEX).apply { error = "未安装" }
        assertFalse(entry.emptyFailure())
        entry.loading = false
        assertTrue(entry.emptyFailure())
        entry.draft = "保留草稿"
        assertFalse(entry.emptyFailure())
        entry.draft = ""
        entry.begin("保留历史")
        entry.error = "已断开"
        assertFalse(entry.emptyFailure())
    }

    @Test fun onlyEnumeratedProgressReachesTheUI() = runBlocking {
        val seen = mutableListOf<String>()
        val result = readSetup("START\nDOWNLOAD\nVERIFY\nINSTALLED\n".byteInputStream()) { seen.add(it) }
        assertEquals(listOf("DOWNLOAD", "VERIFY"), seen)
        assertEquals("INSTALLED", result)
        for (status in listOf("AVAILABLE", "MISSING", "OLD_NODE", "NO_NPM", "NO_NODE", "FAILED", "UNSUPPORTED")) {
            assertEquals(status, readSetup("START\n$status\n".byteInputStream()) { fail() })
        }
    }

    @Test fun rejectInvalidOrUnboundedRemoteResponses() = runBlocking {
        for (invalid in listOf("START\n", "NO_NODE\n", "START\nVERIFY\nDOWNLOAD\nINSTALLED\n",
            "START\nMISSING\nEXTRA\n", "START\n" + "A".repeat(5000))) {
            assertTrue(runCatching { readSetup(invalid.byteInputStream()) {} }.isFailure)
        }
    }

    @Test fun customIsNeverInstalledOrFoundInManagedPath() {
        val manager = AgentSetup(CoroutineScope(SupervisorJob()), {}) { _, _ -> error("不得执行") }
        assertTrue(runCatching { manager.begin(AgentProgram.CUSTOM, true) }.isFailure)
        assertNull(manager.active)
        assertNull(AgentProgram.CUSTOM.bin("/home/test"))
        assertEquals("/home/test/.local/share/douya-agents/CODEX/current/node_modules/.bin",
            AgentProgram.CODEX.bin("/home/test"))
    }
}
