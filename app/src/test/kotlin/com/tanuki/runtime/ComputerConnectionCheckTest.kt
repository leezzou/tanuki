package com.tanuki.runtime

import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class ComputerConnectionCheckTest {
    private val target = checkNotNull(ComputerTarget.parse("ssh -p 2222 synthetic@fixture.invalid"))

    private suspend fun ComputerConnectionCheck.finished() =
        withTimeout(4_000) { state.first { !it.busy }.result }

    @Test fun oneExplicitHandshakeReceivesOnlyTheEndpoint() = runBlocking {
        val count = AtomicInteger()
        val entered = CompletableDeferred<RemoteHostConfig>()
        val release = CompletableDeferred<Unit>()
        val check = ComputerConnectionCheck(this, ComputerHandshake { config, stage ->
            count.incrementAndGet()
            stage(RemoteConnectionStage.SSH_HANDSHAKE)
            entered.complete(config)
            release.await()
        })
        try {
            assertEquals(0, count.get())
            assertTrue(check.start(target))
            assertEquals(RemoteHostConfig(host = target.host, sshPort = target.port, sshOnly = true),
                withTimeout(2_000) { entered.await() })
            assertFalse(check.start(target))
            release.complete(Unit)
            assertEquals(ComputerCheckResult.RESPONDED, check.finished())
            assertEquals(1, count.get())
            check.clear()
            assertNull(check.state.value.result)
        } finally { release.complete(Unit); check.clear() }
    }

    @Test fun onlyFixedGuidanceLeavesTheCheck() = runBlocking {
        val opaque = "synthetic-secret-at-fixture.invalid"
        for ((error, expected) in listOf(
            ConnectException(opaque) to ComputerCheckResult.REFUSED,
            UnknownHostException(opaque) to ComputerCheckResult.ADDRESS,
            com.jcraft.jsch.JSchException(opaque, UnknownHostException(opaque)) to ComputerCheckResult.ADDRESS,
            NoRouteToHostException(opaque) to ComputerCheckResult.NETWORK,
            SocketTimeoutException(opaque) to ComputerCheckResult.TIMEOUT,
            IllegalStateException("auth fail $opaque") to ComputerCheckResult.NO_SSH
        )) {
            val check = ComputerConnectionCheck(this, ComputerHandshake { _, _ -> throw error })
            assertTrue(check.start(target))
            val result = checkNotNull(check.finished())
            assertEquals(expected, result)
            assertFalse(opaque in result.message || "密码" in result.message || target.host in result.message)
        }
        assertTrue("远程登录" in ComputerCheckResult.REFUSED.message)
    }

    @Test fun aNonSshServiceCannotProduceASuccessOrLoginSuggestion() = runBlocking {
        val check = ComputerConnectionCheck(this, ComputerHandshake { _, stage ->
            stage(RemoteConnectionStage.SSH_HANDSHAKE)
            throw java.io.IOException("synthetic response from fixture.invalid")
        })
        assertTrue(check.start(target))
        assertEquals(ComputerCheckResult.NO_SSH, check.finished())
    }

    @Test fun lateResolutionCannotConnectOrPublishAfterCancellationOrTimeout() = runBlocking {
        for (expire in listOf(false, true)) {
            val entered = CompletableDeferred<SshPendingDial>()
            val closed = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val probe = ComputerHandshake { _, _ ->
                val dial = checkNotNull(currentCoroutineContext()[SshPendingDial])
                dial.register(object : Socket() {
                    override fun close() { super.close(); closed.complete(Unit) }
                })
                entered.complete(dial)
                // 模拟系统解析器尚未退出，取消后仍可能返回一个迟到的结果。
                withContext(NonCancellable) { release.await() }
            }
            val check = ComputerConnectionCheck(this, probe, timeoutMs = if (expire) 300 else 4_000)
            try {
                assertTrue(check.start(target))
                val dial = withTimeout(2_000) { entered.await() }
                if (!expire) check.clear()
                withTimeout(2_000) { closed.await() }
                assertThrows(CancellationException::class.java) { dial.ensureOpen() }
                assertFalse(check.start(target))
                val expected = if (expire) ComputerCheckResult.TIMEOUT else null
                assertEquals(expected, check.state.value.result)
                release.complete(Unit)
                assertEquals(expected, check.finished())
            } finally { release.complete(Unit); check.clear() }
        }
    }

    @Test fun leavingTheOwnerCancelsASuspendedProbe() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val registered = CompletableDeferred<SshPendingDial>()
        val check = ComputerConnectionCheck(scope, ComputerHandshake { _, _ ->
            registered.complete(checkNotNull(currentCoroutineContext()[SshPendingDial]))
            awaitCancellation()
        })
        try {
            assertTrue(check.start(target))
            val dial = withTimeout(2_000) { registered.await() }
            scope.cancel()
            assertNull(check.finished())
            assertThrows(CancellationException::class.java) { dial.ensureOpen() }
            assertFalse(check.start(target))
        } finally { scope.cancel() }
    }

    @Test fun cancellingDuringHandshakeClosesOnlyTheSyntheticPeer() = runBlocking {
        // 回环对端只读取客户端版本行，不发送服务标识、公钥或认证挑战。
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 4_000
            val hello = CompletableDeferred<Unit>()
            val peer = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 4_000
                    val reader = socket.getInputStream().bufferedReader()
                    assertTrue(reader.readLine().orEmpty().startsWith("SSH-"))
                    hello.complete(Unit)
                    assertEquals(-1, reader.read())
                }
            }
            val check = ComputerConnectionCheck(this)
            try {
                assertTrue(check.start(checkNotNull(ComputerTarget.parse("synthetic@127.0.0.1:${server.localPort}"))))
                withTimeout(4_000) { hello.await() }
                check.clear()
                assertNull(check.finished())
                withTimeout(4_000) { peer.await() }
            } finally { check.clear() }
        }
    }
}
