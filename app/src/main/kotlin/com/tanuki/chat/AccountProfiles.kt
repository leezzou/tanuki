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

/** 在选择器打开后更换密钥、删除模型或收紧范围时，不得借旧选择启动新的付费连接。 */
internal data class AgentModelChoice(val id: String, val revision: String, val model: String)

/** 切换确认页的原始选择。只有主动恢复 CLI 自带设置才能传空渠道。 */
internal class CliSelection private constructor(val pick: AgentModelChoice?) {
    companion object {
        fun launched(choice: AgentModelChoice) = CliSelection(choice)
        fun personal() = CliSelection(null)

        fun checked(scope: String?, current: String, id: String, revision: String?, model: String?, useDefault: Boolean): CliSelection {
            require(current.isNotBlank() && scope == current)
            if (useDefault) {
                require(id.isEmpty() && revision == null && model == null)
                return CliSelection(null)
            }
            require(id.isNotBlank() && !revision.isNullOrBlank() && model != null && ChannelAccess.valid(model))
            return CliSelection(AgentModelChoice(id, revision, model))
        }
    }
}

/** 除显式同步至本机 DSH 外，配置只用于新建本机 CLI 进程。读回给界面的投影不含密钥。 */
internal class AccountProfiles(private val vault: SecretVault) {
    val waiting = WaitingDshModels(vault)
    companion object {
        val compatible = mapOf(
            "openai" to listOf("CODEX", "QWEN"), "anthropic" to listOf("CLAUDE"),
            "google" to listOf("GEMINI"), "deepseek" to emptyList(), "openrouter" to emptyList(),
            "groq" to emptyList(), "mistral" to emptyList(),
            "magpie" to listOf("CODEX", "CLAUDE", "GEMINI", "QWEN")
        ).mapValues { it.value + listOf("PI", "GOOSE", "OPENCODE", "CUSTOM") }

        val shared = (compatible.keys + ChannelAccess.accounts + PLAN_PROVIDER + DEEPSEEK_PROVIDER).associateWith {
            if (it in ChannelAccess.accounts) ChannelAccess.clients - ChannelAccess.agy else ChannelAccess.clients
        }
        private val withoutAgy = shared.mapValues { (_, ids) -> ids - ChannelAccess.agy }
        fun forHost(verifiedAgy: Boolean) = if (verifiedAgy) shared else withoutAgy
        private fun validModel(model: String) = ChannelAccess.valid(model)
    }
    private fun records() = JSONArray(vault.get("profiles") ?: "[]").objects()
    private fun write(rows: List<JSONObject>) {
        vault.put("profiles", JSONArray(rows).toString())
        ActiveModelRequests.changed(rows)
    }
    fun get(id: String) = records().single { it.getString("id") == id }
    fun find(id: String) = records().singleOrNull { it.getString("id") == id }
    fun list() = records().map(ChannelAccess::projection)

    // 仅输出托管渠道的公开信息。旧版 DSH 登录单独管理，不能在启动 CLI 时隐式唤醒 DSH。
    fun launchOptions(): List<Frame> = records().filter {
        it.has("models") && (!it.optBoolean("account") || it.isHosted())
    }.map(ChannelAccess::projection)

    fun bindChoice(program: AgentProgram, pick: AgentModelChoice): ChannelBinding {
        val row = get(pick.id)
        check(row.has("models") && row.getString("revision") == pick.revision &&
            (!row.optBoolean("account") || row.isHosted()) && ChannelAccess.allowed(row, program.name, pick.model))
        assign(program, pick.id, pick.model)
        return checkNotNull(binding(program)).also {
            check(it.id == pick.id && it.revision == pick.revision && it.model == pick.model)
        }
    }
    fun findAccount(provider: String) = records().singleOrNull { it.optBoolean("account") && it.optString("provider") == provider }

    /** 仅保存账号渠道的公开目录。授权由对应的官方宿主持有。 */
    fun account(provider: String, name: String, catalog: List<String>, issue: String = ""): String {
        require(provider in ChannelAccess.accounts)
        val all = records()
        val existing = all.singleOrNull { it.optBoolean("account") && it.optString("provider") == provider }
        val row = existing ?: JSONObject().put("id", "account-$provider").put("account", true)
            .put("name", name).put("provider", provider).put("agents", JSONArray()).put("choices",JSONObject())
            .put("revision", UUID.randomUUID().toString())
        val models = catalog.distinct().filter(ChannelAccess::valid).take(1000)
        val available = models.isNotEmpty() && issue.isEmpty()
        if (existing != null && ChannelAccess.available(existing) != available) row.put("revision",UUID.randomUUID().toString())
        if (models.isNotEmpty() || existing == null) {
            row.put("models",JSONArray(models))
            if (row.optString("model") !in models) row.put("model", models.firstOrNull().orEmpty())
        }
        row.put("available",available).put("issue",issue)
        ChannelAccess.apply(row,emptyMap())
        write(listOf(row) + all.filterNot { it === existing })
        return row.getString("id")
    }

    /** 账号凭据独立加密。普通渠道只记录模型、可见范围和用户可编辑的名称。 */
    fun plan(
        id:String, models:Map<String,String>?, issue:String="", renewed:Boolean=false, signedIn:Boolean=true
    ) {
        require(validPlanId(id))
        hosted(id,PLAN_PROVIDER,"ChatGPT",models,issue,renewed,signedIn)
    }

    fun deepSeek(id:String, models:Map<String,String>?, issue:String="", signedIn:Boolean=true,
                 subjectDigest:String?=null, renewed:Boolean=false) {
        require(validDeepSeekId(id))
        hosted(id,DEEPSEEK_PROVIDER,"DeepSeek",models,issue,renewed,signedIn,subjectDigest)
    }

    private fun hosted(id:String,provider:String,title:String,models:Map<String,String>?,
                       issue:String,renewed:Boolean,signedIn:Boolean,subjectDigest:String?=null) {
        val rows=records()
        val previous=rows.singleOrNull { it.getString("id")==id }
        val original = previous?.toString()
        val count=rows.count { it.optString("provider")==provider }
        require(previous!=null || count<32)
        require(previous==null || previous.isHosted() && previous.getString("provider")==provider)
        val name=generateSequence(1) { it+1 }.map { if (it==1) title else "$title $it" }
            .first { candidate -> rows.none { it.optString("name")==candidate } }
        val current=previous ?: JSONObject().put("id",id).put("account",true).put("name",name)
            .put("provider",provider).put("agents",JSONArray()).put("choices",JSONObject())
            .put("models",JSONArray()).put("model","")
        // 新登录的共享账号首次写入即不对任何助手开放。刷新、退出和同主体重连保留原范围。
        if (previous == null) current.put("visible", JSONArray())
        if (current.isDeepSeek() && subjectDigest != null) {
            require(previous == null || current.optString("subjectDigest") == subjectDigest)
            current.put("subjectDigest", subjectDigest)
        }
        if (models!=null) {
            require(models.size<=1000 && models.keys.all(ChannelAccess::valid))
            current.put("models",JSONArray(models.keys.toList()))
            current.put("modelNames",JSONObject(models))
            if (current.optString("model") !in models) current.put("model",models.keys.firstOrNull().orEmpty())
        }
        val usable=signedIn && issue.isEmpty() && ChannelAccess.catalog(current).isNotEmpty()
        if (renewed || previous==null || usable!=ChannelAccess.available(current)) {
            current.put("revision",UUID.randomUUID().toString())
        }
        current.put("signedIn",signedIn).put("available",usable).put("issue",issue)
        ChannelAccess.apply(current,emptyMap())
        // 刷新目录不能改变账号顺序，内容未变也无需重写加密文件。
        if (previous == null) write(listOf(current) + rows)
        else if (original != current.toString()) write(rows)
    }

    fun removeSignedOut(id: String) {
        val rows = records()
        val row = rows.single { it.getString("id") == id }
        check(row.isDeepSeek() && !row.optBoolean("signedIn"))
        write(rows.filterNot { it === row })
        waiting.drop(id)
    }

    fun renamePlan(id:String,name:String) {
        val rows=records()
        val row=rows.single { it.getString("id")==id && it.isHosted() }
        require(name.length in 1..48 && name.none(Char::isISOControl) &&
            rows.none { it!==row && it.optString("name")==name })
        row.put("name",name)
        write(rows)
    }

    fun accessPreview(id: String, values: Frame) = get(id).also { ChannelAccess.apply(it,values) }

    // 停机时也先收紧本机授权。状态和同步标记一次写入，只保留最新范围。
    fun changeAccess(id: String, values: Frame, revision: String? = null): JSONObject {
        val rows = records()
        val row = rows.single { it.getString("id") == id }
        if (revision != null) check(row.getString("revision") == revision) { "渠道已变更，请重新核对可见范围" }
        val before = JSONObject(row.toString())
        ChannelAccess.apply(row, values)
        markScope(before, row)
        write(rows)
        return row
    }

    private fun markScope(before: JSONObject, row: JSONObject) {
        if (!row.optBoolean("linked") || row.optBoolean("account")) return
        // 同地址、同模型换凭据也要等 DSH 确认，防止设置冲突后继续使用旧账号。
        val rotated = before.optString("apiKey") != row.optString("apiKey") ||
            before.optBoolean("noAuth") != row.optBoolean("noAuth")
        if (rotated || ChannelAccess.dshScopeChanged(before, row) || before.has("scopeRevision")) {
            row.put("scopeRevision", UUID.randomUUID().toString())
        }
    }

    fun pendingScopes(id: String? = null): List<JSONObject> = records().filter {
        it.optBoolean("linked") && !it.optBoolean("account") && it.has("scopeRevision") &&
            (id == null || it.getString("id") == id)
    }

    fun scopeApplied(applied: JSONObject): Boolean {
        if (!applied.has("scopeRevision")) return false
        val rows = records()
        val current = rows.singleOrNull { it.getString("id") == applied.getString("id") } ?: return false
        if (current.optString("scopeRevision") != applied.getString("scopeRevision")) return false
        current.remove("scopeRevision")
        write(rows)
        return true
    }

    fun preview(values: Frame): JSONObject = update(values, false)
    /** 新建只授予表单中确认的范围。默认选择与可见范围分别保存，编辑不能顺带改权限。 */
    fun saveFromEditor(values: Frame, useDsh: Boolean): String {
        val id = (values["id"] as? String).orEmpty().trim()
        val defaults = (values["agents"] as? List<*>)?.map { requireNotNull(it as? String) }.orEmpty()
        require("antigravity" !in values && "enabled" !in values)
        if (id.isNotEmpty()) {
            val previous = get(id)
            require(!previous.optBoolean("account") && "visible" !in values && "modelAccess" !in values)
            require(values["revision"] == previous.getString("revision"))
            val visible = ChannelAccess.visible(previous)
            val alreadyAssigned = previous.getJSONArray("agents").strings()
            require(defaults.all { it in visible || it in alreadyAssigned })
            require(!useDsh || ChannelAccess.DSH in visible)
            if (previous.optBoolean("linked") && !useDsh) {
                require((values["apiKey"] as? String).isNullOrBlank() && values["clearKey"] != true &&
                    (values["noAuth"] == true) == previous.optBoolean("noAuth"))
            }
            return save(values)
        }
        val scope = if ("visible" in values) {
            requireNotNull(values["visible"] as? List<*>).map { requireNotNull(it as? String) }.distinct()
        } else defaults + listOfNotNull(ChannelAccess.DSH.takeIf { useDsh })
        require(ChannelAccess.agy !in scope && (ChannelAccess.DSH in scope) == useDsh)
        require(defaults.all { it in scope })
        if ("modelAccess" in values) {
            val limits = requireNotNull(values["modelAccess"] as? Map<*, *>)
            require(limits.all { (agent, models) ->
                agent is String && agent in scope && agent != ChannelAccess.DSH &&
                    models is List<*> && models.isNotEmpty()
            })
        }
        return save(values + ("visible" to scope))
    }

    fun save(values: Frame): String = update(values, true).getString("id")
    private fun update(values: Frame, persist: Boolean): JSONObject {
        fun value(name: String) = (values[name] as? String).orEmpty().trim()
        val id = value("id")
        val all = records()
        val old = id.takeIf { it.isNotEmpty() }?.let { all.single { row -> row.getString("id") == id } }
        require(old?.optBoolean("account") != true && (old != null || all.count { !it.optBoolean("account") } < 64))
        val provider = value("provider")
        val managed = values.containsKey("models") || old?.has("models") == true
        require(provider in compatible)
        val allowed = if (managed) shared.getValue(provider) else compatible.getValue(provider)
        val agents = (values["agents"] as List<*>).map { it as String }.distinct()
        require(agents.all { it in allowed })
        // 编辑密钥不能顺带把新程序设成默认消费方。开放渠道和绑定模型分别走独立确认。
        require("antigravity" !in values)
        require(ChannelAccess.agy !in agents || old?.optJSONArray("agents")?.strings()?.contains(ChannelAccess.agy) == true)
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
        if (url != null && !managed) {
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
        if (persist && managed) require(noAuth || key.isNotEmpty())
        require(key.length <= 4096 && key.all { it.code in 33..126 })
        val sameEndpoint = old != null && old.optString("provider") == provider && old.optString("baseUrl") == url.orEmpty()
        // DSH 的路由由所有历史会话共享。先撤销旧路由，换地址后再分配新身份，防止旧会话改投新服务。
        require(!persist || sameEndpoint || old?.optBoolean("linked") != true) { "更换地址或协议前，请先从 DSH 移除该渠道" }
        val usedByDsh = old?.let { it.optBoolean("linked") || it.optBoolean("usedByDsh") } == true
        val next = if (id.isNotEmpty() && (!usedByDsh || sameEndpoint)) id else UUID.randomUUID().toString().replace("-", "")
        val record = JSONObject().put("id", next).put("name", name).put("model", model)
            .put("provider", provider).put("baseUrl", url).put("noAuth", noAuth).put("linked", old?.optBoolean("linked") == true).put("apiKey", key.ifEmpty { null }).put("agents", JSONArray(agents))
        if (persist && managed) {
            ChannelAccess.setModels(record, values["models"] ?: ChannelAccess.catalog(requireNotNull(old)))
        }
        ChannelAccess.apply(record,values,old)
        // 凭据更换后，即使模型和 URL 一致，也要隔离原生会话标识和历史。
        val same = old != null && listOf("provider", "model", "baseUrl", "apiKey", "noAuth")
            .all { old.opt(it) == record.opt(it) }
        val revision = if (same) old.optString("revision") else null
        record.put("revision", revision?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString())
        if (!persist) return record
        if (sameEndpoint) {
            markScope(old, record)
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
        if (model != null) require(ChannelAccess.allowed(row,name,model))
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
        row.put("model",ChannelAccess.selected(row,name))
    }
    // 账号页还允许用户主动选择旧版 DSH 登录和自定义 CLI，安装引导仍只允许 bindChoice。
    fun applySelection(program: AgentProgram, selection: CliSelection) {
        val pick = selection.pick
        if (pick != null) check(get(pick.id).getString("revision") == pick.revision)
        assign(program, pick?.id.orEmpty(), pick?.model)
    }

    private fun validate(program: AgentProgram, profile: JSONObject, model: String?) {
        val provider = profile.getString("provider")
        val managed = profile.has("models")
        require(program.name in (if (managed) shared else compatible).getValue(provider))
        require(ChannelAccess.allowed(profile,program.name,model))
        if (profile.has("baseUrl")) {
            require(managed || program != AgentProgram.GOOSE || provider in setOf("openai", "anthropic", "magpie"))
            require(profile.optBoolean("noAuth") || profile.has("apiKey") || program == AgentProgram.CUSTOM)
        }
    }

    // 对话内的选模不能借用或改写默认项。旧版无密钥的 CLI 专属模型仍沿用对应配置。
    private fun pinned(program: AgentProgram, selection: CliSelection): JSONObject? {
        val pick = selection.pick ?: return null
        val profile = get(pick.id)
        check(profile.getString("revision") == pick.revision && validModel(pick.model))
        validate(program, profile, pick.model)
        // 普通 CLI 不得因旧渠道缺少凭据而借用个人官方登录。自定义 CLI 保留显式的无密钥配置。
        check(profile.optBoolean("account") || profile.optBoolean("noAuth") ||
            profile.has("apiKey") || program == AgentProgram.CUSTOM)
        return profile
    }

    data class ConversationRoute(val label: String, val binding: ChannelBinding?)

    fun conversationRoute(program: AgentProgram, selection: CliSelection): ConversationRoute {
        val profile = pinned(program, selection) ?: return ConversationRoute("", null)
        return ConversationRoute(profile.getString("name"), binding(program, profile, checkNotNull(selection.pick).model))
    }

    fun assign(program: AgentProgram, id: String, model: String? = null) {
        val rows = records()
        if (id.isNotEmpty()) validate(program, rows.single { it.getString("id") == id }, model)
        for (profile in rows) {
            val assigned = profile.getJSONArray("agents").strings()
            val selected = profile.getString("id") == id
            // 仅确认同一渠道时保留独立选模。明确传入默认模型或解除绑定才清除覆盖项。
            if (selected && program.name in assigned && model == null) continue
            val previous = assigned - program.name
            val names = if (selected) previous + program.name else previous
            choose(profile, program.name, model.takeIf { selected })
            profile.put("agents", JSONArray(names))
        }
        write(rows)
    }
    fun linked(id: String, linked: Boolean) {
        val all = records()
        val channel = all.single { it.getString("id") == id }
        channel.put("linked", linked).put("usedByDsh", true)
        if (!linked) channel.remove("scopeRevision")
        write(all)
    }
    fun remove(id: String) {
        require(!get(id).let { it.optBoolean("linked") || it.optBoolean("account") })
        require(id.isNotBlank())
        write(records().filterNot { it.getString("id") == id })
        waiting.drop(id)
    }
    private fun assigned(program: AgentProgram): JSONObject? {
        val rows = records().filter { program.name in it.getJSONArray("agents").strings() }
        check(rows.size <= 1) { "存在多个默认渠道，请重新选择" }
        return rows.singleOrNull()
    }

    // 仅为新对话固定用户当前指定的渠道，旧对话和分支继续使用原有选择。
    fun freshSelection(program: AgentProgram): CliSelection {
        val active = binding(program) ?: return CliSelection.personal()
        active.requireAvailable(this)
        return CliSelection.launched(AgentModelChoice(active.id, active.revision, active.model))
    }

    fun binding(program: AgentProgram, expected: CliSelection? = null): ChannelBinding? {
        val row = assigned(program)
        // 保存和异步连接之间可能发生改绑、撤销或换凭据。失配时停止，不能退回其他计费渠道。
        if (expected != null) {
            val actual = row?.let {
                AgentModelChoice(it.getString("id"), it.getString("revision"), ChannelAccess.selected(it, program.name))
            }
            check(actual == expected.pick)
        }
        if (row == null) return null
        return binding(program, row, ChannelAccess.selected(row,program.name))
    }

    private fun binding(program: AgentProgram, row: JSONObject, model: String): ChannelBinding? {
        if (!row.optBoolean("account") && !row.optBoolean("noAuth") && !row.has("apiKey")) {
            check(!row.has("models") && ChannelAccess.allowed(row,program.name))
            return null
        }
        return ChannelBinding(row.getString("id"),row.getString("revision"),model,
            program,row.optBoolean("account"),row.isPlan())
    }

    fun connection(program: AgentProgram): Pair<String, JSONObject> = connection(program, assigned(program), null)

    fun conversationCli(program: AgentProgram, selection: CliSelection): Pair<String, JSONObject> {
        val profile = pinned(program, selection)
        check(profile == null || !profile.optBoolean("account") && !profile.optBoolean("noAuth") &&
            !profile.has("apiKey") && !profile.has("models"))
        return connection(program, profile, selection.pick?.model)
    }

    private fun connection(program: AgentProgram, profile: JSONObject?, chosen: String?): Pair<String, JSONObject> {
        check(program != AgentProgram.ANTIGRAVITY || profile == null)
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
            val model = chosen ?: ChannelAccess.selected(profile,program.name)
            result.put("model",model)
            if (model != profile.optString("model")) revision += "|$model"
            if (profile.has("models")) result.put("channelId",profile.getString("id"))
            // Pi 和 OpenCode 各自缓存会话。切换同址账号或独立选模也要使用不同的本机目录。
            if (program == AgentProgram.PI || program == AgentProgram.OPENCODE) {
                require(validModel(result.getString("model")))
                if (result.has("baseUrl") || result.has("apiKey")) result.put("profileRevision", revision)
            }
        }
        return revision to result
    }
}
