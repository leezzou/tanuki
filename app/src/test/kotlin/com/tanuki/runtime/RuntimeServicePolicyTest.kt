package com.tanuki.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RuntimeServicePolicyTest {
    private val root = BackendProbe("DROIDSPACES", true, 13, privileged = true)
    private val standard = BackendProbe("TAWCROOT", true, 31, privileged = false)
    private val failed = BackendProbe("DIRECT", false, null, "不兼容", privileged = false)

    @Test fun automaticRechecksAuthorizationAndRequiresAWorkingProbeAfterInstallation() {
        val pending = standard.copy(elapsedMillis = null)
        assertNull(automaticBackend(listOf(root,pending,failed), ready = true, rootAllowed = false))
        assertEquals(pending.id,automaticBackend(listOf(root,pending,failed), ready = false, rootAllowed = false))
        assertNull(automaticBackend(listOf(root,failed),ready = false,rootAllowed = false))
        assertEquals(root.id,automaticBackend(listOf(root,standard),ready = true,rootAllowed = true))
        val next = automaticBackend(listOf(root,standard),ready = true,rootAllowed = false)
        assertEquals(standard.id,next)
        val restored = runtimePicker(listOf(root,standard),next,manual = false,rootAllowed = false)
        assertFalse(restored.fallback)
        assertNull(restored.requested)
        assertEquals(standard.id,restored.launchTarget(5).id)
    }

    @Test fun startupShowsActualChoiceWithoutRewritingTheManualPreference() {
        val options = listOf(root, standard, failed)
        val selected = runtimePicker(options, root.id, manual = true, rootAllowed = true)
        assertEquals(root.id, selected.decision.active)
        assertTrue(selected.manualActive)
        assertFalse(selected.fallback)
        for (preferred in listOf(root.id, failed.id)) {
            val fallback = runtimePicker(options, preferred, manual = true, rootAllowed = false)
            assertEquals(preferred, fallback.requested)
            assertTrue(fallback.fallback)
            assertEquals(standard.id, fallback.decision.active)
            assertFalse(fallback.manualActive)
        }
        val automatic = runtimePicker(listOf(standard), null, manual = false, rootAllowed = false)
        assertNull(automatic.requested)
        assertFalse(automatic.manualActive)
        assertFalse(automatic.fallback)
        assertNull(runtimePicker(listOf(failed), failed.id, true, false).decision.active)
    }

    @Test fun bootChecksNeverSelectAnAuthorizedPrivilegedLoaderOrRetryAFailedOne() {
        assertEquals(standard.id, bootBackend(listOf(root, standard, failed), root.id))
        assertEquals(standard.id, bootBackend(listOf(root, standard, failed), failed.id))
        assertNull(bootBackend(listOf(root, failed), root.id))
        assertNull(bootBackend(listOf(root), null))
    }

    @Test fun explicitBootOptInAndGenerationAreRecheckedAcrossInitialization() = runBlocking {
        var allowed = false
        var preparations = 0
        var probes = 0
        suspend fun run() = performBootCheck(allowed = { allowed }, initialized = {
            preparations++
            allowed = false
            true
        }, inspect = { probes++; BootResult(BootStatus.PASSED, standard.id) })
        assertNull(run())
        assertEquals(0, preparations)
        allowed = true
        assertNull(run())
        assertEquals(1, preparations)
        assertEquals(0, probes)
        assertFalse(mayRunBootCheck(false, false, 1, 1))
        assertFalse(mayRunBootCheck(true, true, 1, 1))
        assertFalse(mayRunBootCheck(true, false, 1, 2))
        assertFalse(mayRunBootCheck(true, false, -1, -1))
        assertTrue(mayRunBootCheck(true, false, 0, 0))
    }

    @Test fun bootDeadlineIncludesRecoveryAndNoStaleResultSurvivesRevocation() = runBlocking {
        var probes = 0
        val timeout = performBootCheck({ true }, { delay(500); true }, {
            probes++; BootResult(BootStatus.PASSED)
        }, deadlineMs = 20)
        assertEquals(BootStatus.TIMED_OUT, timeout?.status)
        assertEquals(0, probes)
        assertEquals(BootStatus.FAILED,
            performBootCheck({true}, {false}, {error("不应执行")})?.status)
        assertEquals(BootStatus.TIMED_OUT,
            performBootCheck({true}, {true}, {delay(500); BootResult(BootStatus.PASSED)}, 20)?.status)
        var enabled = true
        assertNull(performBootCheck({enabled}, {true}, { enabled = false; BootResult(BootStatus.PASSED) }))
        assertEquals(BootStatus.FAILED, performBootCheck({true}, {true}, {error("合成错误")})?.status)
        try {
            performBootCheck({true}, {true}, {throw CancellationException("主动取消")})
            fail("不得吞掉取消")
        } catch (_: CancellationException) { }
    }

    @Test fun previousForegroundServiceCannotStopItsSuccessor() {
        val owner = ForegroundGeneration()
        val first = owner.attach()
        val second = owner.attach()
        assertFalse(owner.detach(first))
        assertFalse(owner.lost(first))
        assertTrue(owner.detach(second))
        assertTrue(owner.lost(second))
        assertFalse(owner.detach(second))
        val third = owner.attach()
        assertFalse(owner.lost(second))
        assertFalse(owner.lost(third))
        assertTrue(owner.detach(third))
    }

    @Test fun stoppingDshDoesNotRetireClientsTransfersOrInstallations() {
        fun state(service: ServiceState = ServiceState.STOPPED, busy: Boolean = false,
                  clients: Boolean = false, restart: Boolean = false) =
            runtimeRetention(service, busy, clients, restart)
        val clients = state(clients = true)
        assertFalse(clients.idle)
        assertFalse(clients.keepAwake)
        assertFalse(state(busy = true).idle)
        assertTrue(state(busy = true).keepAwake)
        assertFalse(state(restart = true).idle)
        assertFalse(state(service = ServiceState.RUNNING, clients = true).idle)
        assertTrue(state(service = ServiceState.RUNNING).keepAwake)
        assertFalse(state(service = ServiceState.STOPPING).idle)
        assertFalse(state(service = ServiceState.STARTING).idle)
        assertTrue(state().idle)
        assertTrue(state(ServiceState.FAILED).idle)
        assertTrue(state(ServiceState.INTERRUPTED).idle)
    }

    @Test fun legacyStopOrStaleStopCannotInterruptTheCurrentSession() {
        assertFalse(acceptServiceStop(null, 8, true))
        assertFalse(acceptServiceStop(-1, 8, true))
        assertFalse(acceptServiceStop(7, 8, true))
        assertFalse(acceptServiceStop(8, 8, false))
        assertTrue(acceptServiceStop(8, 8, true))
    }
}
