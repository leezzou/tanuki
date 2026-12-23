package com.tanuki.chat

import com.tanuki.web.DshTransport
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** 渠道只按预设协议探测，拒绝重定向，返回值仅保留模型标识。 */
internal object ModelChannel {
    val defaults = mapOf(
        "openai" to "https://api.openai.com/v1", "anthropic" to "https://api.anthropic.com",
        "google" to "https://generativelanguage.googleapis.com", "deepseek" to "https://api.deepseek.com/v1",
        "openrouter" to "https://openrouter.ai/api/v1", "groq" to "https://api.groq.com/openai/v1",
        "mistral" to "https://api.mistral.ai/v1"
    )
    // Anthropic 和 Gemini 的推理客户端会追加版本；拉取目录时由本机负责追加。
    // OpenAI 兼容地址可以是任意路径，保留用户指定的版本与反向代理前缀。
    private val versions = mapOf("anthropic" to "/v1", "google" to "/v1beta")
    private fun serviceRoot(profile: JSONObject): String {
        val provider = profile.getString("provider")
        val base = checkedServiceUrl(profile.optString("baseUrl").ifEmpty { defaults.getValue(provider) })
        val version = versions[provider] ?: return base
        return if (URI(base).rawPath.endsWith(version)) base.removeSuffix(version) else base
    }

    fun models(profile: JSONObject): List<String> {
        val provider = profile.getString("provider")
        val catalog = serviceRoot(profile) + versions[provider].orEmpty() + "/models"
        val connection = URL(catalog).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8000
            connection.readTimeout = 12000
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            val key = profile.optString("apiKey")
            if (key.isNotBlank()) when (provider) {
                "google" -> connection.setRequestProperty("x-goog-api-key", key)
                "anthropic" -> {
                    connection.setRequestProperty("x-api-key", key)
                    connection.setRequestProperty("anthropic-version", "2023-06-01")
                }
                else -> connection.setRequestProperty("Authorization", "Bearer $key")
            }
            check(connection.responseCode == 200)
            val buffer = ByteArrayOutputStream()
            connection.inputStream.use { stream ->
                val block = ByteArray(8192)
                while (true) {
                    val size = stream.read(block)
                    if (size == -1) break
                    require(buffer.size() + size <= 2 * 1024 * 1024)
                    buffer.write(block, 0, size)
                }
            }
            val text = buffer.toString("UTF-8")
            checkDepth(text)
            val root = JSONObject(text)
            val rows = root.optJSONArray("data") ?: root.getJSONArray("models")
            return rows.objects().map { it.optString("id").ifEmpty { it.optString("name").removePrefix("models/") } }
                .filter { it.isNotBlank() && it.length <= 180 && it.none(Char::isISOControl) }
                // 自定义服务返回的标识会展示在界面并可另存，不接受凭据回显。
                .filterNot { it == key || key.length >= 8 && it.contains(key) }.distinct().take(1000)
        } finally { connection.disconnect() }
    }

    internal fun checkDepth(text: String) {
        var escaped = false
        var quoted = false
        var depth = 0
        for (ch in text) when {
            escaped -> escaped = false
            quoted && ch == '\\' -> escaped = true
            ch == '"' -> quoted = !quoted
            quoted -> Unit
            ch == '{' || ch == '[' -> require(++depth <= 48)
            ch == '}' || ch == ']' -> require(--depth >= 0)
            ch == '\'' || ch == '/' || ch == '#' -> error("模型目录格式错误")
        }
        require(depth == 0 && !quoted)
    }
    /** 每个豆芽渠道独享配置项，避免覆盖用户手工添加的同名供应商。 */
    suspend fun applyDsh(transport: DshTransport, profile: JSONObject, session: String?, remove: Boolean) {
        val route = "douya-" + profile.getString("id")
        val ref = route.uppercase().replace('-', '_') + "_API_KEY"
        val provider = profile.getString("provider")
        val model = profile.getString("model")
        val action = JSONObject().put("path", JSONArray(listOf("providers", route)))
        if (remove) action.put("op", "unset") else {
            require(provider != "google" && !session.isNullOrBlank())
            require(profile.optBoolean("noAuth") || profile.optString("apiKey").isNotBlank())
            val api = if (provider == "anthropic") "anthropic-messages" else "openai-completions"
            val settings = JSONObject().put("api", api).put("apiKeyEnv", ref)
                .put("displayName", profile.getString("name"))
                .put("baseURL", serviceRoot(profile))
                .put("models", JSONArray().put(JSONObject().put("id", model)))
            action.put("op", "set").put("value", settings)
        }
        // 先解除旧凭据再变更地址，禁止把旧 Key 发送到修改后的地址。
        val reference = JSONObject().put("ref", ref)
        val refs = transport.call("credentials/describe", JSONObject().put("refs", JSONArray().put(ref))) as JSONObject
        if (refs.optJSONObject(ref)?.optBoolean("configured") == true || refs.optJSONObject(ref)?.optBoolean("set") == true) {
            transport.call("credentials/unset", reference)
        }
        transport.call("settings/mutate", JSONObject().put("ns", "llm-pi-ai").put("ops", JSONArray().put(action)))
        if (!remove) {
            val key = if (profile.optBoolean("noAuth")) "douya-local" else profile.getString("apiKey")
            transport.call("credentials/set", reference.put("value", key))
            transport.call("session/selectModel", JSONObject().put("request", JSONObject()
                .put("sessionId", session).put("provider", route).put("model", model)))
        }
    }
}
