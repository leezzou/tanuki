package com.tanuki.chat

import java.net.URI
import org.json.JSONObject

/** 选择列表只含展示字段，不返回密钥、授权头或聊天配置。只允许同一已保存的 HTTPS 服务升级到 WSS。 */
internal fun realtimeOption(row: Frame): Frame? {
    if (row["enabled"] == false || row["available"] == false) return null
    if (row["provider"] !in listOf("openai", "magpie")) return null
    val revision = (row["revision"] as? String)?.takeIf { it.isNotBlank() } ?: return null
    val edit = (row["editRevision"] as? String)?.takeIf { it.isNotBlank() } ?: revision
    val noAuth = row["noAuth"] == true
    val custom = (row["baseUrl"] as? String).orEmpty()
    if (noAuth && custom.isBlank() || !noAuth && row["hasKey"] != true) return null
    if (row["provider"] == "magpie" && custom.isBlank()) return null
    val base = if (custom.isEmpty()) "https://api.openai.com/v1" else custom
    val uri = runCatching { URI(checkedServiceUrl(base)) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.host == null || uri.rawAuthority.endsWith(':')) return null
    val path = uri.rawPath
    if (!Regex("(/[a-zA-Z0-9._~-]+)*").matches(path) || path.split('/').any { it == "." || it == ".." }) return null
    return mapOf("id" to row["id"], "name" to row["name"], "noAuth" to noAuth,
        "revision" to revision, "editRevision" to edit,
        "endpoint" to "wss://${uri.rawAuthority}$path/realtime")
}

internal class RealtimeSelection private constructor(val id: String, val model: String, private val choice: Frame) {
    val revision get() = choice.getValue("revision") as String

    companion object {
        private val validModel = Regex("[a-zA-Z0-9][a-zA-Z0-9_./:+@-]{0,127}")
        fun read(args: Frame): RealtimeSelection {
            val id = args["id"] as String
            val model = args["model"] as String
            require(id.length in 1..64 && model.matches(validModel))
            for (field in listOf("revision", "editRevision")) {
                val value = args[field] as? String
                require(!value.isNullOrBlank() && value.length <= 128)
            }
            return RealtimeSelection(id, model, args - "model")
        }
    }

    /** 麦克风授权可能迟到。原地址更换密钥或暂停后恢复，也必须重新选择。 */
    fun authorize(profile: JSONObject): RealtimeCredentials {
        require(ChannelAccess.enabled(profile) && ChannelAccess.available(profile))
        val key = profile.optString("apiKey").takeIf { !profile.isNull("apiKey") }.orEmpty()
        val actual = realtimeOption(mapOf(
            "id" to profile.getString("id"), "name" to profile.getString("name"),
            "revision" to profile.getString("revision"), "editRevision" to ChannelAccess.editRevision(profile),
            "provider" to profile.getString("provider"), "baseUrl" to profile.optString("baseUrl"),
            "noAuth" to profile.optBoolean("noAuth"), "hasKey" to key.isNotEmpty()
        ))
        require(choice == actual && (key.isEmpty() == (choice["noAuth"] == true)))
        require(key.length <= 4096 && key.all { it.code in 33..126 })
        return RealtimeCredentials(URI(choice.getValue("endpoint") as String), model, key)
    }
}

// 不使用 data class，避免自动生成包含凭据的字符串表示。
internal class RealtimeCredentials(val target: URI, val model: String, val key: String)
