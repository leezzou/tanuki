package com.tanuki.chat

import com.tanuki.web.DshTransport
import com.tanuki.web.DshModelSelection
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

    // 仅处理新输入的地址。检查原始路径，不能把主机名当成版本或改写代理前缀。
    fun enteredBase(provider: String, base: String): String {
        val uri = URI(base)
        val path = uri.rawPath
        val official = defaults[provider]?.let(::URI)?.takeIf {
            uri.scheme == it.scheme && uri.host.equals(it.host, ignoreCase = true) && (uri.port == -1 || uri.port == 443)
        }
        // DeepSeek 的三个官方推理地址共用一个账号的 API Key，第三方同名路径不可合并。
        if (provider == "deepseek" && official != null &&
            path in setOf("/v1/responses", "/responses", "/anthropic", "/anthropic/v1/messages", "/models"))
            return checkedServiceUrl(base.removeSuffix(path) + official.rawPath)
        val suffix = when {
            path.endsWith("/v1/models") -> "/models"
            path.endsWith("/v1beta/models") && provider == "google" -> "/models"
            path.endsWith("/v1/messages") && provider in setOf("anthropic", "magpie") -> "/messages"
            path.endsWith("/v1/responses") && (provider == "magpie" || provider == "openai" && official != null) -> "/responses"
            path.endsWith("/chat/completions") && provider !in versions -> "/chat/completions"
            else -> ""
        }
        val root = base.removeSuffix(suffix)
        val prefix = path.removeSuffix(suffix)
        return checkedServiceUrl(when {
            provider == "magpie" && !prefix.endsWith("/v1") -> "$root/v1"
            prefix.isEmpty() && official != null && provider in setOf("openai", "openrouter", "groq", "mistral") ->
                root + official.rawPath
            else -> root
        })
    }

    // 用户常粘贴完整的目录地址或带 /v1 的代理前缀。旧地址和新地址采用同一个版本规则。
    fun googleRoot(base: String): String {
        val url = enteredBase("google", base)
        val path = URI(url).rawPath
        return when {
            path.endsWith("/v1") -> url.removeSuffix("/v1")
            path.endsWith("/v1beta") -> url.removeSuffix("/v1beta")
            else -> url
        }
    }

    private fun serviceRoot(profile: JSONObject): String {
        val provider = profile.getString("provider")
        val base = checkedServiceUrl(profile.optString("baseUrl").ifEmpty { defaults.getValue(provider) })
        if (provider == "google") return googleRoot(base)
        val version = versions[provider] ?: return base
        return if (URI(base).rawPath.endsWith(version)) base.removeSuffix(version) else base
    }

    fun catalogUrl(profile: JSONObject): String {
        val provider = profile.getString("provider")
        val root = serviceRoot(profile)
        // 第三方 Responses 专用地址须原样传给推理网关，只在获取目录时改成同版本的列表端点。
        val base = if (provider == "openai" && URI(root).rawPath.endsWith("/v1/responses"))
            root.removeSuffix("/responses") else root
        return base + versions[provider].orEmpty() + "/models"
    }

    suspend fun models(profile: JSONObject): List<String> = ModelCatalog().read(profile).models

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
    private val channelWrites = Mutex()

    // 只在本机连接上重放最新范围。旧回执不能抹掉较新的暂停或恢复操作。
    suspend fun syncPending(
        transport: DshTransport, profiles: AccountProfiles, id: String? = null, onApplied: () -> Unit = {}
    ) {
        val rows = withContext(agentStorageIo) { profiles.pendingScopes(id) }
        for (profile in rows) {
            try {
                syncScope(transport, profile)
                if (withContext(agentStorageIo) { profiles.scopeApplied(profile) }) onApplied()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 连接中断或 DSH 设置冲突时保留标记。失败渠道不影响其他渠道。
            }
        }
    }

    // 收窄范围时只同步供应商目录，不更改任一会话的选择。暂停期间移除 DSH 侧凭据。
    suspend fun syncScope(transport: DshTransport, profile: JSONObject) {
        val remove = !ChannelAccess.allowed(profile, ChannelAccess.DSH)
        val config = JSONObject(profile.toString())
        if (!remove) config.put("model", ChannelAccess.selected(profile, ChannelAccess.DSH))
        syncDsh(transport, config, null, remove)
    }

    suspend fun applyDsh(
        transport: DshTransport, profile: JSONObject, session: String?, remove: Boolean,
        verify: suspend () -> Unit = {}
    ): DshModelProjection? {
        require(remove || !session.isNullOrBlank())
        return syncDsh(transport, profile, session, remove, verify)
    }

    /** 所有会话共享同一个供应商目录。只改豆芽创建的条目，保留其他会话选择过的模型。 */
    private suspend fun syncDsh(
        transport: DshTransport, profile: JSONObject, session: String?, remove: Boolean,
        verify: suspend () -> Unit = {}
    ): DshModelProjection? =
        channelWrites.withLock {
            val route = "douya-" + profile.getString("id")
            val ref = route.uppercase().replace('-', '_') + "_API_KEY"
            val provider = profile.getString("provider")
            val model = profile.getString("model")
            if (!remove) {
                require(profile.optBoolean("noAuth") || profile.optString("apiKey").isNotBlank())
            }
            val ns = "llm-pi-ai"
            verify()
            val settings = transport.call("settings/describe", JSONObject()) as JSONObject
            check(settings.getBoolean("writable"))
            val view = settings.getJSONArray("namespaces").objects().single { it.optString("ns") == ns }
            fun providers(layer: String) = view.optJSONObject(layer)?.optJSONObject("providers")
            val existing = providers("user")?.optJSONObject(route)
            check(providers("base")?.has(route) != true)
            check(existing != null || providers("value")?.has(route) != true)
            if (existing != null) check(existing.getString("apiKeyEnv") == ref)

            val ops = JSONArray()
            fun edit(field: String? = null, value: Any? = null) {
                val path = JSONArray(listOf("providers", route))
                if (field != null) path.put(field)
                ops.put(JSONObject().put("path", path).put("op", if (value == null) "unset" else "set").put("value", value))
            }
            if (remove) {
                if (existing != null) edit()
            } else {
                val api = when (provider) {
                    "google" -> "google-generative-ai"
                    "anthropic" -> "anthropic-messages"
                    else -> "openai-completions"
                }
                val base = serviceRoot(profile) + if (provider == "google") "/v1beta" else ""
                val name = profile.getString("name")
                require(ChannelAccess.allowed(profile,ChannelAccess.DSH,model))
                val permitted = if (profile.has("models")) ChannelAccess.filter(profile,ChannelAccess.DSH) else listOf(model)
                val additions = permitted.map { JSONObject().put("id",it) }
                if (existing == null) {
                    edit(value = JSONObject().put("api", api).put("apiKeyEnv", ref).put("displayName", name)
                        .put("baseURL", base).put("models", JSONArray(additions)))
                } else {
                    // 若地址或协议在 DSH 侧另被修改，不能向它写入本机凭据。
                    check(existing.getString("api") == api && existing.getString("baseURL") == base)
                    val existingModels = existing.getJSONArray("models").objects()
                    val kept = if (profile.has("models")) existingModels.filter { it.optString("id") in permitted } else existingModels
                    val ids = kept.map { it.optString("id") }.toSet()
                    edit("models", JSONArray(kept + additions.filterNot { it.optString("id") in ids }))
                    if (existing.optString("displayName") != name) edit("displayName", name)
                }
            }
            // 跨窗口串行化并校验宿主版本。更新冲突时保留旧凭据，禁止先置空再改写。
            if (ops.length() > 0) {
                verify()
                transport.call("settings/mutate", JSONObject().put("ns", ns)
                    .put("expectedRevision", view.getLong("revision")).put("ops", ops))
            }
            val reference = JSONObject().put("ref", ref)
            if (remove) {
                val refs = transport.call("credentials/describe", JSONObject().put("refs", JSONArray().put(ref))) as JSONObject
                if (refs.getJSONObject(ref).getBoolean("configured")) transport.call("credentials/unset", reference)
            } else {
                val key = if (profile.optBoolean("noAuth")) "douya-local" else profile.getString("apiKey")
                verify()
                transport.call("credentials/set", reference.put("value", key))
                if (session != null) return@withLock transport.selectAndConfirm(session,
                    DshModelSelection(route, model), verify)
            }
            null
        }
}
