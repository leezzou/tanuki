package com.tanuki.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 每条本机显示连接独享，收发均在主线程。EventSink.success 只表示入队，不代表界面已处理。
 * 单包上限 16K 个 UTF-16 单元。一批最多 32K 或 8 包，尾包标号，等待 xterm 解析后再传下一批。
 * 这是本机显示流控，不参与 PTY 输入确认、DSH 协议或登录终端。
 */
internal class TerminalDisplay(private val timeoutMs: Long = 2500) {
    private var units = 0
    private var packets = 0
    private var sequence = 0L
    private var pending: CompletableDeferred<Unit>? = null

    suspend fun send(frame: Map<String, Any?>, publish: (Map<String, Any?>) -> Unit): Boolean {
        if (frame["type"] != "output") {
            publish(frame)
            return true
        }
        units += (frame["data"] as String).length
        packets++
        if (units <= 16 * 1024 && packets < 8) {
            publish(frame)
            return true
        }
        packets = 0
        units = 0
        val receipt = CompletableDeferred<Unit>()
        pending = receipt
        try {
            publish(frame + ("displaySequence" to ++sequence))
            return withTimeoutOrNull(timeoutMs) { receipt.await() } != null
        } finally {
            pending = null
        }
    }

    fun consumed(value: Long) {
        if (sequence == value) pending?.complete(Unit)
    }
}
