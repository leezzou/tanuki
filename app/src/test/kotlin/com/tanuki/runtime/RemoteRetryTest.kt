package com.tanuki.runtime

import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

/** 手动推进现有五秒隧道检查。传输、主机和凭据均为内存夹具，不打开任何端口。 */
class RemoteRetryTest {
    @OptIn(InternalCoroutinesApi::class)
    private class Clock : CoroutineDispatcher(), Delay {
        private val pending = mutableListOf<CancellableContinuation<Unit>>()
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            pending.add(continuation)
        }
        fun tick() {
            val batch = pending.toList()
            pending.clear()
            batch.filter { it.isActive }.forEach { it.resume(Unit) }
        }
    }
    private class Memory : KeyValueStore {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String) = values[key]
        override fun putString(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
        override fun clear() = values.clear()
    }
    private class Vault : SecretVault {
        private val memory = Memory()
        override fun get(name: String) = memory.getString(name)
        override fun put(name: String, value: String) = memory.putString(name, value)
        override fun remove(name: String) = memory.remove(name)
    }
    private class Tunnel : SshTunnel {
        override val localPort = 0
        var live = true
        override fun isAlive() = live
        override fun close() { live = false }
        override suspend fun checkManagedPrerequisites() = Unit
    }

    private val clock = Clock()
    private val scope = CoroutineScope(SupervisorJob() + clock)
    private val storage = RemoteHostStorage(Memory(), Memory(), Vault())
    private val profiles = RemoteHostProfileStore(Memory(), Vault())
    private val a = RemoteHostConfig("a.example", user = "first", auth = RemoteAuthType.PASSWORD,
        password = "synthetic-one", sshOnly = true)
    private val b = a.copy(host = "b.example", user = "second", password = "synthetic-two")
    private val managed = b.copy(sshOnly = false, managed = true, installLatest = true)
    private val first = profiles.save("电脑 A", a)
    private val second = profiles.save("电脑 B", b)
    private val active = Tunnel()
    private var reject = false
    private var changedKey = false
    private val opened = mutableListOf<RemoteHostConfig>()
    private val transport = object : SshTransport {
        override suspend fun probeHostKey(config: RemoteHostConfig) = HostKeyProbe("fixture")
        override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String): SshTunnel {
            opened.add(config)
            if (changedKey) throw RemoteHostKeyChangedException("SHA256:mock")
            if (reject) throw IOException("Auth fail")
            return if (opened.size == 1) active else Tunnel()
        }
    }
    private val controller = RemoteHostController(storage, transport, scope, RemoteHostMachine(),
        httpProbe = { error("仅 SSH 的测试不允许探测 DSH") }, profileStore = profiles)
    private val ui get() = controller.ui.value

    @After fun close() {
        controller.close()
        scope.cancel()
    }

    private fun ready() {
        storage.trustFingerprint(a.host, a.sshPort, "fixture")
        controller.connectProfile(first)
        assertTrue(ui.status.sshConnected)
        assertEquals(first.id, ui.sourceProfileId)
    }

    private fun lose() {
        active.live = false
        clock.tick()
        assertEquals(RemotePhase.FALLBACK, ui.status.phase)
        assertEquals(RemoteFailureKind.NETWORK, ui.failure?.kind)
        assertNull(ui.attemptConfig)
        assertNull(ui.attemptProfileId)
        assertNull(ui.attemptReceipt)
        assertNull(ui.cancellableAttemptId)
        assertNull(ui.pendingFingerprint)
    }

    @Test fun failedSwitchDoesNotTurnTunnelLossIntoRetryOnAnotherComputer() {
        ready()
        reject = true
        controller.connectProfile(second)
        controller.confirmHostKey()
        assertNotNull(ui.failure)
        assertEquals(b, ui.attemptConfig)
        lose()
        assertEquals(a, ui.saved)
        assertEquals(first.id, ui.sourceProfileId)
    }

    @Test fun aCompletedInstallCheckCannotBecomeAnInstallButtonOnDisconnect() {
        ready()
        controller.test(managed)
        controller.confirmHostKey()
        assertTrue(ui.attemptSucceeded)
        assertEquals(managed, ui.attemptConfig)
        assertTrue(opened.last().sshOnly)
        lose()
        assertEquals(listOf(a, b), opened)
    }

    @Test fun cancelledConfirmationCannotOwnTheNextFailure() {
        ready()
        controller.connectProfile(second)
        assertTrue(controller.cancelAttempt(requireNotNull(ui.cancellableAttemptId)))
        lose()
        assertEquals(listOf(a), opened)
    }

    @Test fun losingTheCurrentTunnelRetiresTheOtherPendingFingerprint() {
        ready()
        controller.connectProfile(second)
        val ticket = requireNotNull(ui.cancellableAttemptId)
        lose()
        assertFalse(controller.confirmAttempt(ticket))
        assertEquals(listOf(a), opened)
    }

    private val saved = RemoteRecoverySource.SAVED
    private val failed = RemoteRecoverySource.FAILED

    private fun failB(): RemoteHostUiState {
        ready()
        reject = true
        storage.trustFingerprint(b.host, b.sshPort, "fixture")
        controller.connectProfile(second)
        assertTrue(ui.status.sshConnected)
        assertEquals(b, ui.attemptConfig)
        assertNotNull(ui.failure)
        return ui
    }

    @Test fun aFailedSwitchShowsItsOwnEndpointAndNeedsANewConfirmation() {
        val expected = failB()
        val target = requireNotNull(controller.recoveryTarget(expected, failed))
        assertEquals("second@b.example:22", target.endpoint)
        assertEquals("电脑 B", target.name)
        assertEquals(second.id, target.profileId)
        assertTrue(target.switching)
        assertTrue(target.needsConfirmation)
        assertEquals(a.host, ui.status.host)
        reject = false
        assertFalse(controller.reconnect(expected, failed))
        assertFalse(controller.reconnect(expected, saved, confirmed = true))
        assertEquals(listOf(a, b), opened)
        assertTrue(controller.reconnect(expected, failed, confirmed = true))
        assertEquals(b, ui.saved)
        assertEquals(second.id, ui.sourceProfileId)
        assertEquals(listOf(a, b, b), opened)
        assertFalse(controller.reconnect(expected, failed, confirmed = true))
    }

    @Test fun lateSwitchConfirmationCannotClaimReconnectAfterLoss() {
        val expected = failB()
        lose()
        reject = false
        assertNull(controller.recoveryTarget(expected, failed))
        assertNull(controller.recoveryTarget(ui, failed))
        assertFalse(controller.reconnect(expected, failed, confirmed = true))
        assertFalse(controller.reconnect(ui, failed, confirmed = true))
        assertEquals(first.id, controller.recoveryTarget(ui, saved)?.profileId)
        assertTrue(controller.reconnect(ui, saved))
        assertEquals(listOf(a, b, a), opened)
        assertEquals(a, ui.saved)
        assertEquals(first.id, storage.sourceProfileId())
    }

    @Test fun anIdenticalButNewAttemptInvalidatesTheOldRetryAndEdit() {
        val old = failB()
        controller.connectProfile(second)
        assertNotEquals(old.attemptReceipt, ui.attemptReceipt)
        assertNull(controller.recoveryTarget(old, failed))
        assertFalse(controller.reconnect(old, failed, confirmed = true))
        assertFalse(controller.reconnect(ui.copy(), failed, confirmed = true))
        assertEquals(3, opened.size)
    }

    @Test fun retryingATestNeverTurnsTheInstallCheckIntoAConnection() {
        ready()
        val previous = ui.status
        storage.trustFingerprint(b.host, b.sshPort, "fixture")
        reject = true
        controller.test(managed)
        val check = requireNotNull(ui.recovery(failed))
        assertTrue(check.testOnly)
        assertFalse(check.needsConfirmation)
        reject = false
        assertTrue(controller.reconnect(ui, failed))
        assertTrue(ui.attemptSucceeded)
        assertTrue(ui.attemptTestOnly)
        assertEquals(previous, ui.status)
        assertEquals(a, storage.load())
        assertEquals(listOf(a, b, b), opened)
        assertTrue(active.live)
        lose()
        assertNull(ui.recovery(failed))
        assertTrue(controller.reconnect(ui, saved))
        assertEquals(a, opened.last())
    }

    @Test fun managedActionsStillRequireApprovalWhileDisconnected() {
        storage.trustFingerprint(b.host, b.sshPort, "fixture")
        reject = true
        controller.connect(managed, null)
        assertTrue(requireNotNull(ui.recovery(failed)).needsConfirmation)
        assertFalse(controller.reconnect(ui, failed))
        assertEquals(listOf(managed), opened)
    }

    @Test fun aChangedSecretOrDeletedSourceCannotResurfaceAsAManualTarget() {
        val old = failB()
        controller.saveProfile("电脑 B", b.copy(password = "synthetic-new"), second.id, false)
        assertNull(ui.recovery(failed))
        assertNull(controller.recoveryTarget(old, failed))
        assertFalse(controller.reconnect(ui, failed, confirmed = true))
        controller.deleteProfile(first.id)
        lose()
        assertNull(ui.recovery(saved))
        assertFalse(controller.reconnect(ui, saved))
        assertEquals(listOf(a, b), opened)
    }

    @Test fun retargetedActiveProfileIsNotEligibleForEditOrReconnect() {
        ready()
        controller.saveProfile("电脑 A", managed, first.id, false)
        assertEquals(a, ui.saved)
        lose()
        assertNull(ui.recovery(saved))
        assertFalse(controller.reconnect(ui, saved, confirmed = true))
        assertEquals(listOf(a), opened)
    }

    @Test fun theStoredSourceIsRecheckedBeforeDialAndAfterTheScreenWasDrawn() {
        val old = failB()
        profiles.save("电脑 B", managed, second.id)
        reject = false
        assertTrue(controller.reconnect(old, failed, confirmed = true))
        assertNull(ui.attemptConfig)
        assertNull(ui.recovery(failed))
        assertEquals(RemoteFailureKind.VALIDATION, ui.failure?.kind)
        assertEquals(listOf(a, b), opened)
        assertTrue(active.live)
        assertEquals(a, ui.saved)
    }

    @Test fun replacingAManualSavedConfigDoesNotDialEitherHostFromTheStalePage() {
        storage.trustFingerprint(a.host, a.sshPort, "fixture")
        controller.connect(a, null)
        lose()
        val disconnected = ui
        storage.save(b)
        assertTrue(controller.reconnect(disconnected, saved))
        assertNull(ui.recovery(saved))
        assertEquals(listOf(a), opened)
        assertEquals(b, storage.load())
    }

    @Test fun hostKeyConflictNeverOffersAnotherAutomaticTry() {
        ready()
        storage.trustFingerprint(b.host, b.sshPort, "old")
        changedKey = true
        controller.connectProfile(second)
        assertEquals(RemoteFailureKind.HOST_KEY, ui.failure?.kind)
        assertFalse(requireNotNull(ui.failure).retryable)
        assertNotNull(ui.recovery(failed))
        assertFalse(controller.reconnect(ui, failed, confirmed = true))
        assertEquals(listOf(a, b), opened)
    }

    @Test fun displayTargetUsesOnlyLoginEndpointAndNeverAuthenticationMaterial() {
        val row = b.copy(host = "2001:db8::42", sshPort = 2202, sshOnly = false, token = "synthetic-token")
        val state = RemoteHostUiState(saved = row)
        val target = requireNotNull(state.recovery(saved))
        assertEquals("second@[2001:db8::42]:2202", target.endpoint)
        assertNull(state.copy(saved = row.copy(password = "")).recovery(saved))
        assertNull(state.copy(saved = row.copy(host = "https://example.test")).recovery(saved))
        assertNull(state.copy(saved = row, sourceProfileId = first.id).recovery(saved))
    }

    @Test fun retryWhileDisconnectedKeepsTheExactFailedAccount() {
        storage.trustFingerprint(b.host, b.sshPort, "fixture")
        reject = true
        controller.connectProfile(second)
        val target = requireNotNull(ui.recovery(failed))
        assertFalse(target.needsConfirmation)
        assertFalse(target.testOnly)
        reject = false
        assertTrue(controller.reconnect(ui, failed))
        assertEquals(b, storage.load())
        assertEquals(second.id, storage.sourceProfileId())
        assertEquals(listOf(b, b), opened)
    }
}
