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

/** Flutter 只传固定操作名。宿主保存设备配置、进程权限和实际主机身份。 */
internal class WorkspaceHub(
    private val runtime: RuntimeManager, private val agents: AgentPool, private val transport: DshTransport,
    activity: androidx.activity.ComponentActivity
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

    private suspend fun applyChannel(id: String, session: String?, remove: Boolean) {
        check(!agents.remote && runtime.state.value.remote.usingPhone)
        val profile = withContext(agentStorageIo) { profiles.selected(id, "DSH") }
        if (!remove) {
            require(profile.getString("provider") != "google")
            require(profile.optBoolean("noAuth") || profile.optString("apiKey").isNotBlank())
            if (session.isNullOrBlank()) {
                prefs.edit().putString("pendingModel", id).apply()
                currentModel = profile.getString("model")
                currentProvider = "douya-$id"
                modelIssue = "新建本机 DSH 对话后自动应用"
                return
            }
            // 标记已开始同步，中途失败也保留清理凭据的入口。
            withContext(agentStorageIo) { profiles.linked(id, true) }
        }
        ModelChannel.applyDsh(transport, profile, session, remove)
        if (remove) withContext(agentStorageIo) { profiles.linked(id, false) }
        if (!remove || prefs.getString("pendingModel", "") == id) prefs.edit().remove("pendingModel").apply()
        currentModel = if (remove) "" else profile.getString("model")
        currentProvider = if (remove) "" else "douya-$id"
        modelIssue = ""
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
            val snapshot = transport.call("session/projections",
                JSONObject().put("request", JSONObject().put("sessionId", session))) as JSONObject
            permission = session to SessionPermissions.current(snapshot)
            val model = snapshot.optJSONObject("values")?.optJSONObject("modelSelection")
            val active = model?.optJSONObject("next")?.takeIf { it.optString("model").isNotBlank() }
                ?: model?.optJSONObject("lastUsed")?.takeIf { it.optString("model").isNotBlank() }
            val fallback = if (active == null) admin.models().getOrNull()?.default else null
            currentModel = active?.optString("model") ?: fallback?.model.orEmpty()
            currentProvider = active?.optString("provider") ?: fallback?.provider.orEmpty()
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
            "stage" to s.stage, "failure" to (s.failure?.title ?: ""),
            "received" to (s.download?.received ?: s.bytes), "total" to (s.download?.total ?: s.total),
            "elapsed" to if (s.operationActive && s.timing.startedAtMillis > 0)
                (SystemClock.elapsedRealtime() - s.timing.startedAtMillis).coerceAtLeast(0) / 1000 else 0
        )
    }

    suspend fun handle(call: MethodCall, selected: String?, command: (String) -> Unit,
                       permissionAvailable: () -> Boolean): Any? {
        if (call.method.startsWith("hubExt")) return extensions.handle(call, selected)
        fun arg(key: String) = requireNotNull(call.argument<String>(key))
        return when (call.method) {
            "hubAccountState", "hubAccountStart", "hubAccountCancel" -> {
                check(!agents.remote && runtime.state.value.remote.usingPhone)
                when (call.method) {
                    "hubAccountState" -> account.state()
                    "hubAccountStart" -> account.start()
                    else -> account.cancel()
                }
            }
            "hubOption" -> {
                val key = arg("key")
                require(key in setOf("simple", "reduceMotion"))
                prefs.edit().putBoolean(key, call.argument<Boolean>("enabled") == true).apply()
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
            "hubCatalog" -> {
                admin.models().getOrThrow().groups.flatMap { group ->
                    group.models.map { model ->
                        mapOf("provider" to group.id, "label" to group.name, "model" to model.id, "name" to model.name,
                            "efforts" to model.efforts.map { mapOf("id" to it.id, "name" to it.name) },
                            "defaultEffort" to model.defaultEffort)
                    }
                }
            }
            "hubSelectModel" -> mutations.withLock {
                require(agents.current == null && selected != null)
                val choice = DshModelSelection(arg("provider"), arg("model"), call.argument<String>("effort"))
                require(choice.provider.isNotBlank() && choice.model.isNotBlank())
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
            "hubProfiles" -> withContext(agentStorageIo) {
                mapOf("profiles" to profiles.list(), "compatible" to AccountProfiles.compatible, "defaults" to ModelChannel.defaults)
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
                withContext(Dispatchers.IO) { ModelChannel.models(profile) }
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
