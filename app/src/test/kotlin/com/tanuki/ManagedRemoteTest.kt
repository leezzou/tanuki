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
}
