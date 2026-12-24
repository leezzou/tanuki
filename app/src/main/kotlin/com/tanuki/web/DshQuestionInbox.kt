package com.tanuki.web

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class OpenQuestion(
    val request: DshUserRequest,
    val key: String = UUID.randomUUID().toString(),
    val sending: Boolean = false,
    val error: String = "",
) {
    fun view() = mapOf("key" to key, "items" to request.view(), "sending" to sending,
        "error" to error, "continued" to request.continued, "timed" to request.timed)
}

internal data class QuestionList(
    val pending: List<OpenQuestion> = emptyList(),
    val revision: Long = 0L,
    val settled: SettledQuestions = SettledQuestions(),
)

internal typealias QuestionRpc = suspend (String, JSONObject) -> Any?

/**
 * 提问使用与审批相同的事件流，但没有自动批准或记忆规则。
 * 连接重建后由主机重新下发，新卡片拥有不同的本地标识。异步读写不跨连接复用。
 */
internal class DshQuestionInbox(private val io: CoroutineDispatcher = Dispatchers.IO) {
    private val data = MutableStateFlow(QuestionList())
    val state: StateFlow<QuestionList> = data
    private var connection: DshApprovalTransport? = null
    private var generation = -1
    private var readSerial = 0L

    @Synchronized
    fun open(token: Int, source: DshApprovalTransport) {
        if (token < generation || token == generation && connection === source) return
        generation = token
        connection = source
        readSerial++
        data.value = QuestionList(revision = data.value.revision + 1)
    }

    @Synchronized
    fun close(token: Int) {
        if (token < generation) return
        generation = token
        connection = null
        readSerial++
        data.value = QuestionList(revision = data.value.revision + 1)
    }

    @Synchronized
    fun offer(token: Int, request: DshUserRequest): Boolean {
        if (token != generation || connection == null || request.continued) return false
        val rows = state.value.pending
        if (rows.any { it.request.event == request.event && it.request == request }) return true
        val kept = rows.filterNot { it.request.event == request.event || (request.call != null &&
            it.request.call == request.call && it.request.session == request.session) }
        // 不抢占别的窗口，也不让畸形主机无限占用内存。
        if (kept.count { !it.request.continued } >= 32) return false
        data.value = data.value.copy(pending = kept + OpenQuestion(request))
        return true
    }

    @Synchronized
    fun remove(token: Int, event: String) {
        if (token != generation) return
        val prior = data.value
        val item = prior.pending.firstOrNull { it.request.event == event } ?: return
        readSerial++
        data.value = prior.copy(pending = prior.pending - item,
            revision = prior.revision + if (item.request.call != null) 1 else 0)
    }

    private suspend fun read(session: String, rpc: QuestionRpc): JSONObject {
        val request = JSONObject().put("request", JSONObject().put("sessionId", session))
        return rpc("session/projections", request) as JSONObject
    }

    suspend fun refresh(session: String, rpc: QuestionRpc) {
        if (!DshComposerProtocol.validSessionId(session)) return
        val serial = synchronized(this) {
            if (connection == null) return
            ++readSerial
        }
        val (pending, settled) = try {
            val snapshot = read(session, rpc)
            withContext(io) {
                DshUserQuestions.continued(session, snapshot) to SettledQuestions.from(session, snapshot)
            }
        }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { return }
        synchronized(this) {
            if (serial != readSerial) return
            val prior = data.value.pending
            val current = prior.filterNot { it.request.continued }
            val active = current.filter { it.request.session == session }.mapNotNull { it.request.call }.toSet()
            val late = pending.filterNot { it.call in active }.take(16).map { request ->
                prior.firstOrNull { it.request == request } ?: OpenQuestion(request)
            }
            data.value = data.value.copy(pending = current + late, settled = settled)
        }
    }

    /** 仅接受用户当前正在看的题目。请求未确认时保留可见警告，不自动重放。 */
    suspend fun reply(
        session: String, key: String, answers: List<*>, decline: Boolean, confirmed: Boolean,
        rpc: QuestionRpc, visible: () -> Boolean = { true },
    ) {
        check(visible())
        val (item, answer, source) = synchronized(this) {
            val row = data.value.pending.single { it.request.session == session && it.key == key }
            check(!row.sending)
            val source = checkNotNull(connection)
            val answer = row.request.answer(answers, decline, confirmed)
            readSerial++
            replace(key, row.copy(sending = true, error = ""))
            Triple(row, answer, source)
        }
        val request = item.request
        fun verify() = synchronized(this) {
            check(connection === source && data.value.pending.any { it.key == key && it.sending })
        }
        var sent = false
        var stale = false
        try {
            if (request.continued) {
                val active = DshUserQuestions.continued(session, read(session, rpc))
                stale = request !in active
                check(!stale && visible())
                verify()
                val args = JSONObject().put("agentId", session).put("callId", requireNotNull(request.call))
                    .put("answer", JSONObject().put("answers", requireNotNull(answer.answers)))
                val accepted = rpc("userQuestions/answer", args)
                stale = accepted == false
                check(accepted == true)
            } else {
                check(visible())
                withContext(io) {
                    verify()
                    source.answerQuestion(requireNotNull(request.event), answer).getOrThrow()
                }
            }
            sent = true
        } finally {
            synchronized(this) {
                if (connection === source && data.value.pending.any { it.key == key }) {
                    readSerial++
                    if (sent || stale) replace(key, null)
                    else replace(key, item.copy(error = "未收到确认，请先核对对话再重试"))
                    if (stale || sent && request.continued) {
                        data.value = data.value.copy(revision = data.value.revision + 1)
                    }
                }
            }
        }
    }

    private fun replace(key: String, item: OpenQuestion?) {
        data.value = data.value.copy(pending = data.value.pending.mapNotNull { if (it.key == key) item else it })
    }
}
