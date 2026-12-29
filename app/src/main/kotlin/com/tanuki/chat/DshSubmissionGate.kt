// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.web.DshChatSource
import com.tanuki.web.DshTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class DshSubmissionConflict(message: String) : IllegalStateException(message)

/** DSH 还不能证明目录与协作成员互相独立。主线程串行核对两侧的启动，网络仍由原客户端负责。 */
internal class DshSubmissionGate(
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val teamActive: () -> Boolean,
) {
    private var sending = 0

    fun checkAvailable() {
        if (teamActive()) throw DshSubmissionConflict("协作正在使用工作区，请在协作结束后发送")
    }

    fun checkTeamStart() {
        if (sending != 0) throw DshSubmissionConflict("DSH 正在提交请求，请稍后再开始协作")
    }

    private suspend fun <R> submit(block: suspend () -> R): R = withContext(dispatcher) {
        checkAvailable()
        sending++
        try { block() } finally { sending-- }
    }

    fun <T> bind(source: T) where T : DshTransport, T : DshChatSource = Client(this, source, source)

    internal class Client(
        private val gate: DshSubmissionGate, private val transport: DshTransport, private val source: DshChatSource,
    ) : DshTransport by transport, DshChatSource by source {
        override fun reset() = source.reset()
        override fun live(sessionId: String) = source.live(sessionId)

        // 语音和历史重试走原生发送接口，沿用控制器的失败回滚和草稿恢复。
        override suspend fun send(sessionId: String, text: String): Result<Unit> = try {
            gate.submit { source.send(sessionId, text) }
        } catch (conflict: DshSubmissionConflict) {
            Result.failure(conflict)
        }

        // 在附件编码、模型核对和子会话归属核对之后再检查。停止、审批、问答和清理分支队列照常执行。
        override suspend fun call(method: String, args: JSONObject): Any? = when (method) {
            "session/prompt", "commands/execute", "subagents/prompt", "session/fork" ->
                gate.submit { transport.call(method, args) }
            else -> transport.call(method, args)
        }
    }
}
