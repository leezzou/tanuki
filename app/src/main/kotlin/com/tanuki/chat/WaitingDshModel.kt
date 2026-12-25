package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import com.tanuki.web.DshModelSelection
import java.util.UUID
import org.json.JSONObject

/** 没有使用权的名称不作为「当前模型」发往界面。限制原因和请求失败分开处理。 */
internal enum class DshModelStatus(val label: String) {
    READY(""), PAUSED("渠道已暂停"), HIDDEN("未向 DSH 开放"), UNAVAILABLE("模型不可用"),
    UNSELECTED("请选择模型"), SYNCING("等待同步 DSH"), CHANGED("渠道已变更");

    fun frame(model: String, provider: String, checking: Boolean = false): Frame = mapOf(
        "checkingModel" to checking,
        "currentModel" to if (!checking && this == READY) model else "",
        "currentProvider" to if (!checking && this == READY) provider else "",
        "modelStatus" to if (checking) "" else label,
        // 等待同步的渠道仍须允许宿主在发送前重试同步。
        "modelBlocked" to (!checking && this != READY && this != SYNCING)
    )

    companion object {
        fun of(row: JSONObject?, model: String): DshModelStatus = when {
            row == null -> UNAVAILABLE
            !ChannelAccess.enabled(row) -> PAUSED
            !ChannelAccess.available(row) -> UNAVAILABLE
            row.has("models") && model !in ChannelAccess.catalog(row) -> UNAVAILABLE
            !ChannelAccess.allowed(row, ChannelAccess.DSH, model) -> HIDDEN
            row.has("scopeRevision") -> SYNCING
            else -> READY
        }
    }
}

/** 只比较连接版本。表单、默认模型和其他助手的权限编辑不应替换已同意的计费身份。 */
internal class DshSelectionChanged : IllegalArgumentException()

internal fun JSONObject?.matchesChannelRevision(id: String?, revision: String?): Boolean =
    this != null && !id.isNullOrBlank() && !revision.isNullOrBlank() &&
        opt("id") == id && opt("revision") == revision

/** 首次出现对话后，重试必须留在那条对话。缺失版本的旧预选仅保留归属，等待用户重新选择。 */
internal data class WaitingDshModel(
    val id: String, val model: String, val revision: String, val owner: String = ""
) {
    fun status(row: JSONObject?) = when {
        row == null || row.opt("id") != id -> DshModelStatus.UNAVAILABLE
        !row.matchesChannelRevision(id, revision) || !ChannelAccess.valid(model) -> DshModelStatus.CHANGED
        else -> DshModelStatus.of(row, model)
    }
}

/** 使用账号已有的加密存储，在 agentStorageIo 串行调用。记录不复制账号凭据。 */
internal class WaitingDshModels(private val vault: SecretVault) {
    private val key = "waiting_dsh_model"

    private fun read(): WaitingDshModel? = vault.get(key)?.let {
        val data = JSONObject(it)
        WaitingDshModel(data.getString("id"), (data.opt("model") as? String).orEmpty(),
            (data.opt("revision") as? String).orEmpty(), data.optString("owner"))
    }

    private fun save(choice: WaitingDshModel) {
        vault.put(key, JSONObject().put("id", choice.id).put("model", choice.model)
            .put("revision", choice.revision).put("owner", choice.owner).toString())
    }

    fun remember(id: String, model: String, revision: String) {
        require(id.isNotBlank() && ChannelAccess.valid(model) && revision.isNotBlank())
        save(WaitingDshModel(id, model, revision))
    }

    // 老版偏好只存渠道名。既不能猜用户当时的模型和凭据，也不能回退到主机默认模型。
    fun importUnverified(id: String) {
        if (id.isNotBlank() && read() == null) save(WaitingDshModel(id, "", ""))
    }

    // 仅更新编辑页关联的预选状态。查看不占用下一次对话的归属，也不触发同步。
    fun peek(id: String, session: String?): WaitingDshModel? =
        inspect(session)?.takeIf { it.id == id }

    /** 团队页只读，不接管尚未分配的预选，也不清空主会话的首发回执。 */
    fun inspect(session: String?): WaitingDshModel? =
        read()?.takeIf { it.owner.isEmpty() || it.owner == session }

    fun forSession(session: String?): WaitingDshModel? {
        val choice = read() ?: return null
        return when {
            choice.owner.isNotEmpty() -> choice.takeIf { it.owner == session }
            session.isNullOrBlank() -> choice
            else -> {
                // 用户离线时主动重选，首次绑定到这条会话后取代旧待核验记录。原预选仍在。
                vault.remove(ackKey(session))
                choice.copy(owner = session).also(::save)
            }
        }
    }

    // 多窗口可分别等待首发。文件名不暴露会话标识，解密后仍核对原会话和本次选模编号。
    private fun ackKey(session: String) = "dsh_selection_" + UUID.nameUUIDFromBytes(session.toByteArray())

    fun receipt(session: String): DshModelAck? = vault.get(ackKey(session))?.let {
        val data = JSONObject(it)
        if (data.opt("session") != session) throw DshSelectionChanged()
        DshModelAck(session, DshModelSelection(data.getString("provider"), data.getString("model"),
            data.opt("effort") as? String), data.opt("id") as? String, data.opt("revision") as? String,
            data.getString("attempt"), if (data.has("seq")) data.getLong("seq") else null)
    }

    private fun record(pick: DshModelAck) {
        val choice = pick.selection
        vault.put(ackKey(pick.session), JSONObject().put("session", pick.session).put("attempt", pick.attempt)
            .put("provider", choice.provider).put("model", choice.model).put("effort", choice.reasoningEffort)
            .put("id", pick.id).put("revision", pick.revision).put("seq", pick.sequence).toString())
        if (receipt(pick.session) != pick) throw DshSelectionChanged()
    }

    fun begin(pick: DshModelAck) {
        require(pick.sequence == null)
        forSession(pick.session)
        record(pick)
    }

    fun confirm(pick: DshModelAck, sequence: Long) {
        if (pick.sequence != null || receipt(pick.session) != pick) throw DshSelectionChanged()
        record(pick.copy(sequence = sequence))
        // 用户已明确选中另一模型时，不再保留被替代的预选。正常刷新仍须等到首发。
        val previous = read()?.takeIf { it.owner == pick.session } ?: return
        if (previous.id != pick.id || previous.revision != pick.revision || previous.model != pick.selection.model)
            drop(session = pick.session)
    }

    fun consume(pick: DshModelAck) {
        if (pick.sequence == null || receipt(pick.session) != pick) throw DshSelectionChanged()
        val previous = read()
        if (previous != null && previous.owner.isEmpty()) throw DshSelectionChanged()
        if (previous?.owner == pick.session) drop(session = pick.session)
        vault.remove(ackKey(pick.session))
    }

    fun retain(pick: DshModelAck) {
        if (receipt(pick.session) == null) record(pick)
    }

    // 移除整条渠道时可跨会话取消。手动切换模型只清除本会话待应用的选择。
    fun drop(id: String? = null, session: String? = null): Boolean {
        val entry = read() ?: return false
        if (id != null && entry.id != id) return false
        if (session != null && entry.owner.isNotEmpty() && session != entry.owner) return false
        vault.remove(key)
        return true
    }
}
