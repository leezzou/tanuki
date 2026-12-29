package com.tanuki.chat

import com.tanuki.agents.CliSession
import com.tanuki.runtime.AgentBusy
import com.tanuki.runtime.AgentMaintenanceBusy
import com.tanuki.runtime.AgentRuntimeBlocked
import com.tanuki.runtime.AgentRuntimeIssue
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

    // 一次维护受阻只影响该操作，不禁用整个选择器和账号管理。
    var maintenanceBlocked: AgentProgram? = null
        private set
    var runtimeIssue: AgentRuntimeIssue? = null
        private set

    private enum class Agy { INVALID, VERIFIED, RECHECK }
    @Volatile private var antigravity = Agy.INVALID
    private var agyRejections = 0L
    // 已有对话的下一次授权或工具核验只等待本次准入结果，不等待下载或更新。
    private var openingAgy: CompletableDeferred<Unit>? = null
    suspend fun awaitAgyAdmission() { openingAgy?.await() }
    val awaitingAgyVerification get() = antigravity == Agy.RECHECK
    fun verifiedAgy(local: Boolean) = local && antigravity == Agy.VERIFIED

    // 仅用于监视已绑定的会话。暂时取不到清单不能撤销正在返回的回答，账号和模型仍逐项检查。
    fun activeChannelIssue(program: AgentProgram, local: Boolean, checkAccount: () -> String): String =
        if (program == AgentProgram.ANTIGRAVITY && (!local || antigravity == Agy.INVALID)) CliSession.AGY_VERSION
        else checkAccount()

    private fun record(program: AgentProgram, row: Frame, inconclusive: Boolean = false) {
        states[program] = row
        if (program == AgentProgram.ANTIGRAVITY) {
            antigravity = when {
                managedAntigravity(row, true) -> Agy.VERIFIED
                inconclusive && antigravity != Agy.INVALID -> Agy.RECHECK
                else -> Agy.INVALID
            }
        }
    }

    fun invalidateAntigravity() {
        agyRejections++
        val key = AgentProgram.ANTIGRAVITY
        if (maintenanceBlocked == key) maintenanceBlocked = null
        record(key, mapOf("program" to key.name, "state" to "FAILED"))
        changed()
    }

    fun frames() = states.values.toList()

    fun sshRevision(program: AgentProgram): String? =
        if (program.requiresModelChannel && active != program && !checking)
            states[program]?.get("sshRevision") as? String else null

    /** 每次打开选择器只用一次只读检查。整批验证后再提交，不混合两个主机或两次检测的状态。 */
    suspend fun refresh(online: Boolean = false, inspect: suspend () -> AgentPipe) {
        if (active != null || checking || !scope.isActive) return
        maintenanceBlocked = null
        checking = true
        onlineCheck = online
        val rejections = agyRejections
        changed()
        try {
            var opened = false
            var inconclusive = false
            val results = try {
                withTimeout(40_000L) {
                    exchange(inspect) {
                        opened = true
                        try {
                            readProgramInventory(it)
                        } catch (_: IllegalArgumentException) {
                            // 已拿到管道却未收到完整清单。只传固定标识，保留原有 FAILED 授权判定。
                            AgentProgram.entries.associateWith { mapOf("state" to "FAILED", "invalidInventory" to true) }
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                inconclusive = true
                AgentProgram.entries.associateWith { mapOf("state" to "TIMEOUT") }
            } catch (e: CancellationException) {
                throw e
            } catch (blocked: AgentRuntimeBlocked) {
                // 根本没有拿到管道，保留上一份安装事实。历史版本不可签发新的受管授权。
                runtimeIssue = blocked.issue
                if (antigravity == Agy.VERIFIED) antigravity = Agy.RECHECK
                return
            } catch (_: AgentBusy) {
                inconclusive = true
                AgentProgram.entries.associateWith { mapOf("state" to "BUSY") }
            } catch (_: Exception) {
                // 启动前未获得管道没有版本结论。协议异常或单项明确失败仍须收回授权。
                inconclusive = !opened
                AgentProgram.entries.associateWith { mapOf("state" to "FAILED") }
            }
            if (!scope.isActive) return
            runtimeIssue = null
            results.forEach { (program, item) ->
                // CLI 在检测途中拒绝了版本时，旧清单不得覆盖该判定。
                if (program == AgentProgram.ANTIGRAVITY && rejections != agyRejections) return@forEach
                val prior = states[program]
                // 重开面板的本地检测只验证安装状态，不丢掉刚查询到的同版本升级结果。
                val keep = (!online || item["source"] == "LOCAL") && prior?.get("state") == "INSTALLED" && item["version"] != null &&
                    prior["version"] == item["version"] && prior["source"] in setOf("ONLINE","OFFLINE")
                // 清单中撤销的 SSH 授权不能被上一轮在线版本信息带回来。
                val row = if (keep) (requireNotNull(prior) - "sshRevision") +
                    item.filterKeys { it == "sshRevision" } else item + ("program" to program.name)
                record(program, row, inconclusive)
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
        val previousAgy = antigravity
        val admission = if (install && program == AgentProgram.ANTIGRAVITY && previousAgy == Agy.VERIFIED)
            CompletableDeferred<Unit>() else null
        openingAgy = admission
        var denied: AgentRuntimeIssue? = null
        maintenanceBlocked = null
        active = program
        val start = System.nanoTime()
        var status = "START"
        var opened = false
        val rejections = agyRejections
        var received = 0L
        var total = 0L
        fun update() {
            if (program == AgentProgram.ANTIGRAVITY && rejections != agyRejections) {
                changed()
                return
            }
            // 单项检测没有版本信息。等待完整清单时只保持原回合，不能开放新渠道。
            // 获取维护租约期间尚未运行安装器，不得让临时进度撤销已有会话的版本核验。
            val pending = (!opened && active != null) ||
                (!install && (active != null || !opened || status in setOf("BUSY", "TIMEOUT", "INSTALLED")))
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
            }, inconclusive = pending)
            changed()
        }
        update()
        val operation = scope.launch {
            val tick = launch { while (isActive) { delay(1000); update() } }
            try {
                status = withTimeout(if (install) 760_000L else 40_000L) {
                    exchange(startPipe) { input ->
                        opened = true
                        admission?.complete(Unit)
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
            } catch (_: com.tanuki.runtime.LocalNpmUnavailable) {
                status = "NO_NPM"
            } catch (blocked: AgentRuntimeBlocked) {
                denied = blocked.issue
            } catch (_: AgentMaintenanceBusy) {
                if (program != AgentProgram.ANTIGRAVITY || rejections == agyRejections)
                    maintenanceBlocked = program
            } catch (_: AgentBusy) {
                status = "BUSY"
            } catch (_: Exception) {
                status = "FAILED"
            } finally {
                tick.cancel()
                active = null
                openingAgy = null
                if (scope.isActive) {
                    if (denied == null && maintenanceBlocked == null) update() else {
                        if (denied != null) runtimeIssue = denied
                        // 单项操作已显示临时进度。回退时不得覆盖期间由对话桥报告的版本拒绝。
                        if (program != AgentProgram.ANTIGRAVITY || rejections == agyRejections) {
                            if (previous.isEmpty()) states.remove(program) else states[program] = previous
                            if (program == AgentProgram.ANTIGRAVITY && previousAgy != Agy.INVALID)
                                antigravity = if (maintenanceBlocked != null) previousAgy else Agy.RECHECK
                        }
                        changed()
                    }
                }
            }
            // 安装/单项检测回执没有版本，读回本机清单后才开放模型渠道。
            if (scope.isActive && program == AgentProgram.ANTIGRAVITY && status == "INSTALLED" &&
                upgrade == null && rejections == agyRejections) recheckAgy()
        }
        // 未拿到管道也要等回滚或拒绝状态发布后再唤醒核验，不从等待结果推断权限。
        if (admission != null) operation.invokeOnCompletion { admission.complete(Unit) }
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
    fun line(limit: Int = 76): String {
        val text = StringBuilder()
        repeat(limit) {
            val byte = stream.read()
            if (byte == 10) return text.toString()
            require(byte in 65..90 || byte in 48..57 || byte == 95 || byte == 32 || byte == 46)
            text.append(byte.toChar())
        }
        throw IllegalArgumentException("安装响应过长")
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
        val line = reader.line(113)
        if (index == 0 && line == "NO_NODE") {
            reader.end()
            return AgentProgram.entries.associateWith { mapOf("state" to "NO_NODE") }
        }
        val parts = line.split(' ')
        val marker = parts.last().takeIf { it.startsWith("SSH_") }
        val fields = if (marker == null) parts else parts.dropLast(1)
        require(fields.size == 2 || fields.size == 5)
        val key = AgentProgram.valueOf(fields[0])
        val state = fields[1]
        require(state in checkResults && key !in results)
        results[key] = buildMap {
            put("state", state)
            if (marker != null) {
                require(key.requiresModelChannel && state in setOf("AVAILABLE", "INSTALLED"))
                require(marker.matches(Regex("SSH_[A-F0-9]{32}")))
                put("sshRevision", marker.removePrefix("SSH_"))
            }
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
