// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import java.io.OutputStream
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 每次只跟随本次推理协程，传输层只报告开始写出和响应码，不交出请求、凭据或错误文本。 */
internal class UsageDispatch : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<UsageDispatch>
    var sent = false
    var status: Int? = null
}

internal suspend fun AccountProfiles.streamMeasuredKey(
    choice: PlanSelection, row: JSONObject, wire: MagpieCodec.Wire,
    started: (Int, Boolean) -> Unit, output: OutputStream
) = measureInference(choice, wire.protocol, output, output as? ProbeReply) { begin, body ->
    KeyTransport.stream(row, choice.model, wire.protocol, wire.stream, wire.bytes, { code, events ->
        begin(code, events)
        started(code, events)
    }, body)
}

/** 两种托管账号的发送接口都要求上游返回 SSE，非 200 或协议不符在 started 前结束。 */
internal suspend fun AccountProfiles.streamMeasuredHosted(
    choice: PlanSelection, protocol: String, started: () -> Unit, output: OutputStream,
    probe: ProbeReply? = output as? ProbeReply, stream: suspend (() -> Unit, OutputStream) -> Unit
) = measureInference(choice, protocol, output, probe) { begin, body ->
    stream({ begin(200, true); started() }, body)
}

private suspend fun AccountProfiles.measureInference(
    choice: PlanSelection, protocol: String, output: OutputStream, probe: ProbeReply?,
    send: suspend ((Int, Boolean) -> Unit, OutputStream) -> Unit
) {
    val request = UsageDispatch()
    val capture = UsageCapture(output, test = probe != null)
    var events = false
    var failure: Exception? = null
    try {
        withContext(request) {
            send({ code, sse ->
                request.status = code
                events = sse
                capture.begin(protocol, code, sse)
            }, capture)
        }
    } catch (error: Exception) {
        failure = error
        throw error
    } finally {
        // 只有实际发送的推理才入账。账号登录、续期、列表和本地校验均不经过发送标记。
        val status = request.status ?: (failure as? PlanApiFailure)?.status
        if (request.sent || status != null) try {
            val cause = try {
                currentCoroutineContext().ensureActive()
                failure
            } catch (cancelled: CancellationException) {
                cancelled
            }
            val cancelled = cause is CancellationException && cause !is TimeoutCancellationException
            val usage = capture.finish(status, failed = cause != null, cancelled = cancelled)
            if (usage != null) {
                val result = when {
                    cancelled -> usage
                    // 保留实际 HTTP 200。账号客户端用 502 包装了非 SSE 响应，不能误报上游宕机。
                    cause is KeyTransport.NonModelContent || cause is PlanApiFailure && status == 200 ->
                        usage.copy(outcome = UsageOutcome.PROTOCOL)
                    cause is PlanApiFailure && cause.limited -> usage.copy(outcome = UsageOutcome.RATE_LIMIT)
                    probe != null && usage.outcome == UsageOutcome.SUCCESS ->
                        usage.copy(outcome = probe.testOutcome(protocol, events))
                    else -> usage
                }
                if (result.outcome == UsageOutcome.REFUSAL) probe?.markRefused()
                recordUsage(choice.id, choice.revision, choice.model, choice.agent, result)
            }
        } catch (_: Exception) {
            // 统计失败不得改变原响应、覆盖原异常或触发重试。
        }
    }
}

// 工具调用没有文字仍可正常完成对话，但不满足渠道测试的成功标准。
private fun ProbeReply.testOutcome(protocol: String, events: Boolean): UsageOutcome = when (
    try { check(protocol, events) } catch (_: Exception) { ProbeReply.State.INVALID }
) {
    ProbeReply.State.OK -> UsageOutcome.SUCCESS
    ProbeReply.State.EMPTY, ProbeReply.State.FORMAT -> UsageOutcome.MODEL
    ProbeReply.State.REFUSAL -> UsageOutcome.REFUSAL
    ProbeReply.State.DENIED -> UsageOutcome.FORBIDDEN
    ProbeReply.State.AUTH -> UsageOutcome.AUTH
    ProbeReply.State.LIMIT -> UsageOutcome.RATE_LIMIT
    ProbeReply.State.BUSY -> UsageOutcome.UPSTREAM
    ProbeReply.State.ERROR -> UsageOutcome.INTERRUPTED
    ProbeReply.State.INVALID -> UsageOutcome.PROTOCOL
}
