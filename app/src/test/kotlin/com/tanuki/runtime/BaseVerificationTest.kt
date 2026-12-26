package com.tanuki.runtime

import java.io.Closeable
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BaseVerificationTest {
    @get:Rule val temporary = TemporaryFolder()
    private var identity: String? = "fixture"
    private var proof: String? = null
    private val tools = RequiredToolsStatus(true, emptyList(), "${RuntimeManager.UBUNTU} ${RuntimeManager.UBUNTU_SHA}", 1L)

    private fun verification() = BaseVerification({ identity }, { proof }, { proof = it })

    @Test fun coldStartRequiresEvidenceBeyondComponentMarkersAndDoesNotRunLinux() {
        for (previous in listOf(null, "", "incomplete", "old", "fixture")) {
            proof = previous
            val check = verification()
            check.restore(false)
            assertEquals(BaseStatus.PENDING, check.status.value)
            check.restore(true)
            assertEquals(previous == identity, check.status.value == BaseStatus.VERIFIED)
        }
        identity = null
        verification().also { it.restore(true); assertEquals(BaseStatus.PENDING, it.status.value) }
    }

    @Test fun interruptedCheckCannotPublishAndUpgradeCanVerifyLocally() = runBlocking {
        val check = verification()
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            check.verify { entered.complete(Unit); awaitCancellation() }
        }
        entered.await()
        assertEquals(BaseStatus.CHECKING, check.status.value)
        job.cancelAndJoin()
        assertNull(proof)
        assertEquals(BaseStatus.PENDING, check.status.value)
        check.verify { true }
        assertEquals(identity, proof)
        val upgraded = verification()
        upgraded.restore(true)
        assertEquals(BaseStatus.VERIFIED, upgraded.status.value)
        identity = "changed"
        upgraded.restore(true)
        assertEquals(BaseStatus.PENDING, upgraded.status.value)
    }

    @Test fun interruptedRepairCannotRecoverOldReceiptEvenIfFilesUnchanged() {
        val check = verification()
        proof = identity
        check.restore(true)
        check.beginMaintenance()
        assertEquals(BaseStatus.PENDING, check.status.value)
        verification().also { it.restore(true); assertEquals(BaseStatus.PENDING, it.status.value) }
    }

    @Test fun existingCheckHoldsLeaseButReleasesAdmissionAndSkipsDuplicates() = runBlocking {
        val mutation = Mutex()
        val entered = CompletableDeferred<Unit>()
        var identityOutsideLock = false
        val complete = CompletableDeferred<Unit>()
        var released = 0
        val check = BaseVerification({ identityOutsideLock = !mutation.isLocked; identity }, { proof }, { proof = it })
        val job = launch {
            check.inspectExisting(mutation) {
                assertTrue(mutation.isLocked)
                BaseReview(Closeable { released++ }) {
                    entered.complete(Unit)
                    complete.await()
                    true
                }
            }
        }
        entered.await()
        assertTrue(identityOutsideLock)
        assertTrue(mutation.tryLock())
        mutation.unlock()
        assertEquals(0, released)
        check.inspectExisting(mutation) { error("不应重复启动") }
        complete.complete(Unit)
        job.join()
        assertEquals(1, released)
        assertEquals(BaseStatus.VERIFIED, check.status.value)
        check.inspectExisting(mutation) { error("已有回执不应重复检查") }
    }

    @Test fun stoppedOrMissingToolsCannotCreateProofAndAlwaysReleaseLease() = runBlocking {
        val mutation = Mutex()
        val check = verification()
        check.inspectExisting(mutation) { null }
        assertFalse(mutation.isLocked)
        assertEquals(BaseStatus.PENDING, check.status.value)
        var released = false
        assertTrue(runCatching {
            check.inspectExisting(mutation) { BaseReview(Closeable { released = true }) { false } }
        }.isFailure)
        assertTrue(released)
        assertFalse(mutation.isLocked)
        assertNull(proof)
        assertEquals(BaseStatus.FAILED, check.status.value)
        check.inspectExisting(mutation) { error("失败后不应连续重试") }
        check.inspectExisting(mutation, retry = true) { BaseReview(Closeable {}) { true } }
        assertEquals(BaseStatus.VERIFIED, check.status.value)
    }

    @Test fun onlyExplicitInspectionRechecksVerifiedToolsAndRemovesAStaleReceipt() = runBlocking {
        val mutation = Mutex()
        val check = verification()
        check.verify { true }
        check.inspectExisting(mutation, retry = true) { error("启动和切换不能强制重查已通过项") }
        check.inspectExisting(mutation, force = true) { null }
        assertEquals(identity, proof)
        assertEquals(BaseStatus.VERIFIED, check.status.value)
        var closed = false
        val failed = runCatching {
            check.inspectExisting(mutation, force = true) {
                BaseReview(Closeable { closed = true }) {
                    assertFalse(mutation.isLocked)
                    assertEquals("", proof)
                    false
                }
            }
        }
        assertTrue(failed.exceptionOrNull() is IllegalStateException)
        assertTrue(closed)
        assertEquals(BaseStatus.FAILED, check.status.value)
        verification().also { it.restore(true); assertEquals(BaseStatus.PENDING, it.status.value) }
        check.inspectExisting(mutation) { error("失败后不能循环检测") }
        check.inspectExisting(mutation, force = true) { BaseReview(Closeable {}) { true } }
        assertEquals(identity, proof)
        assertEquals(BaseStatus.VERIFIED, check.status.value)
    }

    @Test fun explicitInspectionNeverQueuesOrDuplicatesAnActiveCheck() = runBlocking {
        val mutation = Mutex()
        val check = verification()
        check.verify { true }
        mutation.lock()
        try {
            withTimeout(1_500) { check.inspectExisting(mutation, force = true) { error("忙时不排队") } }
        } finally { mutation.unlock() }
        assertEquals(identity, proof)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val first = launch {
            check.inspectExisting(mutation, force = true) {
                BaseReview(Closeable {}) { started.complete(Unit); finish.await(); true }
            }
        }
        withTimeout(1_500) { started.await() }
        check.inspectExisting(mutation, force = true) { error("重复复核") }
        assertEquals(BaseStatus.CHECKING, check.status.value)
        finish.complete(Unit)
        first.join()
        assertEquals(BaseStatus.VERIFIED, check.status.value)
    }

    @Test fun unsuccessfulOrStaleProbeNeverCreatesReceipt() = runBlocking {
        val check = verification()
        assertTrue(runCatching { check.verify { false } }.isFailure)
        assertNull(proof)
        assertEquals(BaseStatus.FAILED, check.status.value)
        assertTrue(runCatching { check.verify { identity = "replacement"; true } }.isFailure)
        assertNull(proof)
        val unwritable = BaseVerification({ identity }, { null }, {})
        assertTrue(runCatching { unwritable.verify { true } }.isFailure)
        assertEquals(BaseStatus.FAILED, unwritable.status.value)
    }

    @Test fun identityBindsActualBridgeAndRuntimeFilesNotAppVersionOrUserFiles() {
        val root = temporary.newFolder("ubuntu")
        val node = temporary.newFolder("node")
        fun create(dir: File, path: String) = File(dir, path).apply {
            parentFile!!.mkdirs()
            writeText("test")
        }
        create(root, ".base-verified")
        val binary = create(node, "bin/node")
        create(node, "lib/node_modules/npm/bin/npm-cli.js")
        fun stamp(bridge: String = "bridge", version: String = "22", profile: Int = 1) =
            baseFingerprint(root, node, tools.ubuntuMarker, version, bridge, profile)
        val first = checkNotNull(stamp())
        assertNotEquals(first, stamp("new bridge"))
        assertNotEquals(first, stamp(version = "24"))
        assertNotEquals(first, stamp(profile = 2))
        create(root, "home/tanuki/project")
        assertEquals(first, stamp())
        create(root, "usr/bin/git")
        assertNotEquals(first, stamp())
        val beforeSwap = stamp()
        val redirect = temporary.newFolder("redirect")
        Files.createSymbolicLink(File(root, "etc").toPath(), redirect.toPath())
        assertNull(stamp())
        Files.delete(File(root, "etc").toPath())
        assertTrue(binary.renameTo(File(node, "old-node")))
        create(node, "bin/node")
        assertNotEquals(beforeSwap, stamp())
        assertTrue(binary.delete())
        assertNull(stamp())
    }

    @Test fun pendingVerificationDoesNotOverrideRecoveryOrAnActiveService() {
        val installed = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true, ubuntuVersion = RuntimeManager.UBUNTU)
        val local = Snapshot(environment = EnvironmentState.READY)
        fun prepare(s: Snapshot, verified: Boolean = false, dsh: Boolean = false) =
            checkedPreparation(s, installed.copy(dshInstalled = dsh), tools,
                if (verified) BaseStatus.VERIFIED else BaseStatus.PENDING)
        assertEquals(LocalPreparationAction.TOOLS, prepare(local))
        assertEquals(LocalPreparationAction.BUSY, checkedPreparation(local, installed, tools, BaseStatus.CHECKING))
        assertEquals(LocalPreparationAction.TOOLS, checkedPreparation(local, installed, tools, BaseStatus.FAILED))
        assertEquals(LocalPreparationAction.INITIALIZE, checkedPreparation(Snapshot(), ComponentInventory(), tools, BaseStatus.PENDING))
        assertEquals(LocalPreparationAction.CHOOSE_AGENT, prepare(local, true))
        assertEquals(LocalPreparationAction.TOOLS, prepare(local, dsh = true))
        assertEquals(LocalPreparationAction.START, prepare(local, true, true))
        val running = local.copy(service = ServiceState.RUNNING, webHealthy = true)
        assertEquals(LocalPreparationAction.OPEN_CHAT, prepare(running, dsh = true))
        assertEquals(LocalPreparationAction.OPEN_CHAT, checkedPreparation(
            running, installed.copy(dshInstalled = true), RequiredToolsStatus(), BaseStatus.PENDING))
        assertEquals(LocalPreparationAction.RECOVERY, prepare(local.copy(update = UpdateState.RECOVERY_REQUIRED)))
    }
}
