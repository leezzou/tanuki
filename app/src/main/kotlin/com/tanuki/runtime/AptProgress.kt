package com.tanuki.runtime

/** 页面和隔离测试共用固定阶段。软件包名、下载地址和命令输出不拼进阶段标题。 */
internal enum class AptStep(val label: String) {
    CHECK("检测必要组件"),
    CONFIGURE("配置现有系统组件"),
    REPAIR("修复系统依赖"),
    REPAIR_DOWNLOAD("下载修复组件"),
    INDEX("更新软件包目录"),
    PREPARE("准备安装系统组件"),
    DOWNLOAD("下载系统组件"),
    INSTALL("安装系统组件"),
    UNPACK("安装系统组件 · 解包中"),
    SETUP("安装系统组件 · 配置中"),
    FINISH("正在整理系统组件"),
    RECHECK("复检必要组件")
}

/** 每条 apt 命令独占一份。下载和安装是两组独立计数，命令退出后还要实际自检。 */
internal class AptProgress(
    private val command: AptStep,
    private val publish: (AptStep, Int?) -> Unit
) {
    private var step = command
    private var percent: Int? = null
    private var installing = false
    private var measuredInstall = false

    // Launcher 并行读取两个管道，解析和发布必须一起串行，避免迟到的下载行覆盖安装。
    @Synchronized
    fun line(text: String) {
        if (!text.startsWith("dlstatus:") && !text.startsWith("pmstatus:")) {
            if (command != AptStep.INDEX && !measuredInstall) {
                val detail = installDetail(text) ?: return
                if (installing && detail == AptStep.INSTALL) return
                installing = true
                emit(if (command == AptStep.REPAIR) command else detail, null)
            }
            return
        }
        val match = status.find(text) ?: return
        val value = match.groupValues[1].toDoubleOrNull()?.takeIf { it in 0.0..100.0 } ?: return
        // 100 只表明这个计数器已到末尾。在等待下个阶段或命令退出时恢复不定进度。
        val current = value.takeIf { it < 100.0 }?.toInt()
        if (text.startsWith("dlstatus:")) {
            if (installing) return
            val downloading = when (command) {
                AptStep.PREPARE -> AptStep.DOWNLOAD
                AptStep.REPAIR -> AptStep.REPAIR_DOWNLOAD
                else -> command
            }
            emit(if (current == null) command else downloading, current)
            return
        }
        if (command == AptStep.INDEX) return
        installing = true
        measuredInstall = true
        val next = when {
            command == AptStep.REPAIR -> command
            current == null -> AptStep.FINISH
            else -> installDetail(text.substring(match.range.last + 1))
                ?: step.takeIf { it == AptStep.UNPACK || it == AptStep.SETUP }
                ?: AptStep.INSTALL
        }
        emit(next, current)
    }

    @Synchronized
    fun finish() = emit(step, null)

    private fun emit(next: AptStep, value: Int?) {
        if (step == next && percent == value) return
        step = next
        percent = value
        publish(step, value)
    }

    private companion object {
        // pmstatus 的包名可含架构限定符。只解析固定字段，消息中的数字不参与计算。
        val status = Regex("""^(?:dlstatus:[^:\s]*|pmstatus:[^:\s]*(?::[a-z][a-z0-9-]*)?):([0-9]+(?:\.[0-9]+)?):""")

        // 没有可用的安装计数时，也可识别 dpkg 的阶段。无法识别时保留上次有效状态。
        fun installDetail(text: String): AptStep? = when {
            text.startsWith("Preparing to unpack ") || text.startsWith("Unpacking ") -> AptStep.UNPACK
            text.startsWith("Setting up ") || text.startsWith("Configuring ") ||
                text.startsWith("Processing triggers for ") -> AptStep.SETUP
            text.startsWith("Selecting previously unselected package ") ||
                text.startsWith("(Reading database ...") -> AptStep.INSTALL
            else -> null
        }
    }
}
