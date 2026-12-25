package com.tanuki.chat

import com.tanuki.runtime.AgentBusy
import com.tanuki.runtime.AgentUpgrade
import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.*
import java.io.InputStream

/** 仅认可安装清单核验的本机受管版本。外部命令仍可使用个人登录。 */
internal fun managedAntigravity(row: Frame?, local: Boolean): Boolean {
    if (!local || row?.get("program") != AgentProgram.ANTIGRAVITY.name || row["state"] != "INSTALLED" ||
        row["source"] !in setOf("LOCAL", "ONLINE", "OFFLINE")) return false
    val version = row["version"] as? String ?: return false
    if (!AgentUpgrade.valid(version)) return false
    val (major, minor, patch) = version.split('.').map(String::toInt)
    return major > 1 || major == 1 && (minor > 6 || minor == 6 && patch >= 4)
}

/** 一条 SSH 连接或本机同时只运行一个安装器。只投影固定状态，绝不显示远端原文。 */
internal class AgentSetup(
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
    private val recheckAgy: suspend () -> Unit = {},
    private val open: suspend (AgentProgram, Boolean) -> AgentPipe
) {
    private val states = mutableMapOf<AgentProgram, Frame>()
    var active: AgentProgram? = null
        private set
    var checking = false
        private set
    var onlineCheck = false
        private set

    @Volatile private var antigravity: Frame? = null
    fun verifiedAgy(local: Boolean) = managedAntigravity(antigravity, local)

    private fun record(program: AgentProgram, row: Frame) {
        states[program] = row
        if (program == AgentProgram.ANTIGRAVITY) antigravity = row
    }

    fun invalidateAntigravity() {
        val key = AgentProgram.ANTIGRAVITY
        record(key, mapOf("program" to key.name, "state" to "FAILED"))
        changed()
    }

    fun frames() = states.values.toList()

    /** 每次打开选择器只用一次只读检查。整批验证后再提交，不混合两个主机或两次检测的状态。 */
    suspend fun refresh(online: Boolean = false, inspect: suspend () -> AgentPipe) {
        if (active != null || checking || !scope.isActive) return
        checking = true
        onlineCheck = online
        changed()
        try {
            val results = try {
                withTimeout(40_000L) { exchange(inspect) { readProgramInventory(it) } }
            } catch (_: TimeoutCancellationException) {
                AgentProgram.entries.associateWith { mapOf("state" to "TIMEOUT") }
            } catch (e: CancellationException) {
                throw e
            } catch (_: AgentBusy) {
                AgentProgram.entries.associateWith { mapOf("state" to "BUSY") }
            } catch (_: Exception) {
                AgentProgram.entries.associateWith { mapOf("state" to "FAILED") }
            }
            if (!scope.isActive) return
            results.forEach { (program, item) ->
                val prior = states[program]
                // 重开面板的本地检测只验证安装状态，不丢掉刚查询到的同版本升级结果。
                val keep = (!online || item["source"] == "LOCAL") && prior?.get("state") == "INSTALLED" && item["version"] != null &&
                    prior["version"] == item["version"] && prior["source"] in setOf("ONLINE","OFFLINE")
                record(program, if (keep) requireNotNull(prior) else item + ("program" to program.name))
            }
        } finally {
            checking = false
            onlineCheck = false
            if (scope.isActive) changed()
        }
    }

    fun upgrade(program: AgentProgram, version: AgentUpgrade, start: suspend () -> AgentPipe) {
        val row = requireNotNull(states[program])
        require(program != AgentProgram.CUSTOM && row["state"] == "INSTALLED" &&
            row["version"] == version.from && row["targetVersion"] == version.target)
        begin(program, true, version, start)
    }

    fun begin(program: AgentProgram, install: Boolean) = begin(program, install, null) { open(program, install) }

    private fun begin(program: AgentProgram, install: Boolean, upgrade: AgentUpgrade?, startPipe: suspend () -> AgentPipe) {
        check(active == null && !checking && scope.isActive)
        require(!install || program != AgentProgram.CUSTOM)
        val previous = states[program].orEmpty()
        active = program
        val start = System.nanoTime()
        var status = "START"
        var received = 0L
        var total = 0L
        fun update() {
            record(program, buildMap {
                put("program", program.name)
                put("state", status)
                if (upgrade != null) {
                    val success = status == "INSTALLED"
                    put("version", if (success) upgrade.target else upgrade.from)
                    put("targetVersion", upgrade.target)
                    put("source", previous["source"])
                    if (success) put("updated", true)
                    else if (active == null) {
                        // 更新失败时旧版本仍有效，允许继续使用及重新检查。
                        put("state", "INSTALLED")
                        put("updateError", status)
                    }
                }
                put("elapsed", ((System.nanoTime() - start) / 1_000_000_000L).toInt())
                if (total > 0L && status == "DOWNLOAD") {
                    put("received", received)
                    put("total", total)
                }
            })
            changed()
        }
        update()
        scope.launch {
            val tick = launch { while (isActive) { delay(1000); update() } }
            try {
                status = withTimeout(if (install) 760_000L else 40_000L) {
                    exchange(startPipe) { input ->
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
            // 安装/单项检测回执没有版本，读回本机清单后才开放模型渠道。
            if (scope.isActive && program == AgentProgram.ANTIGRAVITY && status == "INSTALLED" && upgrade == null)
                recheckAgy()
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
private val installResults = checkResults + setOf("CHANGED", "NO_NPM", "NETWORK_ERROR", "SERVER_ERROR", "TLS_ERROR",
    "HASH_MISMATCH", "NO_SPACE", "DOWNLOAD_TIMEOUT", "UNPACK_FAILED", "NPM_FAILED")

/** SSH 对端只可回传有限的标识符和数值，拒绝带正文的消息、额外字段和无界输入。 */
private class SetupReader(input: InputStream) {
    private val stream = input.buffered()
    fun line(): String {
        val text = StringBuilder()
        repeat(76) {
            val byte = stream.read()
            if (byte == 10) return text.toString()
            require(byte in 65..90 || byte in 48..57 || byte == 95 || byte == 32 || byte == 46)
            text.append(byte.toChar())
        }
        error("安装响应过长")
    }
    fun end() = require(stream.read() == -1)
}

internal fun readAgentInventory(input: InputStream): Map<AgentProgram, String> =
    readProgramInventory(input).mapValues { (_, row) -> row.getValue("state") as String }

internal fun readProgramInventory(input: InputStream): Map<AgentProgram, Frame> {
    val reader = SetupReader(input)
    require(reader.line() == "START")
    val results = mutableMapOf<AgentProgram, Frame>()
    for (index in AgentProgram.entries.indices) {
        val line = reader.line()
        if (index == 0 && line == "NO_NODE") {
            reader.end()
            return AgentProgram.entries.associateWith { mapOf("state" to "NO_NODE") }
        }
        val fields = line.split(' ')
        require(fields.size == 2 || fields.size == 5)
        val key = AgentProgram.valueOf(fields[0])
        val state = fields[1]
        require(state in checkResults && key !in results)
        results[key] = buildMap {
            put("state", state)
            if (fields.size == 5) {
                require(state == "INSTALLED" && key != AgentProgram.CUSTOM)
                val version = fields[2]
                val target = fields[3]
                require(AgentUpgrade.valid(version) && fields[4] in setOf("LOCAL", "ONLINE", "OFFLINE"))
                if (version != target) AgentUpgrade(version, target)
                put("version", version)
                put("targetVersion", target)
                put("source", fields[4])
            }
        }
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
