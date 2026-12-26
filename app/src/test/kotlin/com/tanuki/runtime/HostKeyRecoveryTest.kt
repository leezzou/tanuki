package com.tanuki.runtime

import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** 只有内存中的合成身份和假隧道，不连接网络。 */
class HostKeyRecoveryTest {
    private class Memory : KeyValueStore {
        private val data = ConcurrentHashMap<String, String>()
        var failRemoval = false
        var beforeRemove: () -> Unit = {}
        override fun getString(key: String) = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
        override fun remove(key: String) {
            beforeRemove()
            data.remove(key)
            if (failRemoval) error("模拟提交失败")
        }
        override fun clear() { data.clear() }
    }

    private class Tunnel : SshTunnel {
        override val localPort = 0
        private var alive = true
        override fun isAlive() = alive
        override fun close() { alive = false }
    }

    private class Fixture : SshTransport, AutoCloseable {
        val a = RemoteHostConfig(host = "a.example.test", user = "fixture", auth = RemoteAuthType.PASSWORD, password = "synthetic", sshOnly = true)
        val b = a.copy(host = "b.example.test", sshPort = 2222)
        val old = HostKeyFingerprint.of(byteArrayOf(1))
        val current = HostKeyFingerprint.of(byteArrayOf(2))
        val other = HostKeyFingerprint.of(byteArrayOf(3))
        val known = Memory()
        private val vault = AesGcmSecretVault(KeyGenerator.getInstance("AES").apply { init(128) }.generateKey(), Memory())
        val storage = RemoteHostStorage(Memory(), known, vault)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = RemoteHostController(storage, this, scope, RemoteHostMachine())
        var opened = 0
        var probed = 0
        var actual = current
        var beforeOpen: suspend () -> Unit = {}
        val tunnels = mutableListOf<Tunnel>()
        init {
            storage.trustFingerprint(a.host, a.sshPort, other)
            storage.trustFingerprint(b.host, b.sshPort, old)
            storage.trustFingerprint(b.host, 22, other)
        }
        override suspend fun probeHostKey(config: RemoteHostConfig): HostKeyProbe {
            probed++
            return HostKeyProbe(actual)
        }
        override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String): SshTunnel {
            opened++
            beforeOpen()
            if (config.host == b.host && expectedFingerprint != actual) throw RemoteHostKeyChangedException(actual)
            return Tunnel().also { tunnels.add(it) }
        }
        override fun close() { controller.close(); scope.cancel() }
    }

    @Test fun clearingSavedComputerLeavesOtherComputersAndPortsAlone() = runBlocking {
        Fixture().use {
            assertTrue(it.controller.attempt(it.a, true) is RemoteAttemptResult.Success)
            it.controller.disconnectNow()
            it.controller.forgetNow()
            assertNull(it.storage.load())
            assertNull(it.storage.knownFingerprint(it.a.host, it.a.sshPort))
            assertEquals(it.old, it.storage.knownFingerprint(it.b.host, it.b.sshPort))
            assertEquals(it.other, it.storage.knownFingerprint(it.b.host, 22))
        }
    }

    private suspend fun Fixture.blockB(keep: Boolean = true): HostKeyReview {
        assertTrue(controller.attempt(b, keep) is RemoteAttemptResult.Failure)
        val failure = requireNotNull(controller.ui.value.failure)
        assertEquals(RemoteFailureKind.HOST_KEY, failure.kind)
        assertFalse(failure.retryable)
        return requireNotNull(failure.changedKey)
    }

    @Test fun forgettingOnlyTheFailedPortNeverSwitchesOrTrustsTheOfferedKey() = runBlocking {
        Fixture().use { fixture ->
            with(fixture) {
                assertTrue(controller.attempt(a, true) is RemoteAttemptResult.Success)
                val prior = controller.ui.value
                val review = blockB()
                assertEquals("b.example.test:2222", review.address)
                assertEquals(old, review.previous)
                assertEquals(current, review.observed)
                assertEquals(old, storage.knownFingerprint(b.host, b.sshPort))
                assertTrue(controller.forgetChangedHostKey(review))
                assertFalse(controller.forgetChangedHostKey(review))
                assertNull(storage.knownFingerprint(b.host, b.sshPort))
                assertEquals(other, storage.knownFingerprint(a.host, a.sshPort))
                assertEquals(other, storage.knownFingerprint(b.host, 22))
                assertTrue(storage.load() == a)
                assertEquals(prior.status, controller.ui.value.status)
                assertTrue(tunnels.single().isAlive())
                assertNull(controller.ui.value.failure)
                assertFalse(controller.ui.value.attemptSucceeded)
                assertEquals(2, opened)
                assertEquals(0, probed)
                assertTrue(controller.attempt(b, true) is RemoteAttemptResult.HostKeyConfirmation)
                assertEquals(1, probed)
                assertEquals(2, opened)
                assertNull(storage.knownFingerprint(b.host, b.sshPort))
                assertTrue(tunnels.single().isAlive())
                assertTrue(controller.confirmHostKeyNow() is RemoteAttemptResult.Success)
                assertEquals(current, storage.knownFingerprint(b.host, b.sshPort))
                assertTrue(tunnels.first().isAlive())
                assertTrue(controller.keeps(prior.status))
                assertEquals(2, controller.activeHosts.value.size)
            }
        }
    }

    @Test fun oldAndForgedReceiptsDoNotAuthorizeRemoval() = runBlocking {
        Fixture().use { fixture ->
            with(fixture) {
                val first = blockB()
                val second = blockB(keep = false)
                assertFalse(controller.forgetChangedHostKey(first))
                assertEquals(old, storage.knownFingerprint(b.host, b.sshPort))
                val sameIdentity = fixture.storage.readTrust(requireNotNull(b.hostIdentity()))!!
                val copy = HostKeyReview(second.receipt, sameIdentity, second.address, current)
                assertFalse(controller.forgetChangedHostKey(copy))
                assertEquals(old, storage.knownFingerprint(b.host, b.sshPort))
                assertTrue(controller.forgetChangedHostKey(second))
                assertNull(storage.knownFingerprint(b.host, b.sshPort))
            }
        }
    }

    @Test fun changingTargetInvalidatesOldDialogAndOldActiveConfigClear() = runBlocking {
        Fixture().use { fixture ->
            with(fixture) {
                val review = blockB()
                val stale = controller.ui.value
                assertTrue(controller.attempt(a, true) is RemoteAttemptResult.Success)
                assertFalse(controller.forgetChangedHostKey(review))
                controller.forgetNow(stale)
                assertTrue(controller.ui.value.status.sshConnected)
                assertTrue(storage.load() == a)
                assertEquals(other, storage.knownFingerprint(a.host, a.sshPort))
                assertEquals(old, storage.knownFingerprint(b.host, b.sshPort))
            }
        }
    }

    @Test fun staleClearCannotForgetTheNewlyConnectedComputerOrAReissuedRecord() = runBlocking {
        Fixture().use { fixture ->
            with(fixture) {
                assertTrue(controller.attempt(a, true) is RemoteAttemptResult.Success)
                val clearA = controller.forgetAction(controller.ui.value)
                actual = old
                assertTrue(controller.attempt(b, true) is RemoteAttemptResult.Success)
                clearA()
                assertTrue(controller.ui.value.status.sshConnected)
                assertTrue(storage.load() == b)
                assertEquals(old, storage.knownFingerprint(b.host, b.sshPort))
                val clearB = controller.forgetAction(controller.ui.value)
                storage.trustFingerprint(b.host, b.sshPort, current)
                storage.trustFingerprint(b.host, b.sshPort, old)
                clearB()
                assertTrue(controller.ui.value.status.sshConnected)
                assertTrue(storage.load() == b)
                assertEquals(old, storage.knownFingerprint(b.host, b.sshPort))
            }
        }
    }

    @Test fun connectionAndReviewCannotClaimEachOthersSlot() = runBlocking {
        Fixture().use { fixture ->
            with(fixture) {
                val review = blockB()
                val resume = CompletableDeferred<Unit>()
                beforeOpen = { resume.await() }
                controller.connect(a)
                assertTrue(controller.ui.value.busy)
                assertFalse(controller.forgetChangedHostKey(review))
                assertEquals(old, storage.knownFingerprint(b.host, b.sshPort))
                resume.complete(Unit)
                assertTrue(controller.ui.value.status.sshConnected)
                val next = blockB()
                var refused = false
                known.beforeRemove = { refused = controller.testReceipt(a, null) == null }
                assertTrue(controller.forgetChangedHostKey(next))
                assertTrue(refused)
                assertTrue(controller.ui.value.status.sshConnected)
                assertFalse(controller.ui.value.busy)
            }
        }
    }

    @Test fun replacementDuringHandshakeInvalidatesReviewBeforeFirstClick() = runBlocking {
        Fixture().use { fixture ->
            with(fixture) {
                beforeOpen = {
                    storage.trustFingerprint(b.host, b.sshPort, other)
                    storage.trustFingerprint(b.host, b.sshPort, old)
                }
                val review = blockB()
                assertFalse(controller.forgetChangedHostKey(review))
                assertEquals(old, storage.knownFingerprint(b.host, b.sshPort))
            }
        }
    }

    @Test fun replacedEvenByIdenticalDigestOrFailedCommitLeavesTrustUntouched() = runBlocking {
        Fixture().use { fixture ->
            with(fixture) {
                val review = blockB()
                storage.trustFingerprint(b.host, b.sshPort, other)
                assertFalse(controller.forgetChangedHostKey(review))
                assertEquals(other, storage.knownFingerprint(b.host, b.sshPort))
                storage.trustFingerprint(b.host, b.sshPort, old)
                assertFalse(controller.forgetChangedHostKey(review))
                val latest = blockB()
                known.failRemoval = true
                assertFalse(controller.forgetChangedHostKey(latest))
                assertEquals(old, storage.knownFingerprint(b.host, b.sshPort))
                assertFalse(controller.ui.value.busy)
                assertFalse(controller.ui.value.attemptSucceeded)
                assertEquals(0, probed)
            }
        }
    }

    @Test fun noRecoveryForUnstoredChallengeOrInvalidPresentedFingerprint() = runBlocking {
        Fixture().use { fixture ->
            with(fixture) {
                actual = "invalid"
                assertTrue(controller.attempt(b, true) is RemoteAttemptResult.Failure)
                assertNull(controller.ui.value.failure?.changedKey)
                assertFalse(controller.ui.value.failure?.retryable ?: true)
                actual = current
                storage.forgetFingerprint(b.host, b.sshPort)
                assertTrue(controller.attempt(b, true) is RemoteAttemptResult.HostKeyConfirmation)
                actual = other
                assertTrue(controller.confirmHostKeyNow() is RemoteAttemptResult.Failure)
                assertNull(controller.ui.value.failure?.changedKey)
                assertNull(storage.knownFingerprint(b.host, b.sshPort))
                assertEquals(1, probed)
            }
        }
    }
}
