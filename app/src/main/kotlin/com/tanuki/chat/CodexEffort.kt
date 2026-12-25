package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import org.json.JSONObject

// 只有实际绑定官方 DeepSeek 渠道的本机 Codex 可以逐轮设置。不能用模型名推断代理的能力。
private val officialDeepSeek = Regex("""https://api\.deepseek\.com(?:/v1)?/?""")
internal fun ChannelBinding.canChooseEffort(row: JSONObject?): Boolean {
    if (agent != AgentProgram.CODEX || model !in setOf("deepseek-flash", "deepseek-v4-pro") ||
        row == null || issue(row).isNotEmpty() || !row.has("models")) return false
    if (account) return row.isDeepSeek() && row.optBoolean("signedIn")
    val endpoint = row.optString("baseUrl").ifEmpty { ModelChannel.defaults.getValue("deepseek") }
    return !row.optBoolean("account") && row.optString("provider") == "deepseek" &&
        !row.optBoolean("noAuth") && (row.opt("apiKey") as? String)?.isNotBlank() == true &&
        officialDeepSeek.matches(endpoint)
}
