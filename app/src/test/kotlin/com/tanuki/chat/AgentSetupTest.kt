package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.AgentUpgrade
import com.tanuki.runtime.bin
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AgentSetupTest {
    @Test fun sshInventoryAcceptsOnlyTrustedProgramShapeAndOpaqueRevision() {
        val marker = "A1".repeat(16)
        fun parse(program: AgentProgram, row: String): Frame {
            val text = AgentProgram.entries.joinToString("\n", "START\n", "\nDONE\n") {
                it.name + " " + if (it == program) row else "MISSING"
            }
            return readProgramInventory(text.byteInputStream()).getValue(program)
        }
        for (program in listOf(AgentProgram.CLAUDE, AgentProgram.GEMINI)) {
            assertEquals(marker, parse(program, "AVAILABLE SSH_$marker")["sshRevision"])
            assertEquals(marker, parse(program, "INSTALLED 1.2.3 1.2.4 ONLINE SSH_$marker")["sshRevision"])
            assertNull(parse(program, "INSTALLED 1.2.3 1.2.4 ONLINE")["sshRevision"])
            for (invalid in listOf("MISSING SSH_$marker", "AVAILABLE SSH_AB", "AVAILABLE SSH_" + "G".repeat(32),
                    "AVAILABLE SSH_" + marker + "Z", "AVAILABLE SSH_$marker SSH_$marker"))
                assertTrue(runCatching { parse(program, invalid) }.isFailure)
        }
        assertTrue(runCatching { parse(AgentProgram.CODEX, "AVAILABLE SSH_$marker") }.isFailure)
    }

    @Test fun versionsAreBoundedOrderedAndNeverCommands() {
        fun parse(row: String): Frame {
            val text = AgentProgram.entries.joinToString("\n", "START\n", "\nDONE\n") {
                if (it == AgentProgram.CODEX) "CODEX $row" else "${it.name} MISSING"
            }
            return readProgramInventory(text.byteInputStream()).getValue(AgentProgram.CODEX)
        }
        val valid = parse("INSTALLED 0.9.99 0.10.0 ONLINE")
        assertEquals("0.9.99", valid["version"])
        assertEquals("0.10.0", valid["targetVersion"])
        assertEquals("ONLINE", valid["source"])
        assertEquals("OFFLINE", parse("INSTALLED 1.0.0 1.0.0 OFFLINE")["source"])
        for (bad in listOf("0.9.1 0.9.0 LOCAL", "01.0.0 2.0.0 ONLINE", "0.0.1 1.0.0 UNKNOWN",
            "1.0.0 1.0.1 LOCAL EXTRA", "1.0.0 1.0.1;echo LOCAL", "0.0.1 1234567.0.0 ONLINE")) {
            assertTrue(runCatching { parse("INSTALLED $bad") }.isFailure)
        }
        assertTrue(runCatching { parse("AVAILABLE 0.9.99 1.0.0 LOCAL") }.isFailure)
        for (target in listOf("1.2.3", "1.1.9", "1.2.4 ", "1.2.4\n", "1.2.4;sh", "1.2.04")) {
            assertTrue(runCatching { AgentUpgrade("1.2.3",target) }.isFailure)
        }
        assertEquals("10.0.0", AgentUpgrade("9.99.99", "10.0.0").target)
    }

    @Test fun closingWhileStreamingPreservesPartialReplyAndDraft() {
        val agent = AgentThread(AgentProgram.CODEX).apply {
            connection = "first"
            update(mapOf("type" to "ready"))
            begin("合成提问")
            update(mapOf("type" to "chunk", "text" to "已收到的部分"))
            draft = "下一条"
        }
        val marker = agent.marker
        agent.endConnection()
        assertTrue(agent.archived)
        assertTrue(agent.stream.isEmpty())
        assertFalse(agent.running || agent.loading || agent.live)
        assertEquals("下一条",agent.draft)
        assertEquals(true,agent.history.last()["partial"])
        assertEquals(true,agent.history.last()["interrupted"])
        assertEquals("已收到的部分",agent.history.last()["text"])
        assertNotEquals(marker,agent.marker)
        agent.endConnection()
        assertEquals(2,agent.history.size)
    }

    @Test fun interruptionsDoNotMarkOrdinaryToolProgress() {
        val thread = AgentThread(AgentProgram.QWEN)
        thread.begin("检查")
        thread.update(mapOf("type" to "chunk", "text" to "先查资料"))
        thread.update(mapOf("type" to "tool", "callId" to "one"))
        assertEquals(true, thread.history[1]["partial"])
        assertNull(thread.history[1]["interrupted"])
        thread.update(mapOf("type" to "chunk", "text" to "查到了部分"))
        thread.update(mapOf("type" to "done", "reason" to "cancelled"))
        assertEquals(true, thread.history.last()["interrupted"])
        thread.begin("下一个")
        thread.update(mapOf("type" to "chunk", "text" to "完整回答"))
        thread.update(mapOf("type" to "done"))
        assertNull(thread.history.last()["interrupted"])
    }

    @Test fun recentArchivesPrecedeOlderOnesButNeverHideOpenThreads() {
        val old = AgentThread(AgentProgram.CODEX).apply { loading = false; lastUsed = 10L }
        val recent = AgentThread(AgentProgram.CODEX).apply { loading = false; lastUsed = 20L }
        val open = AgentThread(AgentProgram.CODEX).apply { update(mapOf("type" to "ready")); lastUsed = 1L }
        val pending = AgentThread(AgentProgram.CLAUDE).apply { lastUsed = 5L }
        val source = listOf(old, open, pending, recent)
        assertEquals(listOf(pending, open, recent, old), orderedThreads(source))
        assertEquals(listOf(old, open, pending, recent), source)
        pending.draft = "计划"
        pending.endConnection()
        assertEquals(listOf(open, pending, recent, old), orderedThreads(source))
    }

    @Test fun onlyUnnamedArchivedDraftUsesAShortFirstLine() {
        val a = AgentThread(AgentProgram.CODEX).apply { draft = "  还没发送  \n第二行" }
        assertNull(a.draftHint)
        a.endConnection()
        assertEquals("还没发送", a.draftHint)
        a.draft = "\uD83C\uDF3F".repeat(100)
        val hint = requireNotNull(a.draftHint)
        assertEquals(36, hint.codePointCount(0, hint.length))
        assertTrue(hint.endsWith("\uD83C\uDF3F"))
        a.title = "手工命名"
        assertNull(a.draftHint)
        a.title = a.program.title
        a.begin("已有提问")
        a.endConnection()
        assertNull(a.draftHint)
    }

    @Test fun closingStopsPendingToolsAndRetainsCompletedSteps() {
        val agent = AgentThread(AgentProgram.CLAUDE)
        agent.begin("读取示例")
        agent.update(mapOf("type" to "tool", "callId" to "a","status" to "completed"))
        agent.update(mapOf("type" to "tool", "callId" to "b"))
        agent.endConnection()
        fun status(index: Int) = ((agent.history[index]["steps"] as List<*>).first() as Map<*,*>)["status"]
        assertEquals("SUCCESS", status(1))
        assertEquals("CANCELLED", status(2))
    }

    @Test fun staleOrIncompleteGroupCannotCloseAReplacement() {
        fun opened(label: String) = AgentThread(AgentProgram.CODEX).apply { connection = label }
        val first = opened("first")
        val second = opened("second")
        val threads = listOf(first,second)
        val markers = threads.associate { it.id to it.marker }
        assertEquals(threads, checkedClosures(threads, markers, all = true))
        assertTrue(runCatching { checkedClosures(threads, markers - second.id, all = true) }.isFailure)
        second.begin("新任务")
        assertTrue(runCatching { checkedClosures(threads, markers, all = true) }.isFailure)
        assertEquals(listOf(first), checkedClosures(threads, markers - second.id, all = false))
        first.connection = "changed"
        assertTrue(runCatching { checkedClosures(threads, markers - second.id, all = false) }.isFailure)
        assertTrue(threads.none { it.archived })
    }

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
