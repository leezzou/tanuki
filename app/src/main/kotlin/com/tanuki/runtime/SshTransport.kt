package com.tanuki.runtime

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Properties
import java.util.concurrent.atomic.AtomicReference

data class HostKeyProbe(val fingerprint: String)

internal class SshIdentityFailure : Exception("SSH 私钥无法解锁")

/** 已保存的 known_hosts 指纹与本次主机公钥不一致。 */
class RemoteHostKeyChangedException(val actualFingerprint: String) : Exception("远程主机密钥已变化")

/** 远程 DSH 端口通过隧道不可达等可展示给用户的中文失败。 */
class RemoteHostFailure(message: String) : Exception(message)

interface SshTunnel {
    /** 仅 SSH 模式没有本地监听，返回 0，控制器对外显示为 null。 */
    val localPort: Int
    val managed: ManagedDshInstance? get() = null
    suspend fun openAgentSetup(request: AgentSetupRequest): AgentPipe = throw RemoteHostFailure("当前隧道不支持安装")
    suspend fun openAgent(program: List<String>): AgentPipe = throw RemoteHostFailure("当前隧道不支持远程 Agent")
    suspend fun openPty(cols: Int, rows: Int): SshPty = throw RemoteHostFailure("当前连接不支持 SSH 终端")
    suspend fun checkManagedPrerequisites(): Unit = throw ManagedDshProtocol.failure("")
    suspend fun stopManaged(): Unit = throw RemoteHostFailure("当前连接没有托管 DSH")
    fun isAlive(): Boolean
    fun close()
}

/**
 * SSH 连接抽象。JVM 回归使用假实现，不启动 sshd；
 * 生产实现见 [JschSshTransport]。
 */
interface SshTransport {
    /** 仅用于首次连接：在不发送认证信息的前提下取得主机公钥指纹。 */
    suspend fun probeHostKey(config: RemoteHostConfig): HostKeyProbe

    /** 使用已确认指纹连接并建立到远程 loopback DSH 端口的本地转发。 */
    suspend fun open(config: RemoteHostConfig, expectedFingerprint: String): SshTunnel
}

/**
 * 可选的分阶段回调。
 *
 * 实现该接口的传输会在连接过程中报告 TCP、SSH 握手、认证、端口转发等阶段；
 * 未实现的测试假传输仍走 [SshTransport]，控制器退化为粗粒度进度。
 */
interface StagedSshTransport : SshTransport {
    suspend fun probeHostKey(
        config: RemoteHostConfig,
        onStage: (RemoteConnectionStage) -> Unit
    ): HostKeyProbe

    suspend fun open(
        config: RemoteHostConfig,
        expectedFingerprint: String,
        onStage: (RemoteConnectionStage) -> Unit
    ): SshTunnel
}

/**
 * 基于 JSch 的直连 SSH 实现。
 *
 * - 只连接配置中的 SSH 主机/端口，不做中继；
 * - 主机密钥必须与已确认指纹一致，首次确认由 UI 完成；
 * - 本地转发绑定 127.0.0.1 的随机端口，远程 DSH 仍只看到 loopback；
 * - 私钥/密码只传给 JSch，不写日志。
 */
data class SshDialTarget(val host: String, val port: Int)

class JschSshTransport(
    private val timeoutMs: Int = 15_000,
    private val script: (() -> ByteArray)? = null,
    /** 中继模式把 JSch 的 TCP 目标换成 127.0.0.1 的桥端口；主机密钥仍由指纹仓库校验。 */
    private val dialTarget: ((RemoteHostConfig) -> SshDialTarget)? = null
) : StagedSshTransport {
    internal companion object {
        // 保持已配对主机的 RSA-SHA2 和 ECDSA 顺序。Android 由 JSch 的 Bouncy Castle 实现处理 Ed25519。
        const val hostKeyAlgorithms =
            "rsa-sha2-512,rsa-sha2-256,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,ssh-ed25519"
    }

    /** 返回一个只替换 TCP 拨号目标的副本，供中继桥复用同一套 JSch 认证/转发逻辑。 */
    fun dialing(host: String, port: Int): JschSshTransport =
        JschSshTransport(timeoutMs, script) { SshDialTarget(host, port) }

    override suspend fun probeHostKey(config: RemoteHostConfig): HostKeyProbe = probeHostKey(config) {}

    override suspend fun probeHostKey(
        config: RemoteHostConfig,
        onStage: (RemoteConnectionStage) -> Unit
    ): HostKeyProbe = withContext(Dispatchers.IO) {
        onStage(RemoteConnectionStage.TCP)
        val session = newSession(JSch(), config, onStage)
        val observed = AtomicReference<String>()
        session.hostKeyRepository = recordingRepository(observed)
        try {
            // 未确认主机时 StrictHostKeyChecking=yes 会在认证前拒绝连接。
            session.connect(timeoutMs)
        } catch (error: JSchException) {
            // 仅忽略发现未受信任的公钥后的预期拒绝。早于公钥的 DNS、网络和协商错误必须保留。
            if (observed.get() == null) throw error
        } finally {
            runCatching { session.disconnect() }
        }
        val fingerprint = observed.get()
            ?: throw RemoteHostFailure("无法完成 SSH 主机密钥交换")
        HostKeyProbe(fingerprint)
    }

    override suspend fun open(
        config: RemoteHostConfig,
        expectedFingerprint: String
    ): SshTunnel = open(config, expectedFingerprint) {}

    override suspend fun open(
        config: RemoteHostConfig,
        expectedFingerprint: String,
        onStage: (RemoteConnectionStage) -> Unit
    ): SshTunnel = withContext(Dispatchers.IO) {
        onStage(RemoteConnectionStage.TCP)
        val jsch = JSch()
        val session = newSession(jsch, config, onStage)
        val repository = checkingRepository(expectedFingerprint) {
            onStage(RemoteConnectionStage.AUTHENTICATION)
        }
        session.hostKeyRepository = repository
        try {
            // 私钥解析也可能在连接前失败；与 connect 共用清理路径，避免残留会话。
            if (config.auth == RemoteAuthType.PRIVATE_KEY) {
                val passphrase = config.passphrase.ifEmpty { null }?.toByteArray(Charsets.UTF_8)
                val key = config.privateKey.toByteArray(Charsets.UTF_8)
                try {
                    jsch.addIdentity("tanuki-remote", key, null, passphrase)
                    // JSch 对缺口令或错误口令的密钥也可能正常返回，不能等到服务端拒绝才提示。
                    if (jsch.identityRepository.identities.none { !it.isEncrypted }) throw SshIdentityFailure()
                } catch (_: JSchException) {
                    throw SshIdentityFailure()
                } finally {
                    key.fill(0)
                    passphrase?.fill(0)
                }
            } else {
                session.setPassword(config.password.toByteArray(Charsets.UTF_8))
            }
            session.connect(timeoutMs)
            if (config.sshOnly) return@withContext JschTunnel(session, 0, script?.let(::ManagedRemote), null)
            val supervisor = if (config.managed) ManagedRemote(script ?: throw ManagedDshProtocol.failure("")) else null
            // 指令交给远端前先关闭取消窗口，避免误以为能撤销已开始的安装或启动。
            if (supervisor != null && !config.installLatest) onStage(RemoteConnectionStage.MANAGED_START)
            val managed = supervisor?.start(session, config.installLatest, onStage)
            onStage(RemoteConnectionStage.PORT_FORWARD)
            val localPort = session.setPortForwardingL("127.0.0.1", 0, "127.0.0.1", managed?.remotePort ?: config.remoteDshPort)
            JschTunnel(session, localPort, supervisor, managed)
        } catch (error: JSchException) {
            runCatching { session.disconnect() }
            if (repository.changed) throw RemoteHostKeyChangedException(repository.actualFingerprint)
            throw error
        } catch (error: Throwable) {
            runCatching { session.disconnect() }
            throw error
        }
    }

    private suspend fun newSession(
        jsch: JSch,
        config: RemoteHostConfig,
        onStage: (RemoteConnectionStage) -> Unit
    ): Session {
        val target = dialTarget?.invoke(config) ?: run {
            val host = config.normalizedHost() ?: throw RemoteHostFailure("远程主机格式无效")
            SshDialTarget(host, config.sshPort)
        }
        val dial = currentCoroutineContext()[SshPendingDial]
        val session = jsch.getSession(config.user, target.host, target.port)
        // TCP 接通后立即进入握手阶段。没有收到 SSH 标识时，也能与端口拒连分开提示。
        session.setSocketFactory(object : SocketFactory {
            override fun createSocket(host: String, port: Int): Socket {
                val socket = Socket()
                try {
                    dial?.register(socket)
                    val address = InetSocketAddress(host, port)
                    dial?.ensureOpen()
                    socket.connect(address, timeoutMs)
                    onStage(RemoteConnectionStage.SSH_HANDSHAKE)
                    return socket
                } catch (error: Throwable) {
                    runCatching { socket.close() }
                    throw error
                }
            }
            override fun getInputStream(socket: Socket) = socket.getInputStream()
            override fun getOutputStream(socket: Socket) = socket.getOutputStream()
        })
        session.setConfig(
            Properties().apply {
                setProperty("StrictHostKeyChecking", "yes")
                setProperty(
                    "PreferredAuthentications",
                    if (config.auth == RemoteAuthType.PRIVATE_KEY) "publickey" else "password,keyboard-interactive"
                )
                setProperty("server_host_key", hostKeyAlgorithms)
            }
        )
        session.setTimeout(timeoutMs)
        session.setServerAliveInterval(15_000)
        session.setServerAliveCountMax(3)
        return session
    }

    private fun recordingRepository(
        observed: AtomicReference<String>
    ): HostKeyRepository =
        object : HostKeyRepository {
            override fun check(host: String, key: ByteArray): Int {
                observed.compareAndSet(null, HostKeyFingerprint.of(key))
                return HostKeyRepository.NOT_INCLUDED
            }

            override fun add(hostkey: HostKey, ui: UserInfo?) = Unit
            override fun remove(host: String, type: String) = Unit
            override fun remove(host: String, type: String, key: ByteArray?) = Unit
            override fun getKnownHostsRepositoryID(): String = "tanuki-remote"
            override fun getHostKey(): Array<HostKey> = emptyArray()
            override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
        }

    private fun checkingRepository(
        expectedFingerprint: String,
        onAccepted: () -> Unit
    ): CheckingHostKeyRepository = CheckingHostKeyRepository(expectedFingerprint, onAccepted)

    private class CheckingHostKeyRepository(
        private val expected: String,
        private val onAccepted: () -> Unit
    ) : HostKeyRepository {
        @Volatile var changed: Boolean = false
        @Volatile var actualFingerprint: String = ""

        override fun check(host: String, key: ByteArray): Int {
            val actual = HostKeyFingerprint.of(key)
            actualFingerprint = actual
            if (actual == expected) {
                onAccepted()
                return HostKeyRepository.OK
            }
            changed = true
            return HostKeyRepository.CHANGED
        }

        override fun add(hostkey: HostKey, ui: UserInfo?) = Unit
        override fun remove(host: String, type: String) = Unit
        override fun remove(host: String, type: String, key: ByteArray?) = Unit
        override fun getKnownHostsRepositoryID(): String = "tanuki-remote"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }
}

private class JschTunnel(
    private val session: Session,
    override val localPort: Int,
    private val supervisor: ManagedRemote?,
    override val managed: ManagedDshInstance?
) : SshTunnel {
    override suspend fun openAgentSetup(request: AgentSetupRequest): AgentPipe {
        check(isAlive())
        return session.openRemoteSetup(request)
    }

    override suspend fun openAgent(program: List<String>): AgentPipe {
        check(isAlive())
        return session.openRemoteAgent(program)
    }

    override suspend fun openPty(cols: Int, rows: Int): SshPty {
        check(isAlive() && localPort == 0)
        return session.openSshPty(cols, rows)
    }

    override suspend fun checkManagedPrerequisites() {
        check(isAlive() && supervisor != null && managed == null)
        supervisor.checkPrerequisites(session)
    }

    override suspend fun stopManaged() {
        check(isAlive() && supervisor != null && managed != null)
        supervisor.stop(session, managed)
    }

    @Volatile private var closed = false

    override fun isAlive(): Boolean = !closed && session.isConnected

    override fun close() {
        if (closed) return
        closed = true
        runCatching { session.disconnect() }
    }
}

/** 经本地转发检查远程 DSH 是否响应；只访问 127.0.0.1，不直接访问远程主机。 */
object RemoteHttpProbe {
    fun probe(localPort: Int, timeoutMs: Int = 5_000): Boolean = runCatching {
        val connection = java.net.URL("http://127.0.0.1:$localPort/").openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        try {
            val code = connection.responseCode
            code in 200..399 || code == 401
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)
}
