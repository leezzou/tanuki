package com.tanuki.runtime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.crypto.KeyGenerator
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SshPtyControllerTest {
    private class Memory : KeyValueStore {
        private val values = mutableMapOf<String,String>()
        override fun getString(key: String) = values[key]
        override fun putString(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
        override fun clear() = values.clear()
    }

    private class Pty : SshPty {
        override val input = ByteArrayInputStream(byteArrayOf())
        override val output = ByteArrayOutputStream()
        override val exitCode: Int? = null
        var closed = false
        override fun resize(cols: Int, rows: Int) = Unit
        override fun close() { closed = true }
    }

    private class Fixture : SshTransport {
        val machine = RemoteHostMachine()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = RemoteHostStorage(Memory(),Memory(),
            AesGcmSecretVault(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(),Memory()))
        val cfg = RemoteHostConfig("ssh.example", user="tester", auth=RemoteAuthType.PASSWORD,
            password="synthetic", sshOnly=true)
        var probes = 0
        val controller = RemoteHostController(store, this, scope, machine, httpProbe = { probes++; true })
        val opened = mutableListOf<Pty>()
        var onOpen: suspend () -> Unit = {}

        override suspend fun probeHostKey(config: RemoteHostConfig) = HostKeyProbe("synthetic")

        override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String) = object : SshTunnel {
            override val localPort = if (config.sshOnly) 0 else 17501
            private var alive = true
            override fun isAlive() = alive
            override fun close() { alive = false }
            override suspend fun openPty(cols: Int, rows: Int): SshPty {
                check(alive && config.sshOnly)
                return Pty().also { opened += it; onOpen() }
            }
        }

        suspend fun connect(config: RemoteHostConfig = cfg): Int {
            var result = controller.attempt(config,true)
            if (result is RemoteAttemptResult.HostKeyConfirmation) result = controller.confirmHostKeyNow()
            check(result is RemoteAttemptResult.Success)
            return checkNotNull(machine.status.agentConnectionId)
        }

        fun close() { controller.close(); scope.cancel() }
    }

    @Test fun onlyCurrentExplicitSshLoginCanOpenAShellAndThereIsNoDshProbe() = runBlocking {
        val f = Fixture()
        try {
            suspend fun open(id: Int, live: Boolean = true) =
                runCatching { f.controller.openSshPty(id,80,24) { live } }
            assertTrue(open(1).isFailure)
            assertTrue(f.controller.attempt(f.cfg,true) is RemoteAttemptResult.HostKeyConfirmation)
            assertTrue(open(1).isFailure)
            assertTrue(f.controller.confirmHostKeyNow() is RemoteAttemptResult.Success)
            val first = checkNotNull(f.machine.status.agentConnectionId)
            assertTrue(open(first+1).isFailure)
            assertTrue(open(first,false).isFailure)
            assertTrue(runCatching { f.controller.openSshPty(first,0,0) { true } }.isFailure)
            assertTrue(f.opened.isEmpty())
            open(first).getOrThrow().close()
            assertTrue(f.opened.single().closed)
            f.controller.disconnectNow()
            assertTrue(open(first).isFailure)
            val second = f.connect()
            assertNotEquals(first,second)
            assertTrue(open(first).isFailure)
            open(second).getOrThrow().close()
            assertEquals(0,f.probes)
            val dsh = f.connect(f.cfg.copy(sshOnly=false))
            assertEquals(1,f.probes)
            assertTrue(open(dsh).isFailure)
            assertEquals(2,f.opened.size)
        } finally { f.close() }
    }

    @Test fun disconnectDuringOpenDoesNotWaitForSshNorPublishLateChannelToNewConnection() = runBlocking {
        val f = Fixture()
        val pending = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            val first = f.connect()
            f.onOpen = { pending.complete(Unit); release.await() }
            val opening = async { runCatching { f.controller.openSshPty(first,80,24) { true } } }
            withTimeout(2500) { pending.await() }
            val second = withTimeout(2500) { f.controller.disconnectNow(); f.connect() }
            assertNotEquals(first,second)
            release.complete(Unit)
            assertTrue(opening.await().isFailure)
            assertTrue(f.opened.single().closed)
            f.controller.openSshPty(second,92,36) { true }.close()
            assertTrue(f.opened.all { it.closed })
            assertEquals(0,f.probes)
        } finally { release.complete(Unit); f.close() }
    }

    @Test fun pageRetiredDuringShellNegotiationCannotKeepPtyOnCurrentConnection() = runBlocking {
        val f = Fixture()
        try {
            val id = f.connect()
            var live = true
            f.onOpen = { live = false }
            assertTrue(runCatching { f.controller.openSshPty(id,80,24) { live } }.isFailure)
            assertTrue(f.opened.single().closed)
            assertEquals(id,f.machine.status.agentConnectionId)
            assertEquals(RemotePhase.SSH_ONLY,f.machine.status.phase)
            assertEquals(0,f.probes)
        } finally { f.close() }
    }
}
