package com.tanuki.runtime

import android.content.Context
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** 远端监督者只在内存中保留启动信息。禁止将临时令牌写入连接配置或异常。 */
class ManagedDshInstance internal constructor(
    val remotePort: Int,
    internal val generation: String,
    private val token: String
) {
    internal fun endpoint(localPort: Int): RemoteEndpoint? = RemoteEndpoint.loopback(localPort, token)
    override fun toString(): String = "ManagedDshInstance(remotePort=$remotePort)"
}

internal object ManagedDshProtocol {
    private val readyPattern = Regex("READY ([0-9a-f]{32}) ([1-9][0-9]{0,4}) ([A-Za-z0-9._~-]{1,4096})")
    fun ready(reply: String): ManagedDshInstance {
        val match = readyPattern.matchEntire(reply) ?: throw failure(reply)
        val (generation, port, token) = match.destructured
        if (port.toInt() !in 1..65535) throw failure("")
        return ManagedDshInstance(port.toInt(), generation, token)
    }

    // 只接收闭集阶段标识。不得把包管理器输出或远程主机提供的任意文本显示到界面。
    fun stage(line: String): RemoteConnectionStage = when (line) {
        "STEP resolve" -> RemoteConnectionStage.MANAGED_RESOLVE
        "STEP install" -> RemoteConnectionStage.MANAGED_INSTALL
        "STEP start" -> RemoteConnectionStage.MANAGED_START
        else -> throw failure("")
    }

    fun failure(reply: String) = RemoteHostFailure(when (reply) {
        "ERROR node" -> "托管 DSH 需要在 SSH 环境中运行 Node.js，请检查 node 命令"
        "ERROR npm" -> "托管 DSH 需要 npm，请检查 SSH 环境中的 npm 命令"
        "ERROR engine" -> "托管 DSH 最新版与当前 Node.js 不兼容，请在电脑上更新 Node.js"
        "ERROR registry" -> "托管 DSH 无法获取最新版，请检查电脑到 registry.npmjs.org 的网络"
        "ERROR install" -> "托管 DSH 安装失败，请检查电脑的网络、磁盘空间和家目录权限"
        "ERROR package" -> "托管 DSH 文件校验失败，请检查 ~/.tanuki-remote 中的安装目录"
        "ERROR stale" -> "托管 DSH 已变更或已退出，没有停止其他实例"
        "ERROR stop", "ERROR stopping" -> "托管 DSH 仍在停止，请稍后重新连接"
        "ERROR directory" -> "托管 DSH 需要安全的短路径家目录，请检查 ~/.tanuki-remote 的归属和权限"
        "ERROR socket" -> "托管 DSH 控制端不可达，请在电脑上检查服务状态"
        "ERROR platform" -> "托管 DSH 目前需要 macOS 或 Linux 主机"
        "ERROR timeout" -> "托管 DSH 操作超时，请重新连接确认状态"
        else -> "托管 DSH 没有正常响应，请检查 SSH 环境中的 node 和 dsh 命令"
    })
}

/** 标准输入只发送 APK 自带引导脚本。远端命令无用户自定义路径、主机名或其他可执行参数。 */
internal class ManagedRemote(private val script: () -> ByteArray) {
    suspend fun checkPrerequisites(session: Session) {
        val reply = exchange(session, "node --input-type=commonjs - check", 15_000)
        if (reply != "CHECKED") throw ManagedDshProtocol.failure(reply)
    }

    suspend fun start(
        session: Session,
        installLatest: Boolean,
        onStage: (RemoteConnectionStage) -> Unit
    ): ManagedDshInstance {
        val reply = if (installLatest) {
            onStage(RemoteConnectionStage.MANAGED_CHECK)
            exchange(session, "node --input-type=commonjs - latest", 365_000, onStage)
        } else {
            exchange(session, "node --input-type=commonjs - start", 95_000)
        }
        return ManagedDshProtocol.ready(reply)
    }

    suspend fun stop(session: Session, instance: ManagedDshInstance) {
        check(instance.generation.matches(Regex("[0-9a-f]{32}")))
        val reply = exchange(session, "node --input-type=commonjs - stop " + instance.generation, 15_000)
        if (reply != "STOPPED") throw ManagedDshProtocol.failure(reply)
    }

    private suspend fun exchange(
        session: Session,
        command: String,
        timeoutMs: Long,
        onStage: ((RemoteConnectionStage) -> Unit)? = null
    ): String =
        withContext(Dispatchers.IO) {
            val channel = session.openChannel("exec") as ChannelExec
            val response = LimitedResponse()
            try {
                channel.setCommand("${sshSearchPath()} && exec $command")
                channel.setInputStream(script().inputStream())
                channel.setOutputStream(response)
                channel.setErrStream(null)
                channel.connect(15_000)
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (!channel.isClosed) {
                    if (response.overflow || System.nanoTime() >= deadline) {
                        throw ManagedDshProtocol.failure("ERROR timeout")
                    }
                    if (onStage != null) response.progress(onStage)
                    delay(80)
                }
                if (channel.exitStatus == 127) throw ManagedDshProtocol.failure("ERROR node")
                if (channel.exitStatus != 0 || response.overflow) throw ManagedDshProtocol.failure("")
                if (onStage != null) response.progress(onStage)
                response.line()
            } finally {
                channel.disconnect()
            }
        }

    internal class LimitedResponse : OutputStream() {
        private val bytes = ByteArrayOutputStream()
        @Volatile var overflow = false
            private set

        override fun write(value: Int) {
            if (bytes.size() >= 8192) overflow = true else bytes.write(value)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            if (length > 8192 - bytes.size()) overflow = true else bytes.write(buffer, offset, length)
        }

        private var consumed = 0
        private var lastOrder = -1

        fun progress(onStage: (RemoteConnectionStage) -> Unit) {
            val data = bytes.toString("US-ASCII")
            while (data.startsWith("STEP ", consumed)) {
                val end = data.indexOf('\n', consumed)
                if (end < 0) return
                val stage = ManagedDshProtocol.stage(data.substring(consumed, end))
                if (stage.order <= lastOrder) throw ManagedDshProtocol.failure("")
                consumed = end + 1
                lastOrder = stage.order
                onStage(stage)
            }
        }

        fun line(): String = bytes.toString("US-ASCII").substring(consumed).removeSuffix("\n")
    }
}

internal fun androidRemoteSshTransport(context: Context): SshTransport {
    val direct = JschSshTransport(script = {
        context.assets.open("remote/managed-dsh.cjs").use { it.readBytes() }
    })
    return RoutingSshTransport(direct, RelaySshTransport(direct))
}
