package com.tanuki.runtime

import java.io.Closeable
import java.io.File
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test

/** 仅模拟授权代次和文件租约。真实工具由隔离设备的 BaseReviewDeviceTest 执行。 */
class RootBaseReviewTest {
    private val root = BackendRegistration(RootLaunch.COMPAT, RuntimeSupervisor.privileged(1))
    private val full = BackendRegistration(RootLaunch.CONTAINER, RuntimeSupervisor.privileged(2))
    private val ordinary = BackendRegistration("PROOT", RuntimeSupervisor.APP)
    private val grant = RootKernel(16383)
    private val access = RootSession().apply { complete(grant) }
    private val mutation = Mutex()
    private val leases = FilesystemLeases { _, _ -> Closeable {} }
    private var published = 0
    private var proof: String? = null
    private val base = BaseVerification({ "base" }, { proof }, { proof = it })

    private fun request() = checkNotNull(RootBaseReview.forAction("inspect", root, access) { true })

    private suspend fun runCheck(
        check: RootBaseReview = request(), active: BackendRegistration = root, stopped: Boolean = false,
        retry: Boolean = true, force: Boolean = false, run: suspend () -> Boolean = { error("不允许启动检查") },
    ) = base.inspectExisting(mutation, retry, wait = false, force = force) {
        check.admit(active, stopped, { leases.acquire("test", active.leaseOwner(active)) }, { published++ }, run)
    }

    @Test fun onlyExplicitChecksCanUseTheAlreadyAuthorizedGuest() = runBlocking {
        for (action in listOf("read", "sample", "boot", "background", "root", "automatic", "stop", "usage")) {
            assertNull(action, RootBaseReview.forAction(action, root, access) { true })
        }
        for (action in listOf("inspect", "start", "restart", "select")) {
            assertNull(RootBaseReview.forAction(action, ordinary, access) { true })
            assertNotNull(RootBaseReview.forAction(action, full, access) { true })
        }
        var resumed = true
        val background = checkNotNull(RootBaseReview.forAction("inspect", root, access) { resumed })
        resumed = false
        runCheck(background)
        runCheck(active = full)
        runCheck(active = ordinary)
        runCheck(stopped = true)
        val old = request()
        access.lost(grant)
        runCheck()
        access.complete(grant.copy())
        runCheck(old)
        val denied = checkNotNull(RootBaseReview.forAction("inspect", root, RootSession()) { true })
        runCheck(denied)
        assertEquals(BaseStatus.PENDING, base.status.value)
        assertEquals(0, leases.count("test"))
        assertEquals(0, published)
    }

    @Test fun busyCheckNeverQueuesAndSuccessfulProbeHoldsOnlyTheChosenLease() = runBlocking {
        mutation.lock()
        try { withTimeout(1_500) { runCheck() } } finally { mutation.unlock() }
        assertEquals(BaseStatus.PENDING, base.status.value)
        runCheck {
            assertFalse(mutation.isLocked)
            assertEquals(1, leases.count("test"))
            assertThrows(IllegalStateException::class.java) { leases.reserveTransition("test") }
            assertThrows(IllegalStateException::class.java) { leases.acquire("test", root.leaseOwner(ordinary)) }
            leases.acquire("test", root.leaseOwner(root)).use { assertEquals(2, leases.count("test")) }
            true
        }
        assertEquals(0, leases.count("test"))
        assertEquals("base", proof)
        assertEquals(1, published)
        assertEquals(BaseStatus.VERIFIED, base.status.value)
        runCheck()
        assertEquals(1, published)
        leases.transition("test") { assertEquals(0, leases.count("test")) }
    }

    @Test fun forcedInspectionStillNeedsTheOriginalGrantAndRunningBackend() = runBlocking {
        runCheck { true }
        val original = request()
        runCheck(original, stopped = true, force = true)
        runCheck(original, active = ordinary, force = true)
        access.complete(grant.copy())
        runCheck(original, force = true)
        assertEquals("base", proof)
        assertEquals(1, published)
        val result = runCatching {
            runCheck(force = true) {
                assertEquals("", proof)
                assertTrue(access.lost())
                true
            }
        }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals(BaseStatus.FAILED, base.status.value)
        assertEquals("", proof)
        assertEquals(1, published)
        assertEquals(0, leases.count("test"))
    }

    @Test fun lateSuccessCannotPublishAfterRevocationOrReplacement() = runBlocking {
        for (replace in listOf(false, true)) {
            access.complete(grant)
            val error = runCatching {
                runCheck {
                    assertTrue(access.lost(grant))
                    if (replace) access.complete(grant.copy())
                    true
                }
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertEquals(0, leases.count("test"))
            assertEquals(0, published)
            assertNull(proof)
            assertEquals(BaseStatus.FAILED, base.status.value)
        }
    }

    @Test fun cancelledOrTimedOutCheckReleasesLeaseAndLeavesRetryAvailable() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val running = launch { runCheck { entered.complete(Unit); awaitCancellation() } }
        entered.await()
        running.cancelAndJoin()
        assertEquals(BaseStatus.PENDING, base.status.value)
        assertEquals(0, leases.count("test"))
        val timeout = runCatching { runCheck { throw CommandTimeoutException(60_000) } }.exceptionOrNull()
        assertTrue(timeout is CommandTimeoutException)
        assertEquals(BaseStatus.FAILED, base.status.value)
        runCheck(retry = false)
        assertTrue(runCatching { runCheck { false } }.isFailure)
        assertEquals(0, leases.count("test"))
        assertEquals(0, published)
        assertNull(proof)
        assertTrue(access.allowed)
        runCheck { true }
        assertEquals(1, published)
        assertEquals(BaseStatus.VERIFIED, base.status.value)
    }

    @Test fun realToolListAndBundledBridgeFitOneProbeWithoutNpmOrUserConfigurationWrites() {
        val scripts = BundledCliScripts { File("src/main/assets", it).readBytes() }
        val proc = RuntimeCapabilities(true, root.supervisor, false, "", "", privateProc = true).processFileProbe()
        val program = guestHealthProgram(proc, scripts.probe, includeTools = true)
        assertTrue(program.toByteArray().size < 125_000)
        val probe = guestToolProbe()
        val payload = probe.substringAfter("Buffer.from('").substringBefore("'")
        val checks = Base64.getDecoder().decode(payload).decodeToString()
        assertEquals(RuntimeRequirements.checks(true) + "\necho DOUYA_TOOLS_OK", checks)
        assertTrue(checks.endsWith(RuntimeRequirements.checks(false) + "\necho DOUYA_TOOLS_OK"))
        for (pkg in RuntimeRequirements.packages) assertTrue(pkg, "echo $pkg\n" in checks)
        for (token in listOf("npm_config_offline: 'true'", "npm_config_ignore_scripts: 'true'",
            "NODE_DISABLE_COMPILE_CACHE", "HOME: '/dev/null'", "cwd: '/'", "/opt/node/bin/npm", "--version")) {
            assertTrue(token, token in probe)
        }
        for (token in listOf("apt-get", "npm install", "mkdir", "process.env", "/home/", "writeFile")) {
            assertFalse(token, token in probe || token in checks)
        }
        assertTrue("DOUYA_TOOLS_OK" in program)
        assertFalse("DOUYA_TOOLS_OK" in guestHealthProgram(proc, scripts.probe))
    }
}
