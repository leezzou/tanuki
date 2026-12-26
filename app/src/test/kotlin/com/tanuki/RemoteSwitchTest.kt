package com.tanuki

import com.tanuki.runtime.*
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import javax.crypto.KeyGenerator

/** 只用合成主机和内存存储，不打开设备或访问真实电脑。 */
class RemoteSwitchTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val a = RemoteHostConfig("a.example.test", user = "one", auth = RemoteAuthType.PASSWORD,
        password = "first", sshOnly = true)
    private val b = a.copy(host = "b.example.test", user = "two", password = "second")
    private class Memory : KeyValueStore {
        val values = mutableMapOf<String, String>()
        var fail: ((String, String) -> Boolean)? = null
        override fun getString(key: String) = values[key]
        override fun putString(key: String, value: String) {
            if (fail?.invoke(key, value) == true) throw IOException("synthetic")
            values[key] = value
        }
        override fun remove(key: String) { values.remove(key) }
        override fun clear() = values.clear()
    }
    private val db = Memory()
    private val storage = RemoteHostStorage(db, Memory(), AesGcmSecretVault(
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(), Memory()))
    // 来源编号必须指向仍存在的连接。使用真正的加密连接库，不能伪造来源字符串。
    private val profiles = RemoteHostProfileStore(Memory(), AesGcmSecretVault(
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(), Memory()))
    private val originalId = profiles.save("电脑 A",a).id
    private val nextId = profiles.save("电脑 B",b).id
    private val machine = RemoteHostMachine()
    private class Channel(override val localPort: Int = 0) : SshTunnel {
        var closed = false
        override fun isAlive() = !closed
        override fun close() { closed = true }
    }
    private val active = Channel()
    private val candidate = Channel()
    private val scopes = mutableListOf<String>()
    private val published = mutableListOf<RemoteHostStatus>()
    private var probe: suspend () -> HostKeyProbe = { HostKeyProbe("fingerprint") }
    private var connect: suspend ((RemoteConnectionStage) -> Unit) -> SshTunnel = { candidate }
    private var reachesDsh = true
    private val transport = object : StagedSshTransport {
        override suspend fun probeHostKey(config: RemoteHostConfig, onStage: (RemoteConnectionStage) -> Unit) = probe()
        override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String,
            onStage: (RemoteConnectionStage) -> Unit): SshTunnel {
            onStage(RemoteConnectionStage.AUTHENTICATION)
            return if (config == a) active else connect(onStage)
        }
        override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String) = error("分阶段连接")
        override suspend fun probeHostKey(config: RemoteHostConfig) = error("分阶段探测")
    }
    private val controller = RemoteHostController(storage, transport, scope, machine,
        onStatus = { published += it }, httpProbe = { reachesDsh }, activateScope = { scopes += it }, profileStore = profiles)

    @After fun close() {
        controller.close()
        scope.cancel()
    }

    private fun ready(): RemoteHostStatus {
        storage.trustFingerprint(a.host, 22, "fingerprint")
        controller.connect(a, originalId)
        assertTrue(machine.status.sshConnected)
        scopes.clear()
        published.clear()
        return machine.status
    }

    private fun unchanged(expected: RemoteHostStatus) {
        assertEquals(expected, machine.status)
        assertEquals(expected, controller.ui.value.status)
        assertEquals(a, controller.ui.value.saved)
        assertEquals(a, storage.load())
        assertEquals(originalId, storage.sourceProfileId())
        assertFalse(active.closed)
        assertNull(storage.knownFingerprint(b.host, 22))
        assertTrue(scopes.isEmpty())
        assertFalse(published.any { it != expected })
    }

    @Test fun firstContactCanCancelWithoutDroppingActiveTunnelOrTrust() {
        val previous = ready()
        controller.connect(b, null)
        val id = requireNotNull(controller.ui.value.cancellableAttemptId)
        assertNotNull(controller.ui.value.pendingFingerprint)
        unchanged(previous)
        assertTrue(controller.cancelAttempt(id))
        assertFalse(controller.cancelAttempt(id))
        controller.confirmHostKey()
        assertNull(controller.ui.value.attemptConfig)
        assertNull(controller.ui.value.pendingFingerprint)
        unchanged(previous)
    }

    @Test fun cancelledProbeAndLateAuthenticationCannotReplaceNewerAttempt() {
        val previous = ready()
        val first = CompletableDeferred<Unit>()
        probe = { withContext(NonCancellable) { first.await() }; HostKeyProbe("old") }
        controller.connect(b, null)
        val probeId = requireNotNull(controller.ui.value.cancellableAttemptId)
        assertTrue(controller.cancelAttempt(probeId))
        val second = CompletableDeferred<Unit>()
        probe = { HostKeyProbe("new") }
        connect = { withContext(NonCancellable) { second.await() }; candidate }
        controller.connect(b, null)
        val id = requireNotNull(controller.ui.value.cancellableAttemptId)
        assertFalse(controller.cancelAttempt(probeId))
        assertFalse(controller.confirmAttempt(probeId))
        first.complete(Unit)
        assertEquals("new", controller.ui.value.pendingFingerprint)
        assertTrue(controller.confirmAttempt(id))
        assertFalse(controller.confirmAttempt(id))
        assertTrue(controller.ui.value.busy)
        assertTrue(controller.cancelAttempt(id))
        controller.connect(b.copy(user = "three"), null)
        val third = controller.ui.value
        assertNotEquals(id, third.cancellableAttemptId)
        second.complete(Unit)
        assertTrue(candidate.closed)
        assertEquals(third, controller.ui.value)
        unchanged(previous)
    }

    @Test fun failedAuthenticationAndDshProbeOnlyCloseCandidate() {
        val previous = ready()
        connect = { throw IOException("Auth fail") }
        controller.connect(b, null)
        controller.confirmHostKey()
        assertNotNull(controller.ui.value.failure)
        unchanged(previous)
        val probeChannel = Channel(23123)
        connect = { probeChannel }
        reachesDsh = false
        controller.connect(b.copy(sshOnly = false), null)
        controller.confirmHostKey()
        assertTrue(probeChannel.closed)
        assertNotNull(controller.ui.value.failure)
        unchanged(previous)
    }

    @Test fun connectingAnotherComputerKeepsTheEstablishedTunnel() {
        val previous = ready()
        controller.connect(b, nextId)
        val id = requireNotNull(controller.ui.value.cancellableAttemptId)
        connect = { unchanged(previous); candidate }
        controller.confirmHostKey()
        assertFalse(active.closed)
        assertFalse(candidate.closed)
        assertTrue(controller.keeps(previous))
        assertEquals(listOf(previous, machine.status), controller.activeHosts.value)
        assertNotEquals(previous.agentConnectionId, machine.status.agentConnectionId)
        assertEquals(b.cookieScope(), machine.status.agentScope)
        assertEquals(b, storage.load())
        assertEquals(nextId, storage.sourceProfileId())
        assertNull(controller.ui.value.cancellableAttemptId)
        assertFalse(controller.cancelAttempt(id))
        assertEquals(listOf(machine.status), published)
    }

    @Test fun cannotCancelOnceManagedOperationHasBeenSubmitted() {
        val previous = ready()
        val done = CompletableDeferred<Unit>()
        connect = { stage ->
            stage(RemoteConnectionStage.MANAGED_CHECK)
            done.await()
            throw IOException("managed")
        }
        controller.connect(b.copy(sshOnly = false, managed = true, installLatest = true), null)
        val id = requireNotNull(controller.ui.value.cancellableAttemptId)
        controller.confirmHostKey()
        assertTrue(controller.ui.value.busy)
        assertNull(controller.ui.value.cancellableAttemptId)
        assertFalse(controller.cancelAttempt(id))
        done.complete(Unit)
        unchanged(previous)
    }

    @Test fun interruptedStorageCannotMixHostsOrSwitchActiveConfiguration() {
        val previous = ready()
        db.fail = { _, value -> value == b.user }
        controller.connect(b, nextId)
        controller.confirmHostKey()
        assertTrue(candidate.closed)
        assertNotNull(controller.ui.value.failure)
        unchanged(previous)
    }

    @Test fun disconnectWhileSavingRestoresPriorConnectionAndForgetsOnlyNewTrust() {
        val previous = ready()
        // 模拟最后一个持久化字段写入期间对端断开。
        db.fail = { _, value ->
            if (value == b.host) candidate.close()
            false
        }
        controller.connect(b, nextId)
        controller.confirmHostKey()
        assertTrue(candidate.closed)
        assertNotNull(controller.ui.value.failure)
        assertFalse(controller.ui.value.attemptSucceeded)
        assertFalse(controller.ui.value.busy)
        unchanged(previous)
    }

    @Test fun disconnectOnFirstSaveDoesNotCreateASavedConnectionOrNewTrust() {
        db.fail = { _, value ->
            if (value == b.host) candidate.close()
            false
        }
        controller.connect(b, nextId)
        controller.confirmHostKey()
        assertTrue(candidate.closed)
        assertFalse(machine.status.sshConnected)
        assertNull(controller.ui.value.saved)
        assertNull(storage.load())
        assertNull(storage.sourceProfileId())
        assertNull(storage.knownFingerprint(b.host,22))
    }

    @Test fun disconnectOnSaveKeepsPreexistingTrustAndRestoresOldCookieScope() {
        val previous = ready()
        val desktop = b.copy(sshOnly = false)
        val tunnel = Channel(3137)
        storage.trustFingerprint(b.host, 22, "fingerprint")
        connect = { tunnel }
        db.fail = { _, value ->
            if (value == b.host) tunnel.close()
            false
        }
        controller.connect(desktop,profiles.save("电脑 B",desktop,nextId).id)
        assertTrue(tunnel.closed)
        assertFalse(active.closed)
        assertEquals(previous, machine.status)
        assertEquals(listOf(desktop.cookieScope(), previous.cookieScope),scopes)
        assertEquals(a,storage.load())
        assertEquals(originalId,storage.sourceProfileId())
        assertEquals("fingerprint",storage.knownFingerprint(b.host,22))
        assertFalse(controller.ui.value.attemptSucceeded)
    }

    @Test fun explicitDisconnectRetiresPendingConfirmation() = runBlocking {
        ready()
        controller.connect(b, null)
        val id = requireNotNull(controller.ui.value.cancellableAttemptId)
        controller.disconnectNow()
        assertFalse(controller.cancelAttempt(id))
        assertTrue(controller.confirmHostKeyNow() is RemoteAttemptResult.Failure)
        assertTrue(active.closed)
        assertFalse(machine.status.sshConnected)
        assertEquals(a, storage.load())
    }

    @Test fun cancellationClosesBlockedSocketWithoutAuthentication() = runBlocking {
        // 只在 IPv4 回环等待 SSH 客户端发送协议标识，不提供主机密钥、认证或命令能力。
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5000
            val blocked = RemoteHostController(storage, JschSshTransport(10000), scope, RemoteHostMachine())
            try {
                blocked.connect(b.copy(host = "127.0.0.1", sshPort = listener.localPort), null)
                val id = requireNotNull(blocked.ui.value.cancellableAttemptId)
                listener.accept().use { peer ->
                    peer.soTimeout = 5000
                    val input = peer.getInputStream().bufferedReader(Charsets.US_ASCII)
                    assertTrue(input.readLine().startsWith("SSH-2.0-"))
                    assertTrue(blocked.cancelAttempt(id))
                    assertNull(input.readLine())
                }
                assertNull(blocked.ui.value.pendingFingerprint)
                assertNull(blocked.ui.value.attemptConfig)
                assertNull(blocked.ui.value.failure)
                assertFalse(blocked.ui.value.busy)
                assertNull(storage.load())
            } finally {
                blocked.close()
            }
        }
    }

    @Test fun regularDshHasUniqueArchiveForEachRemoteAccount() {
        val origin = requireNotNull(RemoteEndpoint.loopback(22123, ""))
        machine.sshConnected(a.host, "fingerprint", 1, a.cookieScope())
        val other = a.copy(user = "someone-else", sshOnly = false)
        machine.remoteConnected(origin, a.host, 22123, "fingerprint", other.cookieScope(), agentConnectionId = 2)
        assertEquals(other.cookieScope(), machine.status.agentScope)
        machine.remoteDisconnected("done")
        assertEquals(DshCookieIsolation.LOCAL_SCOPE, machine.status.agentScope)
    }
}
