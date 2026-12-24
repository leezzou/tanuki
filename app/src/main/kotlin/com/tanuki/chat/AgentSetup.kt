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
    var checking = false
        private set

    fun frames() = states.values.toList()

    /** 每次打开选择器只用一次只读检查。整批验证后再提交，不混合两个主机或两次检测的状态。 */
    suspend fun refresh(inspect: suspend () -> AgentPipe) {
        if (active != null || checking || !scope.isActive) return
        checking = true
        changed()
        try {
            val results = try {
                withTimeout(40_000L) { exchange(inspect) { readAgentInventory(it) } }
            } catch (_: TimeoutCancellationException) {
                AgentProgram.entries.associateWith { "TIMEOUT" }
            } catch (e: CancellationException) {
                throw e
            } catch (_: AgentBusy) {
                AgentProgram.entries.associateWith { "BUSY" }
            } catch (_: Exception) {
                AgentProgram.entries.associateWith { "FAILED" }
            }
            if (!scope.isActive) return
            results.forEach { (program, status) ->
                states[program] = mapOf("program" to program.name, "state" to status)
            }
        } finally {
            checking = false
            if (scope.isActive) changed()
        }
    }

    fun begin(program: AgentProgram, install: Boolean) {
        check(active == null && !checking && scope.isActive)
        require(!install || program != AgentProgram.CUSTOM)
        active = program
        val start = System.nanoTime()
        var status = "START"
        var received = 0L
        var total = 0L
        fun update() {
            states[program] = buildMap {
                put("program", program.name)
                put("state", status)
                put("elapsed", ((System.nanoTime() - start) / 1_000_000_000L).toInt())
                if (total > 0L && status == "DOWNLOAD") {
                    put("received", received)
                    put("total", total)
                }
            }
            changed()
        }
        update()
        scope.launch {
            val tick = launch { while (isActive) { delay(1000); update() } }
            try {
                status = withTimeout(if (install) 760_000L else 40_000L) {
                    exchange({ open(program, install) }) { input ->
                        readSetup(input, { bytes, size ->
                            withContext(Dispatchers.Main.immediate) {
                                received = bytes
                                total = size
                                status = "DOWNLOAD"
                                update()
                            }
                        }) { stage ->
                            withContext(Dispatchers.Main.immediate) {
                                if (stage == "RETRY") { received = 0L; total = 0L }
                                status = stage
                                update()
                            }
                        }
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

private suspend fun <T> exchange(open: suspend () -> AgentPipe, consume: suspend (InputStream) -> T): T =
    withContext(Dispatchers.IO) {
        val pipe = open()
        // 读管道可能无法被中断。超时或换主机时独立关闭管道，让读线程退出。
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { pipe.close() }
        }
        try { consume(pipe.input) } finally { closer.cancel() }
    }

private val checkResults = setOf("INSTALLED", "AVAILABLE", "MISSING", "NO_NODE", "OLD_NODE", "UNSUPPORTED", "FAILED")
private val installResults = checkResults + setOf("NO_NPM", "NETWORK_ERROR", "SERVER_ERROR", "TLS_ERROR",
    "HASH_MISMATCH", "NO_SPACE", "DOWNLOAD_TIMEOUT", "UNPACK_FAILED", "NPM_FAILED")

/** SSH 对端只可回传有限的标识符和数值，拒绝带正文的消息、额外字段和无界输入。 */
private class SetupReader(input: InputStream) {
    private val stream = input.buffered()
    fun line(): String {
        val text = StringBuilder()
        repeat(40) {
            val byte = stream.read()
            if (byte == 10) return text.toString()
            require(byte in 65..90 || byte in 48..57 || byte == 95 || byte == 32)
            text.append(byte.toChar())
        }
        error("安装响应过长")
    }
    fun end() = require(stream.read() == -1)
}

internal fun readAgentInventory(input: InputStream): Map<AgentProgram, String> {
    val reader = SetupReader(input)
    require(reader.line() == "START")
    val results = mutableMapOf<AgentProgram, String>()
    for (index in AgentProgram.entries.indices) {
        val line = reader.line()
        if (index == 0 && line == "NO_NODE") {
            reader.end()
            return AgentProgram.entries.associateWith { "NO_NODE" }
        }
        val key = AgentProgram.valueOf(line.substringBefore(' '))
        val state = line.substringAfter(' ')
        require(state in checkResults && key !in results)
        results[key] = state
    }
    require(reader.line() == "DONE")
    reader.end()
    return results
}

internal suspend fun readSetup(
    input: InputStream,
    transfer: suspend (Long, Long) -> Unit = { _, _ -> },
    progress: suspend (String) -> Unit
): String {
    val reader = SetupReader(input)
    require(reader.line() == "START")
    var result = reader.line()
    if (result == "DOWNLOAD") {
        progress(result)
        result = reader.line()
        var bytes = 0L
        var size = 0L
        var attempts = 1
        var messages = 0
        while (result == "RETRY" || result.startsWith("BYTES ")) {
            if (result == "RETRY") {
                require(++attempts <= 3)
                bytes = 0L
                size = 0L
                messages = 0
                progress(result)
            } else {
                require(++messages <= 101)
                val fields = result.split(' ')
                require(fields.size == 3)
                val next = fields[1].toLong()
                val expected = fields[2].toLong()
                require(expected in 1..536_870_912L && (size == 0L || size == expected))
                require(next > bytes && next <= expected)
                bytes = next
                size = expected
                transfer(bytes, size)
            }
            result = reader.line()
        }
        if (result == "VERIFY" || result == "INSTALLED") require(bytes == size && result == "VERIFY")
    }
    if (result == "VERIFY") {
        progress(result)
        result = reader.line()
    }
    require(result in installResults)
    reader.end()
    return result
}
