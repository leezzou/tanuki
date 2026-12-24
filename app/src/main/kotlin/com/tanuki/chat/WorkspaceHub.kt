package com.tanuki.chat

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tanuki.runtime.*
import com.tanuki.web.*
import com.tanuki.ui.AppearancePreferenceStore
import com.tanuki.ui.AppearanceMode
import com.tanuki.ui.WorkbenchText
import com.tanuki.ui.design.WorkbenchAccent
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import io.flutter.plugin.common.MethodCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 运行时收尾期间，下载和启动阶段可能仍保存上一次的就绪文案。 */
internal fun currentLocalStage(snapshot: Snapshot): String =
    if (snapshot.service == ServiceState.STOPPING) "正在停止本机服务" else snapshot.stage

/** Flutter 只传固定操作名。宿主保存设备配置、进程权限和实际主机身份。 */
internal class WorkspaceHub(
    private val runtime: RuntimeManager, private val agents: AgentPool, private val transport: DshTransport,
    private val activity: androidx.activity.ComponentActivity
) {
    private val prefs = runtime.context.getSharedPreferences("douya-ui", Context.MODE_PRIVATE)
    private val extensions = ExtensionManager(runtime, transport, agents.remote)
    private companion object {
        // 同一进程的多个窗口共用渠道和本机 DSH，关联标记和主机变更按同一顺序完成。
        val mutations = Mutex()
    }
    private val account = DshAccount(transport, runtime, activity)
    private var revision by mutableIntStateOf(0)
    private val admin = DshSessionAdminClient(DshAdminTransportAdapter(transport::call))
    private var currentModel by mutableStateOf("")
    private var currentProvider by mutableStateOf("")
    private var modelIssue by mutableStateOf("")
    private val permissions = SessionPermissions(transport::call)
    private var permission by mutableStateOf("" to "")
    private val profiles get() = agents.accounts

    private var scannedGeneration: Long? = null
    private val accountUpdates = Mutex()

    // 登录状态、模型目录分别来自 DSH。凭据已保存并不表示远端已返回可用模型。
    private suspend fun synchronizeAccount(view: Frame, catalog: DshModelCatalog? = null): Frame = accountUpdates.withLock {
        val generation = runtime.startRequestGeneration()
        if (agents.remote || !runtime.state.value.remote.usingPhone) return@withLock view
        val provider = ChannelAccess.DEEPSEEK
        if (view["status"] != "signedIn") {
            if (view["status"] in setOf("ready", "pending")) {
                withContext(agentStorageIo) {
                    if (profiles.findAccount(provider) != null) profiles.account(provider,"DeepSeek 账号",emptyList(),"需要登录")
                }
                scannedGeneration = null
            }
            return@withLock view
        }
        val available = catalog ?: admin.models().getOrNull()
        check(runtime.startRequestGeneration() == generation && runtime.state.value.remote.usingPhone)
        val names = available?.groups?.firstOrNull { it.id == provider }?.models?.map { it.id }
            .orEmpty().filter(ChannelAccess::valid).distinct()
        val failed = available?.failures?.firstOrNull { it.id == provider }
        val warning = when {
            names.isNotEmpty() -> ""
            failed != null -> ChannelAccess.issue(failed.message)
            available == null -> "无法读取本机模型目录，请检查引擎后重试"
            else -> "DeepSeek 账号未返回可用模型，请刷新或重新登录"
        }
        withContext(agentStorageIo) { profiles.account(provider,"DeepSeek 账号",names,warning) }
        scannedGeneration = if (warning.isEmpty()) generation else null
        return@withLock view + mapOf("modelIssue" to warning, "modelCount" to names.size)
    }

    private suspend fun profileView(): Frame {
        if (!agents.remote && runtime.state.value.let { it.remote.usingPhone && it.service == ServiceState.RUNNING } &&
            scannedGeneration != runtime.startRequestGeneration()) {
            kotlinx.coroutines.withTimeoutOrNull(6000) {
                val view=account.state()
                synchronizeAccount(view)
                if (view["status"]=="ready") scannedGeneration=runtime.startRequestGeneration()
            }
        }
        return withContext(agentStorageIo) {
            mapOf("profiles" to profiles.list(), "compatible" to AccountProfiles.shared, "defaults" to ModelChannel.defaults,
                "accessClients" to ChannelAccess.all,
                "planState" to if (!agents.remote && runtime.state.value.remote.usingPhone)
                    (runtime.context.applicationContext as com.tanuki.TanukiApp).planAccounts.frame()
                    else emptyMap<String,Any>())
        }
    }

    private suspend fun permitted(provider: String, model: String): Boolean {
        if (agents.remote || provider.isEmpty()) return true
        return withContext(agentStorageIo) {
            val profile = when {
                provider == ChannelAccess.DEEPSEEK -> profiles.findAccount(provider) ?: return@withContext true
                provider.startsWith("douya-") -> runCatching { profiles.get(provider.removePrefix("douya-")) }.getOrNull()?.takeIf { it.optBoolean("linked") || it.isPlan() }
                    ?: return@withContext false
                else -> return@withContext true
            }
            ChannelAccess.allowed(profile, ChannelAccess.DSH, model)
        }
    }

    private suspend fun readSelection(session: String) {
        val snapshot = transport.call("session/projections",
            JSONObject().put("request", JSONObject().put("sessionId", session))) as JSONObject
        permission = session to SessionPermissions.current(snapshot)
        val model = snapshot.optJSONObject("values")?.optJSONObject("modelSelection")
        val active = model?.optJSONObject("next")?.takeIf { it.optString("model").isNotBlank() }
            ?: model?.optJSONObject("lastUsed")?.takeIf { it.optString("model").isNotBlank() }
        val fallback = if (active == null) admin.models().getOrThrow().default else null
        currentModel = active?.optString("model") ?: fallback?.model.orEmpty()
        currentProvider = active?.optString("provider") ?: fallback?.provider.orEmpty()
    }

    // 发送前以本次会话的投影为准。切换窗口、暂停或删除当前渠道后不能沿用旧的界面状态。
    suspend fun authorizeMessage(session: String?): Boolean = mutations.withLock {
        if (agents.current != null || agents.remote) return@withLock true
        if (session.isNullOrBlank()) return@withLock false
        try {
            readSelection(session)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            modelIssue = "无法核对当前模型，请重新连接"
            return@withLock false
        }
        val ok = currentProvider.isNotBlank() && currentModel.isNotBlank() && permitted(currentProvider, currentModel)
        modelIssue = when {
            ok -> ""
            currentProvider.isBlank() || currentModel.isBlank() -> "先选择一个可用模型"
            else -> "此渠道已暂停或未对 DSH 开放，请切换模型"
        }
        ok
    }

    private suspend fun hostCatalog(): Frame {
        val available=admin.models().getOrThrow()
        if (!agents.remote && available.groups.any { it.id == ChannelAccess.DEEPSEEK }) {
            synchronizeAccount(mapOf("status" to "signedIn"),available)
        }
        val filtered = if (agents.remote) emptyMap() else withContext(agentStorageIo) {
            profiles.list().associate { row ->
                val key = if (row["account"]==true && row["provider"]==ChannelAccess.DEEPSEEK) row["provider"] else "douya-${row["id"]}"
                key to row
            }
        }
        val models = available.groups.flatMap { group ->
            val row=filtered[group.id]
            if (row == null && !agents.remote && group.id.startsWith("douya-")) return@flatMap emptyList()
            // 本地有记录的渠道由同一个选择器绘制，不能从主机目录绕过授权。
            val policy = row?.let { JSONObject(it) }
            group.models.filter { model -> policy==null || ChannelAccess.allowed(policy,ChannelAccess.DSH,model.id) }
                .map { model ->
                    mapOf("provider" to group.id, "label" to group.name, "model" to model.id, "name" to model.name,
                        "efforts" to model.efforts.map { mapOf("id" to it.id, "name" to it.name) },
                        "defaultEffort" to model.defaultEffort)
                }
        }
        val failures = available.failures.filter { it.id !in filtered || filtered[it.id]?.get("enabled") == true }.map {
            val label=if (it.id==ChannelAccess.DEEPSEEK) "DeepSeek 账号" else it.name.take(80)
            mapOf("provider" to it.id, "label" to label, "issue" to ChannelAccess.issue(it.message))
        }
        return mapOf("models" to models, "failures" to failures, "profiles" to filtered.values.toList())
    }

    private suspend fun applyChannel(id: String, session: String?, remove: Boolean) {
        check(!agents.remote && runtime.state.value.remote.usingPhone)
        val profile = withContext(agentStorageIo) { if (remove) profiles.get(id) else profiles.selected(id, "DSH") }
        val official=profile.optBoolean("account")
        val route=when { profile.isPlan() -> planProviderId(id); official -> profile.getString("provider"); else -> "douya-$id" }
        if (official) require(!remove && (route == ChannelAccess.DEEPSEEK || profile.isPlan()))
        if (!remove) {
            require(official || profile.optBoolean("noAuth") || profile.optString("apiKey").isNotBlank())
            if (session.isNullOrBlank()) {
                prefs.edit().putString("pendingModel", id).apply()
                currentModel = profile.getString("model")
                currentProvider = route
                // 已选模型等待首个会话绑定，属于正常状态。\n                modelIssue = ""
                return
            }
            // 标记已开始同步，中途失败也保留清理凭据的入口。
            if (!official) withContext(agentStorageIo) { profiles.linked(id, true) }
        }
        if (official) {
            if (profile.isPlan()) {
                // 登录刚结束时先同步宿主可见模型，再切换该对话的模型。
                ChannelHost.refreshPlans()
                check(kotlinx.coroutines.withTimeoutOrNull(6000) {
                    while (admin.models().getOrThrow().groups.none { group ->
                        group.id==route && group.models.any { it.id==profile.getString("model") }
                    }) kotlinx.coroutines.delay(150)
                    true
                }==true)
            }
            admin.selectModel(requireNotNull(session),DshModelSelection(route,profile.getString("model"),null)).getOrThrow()
        } else ModelChannel.applyDsh(transport, profile, session, remove)
        if (remove) withContext(agentStorageIo) { profiles.linked(id, false) }
        if (!remove || prefs.getString("pendingModel", "") == id) prefs.edit().remove("pendingModel").apply()
        if (!remove) {
            currentModel = profile.getString("model")
            currentProvider = route
            modelIssue = ""
        } else if (currentProvider == route) {
            modelIssue = "渠道已移除，请切换模型"
        }
    }

    suspend fun refreshModel(session: String?) = mutations.withLock {
        currentModel = ""
        currentProvider = ""
        modelIssue = ""
        permission = "" to ""
        val pending = if (agents.remote) "" else prefs.getString("pendingModel", "").orEmpty()
        try {
            if (pending.isNotEmpty() && runtime.state.value.remote.usingPhone) {
                applyChannel(pending, session, false)
            }
            if (session.isNullOrBlank()) {
                return@withLock
            }
            readSelection(session)
            if (!permitted(currentProvider,currentModel)) modelIssue = "此渠道已暂停或未对 DSH 开放，请切换模型"
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            if (pending.isNotEmpty() && currentProvider.isBlank()) modelIssue = "渠道同步失败，请点切换模型重试"
        }
    }

    fun modelFrame(session: String?): Frame = mapOf(
        "currentModel" to currentModel, "currentProvider" to currentProvider, "modelIssue" to modelIssue,
        "currentPermission" to permission.second.takeIf { permission.first == session }.orEmpty()
    )


    fun frame(s: Snapshot, guide: Boolean, space: Long, preparation: String): Frame {
        val mode = EngineLaunchPreferences.read(runtime.context)
        return mapOf(
            "preferences" to revision, "simple" to prefs.getBoolean("simple", true),
            "reduceMotion" to prefs.getBoolean("reduceMotion", false), "needsGuide" to guide,
            "space" to space, "prepare" to preparation, "engine" to mode.name,
            "engines" to EngineLaunchMode.entries.map { mapOf("name" to it.name, "label" to it.title,
                "restriction" to EngineLaunchPreferences.restriction(runtime.context, it)) },
            "ubuntu" to s.ubuntu, "node" to s.node, "dsh" to s.dsh, "candidate" to s.candidate,
            "updateAvailable" to (s.update == UpdateState.AVAILABLE && s.candidate.isNotBlank()),
            "preparingComponents" to s.preparingComponents, "phasePercent" to s.phasePercent,
            "serviceStarting" to (s.remote.usingPhone && s.service == ServiceState.STARTING),
            "serviceStopping" to (s.remote.usingPhone && s.service == ServiceState.STOPPING),
            "serviceFailed" to (s.remote.usingPhone && s.service in setOf(ServiceState.FAILED, ServiceState.INTERRUPTED)),
            "autoStart" to runtime.context.getSharedPreferences("runtime",0).getBoolean(EarlyRuntimeStart.PREFERENCE,true),
            "stage" to currentLocalStage(s), "failure" to (s.failure?.title ?: ""),
            "received" to (s.download?.received ?: s.bytes), "total" to (s.download?.total ?: s.total),
            "elapsed" to if (s.operationActive && s.timing.startedAtMillis > 0)
                (SystemClock.elapsedRealtime() - s.timing.startedAtMillis).coerceAtLeast(0) / 1000 else 0
        )
    }

    suspend fun handle(call: MethodCall, selected: String?, command: (String) -> Unit,
                       permissionAvailable: () -> Boolean): Any? {
        if (call.method.startsWith("hubPlan")) {
            check(!agents.remote && runtime.state.value.remote.usingPhone)
            val plans = (runtime.context.applicationContext as com.tanuki.TanukiApp).planAccounts
            if (call.method == "hubPlanCatalog") {
                val thread = agents.current
                val program = thread?.program?.name ?: ChannelAccess.DSH
                require(program == call.argument<String>("program"))
                val rows = plans.broker.picker(program, call.argument<String>("profileId")) {
                    runtime.state.value.remote.usingPhone
                }
                check(!agents.remote && agents.current === thread && runtime.state.value.remote.usingPhone)
                return mapOf("profiles" to rows)
            }
            return plans.perform(activity,call)
        }
        if (call.method.startsWith("hubExt")) return extensions.handle(call, selected)
        fun arg(key: String) = requireNotNull(call.argument<String>(key))
        return when (call.method) {
            "hubAccountState", "hubAccountStart", "hubAccountCancel" -> {
                check(!agents.remote && runtime.state.value.remote.usingPhone)
                val result = when (call.method) {
                    "hubAccountState" -> account.state()
                    "hubAccountStart" -> account.start()
                    else -> account.cancel()
                }
                synchronizeAccount(result)
            }
            "hubOption" -> {
                val key = arg("key")
                require(key in setOf("simple", "reduceMotion", "autoStart"))
                val enabled = call.argument<Boolean>("enabled") == true
                if (key == "autoStart") runtime.context.getSharedPreferences("runtime",0)
                    .edit().putBoolean(EarlyRuntimeStart.PREFERENCE,enabled).apply()
                else prefs.edit().putBoolean(key, enabled).apply()
                revision++
                null
            }
            "hubAppearance" -> {
                val store = AppearancePreferenceStore.get(runtime.context)
                when (arg("key")) {
                    "mode" -> store.select(AppearanceMode.entries.first { it.storedValue == arg("value") })
                    "accent" -> store.selectAccent(requireNotNull(WorkbenchAccent.fromId(arg("value"))))
                    "text" -> store.selectText(requireNotNull(WorkbenchText.fromValue(arg("value"))))
                    "reset" -> store.reset()
                    "reload" -> store.reload()
                    else -> error("未知的外观选项")
                }
                null
            }
            "hubEngine" -> {
                val mode = EngineLaunchMode.valueOf(arg("value"))
                check(EngineLaunchPreferences.restriction(runtime.context, mode) == null)
                EngineLaunchPreferences.select(runtime.context, mode)
                revision++
                null
            }
            "hubGuide", "hubNext", "hubBack", "hubSkip", "hubDone", "hubPrepare", "hubCancel", "hubRemote", "hubCheck", "hubStop" -> {
                command(call.method)
                null
            }
            "hubPermissions", "hubSelectPermission" -> mutations.withLock {
                require(selected != null && agents.current == null && !agents.relayOnly && permissionAvailable())
                if (call.method == "hubPermissions") {
                    val view = permissions.read(selected)
                    check(permissionAvailable())
                    permission = selected to (view["current"] as String)
                    view
                } else {
                    val applied = permissions.select(selected, arg("previous"), arg("preset"),
                        call.argument<Boolean>("confirmed") == true, permissionAvailable)
                    permission = selected to applied
                    applied
                }
            }
            "hubCatalog" -> hostCatalog()
            "hubSelectModel" -> mutations.withLock {
                require(agents.current == null && selected != null)
                val choice = DshModelSelection(arg("provider"), arg("model"), call.argument<String>("effort"))
                require(choice.provider.isNotBlank() && choice.model.isNotBlank())
                require(permitted(choice.provider, choice.model))
                val applied = admin.selectModel(selected, choice).getOrThrow()
                currentModel = applied.model
                currentProvider = applied.provider
                if (!agents.remote) prefs.edit().remove("pendingModel").apply()
                modelIssue = ""
                null
            }
            "hubBindAgent" -> mutations.withLock {
                require(!agents.remote && runtime.state.value.remote.usingPhone)
                val program = AgentProgram.valueOf(arg("program"))
                val id = arg("profileId")
                val model = call.argument<String>("model")
                withContext(agentStorageIo) { profiles.assign(program, id, model) }
                null
            }
            "hubSelectCli" -> mutations.withLock {
                val thread = requireNotNull(agents.current)
                require(!agents.remote && !thread.running && !thread.loading)
                val id = arg("profileId")
                val model = call.argument<String>("model")
                withContext(agentStorageIo) { profiles.assign(thread.program, id, model) }
                require(agents.current === thread && !thread.running)
                agents.archive(thread)
                agents.start(thread.program)
                null
            }
            "hubProfiles" -> profileView()
            "hubAccess" -> mutations.withLock {
                require(!agents.remote && runtime.state.value.remote.usingPhone)
                val id=arg("profileId")
                val patch=requireNotNull(call.argument<Map<String, Any?>>("access"))
                val (before,preview) = withContext(agentStorageIo) { profiles.get(id) to profiles.accessPreview(id,patch) }
                val affectingDsh = ChannelAccess.dshScopeChanged(before,preview)
                if (affectingDsh) ModelChannel.syncScope(transport, preview)
                withContext(agentStorageIo) { profiles.changeAccess(id,patch) }
                if (preview.isPlan()) ChannelHost.refreshPlans()
                if (!ChannelAccess.allowed(preview,"DSH") && prefs.getString("pendingModel","")==id) {
                    prefs.edit().remove("pendingModel").apply()
                }
                if (currentProvider == "douya-$id" || currentProvider == preview.optString("provider") && preview.optBoolean("account")) {
                    if (!ChannelAccess.allowed(preview,"DSH",currentModel)) {
                        modelIssue="此渠道已暂停或未对 DSH 开放，请切换模型"
                    } else if (modelIssue.startsWith("此渠道")) modelIssue=""
                }
                null
            }
            "hubSave" -> mutations.withLock {
                val data = requireNotNull(call.argument<Map<String, Any?>>("profile"))
                val id = withContext(agentStorageIo) { profiles.save(data) }
                if (call.argument<Boolean>("useDsh") == true) {
                    try { applyChannel(id, selected, false) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        modelIssue = "已保存，请在切换模型中重新应用"
                        return@withLock "saved"
                    }
                } else if (prefs.getString("pendingModel", "") == id) {
                    prefs.edit().remove("pendingModel").apply()
                    currentModel = ""
                    modelIssue = ""
                }
                "ok"
            }
            "hubSavedModels" -> {
                require(!agents.remote && runtime.state.value.remote.usingPhone)
                val id = arg("profileId")
                val profile = withContext(agentStorageIo) { profiles.get(id) }
                val program=call.argument<String>("program") ?: agents.current?.program?.name ?: "DSH"
                require(ChannelAccess.allowed(profile,program))
                if (profile.has("models")) ChannelAccess.filter(profile,program)
                else withContext(Dispatchers.IO) { ModelChannel.models(profile) }
            }
            "hubModels" -> {
                val data = requireNotNull(call.argument<Map<String, Any?>>("profile"))
                val profile = withContext(agentStorageIo) { profiles.preview(data) }
                withContext(Dispatchers.IO) { ModelChannel.models(profile) }
            }
            "hubApplyDsh", "hubRemoveDsh", "hubDelete" -> mutations.withLock {
                val id = arg("profileId")
                if (call.method == "hubDelete") {
                    withContext(agentStorageIo) { profiles.remove(id) }
                    if (prefs.getString("pendingModel", "") == id) {
                        prefs.edit().remove("pendingModel").apply()
                        currentModel = ""
                        modelIssue = ""
                    }
                } else {
                    if (call.method == "hubApplyDsh" && !agents.remote && runtime.state.value.remote.usingPhone) {
                        call.argument<String>("model")?.let { model ->
                            withContext(agentStorageIo) { profiles.chooseDsh(id, model) }
                        }
                    }
                    applyChannel(id, selected, call.method == "hubRemoveDsh")
                }
                null
            }
            else -> error("未知操作")
        }
    }
}
