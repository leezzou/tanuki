package com.tanuki.runtime

import org.junit.Assert.*
import org.junit.Test

class BackendSelectionTest {
    @Test fun newBackendsDeclareHandshakeAndWriterGroupWithoutAnEngineEnum() {
        val regular = BackendRegistration("ANOTHER",RuntimeSupervisor.APP)
        val next = BackendRegistration("NEW_HOST",RuntimeSupervisor.privileged(67))
        validateRegistrations(listOf(regular,next))
        assertTrue(regular.supervisor.guardForcedStop)
        assertFalse(regular.privileged)
        assertFalse(next.supervisor.guardForcedStop)
        assertTrue(next.privileged)
        assertEquals(67,next.leaseOwner(next).supervisor.slot)
        assertEquals("ANOTHER",next.leaseOwner(regular).compatibilityLoader)
        assertEquals(0,next.leaseOwner(regular).supervisor.slot)
        assertTrue(runCatching { validateRegistrations(listOf(next,next.copy(id="DIFFERENT"))) }.isFailure)
        assertTrue(runCatching { validateRegistrations(listOf(next,regular.copy(id=next.id))) }.isFailure)
        assertTrue(runCatching { RuntimeSupervisor.privileged(0) }.isFailure)
    }

    private fun probe(id: String, elapsed: Long? = null, available: Boolean = true) =
        BackendProbe(id, available, elapsed, privileged = id in setOf(RootLaunch.CONTAINER, RootLaunch.COMPAT))
    private val droid = probe("DROIDSPACES", 240)
    private val tawc = probe("TAWCROOT")
    private val direct = probe("DIRECT", 90)
    private val proot = probe("PROOT", 175)

    @Test fun partialResultsRecommendOnlyTheMeasuredChoiceAndDoNotOverrideManualPreference() {
        val samples = listOf(tawc, direct, proot)
        val manual = decideBackend(samples, "TAWCROOT", false)
        assertEquals("TAWCROOT", manual.active)
        assertFalse(manual.activeVerified)
        assertEquals("DIRECT", manual.recommended)
        assertTrue(manual.recommendationVerified)
        assertEquals("DIRECT", decideBackend(samples, null, false).active)
    }

    @Test fun rejectedOrUnsupportedSelectionCanOnlyFallBackToNonPrivilegedBackends() {
        val options = listOf(droid, tawc.copy(available = false), direct, proot)
        val result = decideBackend(options, "TAWCROOT", true)
        assertEquals("DIRECT", result.active)
        assertEquals("DROIDSPACES", result.recommended)
        assertTrue(result.activeVerified)
        assertEquals("DIRECT", decideBackend(options, "DROIDSPACES", false).active)
        assertEquals("DIRECT", decideBackend(options, "UNKNOWN", true).active)
        assertEquals("DROIDSPACES", decideBackend(options, "DROIDSPACES", true).active)
        assertEquals("DIRECT", decideBackend(options, "DROIDSPACES", false).recommended)
        assertNull(decideBackend(listOf(droid), "DIRECT", true).active)
        assertNull(decideBackend(listOf(droid), null, false).recommended)
    }

    @Test fun unsupportedProbeCannotBorrowAPreviousTimingOrClaimVerification() {
        val restricted = activeProbe("DIRECT", false, "不支持当前系统", direct)
        assertFalse(restricted.available)
        assertNull(restricted.elapsedMillis)
        assertEquals("不支持当前系统", restricted.reason)
        val choice = decideBackend(listOf(restricted, tawc), "DIRECT", false)
        assertEquals("TAWCROOT", choice.active)
        assertFalse(choice.activeVerified)
        assertFalse(choice.recommendationVerified)
        val empty = decideBackend(listOf(restricted, proot.copy(available = false)), "DIRECT", false)
        assertNull(empty.active)
        assertNull(empty.recommended)
    }

    @Test fun automaticSetupNeverEscalatesAfterFailureOfAnUnprivilegedSelection() {
        val failed = tawc.copy(available = false)
        assertEquals("DIRECT", installationBackend(listOf(droid, failed, direct), failed.id, true, false))
        assertEquals("DIRECT", installationBackend(listOf(droid, failed, direct), failed.id, true, true))
        assertNull(installationBackend(listOf(droid, failed), failed.id, true, false))
        assertEquals("DROIDSPACES", installationBackend(listOf(droid, direct), direct.id, true, false))
        assertEquals("DIRECT", installationBackend(listOf(droid, direct), direct.id, true, true))
        assertEquals("DIRECT", installationBackend(listOf(droid, direct), null, false, false))
    }

    @Test fun additionalPrivilegedBackendCannotBeRecommendedOrRememberedAsUnprivileged() {
        val container = BackendRegistration("NEXT", RuntimeSupervisor.privileged(7))
        val sample = container.checked(BackendProbe("NEXT", true, 7, privileged = false))
        assertTrue(sample.privileged)
        val options = listOf(sample, direct, proot)
        assertFalse(container.visible(false) { fail("拒绝时不应询问特权后端"); null })
        assertFalse(container.visible(true) { "内核不兼容" })
        assertTrue(container.visible(true) { null })
        assertNull(restoredProbe(sample.id, sample.privileged, 7, false))
        assertEquals("DIRECT", decideBackend(options, sample.id, false).active)
        assertEquals("DIRECT", installationBackend(options, sample.id, false, true))
        assertEquals(sample.id, decideBackend(options, sample.id, true).active)
        assertThrows(IllegalArgumentException::class.java) { container.checked(direct) }
        val regular = BackendRegistration("DIRECT", RuntimeSupervisor.APP)
        assertFalse(regular.checked(direct.copy(privileged = true)).privileged)
    }

    @Test fun cachedRejectionsNeverBecomeSuccessOrAuthorizeRoot() {
        assertNull(restoredProbe("CHROOT", true, 120L, false))
        assertNull(restoredProbe("DROIDSPACES", true, 120L, true))
        assertNull(restoredProbe("PROOT", false, -1L, false))
        val failed = restoredProbe("TAWCROOT", false, 99L, true)!!
        assertFalse(failed.available)
        assertNull(failed.elapsedMillis)
        val winner = restoredProbe("DIRECT", false, 123L, false)!!
        assertEquals("DIRECT", decideBackend(listOf(failed, winner), "TAWCROOT", true).active)
    }
}
