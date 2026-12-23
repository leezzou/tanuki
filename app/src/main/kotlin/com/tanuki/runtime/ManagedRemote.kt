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

    fun failure(reply: String) = RemoteHostFailure(when (reply) {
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
    suspend fun start(session: Session): ManagedDshInstance =
        ManagedDshProtocol.ready(exchange(session, "node --input-type=commonjs - start", 95_000))

    suspend fun stop(session: Session, instance: ManagedDshInstance) {
        check(instance.generation.matches(Regex("[0-9a-f]{32}")))
        val reply = exchange(session, "node --input-type=commonjs - stop " + instance.generation, 15_000)
        if (reply != "STOPPED") throw ManagedDshProtocol.failure(reply)
    }

    private suspend fun exchange(session: Session, command: String, timeoutMs: Long): String =
        withContext(Dispatchers.IO) {
            val channel = session.openChannel("exec") as ChannelExec
            val response = LimitedResponse()
            try {
                channel.setCommand(command)
                channel.setInputStream(script().inputStream())
                channel.setOutputStream(response)
                channel.setErrStream(null)
                channel.connect(15_000)
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (!channel.isClosed) {
                    if (response.overflow || System.nanoTime() >= deadline) {
                        throw ManagedDshProtocol.failure("ERROR timeout")
                    }
                    delay(40)
                }
                if (channel.exitStatus != 0 || response.overflow) throw ManagedDshProtocol.failure("")
                response.line()
            } finally {
                channel.disconnect()
            }
        }

    private class LimitedResponse : OutputStream() {
        private val bytes = ByteArrayOutputStream()
        @Volatile var overflow = false
            private set

        override fun write(value: Int) {
            if (bytes.size() >= 8192) overflow = true else bytes.write(value)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            if (length > 8192 - bytes.size()) overflow = true else bytes.write(buffer, offset, length)
        }

        fun line(): String = bytes.toString("US-ASCII").removeSuffix("\n")
    }
}

internal fun androidRemoteSshTransport(context: Context): SshTransport {
    val direct = JschSshTransport(script = {
        context.assets.open("remote/managed-dsh.cjs").use { it.readBytes() }
    })
    return RoutingSshTransport(direct, RelaySshTransport(direct))
}
