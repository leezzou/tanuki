package com.tanuki.chat

import com.tanuki.web.DshModelSelection
import com.tanuki.web.DshTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/** 只保存核验所需的身份。序号为空表示选模已发起但尚无可靠回执，不能重试或使用原模型。 */
internal data class DshModelAck(
    val session: String, val selection: DshModelSelection, val id: String?, val revision: String?,
    val attempt: String = UUID.randomUUID().toString(), val sequence: Long? = null
) {
    init {
        require(session.isNotBlank() && selection.provider.isNotBlank() && selection.model.isNotBlank())
        require((id == null && revision == null) || (!id.isNullOrBlank() && !revision.isNullOrBlank()))
        require(attempt.isNotBlank() && (sequence == null || sequence >= 0))
    }

    // 账号移除后，即使 DSH 主机仍宣告同名提供商，也不能降为无绑定的主机模型。
    fun authorize(store: AccountProfiles, syncing: String? = null) {
        if (id == null) {
            if (selection.provider.startsWith("douya-") ||
                selection.provider == ChannelAccess.DEEPSEEK && store.findAccount(selection.provider) != null)
                throw DshSelectionChanged()
            return
        }
        val row = store.find(id) ?: throw DshSelectionChanged()
        if (!row.matchesChannelRevision(id, revision) || row.dshRoute() != selection.provider ||
            (!row.optBoolean("account") && (!row.optBoolean("linked") ||
                !row.optBoolean("noAuth") && row.optString("apiKey").isBlank()))) throw DshSelectionChanged()
        when (DshModelStatus.of(row, selection.model)) {
            DshModelStatus.READY -> Unit
            DshModelStatus.SYNCING -> if (syncing.isNullOrBlank() || row.opt("scopeRevision") != syncing)
                throw DshSelectionChanged()
            else -> throw DshSelectionChanged()
        }
    }
}

internal fun JSONObject.dshRoute(): String =
    if (optBoolean("account") && !isHosted()) getString("provider") else "douya-" + getString("id")

internal data class DshModelProjection(
    val session: String, val selection: DshModelSelection, val sequence: Long, val permission: String
)

// DSH 的两个调用均通过 request.sessionId 定位会话，通常不回显编号。若有回显也必须匹配。
// 协议标识必须是精确字符串，不接受截断、强制类型转换或名称别名。
private fun Any?.forSession(session: String): JSONObject =
    (this as? JSONObject)?.takeIf { !it.has("sessionId") || it.opt("sessionId") == session }
        ?: throw DshSelectionChanged()

private fun Any?.matchesSelection(session: String, expected: DshModelSelection) {
    val actual = forSession(session)
    if (actual.opt("provider") != expected.provider || actual.opt("model") != expected.model ||
        !expected.reasoningEffort.isNullOrBlank() && actual.opt("reasoningEffort") != expected.reasoningEffort)
        throw DshSelectionChanged()
}

internal suspend fun DshTransport.selectAndConfirm(
    session: String, choice: DshModelSelection, verify: suspend () -> Unit = {}
): DshModelProjection {
    require(session.isNotBlank() && choice.provider.isNotBlank() && choice.model.isNotBlank())
    val request = JSONObject().put("sessionId", session).put("provider", choice.provider).put("model", choice.model)
    choice.reasoningEffort?.takeIf { it.isNotBlank() }?.let { request.put("reasoningEffort", it) }
    verify()
    val reply = call("session/selectModel", JSONObject().put("request", request)).forSession(session)
    reply.opt("selected").matchesSelection(session, choice)
    return confirmNext(session, choice, 0, verify)
}

// 只有带序号的实时投影 next 能说明下轮实际选择。历史 lastUsed、迁移缓存和全局默认均不能替代。
internal suspend fun DshTransport.confirmNext(
    session: String, choice: DshModelSelection, minimum: Long, verify: suspend () -> Unit
): DshModelProjection = readNext(session, choice, minimum, verify)

private suspend fun DshTransport.readNext(
    session: String, expected: DshModelSelection?, minimum: Long, verify: suspend () -> Unit
): DshModelProjection {
    verify()
    val snapshot = call("session/projections", JSONObject().put("request", JSONObject().put("sessionId", session)))
        .forSession(session)
    val seq = snapshot.opt("asOfSeq")
    if (snapshot.opt("kind") != "sequenced" || (seq !is Int && seq !is Long) || (seq as Number).toLong() < minimum)
        throw DshSelectionChanged()
    val selection = snapshot.opt("values").forSession(session).opt("modelSelection").forSession(session)
    val next = selection.opt("next").forSession(session)
    fun identifier(field: String) = (next.opt(field) as? String)
        ?.takeIf { it.isNotBlank() && it == it.trim() && it.none(Char::isISOControl) } ?: throw DshSelectionChanged()
    val choice = expected ?: DshModelSelection(identifier("provider"), identifier("model"))
    next.matchesSelection(session, choice)
    verify()
    return DshModelProjection(session, choice, seq.toLong(), SessionPermissions.current(snapshot))
}

// 团队消息不得认领尚未分配的预选。已应用的预选仍归主对话，团队页只复核，不消费。
private fun AccountProfiles.teamReceipt(session: String): DshModelAck? {
    val pick = waiting.receipt(session)
    if (pick != null && pick.sequence == null) throw DshSelectionChanged()
    waiting.inspect(session)?.let { pending ->
        if (pending.owner != session || pick == null || pending.id != pick.id ||
            pending.revision != pick.revision || pending.model != pick.selection.model) throw DshSelectionChanged()
    }
    return pick
}

/** 主助手与可续聊成员可能使用不同模型。核对各自的真实下一轮，并在投递前一起复查授权。 */
internal suspend fun DshTransport.submitLocalTeam(
    profiles: AccountProfiles, parent: String, child: String?, current: () -> Boolean, submit: suspend () -> Unit
): Boolean {
    fun verify() { if (!current()) throw DshSelectionChanged() }
    try {
        verify()
        val sessions = listOfNotNull(parent, child)
        val picks = withContext(agentStorageIo) { sessions.associateWith(profiles::teamReceipt) }
        val projections = sessions.map { session ->
            val pick = picks.getValue(session)
            readNext(session, pick?.selection, pick?.sequence ?: 0, ::verify)
        }
        // 成员保留创建时的渠道。主助手换渠道后，旧成员的授权不能当成本次同意。
        if (child != null && projections.first().selection.provider != projections.last().selection.provider)
            throw DshSelectionChanged()
        withContext(agentStorageIo) {
            for ((session, choice) in projections) {
                val pick = profiles.teamReceipt(session)
                if (pick != picks.getValue(session)) throw DshSelectionChanged()
                val checked = pick ?: run {
                    val account = when {
                        choice.provider.startsWith("douya-") -> profiles.find(choice.provider.removePrefix("douya-"))
                        choice.provider == ChannelAccess.DEEPSEEK -> profiles.findAccount(choice.provider)
                        else -> null
                    }
                    DshModelAck(session, choice, account?.getString("id"), account?.getString("revision"))
                }
                checked.authorize(profiles)
            }
        }
        verify()
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { return false }
    // 投递本身失败不能报成渠道问题，也不能自动重发。
    submit()
    return true
}

/** 所有调用由工作台的 mutations 串行化。只有首次授权发送才解除固定，不在刷新时重复选模。 */
internal class DshModelVerifier(
    private val profiles: AccountProfiles, private val transport: DshTransport,
    private val current: (String) -> Boolean
) {
    private fun checkSession(pick: DshModelAck) {
        if (!current(pick.session)) throw DshSelectionChanged()
    }

    suspend fun select(
        pick: DshModelAck, syncing: String? = null, apply: suspend (suspend () -> Unit) -> DshModelProjection
    ): DshModelProjection {
        checkSession(pick)
        withContext(agentStorageIo) {
            pick.authorize(profiles, syncing)
            profiles.waiting.begin(pick)
        }
        val snapshot = apply {
            checkSession(pick)
            withContext(agentStorageIo) { pick.authorize(profiles, syncing) }
            checkSession(pick)
        }
        checkSession(pick)
        if (snapshot.session != pick.session || snapshot.selection != pick.selection) throw DshSelectionChanged()
        withContext(agentStorageIo) {
            pick.authorize(profiles)
            profiles.waiting.confirm(pick, snapshot.sequence)
        }
        checkSession(pick)
        return snapshot
    }

    suspend fun verify(pick: DshModelAck, sending: Boolean): DshModelProjection {
        val minimum = pick.sequence ?: throw DshSelectionChanged()
        val snapshot = transport.confirmNext(pick.session, pick.selection, minimum) { checkSession(pick) }
        var consumed = false
        try {
            withContext(agentStorageIo) {
                if (profiles.waiting.receipt(pick.session) != pick) throw DshSelectionChanged()
                pick.authorize(profiles)
                if (sending) {
                    profiles.waiting.consume(pick)
                    consumed = true
                }
            }
            checkSession(pick)
            return snapshot
        } catch (failure: Exception) {
            // 取消或切会话可能发生在存储返回主线程的间隙。保留原确认，稍后只读复核。
            if (consumed) withContext(NonCancellable + agentStorageIo) { profiles.waiting.retain(pick) }
            throw failure
        }
    }
}
