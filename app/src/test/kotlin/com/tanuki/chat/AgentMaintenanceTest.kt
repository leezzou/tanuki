package com.tanuki.chat

import com.tanuki.runtime.*
import java.io.ByteArrayOutputStream
import java.io.Closeable
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** 只使用合成管道，租约和并发准入走真实代码。 */
class AgentMaintenanceTest {
    private val claude = AgentProgram.CLAUDE
    private val agy = AgentProgram.ANTIGRAVITY
    private val node = BackendRegistration("guest", RuntimeSupervisor.privileged(8))
    private val compat = BackendRegistration("compat", RuntimeSupervisor.APP)
    private val access = AgentAccess()
    private val leases = FilesystemLeases()
    private var starts = 0

    private fun pipe(text: String, lease: Closeable? = null) = object : AgentPipe {
        override val input = text.byteInputStream()
        override val output = ByteArrayOutputStream()
        override fun close() { lease?.close() }
    }

    private fun inventory() = pipe(AgentProgram.entries.joinToString("\n", "START\n", "\nDONE\n") {
        it.name + if (it == agy) " INSTALLED 1.6.4 1.6.5 ONLINE" else " MISSING"
    })

    private fun maintenance(backend: BackendRegistration = node): AgentPipe {
        val writer = leases.acquire("fixture", backend.leaseOwner(compat))
        starts++
        return pipe("START\nINSTALLED\n", writer)
    }

    private suspend fun AgentSetup.idle() = withTimeout(5_000L) {
        while (active != null || checking) delay(1)
    }

    @Test fun incompatibleInstallAndUpdatePreserveInventoryAndDoNotStopLiveWork() = runBlocking {
        val setup = AgentSetup(this, {}) { program, install ->
            access.open(null, program, install) { maintenance() }
        }
        setup.refresh(online = true) { inventory() }
        val before = setup.frames()
        val version = AgentUpgrade("1.6.4", "1.6.5")
        leases.acquire("fixture", node.leaseOwner(node), work = true).use {
            setup.begin(claude, true)
            setup.idle()
            assertEquals(before, setup.frames())
            assertSame(claude, setup.maintenanceBlocked)
            assertNull(setup.runtimeIssue)
            setup.upgrade(agy, version) { access.update(null, agy) { maintenance() } }
            setup.idle()
            assertEquals(before, setup.frames())
            assertSame(agy, setup.maintenanceBlocked)
            assertTrue(setup.verifiedAgy(true))
            assertEquals("", setup.activeChannelIssue(agy, true) { "" })
            assertEquals(0, starts)
            assertEquals(1, leases.count("fixture"))
        }
        // 旧租约释放不自动重发。再次明确操作可成功。
        assertEquals(0, starts)
        setup.upgrade(agy, version) { access.update(null, agy) { maintenance() } }
        setup.idle()
        assertNull(setup.maintenanceBlocked)
        assertEquals(1, starts)
        assertEquals("1.6.5", setup.frames().single { it["program"] == agy.name }["version"])
        assertEquals(0, leases.count("fixture"))
    }

    @Test fun deviceCodeAndLoginTerminalNeverRunBeforeAcquiringTheWriter() = runBlocking {
        suspend fun login(program: AgentProgram) = access.open(null, program, true) { maintenance() }
        var showedCode = false
        leases.acquire("fixture", node.leaseOwner(node), work = true).use {
            val codex = runCatching {
                authenticateCodex({ login(AgentProgram.CODEX) }) { showedCode = true }
            }.exceptionOrNull()
            assertTrue(codex is AgentMaintenanceBusy)
            assertFalse(showedCode)
            assertTrue(runCatching { login(claude) }.exceptionOrNull() is AgentMaintenanceBusy)
            assertEquals(0, starts)
            assertEquals(1, leases.count("fixture"))
        }
        login(claude).close()
        login(AgentProgram.CODEX).close()
        assertEquals(2, starts)
        assertEquals(0, leases.count("fixture"))
    }

    @Test fun ordinaryLoadersCanShareWhileAnotherOwnerBusyOrRemoteFailureStaysDistinct() = runBlocking {
        val ordinary = BackendRegistration("regular", RuntimeSupervisor.APP)
        leases.acquire("fixture", ordinary.leaseOwner(ordinary), work = true).use {
            access.open(null, claude, true) { maintenance(ordinary) }.close()
            access.update(null, agy) { maintenance(ordinary) }.close()
            assertEquals(2, starts)
            assertEquals(1, leases.count("fixture"))
            // 换成别的运行方式导致的互斥不能伪装为当前方式的维护占用。
            val different = runCatching { access.open(null, claude, true) { maintenance() } }
            assertTrue(different.exceptionOrNull() is RuntimeWriterConflict)
        }
        val conflict = RuntimeWriterConflict(node.leaseOwner(node), node.leaseOwner(compat))
        val reversed = RuntimeWriterConflict(conflict.requested, conflict.active)
        val failures = listOf(AgentBusy(), IllegalStateException(conflict.message), reversed)
        for (error in failures) {
            assertSame(error, runCatching { access.open(null, claude, true) { throw error } }.exceptionOrNull())
        }
        assertSame(conflict, runCatching { access.open(17, claude, true) { throw conflict } }.exceptionOrNull())
        assertSame(conflict, runCatching { access.open(null, claude, null) { throw conflict } }.exceptionOrNull())
    }

    @Test fun inFlightAccountCheckWaitsForAdmissionWithoutBorrowingNewAccess() = runBlocking {
        val setup = AgentSetup(this, {}) { _, _ -> error("不应安装") }
        setup.refresh { inventory() }
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        leases.acquire("fixture", node.leaseOwner(node), work = true).use {
            setup.upgrade(agy, AgentUpgrade("1.6.4", "1.6.5")) {
                waiting.complete(Unit)
                resume.await()
                access.update(null, agy) { maintenance() }
            }
            withTimeout(5_000L) { waiting.await() }
            assertFalse(setup.verifiedAgy(true))
            val turn = async(start = CoroutineStart.UNDISPATCHED) {
                setup.awaitAgyAdmission()
                setup.verifiedAgy(true)
            }
            assertFalse(turn.isCompleted)
            resume.complete(Unit)
            assertTrue(withTimeout(5_000L) { turn.await() })
            assertEquals(0, starts)
        }
    }

    @Test fun blockedMaintenanceCannotUndoALaterVersionRejectionOrHideSubsequentErrors() = runBlocking {
        val setup = AgentSetup(this, {}) { _, _ -> error("合成安装错误") }
        setup.refresh { inventory() }
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        leases.acquire("fixture", node.leaseOwner(node), work = true).use {
            setup.upgrade(agy, AgentUpgrade("1.6.4", "1.6.5")) {
                waiting.complete(Unit)
                resume.await()
                access.update(null, agy) { maintenance() }
            }
            withTimeout(5_000L) { waiting.await() }
            assertEquals("", setup.activeChannelIssue(agy, true) { "" })
            setup.invalidateAntigravity()
            resume.complete(Unit)
            setup.idle()
            assertFalse(setup.verifiedAgy(true))
            assertNull(setup.maintenanceBlocked)
            assertEquals("FAILED", setup.frames().single { it["program"] == agy.name }["state"])
        }
        setup.refresh { inventory() }
        assertNull(setup.maintenanceBlocked)
        setup.begin(claude, true)
        setup.idle()
        assertNull(setup.maintenanceBlocked)
        assertEquals("FAILED", setup.frames().single { it["program"] == claude.name }["state"])
    }
}
