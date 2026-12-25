package com.tanuki

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.HostKeyFingerprint
import com.tanuki.runtime.JschSshTransport
import com.tanuki.runtime.RemoteAuthType
import com.tanuki.runtime.RemoteConnectionStage
import com.tanuki.runtime.RemoteHostConfig
import com.tanuki.runtime.RemoteHostKeyChangedException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 对端只监听主机回环，脚本通过临时反向转发提供测试端口。无真实账号或命令通道。 */
class SshTransportDeviceTest {
    @Test fun ed25519Loopback(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.containsKey("sshFixturePort"))
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".rewrite.workspacecheck"))
        val port = requireNotNull(args.getString("sshFixturePort")).toInt()
        val code = requireNotNull(args.getString("sshFixtureFingerprint"))
        require(port in 1024..65535 && code.matches(Regex("[a-zA-Z0-9_-]{43}")))
        val expected = "SHA256:" + code.replace('-', '+').replace('_', '/')
        val config = RemoteHostConfig(
            host = "127.0.0.1", sshPort = port, user = "fixture", sshOnly = true,
            auth = RemoteAuthType.PASSWORD, password = "isolated-test-only"
        )
        val ssh = JschSshTransport(timeoutMs = 6500)
        assertEquals(expected, ssh.probeHostKey(config).fingerprint)
        try {
            ssh.open(config, HostKeyFingerprint.of(ByteArray(32))).close()
            fail("指纹不匹配仍连接")
        } catch (_: RemoteHostKeyChangedException) {
            // 对端还会独立验证首次探测和指纹不符时没有发起用户认证。
        }
        val stages = mutableListOf<RemoteConnectionStage>()
        val session = ssh.open(config, expected) { stages.add(it) }
        try {
            assertTrue(session.isAlive())
            assertEquals(0, session.localPort)
            assertEquals(listOf(RemoteConnectionStage.TCP, RemoteConnectionStage.SSH_HANDSHAKE,
                RemoteConnectionStage.AUTHENTICATION), stages)
        } finally {
            session.close()
        }
        assertFalse(session.isAlive())
    }
}
