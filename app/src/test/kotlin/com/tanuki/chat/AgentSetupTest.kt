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

    @Test fun progressCannotExceedTheAnnouncedArchiveOrFoolTheFinalResult() = runBlocking {
        val seen = mutableListOf<Pair<Long,Long>>()
        val input = "START\nDOWNLOAD\nBYTES 3 12\nBYTES 12 12\nVERIFY\nINSTALLED\n"
        val result = readSetup(input.byteInputStream(), { n, total -> seen.add(n to total) }) {}
        assertEquals("INSTALLED", result)
        assertEquals(listOf(3L to 12L, 12L to 12L), seen)
        for (line in listOf("BYTES 8 0", "BYTES 13 12", "BYTES 9 11", "BYTES 1 12",
            "BYTES -4 12", "BYTES 10 800000000", "BYTES 10 12 extra", "BYTES 10 12")) {
            assertTrue(runCatching { readSetup(input.replace("BYTES 12 12", line).byteInputStream()) {} }.isFailure)
        }
    }

    @Test fun inventoryRequiresOneSanitizedResultPerProgram() {
        val rows = AgentProgram.entries.map { "${it.name} MISSING" }
        fun read(lines: List<String>, end: String = "DONE\n") =
            readAgentInventory(("START\n" + lines.joinToString("\n") + "\n" + end).byteInputStream())
        val results = read(rows.reversed())
        assertEquals(AgentProgram.entries.toSet(), results.keys)
        assertEquals(setOf("MISSING"), results.values.toSet())
        assertTrue(readAgentInventory("START\nNO_NODE\n".byteInputStream()).values.all { it == "NO_NODE" })
        for (bad in listOf(rows.drop(1), rows.drop(1) + rows.last(), rows + rows.first(),
            rows.drop(1) + "FAKE MISSING", rows.drop(1) + "CODEX DOWNLOAD", rows.drop(1) + "CODEX INSTALLED accidental",
            rows.drop(1) + "CODEX " + "X".repeat(3000))) {
            assertTrue(runCatching { read(bad) }.isFailure)
        }
        for (bad in listOf("", "DONE\nEXTRA\n", "MISSING\n")) {
            assertTrue(runCatching { read(rows, bad) }.isFailure)
        }
    }

    @Test fun downloadStagesAreBoundedAndDoNotAcceptRawErrors() = runBlocking {
        for (status in listOf("NETWORK_ERROR", "SERVER_ERROR", "HASH_MISMATCH", "UNPACK_FAILED",
            "TLS_ERROR", "NO_SPACE", "NPM_FAILED", "DOWNLOAD_TIMEOUT")) {
            assertEquals(status, readSetup("START\nDOWNLOAD\n$status\n".byteInputStream()) {})
        }
        assertTrue(runCatching { readSetup("START\nDOWNLOAD\nhttps://bad.invalid/\n".byteInputStream()) {} }.isFailure)
    }

    @Test fun customIsNeverInstalledOrFoundInManagedPath() {
        val manager = AgentSetup(CoroutineScope(SupervisorJob()), {}) { _, _ -> error("不得执行") }
        assertTrue(runCatching { manager.begin(AgentProgram.CUSTOM, true) }.isFailure)
        assertNull(manager.active)
        assertNull(AgentProgram.CUSTOM.bin("/home/test"))
        assertEquals("/home/test/.local/share/douya-cli/CODEX/current/node_modules/.bin",
            AgentProgram.CODEX.bin("/home/test"))
    }
}
