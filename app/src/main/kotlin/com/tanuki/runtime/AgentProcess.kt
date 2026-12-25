package com.tanuki.runtime

import java.io.InputStream

internal object AgentProcess {
    fun checked(program: List<String>): List<String> {
        val args = program.toList()
        require(AgentProgram.entries.any { it.argv == args }) { "不支持此 Agent 启动参数" }
        return args
    }

    /** 只有原生 supervisor 发出的第一行可以参与身份校验。即使遇到无限长的行也只用固定缓冲区。 */
    fun drain(stream: InputStream, observe: (String) -> Unit) = drain(stream, false, observe)

    fun drain(stream: InputStream, root: Boolean, observe: (String) -> Unit) {
        stream.buffered().use { input ->
            val buffer = ByteArray(8192)
            var length = 0
            var first = true
            while (length < 256) {
                val value = input.read()
                if (value < 0) return
                if (value == '\n'.code) {
                    val line = String(buffer, 0, length, Charsets.US_ASCII)
                    if (!first) {
                        if (line.startsWith("DOUYA_ROOT_V1 ")) observe(line)
                        break
                    }
                    if (!line.startsWith("TANUKI_IDENTITY ")) break
                    observe(line)
                    if (!root) break
                    first = false
                    length = 0
                    continue
                }
                buffer[length++] = value.toByte()
            }
            while (input.read(buffer) >= 0) {
                // 不解析或存储适配器诊断，避免阻塞管道和泄露内容。
            }
        }
    }
}
