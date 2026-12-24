package com.tanuki.chat

import org.json.JSONObject

/** 只切当前对话，预设和结果来自 DSH。禁止用本机默认值替代主机的实际权限。 */
internal class SessionPermissions(private val rpc: suspend (String, JSONObject) -> Any?) {
    companion object {
        private val known = setOf("read-only", "workspace-write", "auto", "danger-full-access")
        fun current(snapshot: JSONObject): String =
            (snapshot.optJSONObject("values")?.optJSONObject("permissions")?.opt("currentValue") as? String)
                ?.takeIf { it.isNotBlank() && it.length <= 64 }.orEmpty()
    }

    private suspend fun observe(session: String): String {
        require(session.isNotBlank())
        val args = JSONObject().put("request", JSONObject().put("sessionId", session))
        return current(rpc("session/projections", args) as JSONObject).also { check(it.isNotEmpty()) }
    }

    private suspend fun choices(): List<String> {
        val catalog = rpc("permissionPresets/catalog", JSONObject()) as JSONObject
        val options = catalog.getJSONArray("options")
        return buildList {
            for (index in 0 until options.length()) {
                val id = options.optJSONObject(index)?.opt("value") as? String ?: continue
                if (id in known && id !in this) add(id)
            }
        }
    }

    suspend fun read(session: String): Frame = mapOf("current" to observe(session), "choices" to choices())

    suspend fun select(session: String, previous: String, preset: String, confirmed: Boolean,
                       available: () -> Boolean): String {
        require(session.isNotBlank() && previous.isNotBlank() && previous != preset && preset in known)
        require(preset != "danger-full-access" || confirmed)
        check(available() && preset in choices() && observe(session) == previous && available())
        val request = JSONObject().put("sessionId", session).put("preset", preset)
        val applied = rpc("permissionPresets/set", JSONObject().put("request", request)) as JSONObject
        check(applied.opt("currentValue") == preset && available())
        return preset
    }
}
