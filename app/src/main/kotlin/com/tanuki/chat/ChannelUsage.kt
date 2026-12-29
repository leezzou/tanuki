// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import java.io.OutputStream

internal enum class UsageOutcome {
    SUCCESS, AUTH, FORBIDDEN, RATE_LIMIT, MODEL, UPSTREAM, NETWORK, PROTOCOL, INTERRUPTED, CANCELLED, REFUSAL,
}

/** 一个上游请求只产生一条记录。输入已包含缓存，输出已包含推理，明细不能再加一次。 */
internal data class ChannelUsage(
    val outcome: UsageOutcome,
    val httpStatus: Int?,
    val test: Boolean,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val totalTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val cachedTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
)

/**
 * 在手机上游返回正文的位置接入，不接收请求体、授权信息或本地状态行。
 * 先把原字节交给下游。观察器不做 I/O、不回调，不吞下游异常。最终由请求方在 finally 结算。
 */
internal class UsageCapture(private val sink: OutputStream, private val test: Boolean = false) : OutputStream() {
    private var begun = false
    private var ended = false
    private var invalid = false
    private var code: Int? = null
    private var wire: ChannelUsageWire? = null
    private val counts = ChannelUsagePackets()

    @Synchronized
    fun begin(protocol: String, status: Int, sse: Boolean) {
        if (ended) return
        if (begun) {
            invalid = true
            return
        }
        begun = true
        code = status.takeIf { it in 100..599 }
        if (status in 200..299) wire = ChannelUsageWire(protocol, sse, counts)
    }

    override fun write(b: Int) {
        sink.write(b)
        synchronized(this) { observe { byte(b.toByte()) } }
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        sink.write(b, off, len)
        synchronized(this) { observe { bytes(b, off, len) } }
    }

    override fun flush() = sink.flush()
    override fun close() = sink.close()

    private inline fun observe(action: ChannelUsageWire.() -> Unit) {
        if (ended || invalid) return
        try {
            wire?.action()
        } catch (_: Exception) {
            // 不留异常对象。解析器异常有时含原文，不能进入日志或被误作连接错误。
            invalid = true
            wire = null
        }
    }

    /** 只有第一次调用返回结果。status 用于上游在返回正文前直接报告的 HTTP 错误。 */
    @Synchronized
    fun finish(status: Int? = null, failed: Boolean = false, cancelled: Boolean = false): ChannelUsage? {
        if (ended) return null
        observe { end() }
        ended = true
        wire = null
        val http = status?.takeIf { it in 100..599 } ?: code
        val failure = counts.failure
        val outcome = when {
            cancelled -> UsageOutcome.CANCELLED
            http != null && http !in 200..299 -> usageHttpFailure(http)
            failure != null -> failure
            failed -> if (http == null) UsageOutcome.NETWORK else UsageOutcome.INTERRUPTED
            !begun || http == null || invalid -> UsageOutcome.PROTOCOL
            counts.complete -> UsageOutcome.SUCCESS
            else -> UsageOutcome.INTERRUPTED
        }
        return counts.result(outcome, http, test)
    }
}

internal fun usageHttpFailure(status: Int): UsageOutcome = when (status) {
    401 -> UsageOutcome.AUTH
    403 -> UsageOutcome.FORBIDDEN
    402, 429 -> UsageOutcome.RATE_LIMIT
    408 -> UsageOutcome.NETWORK
    in 400..499 -> UsageOutcome.MODEL
    in 500..599 -> UsageOutcome.UPSTREAM
    else -> UsageOutcome.PROTOCOL
}
