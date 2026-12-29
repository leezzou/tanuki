package com.tanuki.chat

import android.content.Context
import android.util.AtomicFile
import com.tanuki.runtime.*
import com.tanuki.storage.DataSnapshots
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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

// 只用于本地用量和模型设置。请求及票据必须始终核验实时 revision。
internal fun JSONObject.settingsRevision(): String {
    if (!isDeepSeek() || !has("settingsRevision")) return getString("revision")
    val saved = getString("settingsRevision")
    require(saved.isNotBlank() && saved.length <= 180 && '|' !in saved)
    return saved
}

internal fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
internal fun JSONArray.strings() = (0 until length()).map { getString(it) }

/** 在选择器打开后更换密钥、删除模型或收紧范围时，不得借旧选择启动新的付费连接。 */
internal data class AgentModelChoice(val id: String, val revision: String, val model: String)

/** 仅当发起确认的前台窗口、主机和会话始终没变，才可以提交。无需已连接的 DSH。 */
internal class ModelGrantWindow(
    private val foreground: () -> Boolean, private val selection: () -> Int
) {
    @Volatile private var epoch = Any()
    fun invalidate() { epoch = Any() }

    fun capture(owner: () -> Boolean): () -> Boolean {
        val screen = epoch
        val session = selection()
        if (!foreground() || !owner()) return { false }
        return { epoch === screen && foreground() && selection() == session && owner() }
    }
}

/** 账号页只提交本人确认的助手、模型和版本，不接收地址、密钥或可见范围表。 */
internal class CliModelGrant private constructor(
    val scope: String, val program: AgentProgram, val id: String, val revision: String,
    val editRevision: String, val model: String, val previousId: String, val previousEditRevision: String,
) {
    companion object {
        private val programs = setOf(AgentProgram.CODEX, AgentProgram.CLAUDE, AgentProgram.GEMINI,
            AgentProgram.QWEN, AgentProgram.PI, AgentProgram.GOOSE, AgentProgram.OPENCODE)

        fun read(fields: Map<*, *>): CliModelGrant {
            require(fields.keys == setOf("id", "scope", "program", "profileId", "revision", "editRevision",
                "model", "previousId", "previousEditRevision", "confirmed"))
            require(fields["id"] is String && fields["confirmed"] == true)
            fun text(name: String, optional: Boolean = false) = requireNotNull(fields[name] as? String).also {
                require(it.length <= 180 && (it.isNotBlank() || optional && it.isEmpty()))
            }
            val program = AgentProgram.valueOf(text("program"))
            val model = text("model")
            val previous = text("previousId", true)
            val edit = text("previousEditRevision", true)
            require(program in programs && ChannelAccess.valid(model) && previous.isEmpty() == edit.isEmpty())
            return CliModelGrant(text("scope"), program, text("profileId"), text("revision"),
                text("editRevision"), model, previous, edit)
        }
    }
}

internal class LegacyDshChanged : IllegalStateException()

internal fun resolvedCliRoute(route: String) = route.isNotBlank() && route != "pending" && route != "invalid"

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
internal class AccountProfiles(private val vault: SecretVault, private val dshHome: (() -> String)?) {
    constructor(vault: SecretVault) : this(vault, null)
    constructor(vault: SecretVault, paths: Paths) : this(vault, { DataSnapshots.cliSessionLogin(paths, "") })

    val waiting = WaitingDshModels(vault)
    private val usageLedger = ChannelUsageLedger(vault)
    val specs = ModelSpecStore(vault)

    // 已发送的请求即使被取消也要结算。写入与账号编辑共用队列，防止旧请求复活已删除的账本。
    internal suspend fun recordUsage(id: String, revision: String, model: String, client: String, usage: ChannelUsage) =
        withContext(NonCancellable + agentStorageIo) {
            val row = find(id) ?: return@withContext
            if (row.optString("revision") == revision && ChannelAccess.managedGateway(row)) {
                usageLedger.record(id, row.settingsRevision(), model, client, usage)
            }
        }

    fun usageSummary(id: String, revision: String, editRevision: String, days: Int): Frame {
        val row = requireNotNull(find(id))
        require(revision.isNotBlank() && editRevision.isNotBlank() && row.optString("revision") == revision &&
            ChannelAccess.editRevision(row) == editRevision && ChannelAccess.managedGateway(row))
        return usageLedger.summary(id, row.settingsRevision(), days)
    }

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
    // 加密账号库不随快照替换，但旧 DSH 的登录会换人。仅核对这类账号，旧设备无恢复记录时保留原版本。
    private fun records() = JSONArray(vault.get("profiles") ?: "[]").objects().onEach { row ->
        if (dshHome == null || !row.optBoolean("account") || row.isHosted()) return@onEach
        val home = try { dshHome.invoke() } catch (_: Exception) {
            // 恢复未完成或记录损坏只阻断本机 DSH，独立账号和 API Key 仍可用。
            row.put("unverifiedDsh", true)
            return@onEach
        }
        row.remove("unverifiedDsh")
        if (row.optString("dshHome") == home) return@onEach
        // 未写回时，多窗口重读也须看到同一新票据。连接版本同时用于归档、子进程目录和逐次授权。
        val revision = UUID.nameUUIDFromBytes("dsh:$home:${row.getString("revision")}".toByteArray()).toString()
        row.put("dshHome", home).put("revision", revision).remove("editRevision")
        // 保留原分配占位，防止隐式改用 CLI 个人账号。目录刷新和重新启用渠道不能代替用户选择。
        row.put("reviewDsh", JSONObject().also { pending ->
            row.getJSONArray("agents").strings().forEach { pending.put(it, true) }
        })
    }

    private fun pendingDsh(row: JSONObject, agent: String) = row.optJSONObject("reviewDsh")?.has(agent) == true

    private fun write(rows: List<JSONObject>, removed: JSONObject? = null) {
        vault.put("profiles", JSONArray(rows).toString())
        ActiveModelRequests.changed(rows, removed)
        removed?.getString("id")?.let { id ->
            if (rows.none { it.optString("id") == id }) {
                usageLedger.forget(id)
                specs.clear(id)
            }
        }
    }
    // 保持已有会话的连接身份，避免旧设置页覆盖之后保存的渠道、授权和默认绑定。
    private fun edited(row: JSONObject) {
        row.put("editRevision", UUID.randomUUID().toString())
    }
    fun get(id: String) = records().single { it.getString("id") == id }
    fun find(id: String) = records().singleOrNull { it.getString("id") == id }
    fun list() = records().map { row ->
        val visible = ChannelAccess.projection(row) + mapOf(
            "usageAvailable" to ChannelAccess.managedGateway(row),
            "modelSpecAvailable" to (ModelSpecStore.supports(row) &&
                (!row.optBoolean("account") || row.optBoolean("signedIn")) && ChannelAccess.catalog(row).isNotEmpty())
        )
        val pending = row.getJSONArray("agents").strings().filter { pendingDsh(row, it) }
        if (pending.isEmpty()) visible else visible + ("reviewDsh" to pending)
    }

    // 旧版脚本的自设地址没有平台凭据，仅保留已明确分配给 CUSTOM 的私有配置。
    private fun localCustom(row: JSONObject) = !row.has("models") && !row.optBoolean("account") &&
        !row.optBoolean("noAuth") && !row.has("apiKey") && row.optString("baseUrl").isNotBlank() &&
        AgentProgram.CUSTOM.name in row.getJSONArray("agents").strings()

    private fun dshAccount(row: JSONObject) = row.optBoolean("account") && row.has("models") &&
        row.optString("provider") == ChannelAccess.DEEPSEEK && row.optString("id") == "account-${ChannelAccess.DEEPSEEK}"

    // 本机 DSH 的授权由进程持有。只能启动明确分配过的助手和模型，撤权后不能改选目录首项。
    private fun boundDshModel(row: JSONObject, agent: String): String? {
        if (pendingDsh(row, agent) || agent !in row.getJSONArray("agents").strings()) return null
        val model = row.optJSONObject("choices")?.optString(agent).orEmpty().ifEmpty { row.optString("model") }
        return model.takeIf { ChannelAccess.valid(it) && ChannelAccess.allowed(row, agent, it) }
    }

    private fun dshLaunchOption(row: JSONObject): Frame? {
        val assigned = row.getJSONArray("agents").strings().distinct().filter { it in shared.getValue(ChannelAccess.DEEPSEEK) }
        if (assigned.isEmpty()) return null
        val granted = assigned.mapNotNull { agent ->
            boundDshModel(row, agent)?.let { agent to it }
        }.toMap()
        // 保留不可用的绑定，避免把没有可选模型误判为用户选择了 CLI 个人账号。
        if (granted.isEmpty()) return mapOf("agents" to assigned, "available" to false)
        val models = granted.values.distinct()
        return mapOf("id" to row.getString("id"), "revision" to row.getString("revision"),
            "provider" to ChannelAccess.DEEPSEEK, "name" to row.getString("name"),
            "account" to true, "shared" to true, "agents" to assigned, "visible" to granted.keys.toList(),
            "model" to models.first(), "models" to models, "modelAccess" to granted.mapValues { listOf(it.value) })
    }

    fun launchOptions(): List<Frame> = records().mapNotNull { row ->
        if (dshAccount(row)) return@mapNotNull dshLaunchOption(row)
        if (row.has("models") && (!row.optBoolean("account") || row.isHosted())) return@mapNotNull ChannelAccess.projection(row)
        if (!localCustom(row)) return@mapNotNull null
        val client = AgentProgram.CUSTOM.name
        val assigned = mapOf("localCustom" to true, "agents" to listOf(client))
        if (!ChannelAccess.allowed(row, client)) return@mapNotNull assigned + ("available" to false)
        val model = ChannelAccess.selected(row, client)
        assigned + mapOf("id" to row.getString("id"), "revision" to row.getString("revision"),
            "name" to row.getString("name"), "provider" to row.getString("provider"),
            "model" to model, "models" to listOf(model), "visible" to listOf(client))
    }

    // 启动只读本次选择。另一窗口刚保存的默认值不能被迟到的启动或重试覆盖。
    fun launchBinding(program: AgentProgram, pick: AgentModelChoice): ChannelBinding? {
        val row = checkNotNull(pinned(program, CliSelection.launched(pick)))
        if (program == AgentProgram.CUSTOM && localCustom(row)) {
            check(assigned(program)?.getString("id") == pick.id && ChannelAccess.selected(row, program.name) == pick.model)
            // 返回空网关绑定仅允许按原选择读取脚本设置，绝不取此时的默认账号。
            return null
        }
        if (dshAccount(row)) {
            check(assigned(program)?.getString("id") == pick.id && boundDshModel(row, program.name) == pick.model)
        } else check(row.has("models") && (!row.optBoolean("account") || row.isHosted()))
        return checkNotNull(binding(program, row, pick.model))
    }

    fun bindChoice(program: AgentProgram, pick: AgentModelChoice): ChannelBinding {
        val selected = checkNotNull(launchBinding(program, pick))
        check(!selected.account || selected.hosted)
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
        val original = existing?.let(ChannelAccess::projection)
        val row = existing ?: JSONObject().put("id", "account-$provider").put("account", true)
            .put("name", name).put("provider", provider).put("agents", JSONArray()).put("choices",JSONObject())
            .put("revision", UUID.randomUUID().toString())
        val models = catalog.distinct().filter(ChannelAccess::valid).take(1000)
        val available = models.isNotEmpty() && issue.isEmpty()
        if (existing != null && ChannelAccess.available(existing) != available) row.put("revision",UUID.randomUUID().toString())
        if (models.isNotEmpty() || existing == null) {
            row.put("models",JSONArray(models))
            val previous = row.optString("model")
            if (previous !in models) {
                // 历史记录里“使用渠道默认模型”没有独立的选择项。旧默认消失时保留原绑定，待用户重选。
                if (previous.isNotEmpty()) {
                    val choices = row.optJSONObject("choices") ?: JSONObject()
                    for (agent in row.getJSONArray("agents").strings()) {
                        if (!choices.has(agent)) choices.put(agent, previous)
                    }
                    row.put("choices", choices)
                }
                row.put("model", models.firstOrNull().orEmpty())
            }
        }
        row.put("available",available).put("issue",issue)
        ChannelAccess.apply(row,emptyMap())
        if (original != null && original != ChannelAccess.projection(row)) edited(row)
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
        // 只按实际账号状态比较。JSON 对象的字段顺序与用户权限无关。
        val original = previous?.let(ChannelAccess::projection)
        val count=rows.count { it.optString("provider")==provider }
        require(previous!=null || count<32)
        require(previous==null || previous.isHosted() && previous.getString("provider")==provider)
        val name = uniqueName(title, rows)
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
            ChannelAccess.keepAssignedModels(current, models.keys)
            current.put("models",JSONArray(models.keys.toList()))
            current.put("modelNames",JSONObject(models))
            if (current.optString("model") !in models) current.put("model",models.keys.firstOrNull().orEmpty())
        }
        val usable=signedIn && issue.isEmpty() && ChannelAccess.catalog(current).isNotEmpty()
        val changedLogin = previous != null && current.isDeepSeek() && signedIn != previous.optBoolean("signedIn")
        if (renewed || previous == null || changedLogin || usable != ChannelAccess.available(current)) {
            // 临时空目录仍要撤销旧请求，但要让模型重新上架时沿用同一登录期的预算。
            // 旧记录以原 revision 为归属。真正换票、退出或重登后不再沿用。
            // 登录后第一次取得目录时，还没有可用授权，仍以第一次实际可用的版本开始记账。
            val retained = previous != null && (current.has("settingsRevision") || ChannelAccess.available(current))
            if (current.isDeepSeek() && retained && !renewed && !changedLogin && signedIn) {
                current.put("settingsRevision", current.settingsRevision())
            } else {
                current.remove("settingsRevision")
            }
            current.put("revision",UUID.randomUUID().toString())
        }
        current.put("signedIn",signedIn).put("available",usable).put("issue",issue)
        ChannelAccess.apply(current,emptyMap())
        // 刷新目录不能改变账号顺序，内容未变也无需重写加密文件。
        if (previous == null) write(listOf(current) + rows)
        else if (original != ChannelAccess.projection(current)) {
            // 账号换票、退出和目录收缩都使旧表单失效。普通的重读不能打断正在编辑的页面。
            edited(current)
            write(rows)
        }
    }

    fun removeSignedOut(id: String) {
        val rows = records()
        val row = rows.single { it.getString("id") == id }
        check(row.isDeepSeek() && !row.optBoolean("signedIn"))
        write(rows.filterNot { it === row }, row)
        waiting.drop(id)
    }

    // 使用保存时的清单分配编号。名称不含凭据片段，删除其他渠道不改变已有名称和绑定。
    private fun uniqueName(title: String, rows: List<JSONObject>): String {
        val used = rows.mapTo(mutableSetOf()) { it.optString("name") }
        if (title !in used) return title
        for (n in 2..(used.size + 2)) {
            val suffix = " $n"
            val prefix = title.take(48 - suffix.length).dropLastWhile { it.isHighSurrogate() }.trimEnd()
            val name = prefix + suffix
            if (name !in used) return name
        }
        error("无法分配渠道名称")
    }

    fun renamePlan(id:String,name:String) {
        val rows=records()
        val row=rows.single { it.getString("id")==id && it.isHosted() }
        require(name.length in 1..48 && name.none(Char::isISOControl) &&
            rows.none { it!==row && it.optString("name")==name })
        if (row.optString("name") == name) return
        row.put("name",name)
        edited(row)
        write(rows)
    }

    fun accessPreview(id: String, values: Frame) = get(id).also { ChannelAccess.apply(it,values) }

    // 停机时也先收紧本机授权。状态和同步标记一次写入，只保留最新范围。
    fun changeAccess(id: String, values: Frame, revision: String? = null): JSONObject {
        val rows = records()
        val row = rows.single { it.getString("id") == id }
        if (revision != null) check(ChannelAccess.editRevision(row) == revision) { "渠道已变更，请重新核对可见范围" }
        val before = JSONObject(row.toString())
        ChannelAccess.apply(row, values)
        ChannelAccess.retainRestrictedChoice(before, row)
        markScope(before, row)
        edited(row)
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
            require(values["revision"] == ChannelAccess.editRevision(previous)) { "渠道已更新，请重新打开编辑" }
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
        require(provider != "magpie" || base != null)
        // 已保存的凭据固定在原地址。只有重新输入密钥时才允许按新规则整理旧端点。
        val original = old != null && old.optString("baseUrl") == base.orEmpty() && old.getString("provider") == provider
        val url = if (base == null || original && value("apiKey").isEmpty()) base else ModelChannel.enteredBase(provider, base)
        val noAuth = values["noAuth"] == true
        if (url != null && !managed) {
            if (provider !in setOf("openai", "anthropic", "magpie")) require("GOOSE" !in agents)
        }
        var key = value("apiKey")
        if (!noAuth && key.isEmpty() && values["clearKey"] != true && old?.has("apiKey") == true) {
            require(original && old.optString("baseUrl") == url.orEmpty())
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
        if (persist) {
            val displayName = uniqueName(name, all.filterNot { it === old })
            if (displayName != name) {
                require(key.isEmpty() || name != key && (key.length < 8 || key !in name))
                record.put("name", displayName)
            }
        }
        if (persist && managed) {
            ChannelAccess.setModels(record, values["models"] ?: ChannelAccess.catalog(requireNotNull(old)))
        }
        ChannelAccess.apply(record,values,old)
        // 凭据更换后，即使模型和 URL 一致，也要隔离原生会话标识和历史。
        // 托管渠道每个会话都已固定独立的模型名。改首选模型仅影响以后新建的会话。
        val same = old != null && old.has("models") == record.has("models") &&
            (record.has("models") || old.opt("model") == record.opt("model")) &&
            listOf("provider", "baseUrl", "apiKey", "noAuth").all { old.opt(it) == record.opt(it) }
        val revision = if (same) old.optString("revision") else null
        record.put("revision", revision?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString())
        if (!persist) return record
        if (same) edited(record)
        if (sameEndpoint) {
            markScope(old, record)
            if (usedByDsh) record.put("usedByDsh", true)
            val choices = old.optJSONObject("choices") ?: JSONObject()
            if (old.optString("model") != model) choices.remove("DSH")
            for (agent in old.getJSONArray("agents").strings() - agents.toSet()) choices.remove(agent)
            record.put("choices", choices)
            ChannelAccess.retainRestrictedChoice(old, record)
        }
        val others = all.filterNot { it === old }
        for (row in others) {
            val assigned = row.getJSONArray("agents").strings()
            if (assigned.any { it in agents }) edited(row)
            row.put("agents", JSONArray(assigned - agents.toSet()))
            for (agent in agents) row.optJSONObject("choices")?.remove(agent)
        }
        // 曾同步到 DSH 的渠道更换服务时会换编号。成功保存后通知使用旧编号的语音连接。
        write(listOf(record) + others, old?.takeIf { id != next })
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
    // 在同一次串行读取中核对本次选中的凭据、模型和可见范围。返回固定模型的副本，
    // 调用方不得在另一轮读取时改用新的默认渠道或凭据。
    fun chooseDsh(pick: AgentModelChoice): JSONObject {
        val rows = records()
        val row = rows.singleOrNull { it.matchesChannelRevision(pick.id, pick.revision) }
            ?: throw DshSelectionChanged()
        require(ChannelAccess.valid(pick.model) && (row.optBoolean("account") || row.optBoolean("noAuth") ||
            row.optString("apiKey").isNotBlank()))
        choose(row, ChannelAccess.DSH, pick.model)
        write(rows)
        return row.put("model", pick.model)
    }
    fun selected(id: String, name: String): JSONObject = get(id).also { row ->
        row.put("model",ChannelAccess.selected(row,name))
    }
    /** 在同一次串行读写中核对并保存可见范围和默认模型，不启动助手或操作旧会话。 */
    fun grantModel(pick: CliModelGrant, currentScope: () -> String?) {
        check(currentScope() == pick.scope)
        val rows = records()
        val agent = pick.program.name
        val target = rows.single { it.getString("id") == pick.id }
        checkedEdit(target, pick.editRevision)
        check(target.getString("revision") == pick.revision && ChannelAccess.enabled(target) &&
            ChannelAccess.available(target) && pick.model in target.getJSONArray("models").strings())
        if (target.optBoolean("account")) {
            check(target.isDeepSeek() && target.opt("signedIn") == true)
        } else {
            check(target.getString("provider") in compatible && !target.optBoolean("noAuth") &&
                !(target.opt("apiKey") as? String).isNullOrBlank())
        }

        // 未分配和已分配给同一渠道也要复核。不能把多份默认值当成尚未选择。
        val matches = rows.filter { agent in it.getJSONArray("agents").strings() }
        check(matches.size <= 1)
        val previous = matches.singleOrNull()
        check(previous?.getString("id").orEmpty() == pick.previousId)
        if (previous != null) checkedEdit(previous, pick.previousEditRevision)

        if (agent !in ChannelAccess.visible(target)) {
            // 隐藏时只新增这一个模型，不恢复历史范围，也不按界面投影重建其他助手的授权。
            val access = if (target.has("modelAccess")) target.getJSONObject("modelAccess") else JSONObject()
            target.getJSONArray("visible").put(agent)
            target.put("modelAccess", access.put(agent, JSONArray(listOf(pick.model))))
        }
        // 已可见时完全沿用当前范围，包括明确设为空列表的情形。
        validate(pick.program, target, pick.model)
        if (previous !== target) {
            if (previous != null) {
                previous.put("agents", JSONArray(previous.getJSONArray("agents").strings() - agent))
                previous.optJSONObject("choices")?.remove(agent)
                edited(previous)
            }
            target.getJSONArray("agents").put(agent)
        }
        choose(target, agent, pick.model)
        edited(target)
        check(currentScope() == pick.scope)
        write(rows)
    }

    // 账号页还允许用户主动选择旧版 DSH 登录和自定义 CLI，安装引导仍只允许 bindChoice。
    fun applySelection(program: AgentProgram, selection: CliSelection) {
        val pick = selection.pick
        assign(program, pick?.id.orEmpty(), pick?.model, pick?.revision)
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
        val pick = selection.pick ?: run {
            check(!program.requiresModelChannel)
            return null
        }
        val profile = get(pick.id)
        if (profile.getString("revision") != pick.revision && profile.has("dshHome") &&
            !profile.optBoolean("unverifiedDsh")) throw LegacyDshChanged()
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

    fun assign(program: AgentProgram, id: String, model: String? = null) = assign(program, id, model, null)

    private fun assign(program: AgentProgram, id: String, model: String?, revision: String?) {
        val rows = records()
        if (id.isNotEmpty()) {
            val selected = rows.single { it.getString("id") == id }
            if (revision != null) check(selected.getString("revision") == revision)
            if (pendingDsh(selected, program.name)) check(revision != null && model != null)
            validate(program, selected, model)
            selected.optJSONObject("reviewDsh")?.remove(program.name)
        }
        for (profile in rows) {
            val assigned = profile.getJSONArray("agents").strings()
            val selected = profile.getString("id") == id
            // 仅确认同一渠道时保留独立选模。明确传入默认模型或解除绑定才清除覆盖项。
            if (selected && program.name in assigned && model == null) continue
            val previous = assigned - program.name
            val names = if (selected) previous + program.name else previous
            if (selected || program.name in assigned) edited(profile)
            choose(profile, program.name, model.takeIf { selected })
            profile.put("agents", JSONArray(names))
        }
        write(rows)
    }
    private fun checkedEdit(row: JSONObject, ticket: String) {
        check(ticket.isNotBlank() && ticket == ChannelAccess.editRevision(row)) { "渠道已更新，请重新核对" }
    }

    fun forDetach(id: String, ticket: String): JSONObject = get(id).also {
        checkedEdit(it,ticket)
        check(!it.optBoolean("account") && it.optBoolean("linked"))
    }

    fun linked(id: String, linked: Boolean, ticket: String? = null) {
        val all = records()
        val channel = all.single { it.getString("id") == id }
        if (ticket != null) checkedEdit(channel,ticket)
        if (channel.optBoolean("linked") != linked) edited(channel)
        channel.put("linked", linked).put("usedByDsh", true)
        if (!linked) channel.remove("scopeRevision")
        write(all)
    }
    fun remove(id: String, ticket: String? = null): JSONObject {
        require(id.isNotBlank())
        val rows = records()
        val row = rows.single { it.getString("id") == id }
        if (ticket != null) checkedEdit(row,ticket)
        require(!row.optBoolean("linked") && !row.optBoolean("account"))
        write(rows.filterNot { it === row }, row)
        waiting.drop(id)
        return row
    }
    private fun assigned(program: AgentProgram): JSONObject? {
        val rows = records().filter { program.name in it.getJSONArray("agents").strings() }
        check(rows.size <= 1) { "存在多个默认渠道，请重新选择" }
        return rows.singleOrNull()?.also {
            if (pendingDsh(it, program.name)) throw LegacyDshChanged()
        }
    }

    // 仅为新对话固定用户当前指定的渠道，旧对话和分支继续使用原有选择。
    fun freshSelection(program: AgentProgram): CliSelection = freshSelection(program, null)

    private fun freshSelection(program: AgentProgram, previous: CliSelection?): CliSelection {
        // 取消默认分配后只允许沿用本次已核验的原选择。无渠道时不读取个人 CLI 登录。
        val row = assigned(program) ?: run {
            if (previous?.pick != null) return previous
            check(!program.requiresModelChannel)
            return CliSelection.personal()
        }
        val model = if (dshAccount(row)) checkNotNull(boundDshModel(row, program.name))
            else ChannelAccess.selected(row, program.name)
        val choice = AgentModelChoice(row.getString("id"), row.getString("revision"), model)
        val selection = CliSelection.launched(choice)
        conversationRoute(program, selection).binding?.requireAvailable(this)
        return selection
    }

    // “新建对话”优先采用已指定的默认值。未指定时只沿用上一会话仍合法的选择。
    // 旧渠道已注销、过期或被撤权时不得跳到其他账号，无法确认的旧历史只供查看。
    fun independentSelection(program: AgentProgram, previous: CliSelection?, route: String): CliSelection {
        check(resolvedCliRoute(route))
        if (previous?.pick != null) conversationRoute(program, previous).binding?.requireAvailable(this)
        val current = freshSelection(program, previous)
        if (previous != null) return current
        if (route == "default" || route.startsWith("default|")) return current
        val pick = checkNotNull(current.pick)
        check(route == "managed|${pick.revision}|${pick.model}" || route == pick.revision)
        return current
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

    // 原先直接给脚本的无密钥地址仍须遵守渠道开关。这里固定所选地址的身份，只用于撤权和发送前检查。
    fun directConnection(program: AgentProgram, fixed: CliSelection?): Triple<String,JSONObject,ChannelBinding?> {
        check(!program.requiresModelChannel)
        val row = if (fixed != null) pinned(program,fixed) else assigned(program)
        check(row == null || !row.optBoolean("account") && !row.optBoolean("noAuth") &&
            !row.has("apiKey") && !row.has("models"))
        val (revision, config) = connection(program,row,fixed?.pick?.model)
        val guard = if (row != null && program == AgentProgram.CUSTOM && row.optString("baseUrl").isNotBlank()) {
            check(localCustom(row))
            val model = config.getString("model")
            check(ChannelAccess.selected(row,program.name) == model)
            ChannelBinding(row.getString("id"),row.getString("revision"),model,program,false,direct = true)
        } else null
        return Triple(revision,config,guard)
    }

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
