package com.tanuki.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BootActivationTest {
    private val phone = BackendProbe("TAWCROOT", true, 10L, privileged = false)
    private val compatible = BackendProbe("PROOT", true, 120L, privileged = false)
    private val root = BackendProbe("DROIDSPACES", true, 8L, privileged = true)
    private val modes = listOf(root, phone, compatible)

    @Test fun activationMustNotFollowRootOrSilentlyUseAReplacement() {
        assertEquals(phone.id, runtimePicker(modes, phone.id, true, false).bootCandidate())
        assertNull(runtimePicker(modes, root.id, true, true).bootCandidate())
        assertNull(runtimePicker(modes, root.id, true, false).bootCandidate())
        assertNull(runtimePicker(modes, "missing", true, false).bootCandidate())
        assertNull(runtimePicker(listOf(root), null, false, false).bootCandidate())
        assertNull(runtimePicker(modes, phone.id, false, false, RuntimeWriter(compatible.id)).bootCandidate())
        assertEquals(phone.id, bootBackend(modes, root.id))
    }

    @Test fun settingsStopOrANewBootExpireTheTicket() {
        val request = BootActivation(phone.id, 3L, 19)
        assertTrue(request.current(phone.id, 3L, 19, false))
        assertFalse(request.current(phone.id, 3L, 19, true))
        assertFalse(request.current(null, 3L, 19, false))
        assertFalse(request.current(compatible.id, 3L, 19, false))
        assertFalse(request.current(phone.id, 4L, 19, false))
        assertFalse(request.current(phone.id, 3L, 20, false))
        assertFalse(request.copy(boot = -1).current(phone.id, 3L, -1, false))
        assertFalse(request.copy(generation = -1).current(phone.id, -1L, 19, false))
    }

    @Test fun activationRequiresBothTheBackendAndOfflineTools() = runBlocking {
        val steps = mutableListOf<String>()
        val result = prepareBootActivation(phone.id, { null },
            { steps.add("probe") }, { steps.add("tools") })
        assertEquals(BootResult(BootStatus.ACTIVATED, phone.id), result)
        assertEquals(listOf("probe", "tools"), steps)
        assertEquals(BootStatus.FAILED, prepareBootActivation(phone.id, { null },
            { false }, { error("不能启动") }).status)
        assertEquals(BootStatus.FAILED, prepareBootActivation(phone.id, { null },
            { true }, { false }).status)
    }

    @Test fun revocationDuringStartupDoesNotStartAnotherBackendOrPublishReadiness() = runBlocking {
        for (reason in listOf(BootStatus.RECOVERING, BootStatus.INTERRUPTED, BootStatus.CHANGED,
                BootStatus.NOT_READY, BootStatus.BUSY)) {
            val blocked = prepareBootActivation(phone.id, { reason },
                { error("不应探测") }, { error("不应启动") })
            assertEquals(reason, blocked.status)
            var refusal: BootStatus? = null
            val late = prepareBootActivation(phone.id, { refusal }, { refusal = reason; true },
                { error("撤权后不应启动") })
            assertEquals(reason, late.status)
        }
    }

    @Test fun offlineReceiptRequiresCompleteCheckAndValidConsent() = runBlocking {
        var identity = "installed"
        var saved = "older"
        val base = BaseVerification({ identity }, { saved }, { saved = it })
        assertFalse(base.verifyForBoot({ false }) { _, _ -> false })
        assertFalse(base.verifyForBoot({ true }) { _, _ -> false })
        assertEquals(BaseStatus.PENDING, base.status.value)
        assertEquals("older", saved)
        try {
            base.verifyForBoot({ identity = "new"; true }) { _, sign -> sign(); true }
            fail("检查期间组件已变化")
        } catch (_: IllegalStateException) { }
        assertEquals("older", saved)
        assertTrue(base.verifyForBoot({ true }) { _, sign -> sign(); true })
        assertEquals(BaseStatus.VERIFIED, base.status.value)
        assertEquals("new", saved)
        assertFalse(base.verifyForBoot({ true }) { _, _ -> false })
        assertEquals("new", saved)
        assertEquals(BaseStatus.VERIFIED, base.status.value)
    }

    @Test fun brokenToolsInvalidateTheOldProofOnlyWhileStillAuthorized() = runBlocking {
        var saved = "signed"
        val base = BaseVerification({ "signed" }, { saved }, { saved = it })
        base.restore(true)
        assertFalse(base.verifyForBoot({ false }) { _, _ -> false })
        assertEquals(BaseStatus.VERIFIED, base.status.value)
        assertEquals("signed", saved)
        assertFalse(base.verifyForBoot({ false }) { passed, sign ->
            assertFalse(passed)
            sign()
            true
        })
        assertEquals(BaseStatus.FAILED, base.status.value)
        assertEquals("", saved)
    }

    @Test fun timeoutOrCancellationCannotPublishActivation() = runBlocking {
        val base = BaseVerification({ "good" }, { null }, { error("不签收") })
        val result = performBootCheck({ true }, { true }, inspect = {
            prepareBootActivation(phone.id, { null }, { true }) {
                base.verifyForBoot({ delay(2000); true }) { _, _ -> error("不签收") }
            }
        }, deadlineMs = 20L)
        assertEquals(BootStatus.TIMED_OUT, result?.status)
        try {
            prepareBootActivation(phone.id, { null }, { throw CancellationException() }) { error("不继续") }
            fail("不能吞掉系统取消")
        } catch (_: CancellationException) { }
        assertEquals(BaseStatus.PENDING, base.status.value)
    }
}
