package com.tanuki

import com.tanuki.runtime.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.KeyGenerator

class ManagedRemoteTest {
    private class Store : KeyValueStore {
        val data = linkedMapOf<String, String>()
        override fun getString(key: String) = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
        override fun remove(key: String) { data.remove(key) }
        override fun clear() = data.clear()
    }

    private val settings = Store()
    private val encrypted = Store()
    private val vault = AesGcmSecretVault(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(), encrypted)
    private val storage = RemoteHostStorage(settings, Store(), vault)
    private val cfg = RemoteHostConfig("host.example", user = "test", auth = RemoteAuthType.PASSWORD,
        password = "synthetic", managed = true)

    @Test fun managedScopeAndStorageAreDistinct() {
        val existing = cfg.copy(managed = false)
        assertNotEquals(cfg.cookieScope(), existing.cookieScope())
        assertFalse(cfg.sameServiceAs(existing))
        assertNotNull(cfg.copy(token = "synthetic").validationError())
        assertTrue(RemoteHostDraft.from(cfg).managed)
        storage.save(cfg)
        assertEquals(cfg, storage.load())
        storage.save(existing)
        assertEquals(existing, storage.load())
        val profiles = RemoteHostProfileStore(Store(), vault)
        val profile = profiles.save("合成主机", cfg)
        assertEquals(cfg, profiles.load(profile.id)?.config)
        profiles.delete(profile.id)
        assertTrue(profiles.list().isEmpty())
    }

    @Test fun rejectsUntrustedRepliesAndHidesSecrets() {
        val prefix = "READY " + "a".repeat(32)
        for (line in listOf("$prefix 0 synthetic", "$prefix 65536 synthetic", "$prefix 123 x/y",
                "$prefix 42 synthetic\nEXTRA", "READY missing", "ERROR leaked-data")) {
            val failure = runCatching { ManagedDshProtocol.ready(line) }.exceptionOrNull()
            assertTrue(failure is RemoteHostFailure)
            assertFalse(failure.toString().contains("leaked-data"))
        }
        val ready = ManagedDshProtocol.ready("$prefix 12345 temporary")
        assertEquals(12345, ready.remotePort)
        assertFalse(ready.toString().contains("temporary"))
    }

    @Test fun disconnectLeavesInstanceAliveAndStopRequiresFreshConfirmation() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        var stops = 0
        val machine = RemoteHostMachine()
        val transport = object : SshTransport {
            override suspend fun probeHostKey(config: RemoteHostConfig) = HostKeyProbe("fp")
            override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String) = object : SshTunnel {
                override val localPort = 16666
                override val managed = ManagedDshProtocol.ready("READY " + "a".repeat(32) + " 4321 temporary")
                override suspend fun stopManaged() { stops++ }
                override fun isAlive() = true
                override fun close() = Unit
            }
        }
        try {
            val controller = RemoteHostController(storage, transport, scope, machine, httpProbe = { true })
            assertTrue(controller.attempt(cfg, true) is RemoteAttemptResult.HostKeyConfirmation)
            assertTrue(controller.confirmHostKeyNow() is RemoteAttemptResult.Success)
            assertEquals("http://127.0.0.1:16666/?token=temporary", machine.authenticatedUrl)
            assertEquals("", storage.load()!!.token)
            val old = machine.status.managedConnectionId!!
            controller.disconnectNow()
            assertEquals(0, stops)
            assertTrue(controller.attempt(cfg, true) is RemoteAttemptResult.Success)
            controller.stopManagedNow(old)
            assertEquals(0, stops)
            assertTrue(machine.remoteActive)
            controller.stopManagedNow(machine.status.managedConnectionId!!)
            assertEquals(1, stops)
            assertFalse(machine.remoteActive)
        } finally { scope.cancel() }
    }

    @Test fun latestIsOptInAndScopedToThisTarget() {
        assertFalse(cfg.installLatest)
        assertNotNull(cfg.copy(managed = false, installLatest = true).validationError())
        val latest = cfg.copy(installLatest = true)
        val profileStore = RemoteHostProfileStore(Store(), vault)
        val profile = profileStore.save("合成主机", latest)
        assertEquals(latest, profileStore.load(profile.id)?.config)
        storage.save(latest)
        assertEquals(latest, storage.load())
        storage.save(cfg)
        assertEquals(cfg, storage.load())
        val wizard = RemoteHostWizard(latest)
        assertEquals(latest, wizard.buildConfig())
        wizard.updateDraft { it.copy(user = "another") }
        assertFalse(wizard.state.value.draft.installLatest)
        wizard.updateDraft { it.copy(installLatest = true) }
        wizard.updateDraft { it.copy(host = "another.example") }
        assertFalse(wizard.state.value.draft.installLatest)
        wizard.updateDraft { it.copy(installLatest = true) }
        wizard.updateDraft { it.copy(managed = false, sshOnly = true) }
        assertFalse(wizard.state.value.draft.installLatest)
    }

    @Test fun latestTestUsesOnlyVerifiedSshAndExplicitConnectStarts() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val calls = mutableListOf<String>()
        val latest = cfg.copy(installLatest = true)
        val transport = object : SshTransport {
            override suspend fun probeHostKey(config: RemoteHostConfig) = HostKeyProbe("fp")
            override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String): SshTunnel {
                assertEquals("fp", expectedFingerprint)
                if (!config.installLatest) assertTrue(config.sshOnly && !config.managed)
                calls += if (config.installLatest) "install" else "ssh"
                return object : SshTunnel {
                    override val localPort = if (config.managed) 16666 else 0
                    override val managed = if (config.managed)
                        ManagedDshProtocol.ready("READY " + "a".repeat(32) + " 4321 temporary") else null
                    override suspend fun checkManagedPrerequisites() { calls += "check" }
                    override fun isAlive() = true
                    override fun close() { calls += "close" }
                }
            }
        }
        try {
            val controller = RemoteHostController(storage, transport, scope, RemoteHostMachine(),
                httpProbe = { calls += "http"; true })
            assertTrue(controller.attempt(latest, false) is RemoteAttemptResult.HostKeyConfirmation)
            assertTrue(calls.isEmpty())
            assertTrue(controller.confirmHostKeyNow() is RemoteAttemptResult.Success)
            assertEquals(listOf("ssh", "check", "close"), calls)
            assertNull(controller.ui.value.localPort)
            assertNull(storage.load())
            assertTrue(controller.attempt(latest, true) is RemoteAttemptResult.Success)
            assertEquals(listOf("ssh", "check", "close", "install", "http"), calls)
            assertEquals(latest, storage.load())
            controller.disconnectNow()
        } finally { scope.cancel() }
    }

    @Test fun progressAcceptsSplitPhasesButRejectsUntrustedTextAndDuplicates() {
        val reply = ManagedRemote.LimitedResponse()
        val stages = mutableListOf<RemoteConnectionStage>()
        reply.write("STEP resol".toByteArray())
        reply.progress { stages += it }
        assertTrue(stages.isEmpty())
        reply.write("ve\nSTEP install\nSTEP start\nREADY ${"a".repeat(32)} 3000 synthetic\n".toByteArray())
        reply.progress { stages += it }
        reply.progress { stages += it }
        assertEquals(listOf(RemoteConnectionStage.MANAGED_RESOLVE, RemoteConnectionStage.MANAGED_INSTALL,
            RemoteConnectionStage.MANAGED_START), stages)
        assertEquals(3000, ManagedDshProtocol.ready(reply.line()).remotePort)
        for (message in listOf("STEP untrusted\n", "STEP install\nSTEP install\n", "STEP start\nSTEP resolve\n")) {
            val invalid = ManagedRemote.LimitedResponse()
            invalid.write(message.toByteArray())
            val error = runCatching { invalid.progress {} }.exceptionOrNull()
            assertTrue(error is RemoteHostFailure)
            assertFalse(error.toString().contains("untrusted"))
        }
        val failure = RemoteConnectionErrors.from(ManagedDshProtocol.failure("ERROR install"),
            RemoteConnectionStage.MANAGED_INSTALL)
        assertTrue(failure.retryable)
        assertEquals(RemoteConnectionStage.MANAGED_INSTALL, failure.stage)
    }
}
