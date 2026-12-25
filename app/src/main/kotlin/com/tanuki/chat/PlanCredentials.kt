package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import java.util.UUID
import org.json.JSONObject

internal const val PLAN_PROVIDER = "chatgpt"

internal fun validPlanId(value: String) = value.matches(Regex("plan-[a-f0-9]{32}"))

internal fun planProviderId(id: String): String {
    require(validPlanId(id))
    return "douya-$id"
}

internal fun planModels(result: JSONObject): Map<String, String> {
    val models = linkedMapOf<String, String>()
    for (entry in result.getJSONArray("models").objects()) {
        if (entry.optString("visibility") != "list") continue
        val slug = entry.optString("slug")
        if (!ChannelAccess.valid(slug)) continue
        val name = entry.optString("display_name").trim()
        models.putIfAbsent(
            slug,
            name.takeIf { it.length in 1..100 && it.none(Char::isISOControl) } ?: slug,
        )
        if (models.size == 1000) break
    }
    return models
}

/** 此类型不实现数据类的自动格式化，不将任何 OAuth 字段混入普通渠道记录。 */
internal class PlanRegistration private constructor(private val data: JSONObject) {
    val client
        get() = requireNotNull(data.opt("client_id") as? String)

    val subject
        get() = requireNotNull(data.opt("sub") as? String)

    val access
        get() = data.optString("access_token")

    val refresh
        get() = data.optString("refresh_token")

    val renewable
        get() =
            refresh.isNotBlank() &&
                access.isNotBlank() &&
                data.has("expires_at") &&
                PLAN_USE in data.optString("scope").split(' ')

    fun nearExpiry(now: Long) = data.optLong("expires_at") <= now + 90

    // 清退只留下原始注册标识。损坏的字段也不能阻止清除凭据，或被转换成有效身份。
    fun signedOut() =
        PlanRegistration(
            JSONObject().put("client_id", data.opt("client_id")).put("sub", data.opt("sub"))
        )

    constructor(
        client: String,
        subject: String,
    ) : this(JSONObject().put("client_id", client).put("sub", subject)) {
        require(validClientId(client) && subject.isNotBlank())
    }

    /** 刷新响应允许不带新续期凭据和权限字段。重新登录则必须重新取得授权。 */
    fun withTokens(response: JSONObject, now: Long, rotating: Boolean): PlanRegistration {
        require(!rotating || renewable)
        fun field(name: String): String =
            if (rotating && !response.has(name)) data.getString(name) else response.getString(name)
        val scope = field("scope")
        if (PLAN_USE !in scope.split(' ')) throw PlanPermissionMissing()
        require(response.optString("token_type", "Bearer").equals("Bearer", ignoreCase = true))
        val lifetime = response.getLong("expires_in")
        require(lifetime in 1..31_536_000L)
        val replacement = signedOut()
        replacement.data.put("scope", scope).put("expires_at", now + lifetime)
        for (name in listOf("access_token", "refresh_token")) {
            val token = if (name == "access_token") response.getString(name) else field(name)
            require(token.length in 1..65536 && token.all { it.code in 33..126 })
            replacement.data.put(name, token)
        }
        return replacement
    }

    fun renewalForm() =
        mapOf(
            "grant_type" to "refresh_token",
            "client_id" to client,
            "resource" to PLAN_API,
            "refresh_token" to refresh,
        )

    fun revokeForm() =
        mapOf("token" to refresh, "token_type_hint" to "refresh_token", "client_id" to client)

    fun write(vault: SecretVault, id: String) {
        require(validPlanId(id))
        vault.put("auth_$id", data.toString())
    }

    companion object {
        fun read(vault: SecretVault, id: String): PlanRegistration {
            require(validPlanId(id))
            return PlanRegistration(JSONObject(requireNotNull(vault.get("auth_$id"))))
        }

        fun hostId(vault: SecretVault): String =
            vault.get("plan_host_id")
                ?: "urn:uuid:${UUID.randomUUID()}".also { vault.put("plan_host_id", it) }
    }
}

internal class PlanPermissionMissing : Exception("未授权使用 ChatGPT 方案")

internal class PlanAccountMismatch : Exception("登录的账号或工作区不匹配，请选择原账号或另行添加")
