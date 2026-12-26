package com.tanuki.chat

import com.tanuki.agents.CliSession
import com.tanuki.runtime.AgentBusy
import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.AgentRuntimeBlocked
import com.tanuki.runtime.AgentRuntimeIssue
import com.tanuki.runtime.AgentUpgrade
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AgentRuntimeIssueTest {
    private fun inventory(codex: String = "INSTALLED 1.0.0 1.1.0 ONLINE") = object : AgentPipe {
        override val input = AgentProgram.entries.joinToString("\n", "START\n", "\nDONE\n") {
            it.name + " " + when (it) {
                AgentProgram.CODEX -> codex
                AgentProgram.ANTIGRAVITY -> "INSTALLED 1.6.4 1.6.4 LOCAL"
                else -> "MISSING"
            }
        }.byteInputStream()
        override val output = ByteArrayOutputStream()
        override fun close() { input.close() }
    }

    private suspend fun AgentSetup.idle() = withTimeout(5_000L) {
        while (active != null || checking) delay(1)
    }

    @Test fun blockedInventoryKeepsInstallationsButCannotGrantFreshAccess() = runBlocking {
        val setup = AgentSetup(this, {}) { _, _ -> error("不得启动安装器") }
        setup.refresh { throw AgentRuntimeBlocked(AgentRuntimeIssue.STOPPED) }
        assertTrue(setup.frames().isEmpty())
        assertFalse(setup.awaitingAgyVerification)
        val agy = AgentProgram.ANTIGRAVITY
        for (issue in AgentRuntimeIssue.entries) {
            setup.refresh { inventory() }
            val before = setup.frames()
            assertTrue(setup.verifiedAgy(true))
            setup.refresh(online = true) { throw AgentRuntimeBlocked(issue) }
            assertSame(issue, setup.runtimeIssue)
            assertEquals(before, setup.frames())
            assertFalse(setup.checking)
            assertFalse(setup.onlineCheck)
            assertFalse(setup.verifiedAgy(true))
            assertTrue(setup.awaitingAgyVerification)
            assertEquals("", setup.activeChannelIssue(agy, true) { "" })
            assertEquals("已暂停", setup.activeChannelIssue(agy, true) { "已暂停" })
            setup.refresh { inventory("MISSING") }
            assertNull(setup.runtimeIssue)
            assertEquals("MISSING", setup.frames().single { it["program"] == "CODEX" }["state"])
            assertTrue(setup.verifiedAgy(true))
        }
    }

    @Test fun admissionDeniedBeforeOpeningRollsBackOnlyTheTemporaryProgressRow() = runBlocking {
        val issue = AgentRuntimeIssue.SELECTION
        val setup = AgentSetup(this, {}) { _, _ -> throw AgentRuntimeBlocked(issue) }
        setup.begin(AgentProgram.CLAUDE, install = false)
        setup.idle()
        assertTrue(setup.frames().isEmpty())
        assertSame(issue, setup.runtimeIssue)
        setup.refresh { inventory() }
        val before = setup.frames()
        setup.upgrade(AgentProgram.CODEX, AgentUpgrade("1.0.0", "1.1.0")) { throw AgentRuntimeBlocked(issue) }
        setup.idle()
        assertSame(issue, setup.runtimeIssue)
        assertEquals(before, setup.frames())
        for (install in listOf(false, true)) {
            setup.refresh { inventory() }
            setup.begin(if (install) AgentProgram.CLAUDE else AgentProgram.ANTIGRAVITY, install)
            setup.idle()
            assertSame(issue, setup.runtimeIssue)
            assertEquals(before, setup.frames())
        }
    }

    @Test fun lateBlockCannotUndoALaterBridgeRejection() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val setup = AgentSetup(this, {}) { _, _ ->
            gate.await()
            throw AgentRuntimeBlocked(AgentRuntimeIssue.STOPPED)
        }
        setup.refresh { inventory() }
        setup.begin(AgentProgram.ANTIGRAVITY, false)
        setup.invalidateAntigravity()
        gate.complete(Unit)
        setup.idle()
        assertFalse(setup.verifiedAgy(true))
        assertEquals(CliSession.AGY_VERSION, setup.activeChannelIssue(AgentProgram.ANTIGRAVITY, true) { "" })
        assertEquals("FAILED", setup.frames().single { it["program"] == "ANTIGRAVITY" }["state"])
    }

    @Test fun ordinaryBusyAndUntrustedMessagesNeverBecomeLocalRuntimeReceipts() = runBlocking {
        val setup = AgentSetup(this, {}) { _, _ -> error("不得启动安装器") }
        setup.refresh { throw AgentRuntimeBlocked(AgentRuntimeIssue.STOPPED) }
        setup.refresh { throw AgentBusy("运行环境已停止，请先启动") }
        assertNull(setup.runtimeIssue)
        assertTrue(setup.frames().all { it["state"] == "BUSY" })
        setup.refresh { throw IllegalStateException("SELECTION") }
        assertNull(setup.runtimeIssue)
        assertTrue(setup.frames().all { it["state"] == "FAILED" })
    }
}
