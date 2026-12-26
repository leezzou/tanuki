package com.tanuki.runtime

import org.junit.Assert.*
import org.junit.Test

class BackendSelectionTest {
    @Test fun projectorShowsAvailableMetadataButKeepsFailedChecksAndProtocolDetailsSeparate() {
        val entry = BackendRegistration("NEXT", RuntimeSupervisor.privileged(3), priority = 500)
        val working = entry.checked(BackendProbe("NEXT", true, 6, privileged = false))
        val fields = working.runtimeOption("本机后端", "支持隔离挂载")
        assertEquals(mapOf(
            "id" to "NEXT", "label" to "本机后端", "ms" to 6L,
            "available" to true, "privileged" to true, "description" to "支持隔离挂载", "detail" to ""
        ), fields)
        val rejected = entry.option("检查失败", working).runtimeOption("本机后端", "支持隔离挂载")
        assertNull(rejected["description"])
        assertEquals("检查失败", rejected["detail"])
        assertNull(rejected["ms"])
    }

    @Test fun recommendationUsesRegisteredPriorityAndVerifiedProbesAcrossThreePrivilegedBackends() {
        val complete = NativeRootMode.DROIDSPACES.registration
        val compatible = NativeRootMode.CHROOT.registration
        val next = BackendRegistration("NEXT", RuntimeSupervisor.privileged(3), priority = complete.priority + 1)
        validateRegistrations(listOf(next, compatible, complete))
        fun checked(entry: BackendRegistration, ms: Long?) =
            entry.checked(BackendProbe(entry.id, true, ms, privileged = false, priority = Int.MAX_VALUE))
        val sample = checked(next, 80)
        assertEquals(next.priority, sample.priority)
        assertEquals(3, next.leaseOwner(next).supervisor.slot)
        val choices = listOf(checked(compatible, 4), direct, checked(complete, 15))
        for (order in listOf(choices, choices.reversed())) {
            val options = order + sample
            assertEquals(next.id, automaticBackend(options, true, true))
            assertEquals(complete.id, recommendBackend(order + checked(next, null), true))
            assertEquals(complete.id, recommendBackend(order + sample.copy(available = false), true))
            assertEquals(compatible.id, recommendBackend(order.filterNot { it.id == complete.id }, true))
            assertEquals(direct.id, recommendBackend(options, false))
            assertEquals(direct.id, bootBackend(options, next.id))
            assertEquals(direct.id, decideBackend(options, next.id, false).active)
            assertEquals(direct.id, decideBackend(options, null, true).active)
            assertEquals(compatible.id, installationBackend(options, compatible.id, true, manual = true))
            assertNull(automaticBackend(listOf(checked(next, null)), true, true))
        }
        assertFalse(next.visible(false) { fail("拒绝授权后不能执行探测"); null })
        assertFalse(next.visible(true) { "内核未通过检查" })
        assertFalse(BackendRegistration("plain", RuntimeSupervisor.APP)
            .checked(BackendProbe("plain", true, 15, privileged = true, priority = 999)).privileged)
    }

    @Test fun optionUsesRegistrationEvenForStaleOrMissingMeasurements() {
        val native = NativeRootMode.DROIDSPACES.registration
        val old = BackendProbe(native.id, true, 2, privileged = false)
        for (previous in listOf(null, old)) {
            val option = native.option(null, previous)
            assertTrue(option.privileged)
            assertEquals(native.priority, option.priority)
            assertEquals(previous?.elapsedMillis, option.elapsedMillis)
            val failed = native.option("本次不可用", previous)
            assertFalse(failed.available)
            assertNull(failed.elapsedMillis)
            assertEquals("本次不可用", failed.reason)
        }
    }

    @Test fun conflictingWritersReportBothOwnersAndLeaveTheCurrentLeaseIntact() {
        val active = RuntimeWriter("fixture", RuntimeSupervisor.privileged(7))
        val requested = RuntimeWriter("fixture", RuntimeSupervisor.APP, compatibilityLoader = "PROOT")
        val leases = FilesystemLeases()
        for ((first, next) in listOf(active to requested, requested to active)) {
            leases.acquire("base", first, work = true).use {
                val error = assertThrows(RuntimeWriterConflict::class.java) { leases.acquire("base", next) }
                assertEquals(first, error.active)
                assertEquals(next, error.requested)
                assertEquals(first, leases.activeWork("base"))
                assertEquals(1, leases.count("base"))
            }
            assertEquals(0, leases.count("base"))
        }
    }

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
