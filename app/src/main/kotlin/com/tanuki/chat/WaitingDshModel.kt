package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import org.json.JSONObject

/** 没有使用权的名称不作为「当前模型」发往界面。限制原因和请求失败分开处理。 */
internal enum class DshModelStatus(val label: String) {
    READY(""), PAUSED("渠道已暂停"), HIDDEN("未向 DSH 开放"), UNAVAILABLE("模型不可用"),
    UNSELECTED("请选择模型"), SYNCING("等待同步 DSH");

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

/** 只记住用户明确选择的渠道和模型。首次出现对话后，重试必须留在那条对话。 */
internal data class WaitingDshModel(val id: String, val model: String, val owner: String = "") {
    fun status(row: JSONObject?) = DshModelStatus.of(row?.takeIf { it.optString("id") == id }, model)
}

/** 使用账号已有的加密存储，在 agentStorageIo 串行调用。记录不复制账号凭据。 */
internal class WaitingDshModels(private val vault: SecretVault) {
    private val key = "waiting_dsh_model"

    private fun read(): WaitingDshModel? = vault.get(key)?.let {
        val data = JSONObject(it)
        WaitingDshModel(data.getString("id"), data.getString("model"), data.optString("owner"))
    }

    private fun save(choice: WaitingDshModel) {
        vault.put(key, JSONObject().put("id", choice.id).put("model", choice.model)
            .put("owner", choice.owner).toString())
    }

    fun remember(id: String, model: String) {
        require(id.isNotBlank() && model.isNotBlank())
        save(WaitingDshModel(id, model))
    }

    fun importIfEmpty(id: String, model: String) {
        if (read() == null) remember(id, model)
    }

    fun forSession(session: String?): WaitingDshModel? {
        val choice = read() ?: return null
        return when {
            choice.owner.isNotEmpty() -> choice.takeIf { it.owner == session }
            session.isNullOrBlank() -> choice
            else -> choice.copy(owner = session).also(::save)
        }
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
