package com.tanuki.runtime

import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.Session
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 已认证 SSH 会话上的交互通道。输入和输出为终端字节，不经过助手协议。 */
interface SshPty : AgentPipe {
    val exitCode: Int?
    val awaitingExit: Boolean get() = false
    fun resize(cols: Int, rows: Int)
}

// EOF 只结束输出。OpenSSH 可以稍后才发送 exit-status，也允许不发送。
// 限时等待仍未收到时保持未知，绝不把断线算成成功。
internal suspend fun SshPty.finalStatus(timeoutMs: Long = 1000): Int? {
    exitCode?.let { return it }
    if (awaitingExit) kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
        while (exitCode == null && awaitingExit) kotlinx.coroutines.delay(12)
    }
    return exitCode
}

/** 只申请服务端的默认登录 shell，不发送命令、环境变量、代理或转发请求。 */
internal suspend fun Session.openSshPty(cols: Int, rows: Int): SshPty {
    require(cols in 2..500 && rows in 1..200)
    var pending: ChannelShell? = null
    try {
        return withContext(Dispatchers.IO) {
            val shell = (openChannel("shell") as ChannelShell).also { pending = it }
            shell.setAgentForwarding(false)
            shell.setXForwarding(false)
            shell.setPty(true)
            shell.setPtyType("xterm-256color", cols, rows, 0, 0)
            val pipe = JschPty(shell)
            shell.connect(12_000)
            pipe
        }
    } catch (error: Throwable) {
        pending?.let(::disconnectShell)
        throw error
    }
}

// 断开通道可能写入网络。关闭单页时保留底层 SSH 连接和其他正在运行的通道。
private fun disconnectShell(shell: ChannelShell) {
    Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { shell.disconnect() } }
}

private class JschPty(private val shell: ChannelShell) : SshPty {
    private val closed = AtomicBoolean()
    override val input: InputStream = shell.inputStream
    override val output: OutputStream = shell.outputStream
    override val exitCode: Int? get() = shell.exitStatus.takeIf { it >= 0 }
    override val awaitingExit get() = !closed.get() && !shell.isClosed && shell.isConnected

    override fun resize(cols: Int, rows: Int) {
        require(cols in 2..500 && rows in 1..200)
        if (!closed.get() && shell.isConnected) shell.setPtySize(cols, rows, 0, 0)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { input.close() }
        disconnectShell(shell)
    }
}
