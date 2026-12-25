package com.tanuki.runtime

import com.jcraft.jsch.JSchException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** 只使用回环监听和合成账号，不依赖电脑上的 SSH 服务或用户登录目录。 */
class SshTransportTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private fun config(port: Int) = RemoteHostConfig(
        host = "127.0.0.1", sshPort = port, user = "fixture",
        auth = RemoteAuthType.PASSWORD, password = "synthetic", sshOnly = true
    )

    @Test fun 拒连保留TCP原因() {
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val stages = mutableListOf<RemoteConnectionStage>()
        val failure = assertThrows(Exception::class.java) {
            runBlocking { JschSshTransport(1200).probeHostKey(config(port)) { stages += it } }
        }
        val info = RemoteConnectionErrors.from(failure, stages.last())
        assertEquals(listOf(RemoteConnectionStage.TCP), stages)
        assertEquals(RemoteFailureKind.TCP, info.kind)
        assertTrue(info.reason.contains("拒绝"))
        assertTrue(info.suggestion.contains("端口"))
    }

    @Test fun 已连通但服务不发送SSH握手时不能提示用户改密钥() {
        ServerSocket(0, 1, loopback).use { server ->
            val stages = mutableListOf<RemoteConnectionStage>()
            val worker = thread(isDaemon = true) {
                server.soTimeout = 3000
                server.accept().use { peer ->
                    peer.soTimeout = 3000
                    runCatching { while (peer.getInputStream().read() >= 0) {} }
                }
            }
            val failure = assertThrows(Exception::class.java) {
                runBlocking { JschSshTransport(500).probeHostKey(config(server.localPort)) { stages += it } }
            }
            worker.join(3500)
            val info = RemoteConnectionErrors.from(failure, stages.last())
            assertEquals(listOf(RemoteConnectionStage.TCP, RemoteConnectionStage.SSH_HANDSHAKE), stages)
            assertEquals(RemoteFailureKind.TIMEOUT, info.kind)
            assertEquals(RemoteConnectionStage.SSH_HANDSHAKE, info.stage)
            assertTrue(info.suggestion.contains("SSH"))
            assertFalse(info.message.contains("Ed25519"))
        }
    }

    @Test fun 分辨网络层逐级包装的异常且不向用户回显详情() {
        val opaque = "fixture-only-host-description"
        val samples = listOf(
            UnknownHostException(opaque) to "解析",
            ConnectException("ECONNREFUSED $opaque") to "拒绝",
            NoRouteToHostException(opaque) to "网络",
            ConnectException("ENETUNREACH $opaque") to "网络",
            SocketTimeoutException(opaque) to "超时"
        )
        for ((cause, hint) in samples) {
            val error = JSchException(opaque, java.io.IOException(opaque, cause))
            val info = RemoteConnectionErrors.from(error, RemoteConnectionStage.TCP)
            assertTrue(info.reason, info.reason.contains(hint))
            assertFalse(info.message.contains(opaque))
        }
    }

    @Test fun 认证拒绝和算法协商分开且不泄露服务端消息() {
        fun mapped(message: String) = RemoteConnectionErrors.from(
            JSchException(message + " synthetic-marker"), RemoteConnectionStage.SSH_HANDSHAKE
        ).also { assertFalse(it.message.contains("synthetic-marker")) }
        val auth = mapped("Auth fail for methods 'publickey'")
        assertEquals(RemoteFailureKind.AUTHENTICATION, auth.kind)
        assertTrue(auth.suggestion.contains("私钥"))
        val algorithm = mapped("Algorithm negotiation fail: algorithmName=server_host_key")
        assertEquals(RemoteFailureKind.SSH_HANDSHAKE, algorithm.kind)
        assertTrue(algorithm.reason.contains("算法"))
        assertFalse(algorithm.message.contains("暂不支持"))
        val host = RemoteConnectionErrors.from(
            RemoteHostKeyChangedException("synthetic-marker"), RemoteConnectionStage.AUTHENTICATION
        )
        assertEquals(RemoteFailureKind.HOST_KEY, host.kind)
        assertFalse(host.retryable)
        assertFalse(host.message.contains("synthetic-marker"))
    }

    @Test fun 已有服务缺失时可单独改用SSH() {
        val info = RemoteConnectionErrors.from(
            RemoteHostFailure("远程 DSH 端口未响应"), RemoteConnectionStage.DSH_PROBE
        )
        assertTrue(info.suggestion.contains("仅 SSH"))
        val offline = RemotePairingGuidance.of(RelayFailureKind.HOST_OFFLINE)
        assertFalse(offline.suggestion.contains("DSH"))
    }

    @Test fun 使用安卓基础类对应的JSch签名实现() {
        com.jcraft.jsch.bc.SignatureEd25519().init()
        assertTrue("ssh-ed25519" in JschSshTransport.hostKeyAlgorithms.split(','))
        assertTrue("ssh-dss" !in JschSshTransport.hostKeyAlgorithms.split(','))
    }
}
