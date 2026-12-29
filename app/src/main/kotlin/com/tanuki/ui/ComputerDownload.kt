package com.tanuki.ui

import com.tanuki.update.AppUpdatePolicy

internal enum class ComputerCpu(val key: String) { X64("x64"), ARM64("arm64") }

/** 只按用户在电脑上看到的信息选择，不能用 Android 手机的处理器替电脑做决定。 */
internal enum class ComputerSystem(val label: String, val key: String, val launcher: String) {
    WINDOWS("Windows", "windows", "start.cmd"),
    MAC("Mac", "macos", "start.command"),
    LINUX("Linux", "linux", "start.sh");

    val processors: List<ComputerCpu>
        get() = if (this == MAC) listOf(ComputerCpu.ARM64, ComputerCpu.X64) else ComputerCpu.entries

    fun labelFor(cpu: ComputerCpu): String = when (this) {
        WINDOWS -> if (cpu == ComputerCpu.X64) "Intel / AMD" else "Windows ARM64"
        MAC -> if (cpu == ComputerCpu.X64) "Intel" else "Apple 芯片"
        LINUX -> if (cpu == ComputerCpu.X64) "x64" else "ARM64"
    }
}

/** 只拼接当前应用发布版本的公开附件路径，链接不含配对、登录或地址表单内容。 */
internal data class ComputerDownload(val system: ComputerSystem, val cpu: ComputerCpu) {
    val file = "douya-host-${system.key}-${cpu.key}.zip"

    fun link(version: String): String {
        require(Regex("""[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?""").matches(version))
        return "https://github.com/${AppUpdatePolicy.REPOSITORY}/releases/download/v$version/$file"
    }
}
