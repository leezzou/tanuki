package com.tanuki.chat

import com.tanuki.runtime.AgentPipe
import java.io.InputStream
import kotlinx.coroutines.*

internal const val CODEX_DEVICE_URL = "https://auth.openai.com/codex/device"

internal suspend fun authenticateCodex(open: suspend () -> AgentPipe, showCode: (String) -> Unit) =
    withContext(Dispatchers.IO) {
        val pipe = open()
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { pipe.close() }
        }
        try {
            readCodexLogin(pipe.input) { code -> withContext(Dispatchers.Main.immediate) { showCode(code) } }
        } catch (e: Exception) {
            // 主动取消或超时关闭管道时，阻塞读取可能先收到 EOF。保留原取消原因。
            currentCoroutineContext().ensureActive()
            throw e
        } finally { closer.cancel() }
    }

internal suspend fun readCodexLogin(input: InputStream, showCode: suspend (String) -> Unit) {
    val stream = input.buffered()
    fun line(): String {
        val text = StringBuilder()
        repeat(128) {
            val byte = stream.read()
            if (byte == 10) return text.toString()
            require(byte in 32..126)
            text.append(byte.toChar())
        }
        error("登录响应过长")
    }
    check(line() == "START" && line() == "INSTALLED")
    val result = line()
    if (result == "SUCCESS") return
    val prefix = "DEVICE $CODEX_DEVICE_URL "
    require(result.startsWith(prefix))
    val code = result.removePrefix(prefix)
    require(code.matches(Regex("[A-Z0-9-]{6,20}")))
    showCode(code)
    check(line() == "SUCCESS")
}
