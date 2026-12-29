package com.tanuki.runtime

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/** 首行是电脑上的绝对工作目录，其后才是 Agent 的协议输出。 */
interface AgentPipe : Closeable {
    val input: InputStream
    val output: OutputStream
}

/** 限定为程序内置的完整命令，不开放来自聊天或网页的任意参数。 */
internal fun remoteAgentCommand(program: List<String>): String {
    val args = AgentProcess.checked(program)
    val target = AgentProgram.entries.single { it.argv == args }
    // 旧版直接启动命令不经过渠道核验。需要专用 API 的助手只能从 SSH 桥进入。
    require(!target.requiresModelChannel)
    return "${sshSearchPath(target)} && pwd -P && exec " + args.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
}

internal suspend fun Session.openRemoteAgent(program: List<String>): AgentPipe =
    openAgentChannel(remoteAgentCommand(program))

internal suspend fun Session.openRemoteSetup(request: AgentSetupRequest): AgentPipe =
    openAgentChannel(request.remoteCommand())

private suspend fun Session.openAgentChannel(command: String): AgentPipe {
    var pending: ChannelExec? = null
    try {
        return withContext(Dispatchers.IO) {
            val channel = (openChannel("exec") as ChannelExec).also { pending = it }
            channel.setPty(false)
            channel.setCommand(command)
            channel.setErrStream(null)
            val pipe = object : AgentPipe {
                override val input: InputStream = channel.inputStream
                override val output: OutputStream = channel.outputStream

                override fun close() {
                    channel.disconnect()
                    runCatching { input.close() }
                    runCatching { output.close() }
                }
            }
            channel.connect(15_000)
            pipe
        }
    } catch (error: Throwable) {
        pending?.disconnect()
        throw error
    }
}
