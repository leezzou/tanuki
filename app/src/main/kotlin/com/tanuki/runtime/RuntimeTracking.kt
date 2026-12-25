package com.tanuki.runtime

import java.io.File
import java.util.concurrent.TimeUnit

/** 安装前仅运行 APK 自带的普通进程监护者。不创建 Linux 客体，不需要 su 或可写的 Ubuntu。 */
internal class RuntimeTracking(private val probe: () -> Int) {
    @Volatile private var known: Int? = null
    val restriction get() = if (known == UNSUPPORTED) UNSUPPORTED_MESSAGE else null

    /** 短暂的资源不足、超时与执行错误允许重试，不记作内核不支持。 */
    @Synchronized fun inspect(): String? {
        val status = known ?: try { probe() } catch (_: Exception) { -1 }
        if (status == 0 || status == UNSUPPORTED) known = status
        return when (status) {
            0 -> null
            UNSUPPORTED -> UNSUPPORTED_MESSAGE
            else -> "无法检查本机进程追踪能力，请重试"
        }
    }

    fun requireAvailable() {
        inspect()?.let { error(it) }
    }

    companion object {
        private const val UNSUPPORTED = 78
        private const val UNSUPPORTED_MESSAGE = "此设备不允许追踪本机子进程，无法安全管理运行环境。可连接电脑使用"

        fun checkNative(library: String): Int {
            val file = File(library, "libsupervisor.so")
            val child = ProcessBuilder(file.absolutePath, "--probe-tracking")
                .apply { environment().clear() }.redirectErrorStream(true).start()
            try {
                child.outputStream.close()
                if (!child.waitFor(3, TimeUnit.SECONDS)) return -1
                return child.exitValue()
            } finally {
                if (child.isAlive) child.destroyForcibly()
                child.inputStream.close()
                child.errorStream.close()
            }
        }
    }
}
