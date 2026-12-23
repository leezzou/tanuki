package com.tanuki.chat

import com.tanuki.runtime.AgentBusy
import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.*
import java.io.InputStream

/** 一条 SSH 连接或本机同时只运行一个安装器。只投影固定状态，绝不显示远端原文。 */
internal class AgentSetup(
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
    private val open: suspend (AgentProgram, Boolean) -> AgentPipe
) {
    private val states = mutableMapOf<AgentProgram, Frame>()
    var active: AgentProgram? = null
        private set

    fun frames() = states.values.toList()

    fun begin(program: AgentProgram, install: Boolean) {
        check(active == null && scope.isActive)
        require(!install || program != AgentProgram.CUSTOM)
        active = program
        val start = System.nanoTime()
        var status = "START"
        fun update() {
            states[program] = mapOf("program" to program.name, "state" to status,
                "elapsed" to ((System.nanoTime() - start) / 1_000_000_000L).toInt())
            changed()
        }
        update()
        scope.launch {
            val tick = launch { while (isActive) { delay(1000); update() } }
            try {
                status = withTimeout(if (install) 660_000L else 40_000L) {
                    withContext(Dispatchers.IO) {
                        val pipe = open(program, install)
                        // 读管道可能无法被中断。超时或换主机时独立关闭管道，让读线程退出。
                        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                            try { awaitCancellation() } finally { pipe.close() }
                        }
                        try {
                            readSetup(pipe.input) { stage ->
                                withContext(Dispatchers.Main.immediate) { status = stage; update() }
                            }
                        } finally { closer.cancel() }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                status = "TIMEOUT"
            } catch (e: CancellationException) {
                throw e
            } catch (_: AgentBusy) {
                status = "BUSY"
            } catch (_: Exception) {
                status = "FAILED"
            } finally {
                tick.cancel()
                active = null
                if (scope.isActive) update()
            }
        }
    }
}

/** 远程 stdout 由对方控制。每行和总行数均设上限，只允许规定顺序，截断或额外输出均失败。 */
internal suspend fun readSetup(input: InputStream, progress: suspend (String) -> Unit): String {
    val stream = input.buffered()
    fun line(): String {
        val text = StringBuilder()
        repeat(24) {
            val byte = stream.read()
            if (byte == 10) return text.toString()
            require(byte in 65..90 || byte == 95)
            text.append(byte.toChar())
        }
        error("安装响应过长")
    }
    require(line() == "START")
    var result = line()
    if (result == "DOWNLOAD") {
        progress(result)
        result = line()
    }
    if (result == "VERIFY") {
        progress(result)
        result = line()
    }
    require(result in setOf("INSTALLED", "AVAILABLE", "MISSING", "NO_NODE", "OLD_NODE", "NO_NPM", "UNSUPPORTED", "FAILED"))
    require(stream.read() == -1)
    return result
}
