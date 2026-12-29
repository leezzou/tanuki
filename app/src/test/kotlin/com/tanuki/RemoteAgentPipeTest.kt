package com.tanuki

import com.tanuki.runtime.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.crypto.KeyGenerator

class RemoteAgentPipeTest {
    @Test fun onlyKnownProgramsMayReachSsh() {
        assertEquals("${sshSearchPath(AgentProgram.CODEX)} && pwd -P && exec 'codex'", remoteAgentCommand(listOf("codex")))
        for (argv in listOf(listOf("sh"), listOf("gemini"), listOf("claude"), listOf("gemini","; id"), listOf("codex-acp'"), emptyList())) {
            assertTrue(runCatching { remoteAgentCommand(argv) }.isFailure)
        }
    }

    @Test fun staleIdentityAndLostConnectionNeverExecute() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = RemoteHostStorage(Memory(), Memory(),
            AesGcmSecretVault(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(), Memory()))
        val cfg = RemoteHostConfig("ssh.example", user = "test", auth = RemoteAuthType.PASSWORD, password = "synthetic")
        var launched = 0
        val transport = object : SshTransport {
            override suspend fun probeHostKey(config: RemoteHostConfig) = HostKeyProbe("synthetic")
            override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String) = object : SshTunnel {
                override val localPort = if (config.sshOnly) 0 else 17611
                var alive = true
                override fun isAlive() = alive
                override fun close() { alive = false }
                override suspend fun openAgent(program: List<String>): AgentPipe {
                    launched++
                    return object : AgentPipe {
                        override val input = ByteArrayInputStream(byteArrayOf())
                        override val output = ByteArrayOutputStream()
                        override fun close() = Unit
                    }
                }
            }
        }
        try {
            val machine = RemoteHostMachine()
            var probes = 0
            val controller = RemoteHostController(store, transport, scope, machine, httpProbe = { probes++; true })
            val argv = listOf("codex")
            assertTrue(runCatching { controller.openAgent(argv, 17611) }.isFailure)
            controller.attempt(cfg, true)
            controller.confirmHostKeyNow()
            val connection = machine.status.agentConnectionId!!
            for (program in listOf(AgentProgram.CLAUDE, AgentProgram.GEMINI)) {
                assertTrue(runCatching { controller.openAgent(program.argv, connection) }.isFailure)
            }
            assertEquals(0, launched)
            assertTrue(runCatching { controller.openAgent(argv, 17612) }.isFailure)
            assertTrue(runCatching { controller.openAgent(listOf("sh"), connection) }.isFailure)
            assertEquals(0, launched)
            controller.openAgent(argv, connection).close()
            controller.attempt(cfg, true)
            assertEquals(17611, machine.status.localPort)
            assertTrue(runCatching { controller.openAgent(argv, connection) }.isFailure)
            assertEquals(2, probes)

            val only = cfg.copy(sshOnly = true)
            assertFalse(cfg.sameServiceAs(only))
            assertNotNull(only.copy(managed = true).validationError())
            assertNotNull(only.copy(token = "synthetic").validationError())
            assertNull(only.endpointFor(17611))
            machine.localConnected("http://127.0.0.1:7777", "synthetic")
            val test = controller.attempt(only, false) as RemoteAttemptResult.Success
            assertNull(test.localPort)
            assertTrue(machine.remoteActive)
            assertFalse(controller.ui.value.completedStages.contains(RemoteConnectionStage.DSH_PROBE))
            controller.attempt(only, true)
            val ssh = machine.status.agentConnectionId!!
            assertEquals(RemotePhase.SSH_ONLY, machine.status.phase)
            assertFalse(machine.status.connected)
            assertTrue(machine.status.sshConnected)
            assertNull(machine.origin)
            assertNull(machine.authenticatedUrl)
            assertNull(machine.status.localPort)
            assertEquals(only, store.load())
            machine.localCleared()
            machine.localConnected("http://127.0.0.1:8888", "synthetic")
            assertNull(machine.origin)
            assertEquals(2, probes)
            controller.openAgent(argv, ssh).close()
            controller.disconnectNow()
            assertNull(machine.status.agentConnectionId)
            assertEquals("http://127.0.0.1:8888", machine.origin)
            assertTrue(runCatching { controller.openAgent(argv, ssh) }.isFailure)
            assertEquals(2, launched)
        } finally { scope.cancel() }
    }

    private class Memory : KeyValueStore {
        private val data = mutableMapOf<String, String>()
        override fun getString(key: String) = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
        override fun remove(key: String) { data.remove(key) }
        override fun clear() = data.clear()
    }
}
