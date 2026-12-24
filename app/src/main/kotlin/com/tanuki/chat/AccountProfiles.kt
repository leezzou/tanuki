package com.tanuki.chat

import android.content.Context
import android.util.AtomicFile
import com.tanuki.runtime.*
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.UUID

/** 单进程串行化所有记录的读写，避免旋转或切换主机时旧页面的写入覆盖新记录。 */
internal val agentStorageIo = Dispatchers.IO.limitedParallelism(1)

internal class AgentFiles(context: Context) : KeyValueStore {
    private val root = File(context.noBackupFilesDir, "cli-private")
    private fun file(key: String): AtomicFile {
        require(key.matches(Regex("[a-z0-9_-]{1,160}")))
        return AtomicFile(File(root, key))
    }
    override fun getString(key: String): String? {
        val f = file(key)
        return if (f.baseFile.exists()) f.readFully().toString(Charsets.UTF_8) else null
    }
    override fun putString(key: String, value: String) {
        val target = file(key)
        val stream = target.startWrite()
        try {
            stream.write(value.toByteArray())
            target.finishWrite(stream)
        } catch (e: Throwable) { target.failWrite(stream); throw e }
    }
    override fun remove(key: String) = file(key).delete()
    override fun clear() = error("请逐条删除")
    fun names(prefix: String) = root.listFiles().orEmpty().filter { it.name.startsWith(prefix) && '.' !in it.name }
        .sortedByDescending { it.lastModified() }.map { it.name }
}

internal fun checkedServiceUrl(value: String): String {
    val uri = URI(value)
    require(value.length <= 512 && uri.host != null && uri.rawUserInfo == null && uri.rawQuery == null &&
        uri.rawFragment == null && uri.port in -1..65535 && uri.port != 0)
    require(uri.scheme == "https" || uri.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1", "[::1]"))
    return value.trimEnd('/')
}

internal fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
internal fun JSONArray.strings() = (0 until length()).map { getString(it) }

/** 除显式同步至本机 DSH 外，配置只用于新建本机 CLI 进程。读回给界面的投影不含密钥。 */
internal class AccountProfiles(private val vault: SecretVault) {
    companion object {
        private val modelId = Regex("[a-zA-Z0-9][a-zA-Z0-9_:./+@-]{0,179}")
        val compatible = mapOf(
            "openai" to listOf("CODEX", "QWEN"), "anthropic" to listOf("CLAUDE"),
            "google" to listOf("GEMINI"), "deepseek" to emptyList(), "openrouter" to emptyList(),
            "groq" to emptyList(), "mistral" to emptyList(),
            "magpie" to listOf("CODEX", "CLAUDE", "GEMINI", "QWEN")
        ).mapValues { it.value + listOf("PI", "GOOSE", "OPENCODE", "CUSTOM") }

        // Google 将模型 ID 拼入路径。拒绝路径跳转，但保留供应商、模型和版本间的斜线。
        private fun validModel(model: String) = model.matches(modelId) &&
            model.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }
    private fun records() = JSONArray(vault.get("profiles") ?: "[]").objects()
    private fun write(rows: List<JSONObject>) = vault.put("profiles", JSONArray(rows).toString())
    fun get(id: String) = records().single { it.getString("id") == id }
    fun list() = records().map {
        val choices = it.optJSONObject("choices")
        mapOf("id" to it.getString("id"), "name" to it.getString("name"), "model" to it.getString("model"),
            "provider" to it.getString("provider"), "baseUrl" to it.optString("baseUrl"),
            "hasKey" to it.has("apiKey"), "noAuth" to it.optBoolean("noAuth"),
            "linked" to it.optBoolean("linked"), "agents" to it.getJSONArray("agents").strings(),
            "choices" to choices?.keys()?.asSequence()?.associateWith { key -> choices.getString(key) }.orEmpty())
    }
    fun preview(values: Frame): JSONObject = update(values, false)
    fun save(values: Frame): String = update(values, true).getString("id")
    private fun update(values: Frame, persist: Boolean): JSONObject {
        fun value(name: String) = (values[name] as? String).orEmpty().trim()
        val id = value("id")
        val all = records()
        val old = id.takeIf { it.isNotEmpty() }?.let { all.single { row -> row.getString("id") == id } }
        require(old != null || all.size < 32)
        val provider = value("provider")
        val allowed = compatible.getValue(provider)
        val agents = (values["agents"] as List<*>).map { it as String }.distinct()
        require(agents.all { it in allowed })
        val name = value("name")
        val model = value("model")
        require(!persist || name.length in 1..48 && name.none { it.isISOControl() })
        require(!persist && model.isEmpty() || validModel(model))
        val base = value("baseUrl").takeIf { it.isNotEmpty() }?.let(::checkedServiceUrl)
        val url = if (provider == "magpie") {
            val root = requireNotNull(base).removeSuffix("/v1")
            checkedServiceUrl("$root/v1")
        } else base
        val noAuth = values["noAuth"] == true
        if (url != null) {
            if (provider !in setOf("openai", "anthropic", "magpie")) require("GOOSE" !in agents)
        }
        var key = value("apiKey")
        if (!noAuth && key.isEmpty() && values["clearKey"] != true && old?.has("apiKey") == true) {
            require(old.optString("baseUrl") == url.orEmpty() && old.getString("provider") == provider)
            key = old.getString("apiKey")
        }
        require(!noAuth || (url != null && key.isEmpty()))
        require(provider != "magpie" || noAuth || key.isNotEmpty())
        require(url == null || noAuth || key.isNotEmpty() || agents.all { it == "CUSTOM" } && persist)
        require(key.length <= 4096 && key.all { it.code in 33..126 })
        val sameEndpoint = old != null && old.optString("provider") == provider && old.optString("baseUrl") == url.orEmpty()
        // DSH 的路由由所有历史会话共享。先撤销旧路由，换地址后再分配新身份，防止旧会话改投新服务。
        require(!persist || sameEndpoint || old?.optBoolean("linked") != true) { "更换地址或协议前，请先从 DSH 移除该渠道" }
        val usedByDsh = old?.let { it.optBoolean("linked") || it.optBoolean("usedByDsh") } == true
        val next = if (id.isNotEmpty() && (!usedByDsh || sameEndpoint)) id else UUID.randomUUID().toString().replace("-", "")
        val record = JSONObject().put("id", next).put("name", name).put("model", model)
            .put("provider", provider).put("baseUrl", url).put("noAuth", noAuth).put("linked", old?.optBoolean("linked") == true).put("apiKey", key.ifEmpty { null }).put("agents", JSONArray(agents))
        // 凭据更换后，即使模型和 URL 一致，也要隔离原生会话标识和历史。
        val same = old != null && listOf("provider", "model", "baseUrl", "apiKey", "noAuth")
            .all { old.opt(it) == record.opt(it) }
        val revision = if (same) old.optString("revision") else null
        record.put("revision", revision?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString())
        if (!persist) return record
        if (sameEndpoint) {
            if (usedByDsh) record.put("usedByDsh", true)
            val choices = old.optJSONObject("choices") ?: JSONObject()
            if (old.optString("model") != model) choices.remove("DSH")
            for (agent in old.getJSONArray("agents").strings() - agents.toSet()) choices.remove(agent)
            record.put("choices", choices)
        }
        val others = all.filterNot { it === old }
        for (row in others) {
            row.put("agents", JSONArray(row.getJSONArray("agents").strings() - agents.toSet()))
            for (agent in agents) row.optJSONObject("choices")?.remove(agent)
        }
        write(listOf(record) + others)
        return record
    }
    // 一个渠道只存一份凭据。独立的模型选择不改其他 Agent 的连接和会话标识。
    private fun choose(row: JSONObject, name: String, model: String?) {
        val values = row.optJSONObject("choices") ?: JSONObject()
        if (model == null || model == row.getString("model")) values.remove(name)
        else {
            require(validModel(model))
            values.put(name, model)
        }
        row.put("choices", values)
    }
    fun chooseDsh(id: String, model: String) {
        val rows = records()
        choose(rows.single { it.getString("id") == id }, "DSH", model)
        write(rows)
    }
    fun selected(id: String, name: String): JSONObject = get(id).also { row ->
        row.optJSONObject("choices")?.optString(name)?.takeIf { it.isNotBlank() }?.let { row.put("model", it) }
    }
    fun assign(program: AgentProgram, id: String, model: String? = null) {
        val rows = records()
        if (id.isNotEmpty()) {
            val profile = rows.single { it.getString("id") == id }
            val provider = profile.getString("provider")
            require(program.name in compatible.getValue(provider))
            if (profile.has("baseUrl")) {
                require(program != AgentProgram.GOOSE || provider in setOf("openai", "anthropic", "magpie"))
                require(profile.optBoolean("noAuth") || profile.has("apiKey") || program == AgentProgram.CUSTOM)
            }
        }
        for (profile in rows) {
            val previous = profile.getJSONArray("agents").strings() - program.name
            val names = if (profile.getString("id") == id) previous + program.name else previous
            choose(profile, program.name, model.takeIf { profile.getString("id") == id })
            profile.put("agents", JSONArray(names))
        }
        write(rows)
    }
    fun linked(id: String, linked: Boolean) {
        val all = records()
        all.single { it.getString("id") == id }.put("linked", linked).put("usedByDsh", true)
        write(all)
    }
    fun remove(id: String) {
        require(!get(id).optBoolean("linked"))
        require(id.isNotBlank())
        write(records().filterNot { it.getString("id") == id })
    }
    fun connection(program: AgentProgram): Pair<String, JSONObject> {
        val profile = records().singleOrNull { program.name in it.getJSONArray("agents").strings() }
        var revision = profile?.getString("revision") ?: "default"
        val result = JSONObject()
        if (profile != null) {
            for (key in listOf("provider", "baseUrl", "model", "apiKey", "noAuth")) result.put(key, profile.opt(key))
            // Magpie 为同一渠道提供多种协议。只有用户明确选择此网关才做协议映射。
            if (result.optString("provider") == "magpie") {
                val protocol = when (program) {
                    AgentProgram.CLAUDE -> "anthropic"
                    AgentProgram.GEMINI -> "google"
                    else -> "openai"
                }
                result.put("provider", protocol)
                if (protocol != "openai") result.put("baseUrl", result.getString("baseUrl").removeSuffix("/v1"))
            }
            profile.optJSONObject("choices")?.optString(program.name)?.takeIf { it.isNotBlank() }?.let {
                result.put("model", it)
                revision += "|$it"
            }
            // Pi 和 OpenCode 各自缓存会话。切换同址账号或独立选模也要使用不同的本机目录。
            if (program == AgentProgram.PI || program == AgentProgram.OPENCODE) {
                require(validModel(result.getString("model")))
                if (result.has("baseUrl") || result.has("apiKey")) result.put("profileRevision", revision)
            }
        }
        return revision to result
    }
}
