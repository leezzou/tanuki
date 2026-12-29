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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// 自动清点只读本机免 Root 环境。手动后端降级、停止或正在安装时保留选择器。
internal fun RuntimePicker.canInspectPhone(engine: String?) =
    engine != null && engine == decision.active && !fallback && !inUse &&
        options.any { it.id == engine && it.available && !it.privileged }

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
    private val recovery = lazy { com.tanuki.agents.ProjectRecovery(runtime) }
    private var previewEpoch = 0L
    private val runtimeStop = RuntimeStopPlan(runtime, agents) {
        activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED
    }

    fun dismissRecovery() {
        runtimeStop.invalidate()
        previewEpoch++
        if (recovery.isInitialized()) recovery.value.dismiss()
    }

    // 恢复正文仅返回给当前本机页面，不使用对话状态、归档或助手工具通道。
    private suspend fun recover(call: MethodCall): Map<String,Any?> {
        val unavailable = mapOf("status" to "unavailable")
        val args = call.arguments as? Map<*, *> ?: return unavailable
        val action = args["action"] as? String ?: return unavailable
        val fields = when (action) {
            "list", "dismiss" -> setOf("id", "action")
            "preview" -> setOf("id", "action", "item")
            "save" -> setOf("id", "action", "ticket")
            else -> return unavailable
        }
        if (args.keys != fields) return unavailable
        if (action == "dismiss") {
            dismissRecovery()
            return mapOf("status" to "ok")
        }
        fun allowed() = !agents.remote && runtime.state.value.remote.usingPhone &&
            activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED
        if (!allowed()) return unavailable
        val stamp = ++previewEpoch
        val result = when (action) {
            "list" -> recovery.value.list()
            "preview" -> recovery.value.preview(args["item"] as? String ?: return unavailable)
            else -> recovery.value.save(args["ticket"] as? String ?: return unavailable)
        }
        if (stamp == previewEpoch && allowed()) return result
        if (action == "preview") dismissRecovery()
        // 保存期间即使失去焦点也不能把已经落盘的结果误报为可重试。
        return if (action == "save") mapOf("status" to "uncertain") else unavailable
    }
    private companion object {
        // 同一进程的多个窗口共用渠道和本机 DSH，关联标记和主机变更按同一顺序完成。
        val mutations = Mutex()
    }
    private val account = DshAccount(transport, runtime, activity)
    private var revision by mutableIntStateOf(0)
    private val runtimeSettings = runtime.context.getSharedPreferences("runtime", Context.MODE_PRIVATE)
    // 两个入口观察同一个状态，切换原生设置与 Flutter 页面时不再显示旧值。
    var launchDsh by mutableStateOf(runtimeSettings.getBoolean(EarlyRuntimeStart.PREFERENCE, true))
        private set

    fun changeDshLaunch(enabled: Boolean) {
        runtimeSettings.edit().putBoolean(EarlyRuntimeStart.PREFERENCE, enabled).apply()
        launchDsh = enabled
    }

    private var channelRevision by mutableIntStateOf(0)
    private val admin = DshSessionAdminClient(DshAdminTransportAdapter(transport::call))
    private var currentModel by mutableStateOf("")
    private var currentProvider by mutableStateOf("")
    private var modelIssue by mutableStateOf("")
    private var modelStatus by mutableStateOf(DshModelStatus.READY)
    private val permissions = SessionPermissions(transport::call)
    private var permission by mutableStateOf("" to "")
    private val profiles get() = agents.accounts

    private var scannedGeneration: Long? = null
    private val accountUpdates = Mutex()
    private val modelCatalog = ModelCatalog()
    private val modelSpecReceipts = ModelSpecReceipts()
    private val modelProbes by lazy {
        ModelProbes(profiles, { (runtime.context.applicationContext as com.tanuki.TanukiApp).planAccounts.broker })
    }

    // 登录状态、模型目录分别来自 DSH。凭据已保存并不表示远端已返回可用模型。
    private suspend fun synchronizeAccount(
        view: Frame, catalog: DshModelCatalog? = null, generation: Long = runtime.startRequestGeneration()
    ): Frame = accountUpdates.withLock {
        check(generation == runtime.startRequestGeneration())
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

    private fun localAccountGeneration(): Long? {
        val generation = runtime.startRequestGeneration()
        val current = runtime.state.value
        return generation.takeIf { !agents.remote && current.remote.usingPhone &&
            current.service == ServiceState.RUNNING && it == runtime.startRequestGeneration() }
    }

    // hubProfiles 只查本机记录。连接中的 DSH 另行更新，未安装或离线不启动它。
    private suspend fun profileView(): Frame {
        val refreshDshAccount = localAccountGeneration()?.let { it != scannedGeneration } == true
        return withContext(agentStorageIo) {
            val agy = agents.managedAntigravityReady
            mapOf("profiles" to profiles.list(), "compatible" to AccountProfiles.forHost(agy),
                "refreshDshAccount" to refreshDshAccount,
                "managedAntigravity" to agy, "defaults" to ModelChannel.defaults,
                "accessClients" to ChannelAccess.all,
                "deepSeekState" to if (!agents.remote && runtime.state.value.remote.usingPhone)
                    (runtime.context.applicationContext as com.tanuki.TanukiApp).deepSeekAccounts.frame()
                    else emptyMap<String,Any>(),
                "planState" to if (!agents.remote && runtime.state.value.remote.usingPhone)
                    (runtime.context.applicationContext as com.tanuki.TanukiApp).planAccounts.frame()
                    else emptyMap<String,Any>())
        }
    }

    // 在 mutations 内执行。远端主机不得接收手机里待同步的配置。
    private suspend fun syncScopes(id: String? = null) {
        val state = runtime.state.value
        if (agents.remote || !state.remote.usingPhone || state.service != ServiceState.RUNNING) return
        kotlinx.coroutines.withTimeoutOrNull(6000) {
            ModelChannel.syncPending(transport, profiles, id) { channelRevision++ }
        }
    }

    private suspend fun selectionStatus(provider: String, model: String, picker: MethodCall? = null): DshModelStatus {
        if (agents.remote) return DshModelStatus.READY
        // 读取会话和默认模型成功后才判断未选，启动首帧和同步期间保留正常的连接流程。
        if (provider.isBlank() || model.isBlank()) return DshModelStatus.UNSELECTED
        return withContext(agentStorageIo) {
            val profile = when {
                provider == ChannelAccess.DEEPSEEK -> profiles.findAccount(provider)
                    ?: if (picker?.hasArgument("profileId") == true) throw DshSelectionChanged()
                       else return@withContext DshModelStatus.READY
                provider.startsWith("douya-") -> profiles.find(provider.removePrefix("douya-"))
                    ?.takeIf { it.optBoolean("linked") || it.isHosted() }
                else -> return@withContext DshModelStatus.READY
            }
            // 已同步的模型也可以从推理强度入口选择，必须和普通渠道使用同一授权。
            if (picker != null && (picker.argument<String>("scope") != agents.scopeId ||
                    !profile.matchesChannelRevision(picker.argument("profileId"), picker.argument("revision")))) {
                throw DshSelectionChanged()
            }
            DshModelStatus.of(profile, model)
        }
    }

    private fun showSelection(model: String = "", provider: String = "", status: DshModelStatus = DshModelStatus.READY) {
        currentModel = model
        currentProvider = provider
        modelStatus = status
        modelIssue = ""
    }

    // 老版只存渠道编号。保留需重选的标志，不能用今天的凭据或默认模型补全。
    private suspend fun waitingFor(session: String?): WaitingDshModel? {
        if (agents.remote || !runtime.state.value.remote.usingPhone) return null
        val legacy = prefs.getString("pendingModel", "").orEmpty()
        return withContext(agentStorageIo) {
            if (legacy.isNotBlank()) {
                profiles.waiting.importUnverified(legacy)
                prefs.edit().remove("pendingModel").apply()
            }
            profiles.waiting.forSession(session)
        }
    }

    private suspend fun forgetWaiting(id: String? = null, session: String? = null): Boolean {
        if (agents.remote) return false
        val legacy = prefs.getString("pendingModel", "").orEmpty()
        val clear = legacy.isNotBlank() && (id == null || id == legacy)
        if (clear) prefs.edit().remove("pendingModel").apply()
        return withContext(agentStorageIo) { profiles.waiting.drop(id, session) } || clear
    }

    private suspend fun readSelectionStatus(session: String) {
        readSelection(session)
        modelStatus = selectionStatus(currentProvider, currentModel)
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

    private fun verifier(current: (String) -> Boolean) = DshModelVerifier(profiles, transport) {
        !agents.remote && runtime.state.value.remote.usingPhone && current(it)
    }

    private suspend fun receipt(session: String?): DshModelAck? {
        if (session.isNullOrBlank() || agents.remote) return null
        if (!runtime.state.value.remote.usingPhone) throw DshSelectionChanged()
        return withContext(agentStorageIo) { profiles.waiting.receipt(session) }
    }

    private fun showConfirmed(session: String, selection: DshModelSelection, projection: DshModelProjection) {
        permission = session to projection.permission
        showSelection(selection.model, selection.provider)
    }

    // 仅本机 DSH 才能访问手机上的选模记录。其他会话即使同名也不能解除当前会话的待核验状态。
    suspend fun authorizeMessage(session: String?, current: (String) -> Boolean): Boolean {
        if (agents.current != null || agents.remote) return true
        if (session.isNullOrBlank() || !current(session)) return false
        return mutations.withLock { authorizeLocal(session, current) }
    }

    /** 团队复核和投递与本机选模串行，远端不读取或同步手机渠道。 */
    suspend fun submitTeam(
        session: String, child: String?, current: (String) -> Boolean, submit: suspend () -> Unit
    ): Boolean {
        if (!current(session) || agents.current != null) return false
        if (agents.remote) {
            if (!runtime.state.value.remote.connected) return false
            submit()
            return true
        }
        return mutations.withLock {
            transport.submitLocalTeam(profiles, session, child, {
                current(session) && runtime.state.value.remote.usingPhone && prefs.getString("pendingModel", "").isNullOrBlank()
            }, submit)
        }
    }

    private suspend fun authorizeLocal(session: String, current: (String) -> Boolean): Boolean {
        try {
            if (!current(session) || !runtime.state.value.remote.usingPhone) throw DshSelectionChanged()
            val pending = waitingFor(session)
            var pick = receipt(session)
            (pick?.id ?: pending?.id)?.let { syncScopes(it) }
            if (pick == null && pending != null) {
                if (!restoreWaiting(pending, session, current)) {
                    modelIssue = "${modelStatus.label}，请切换模型"
                    return false
                }
                pick = receipt(session) ?: throw DshSelectionChanged()
            }
            if (pick != null) {
                // 首发只读复核，不重放选模。旧模型即使本身可用也不代表用户授权了此轮。
                showConfirmed(session, pick.selection, verifier(current).verify(pick, sending = true))
                return true
            }
            readSelectionStatus(session)
            if (modelStatus == DshModelStatus.SYNCING) {
                syncScopes(currentProvider.removePrefix("douya-"))
                modelStatus = selectionStatus(currentProvider, currentModel)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: DshSelectionChanged) {
            showSelection(status = DshModelStatus.CHANGED)
            modelIssue = "未能确认本轮模型，请重新选择"
            return false
        } catch (_: Exception) {
            modelIssue = "无法核对当前模型，请重新连接"
            return false
        }
        val ok = currentProvider.isNotBlank() && currentModel.isNotBlank() && modelStatus == DshModelStatus.READY
        modelIssue = when {
            ok -> ""
            currentProvider.isBlank() || currentModel.isBlank() -> "先选择一个可用模型"
            else -> "${modelStatus.label}，请切换模型"
        }
        return ok && current(session) && runtime.state.value.remote.usingPhone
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
            val pin = if (row == null) emptyMap() else mapOf("profileId" to row["id"], "revision" to row["revision"])
            group.models.filter { model -> policy==null || ChannelAccess.allowed(policy,ChannelAccess.DSH,model.id) }
                .map { model ->
                    mapOf("provider" to group.id, "label" to group.name, "model" to model.id, "name" to model.name,
                        "efforts" to model.efforts.map { mapOf("id" to it.id, "name" to it.name) },
                        "defaultEffort" to model.defaultEffort) + pin
                }
        }
        val failures = available.failures.filter { it.id !in filtered || filtered[it.id]?.get("enabled") == true }.map {
            val label=if (it.id==ChannelAccess.DEEPSEEK) "DeepSeek 账号" else it.name.take(80)
            mapOf("provider" to it.id, "label" to label, "issue" to ChannelAccess.issue(it.message))
        }
        return mapOf("models" to models, "failures" to failures, "profiles" to filtered.values.toList())
    }

    private fun channelRoute(profile: JSONObject): String = profile.dshRoute()

    // 待应用项要按原模型核验。不可用时绝不借用目录首项、另一个渠道或另一条会话。
    private suspend fun restoreWaiting(
        waiting: WaitingDshModel, session: String?, current: (String) -> Boolean
    ): Boolean {
        val row = withContext(agentStorageIo) { profiles.find(waiting.id) }
        val status = waiting.status(row)
        if (row == null || status != DshModelStatus.READY || session.isNullOrBlank()) {
            showSelection(waiting.model, row?.let(::channelRoute).orEmpty(), status)
            return status == DshModelStatus.READY
        }
        applyProfile(row.put("model", waiting.model), session, false, current)
        return true
    }

    private suspend fun applyChannel(
        id: String, session: String?, remove: Boolean, current: (String) -> Boolean = { false }
    ) {
        val profile = withContext(agentStorageIo) { if (remove) profiles.get(id) else profiles.selected(id, ChannelAccess.DSH) }
        applyProfile(profile, session, remove, current)
    }

    private suspend fun applyProfile(
        profile: JSONObject, session: String?, remove: Boolean, current: (String) -> Boolean = { false }
    ) {
        check(!agents.remote && runtime.state.value.remote.usingPhone)
        val id = profile.getString("id")
        val official = profile.optBoolean("account")
        val route = channelRoute(profile)
        if (official) require(!remove && (route == ChannelAccess.DEEPSEEK || profile.isHosted()))
        if (!remove) {
            require(official || profile.optBoolean("noAuth") || profile.optString("apiKey").isNotBlank())
            if (session.isNullOrBlank()) {
                withContext(agentStorageIo) {
                    profiles.waiting.remember(id, profile.getString("model"), profile.getString("revision"))
                }
                prefs.edit().remove("pendingModel").apply()
                showSelection(profile.getString("model"), route)
                return
            }
            if (!current(session)) throw DshSelectionChanged()
            // 标记已开始同步，中途失败也保留清理凭据的入口。
            if (!official) withContext(agentStorageIo) { profiles.linked(id, true) }
        }
        if (remove) {
            ModelChannel.applyDsh(transport, profile, session, true)
            withContext(agentStorageIo) { profiles.linked(id, false, ChannelAccess.editRevision(profile)) }
            forgetWaiting(id)
            if (currentProvider == route) showSelection(status = DshModelStatus.UNAVAILABLE)
            return
        }
        val target = requireNotNull(session)
        if (prefs.contains("pendingModel")) waitingFor(target)
        val requested = DshModelSelection(route, profile.getString("model"))
        val pick = DshModelAck(target, requested, id, profile.getString("revision"))
        val projection = verifier(current).select(pick, profile.opt("scopeRevision") as? String) { verify ->
            if (profile.isHosted()) {
                // 登录刚结束时先同步宿主可见模型，再切换该对话的模型。
                ChannelHost.refreshPlans()
                check(kotlinx.coroutines.withTimeoutOrNull(6000) {
                    while (admin.models().getOrThrow().groups.none { group ->
                        group.id == route && group.models.any { it.id == requested.model }
                    }) {
                        verify()
                        kotlinx.coroutines.delay(150)
                    }
                    true
                } == true)
            }
            val actual = if (official) transport.selectAndConfirm(target, requested, verify)
                else requireNotNull(ModelChannel.applyDsh(transport, profile, target, false, verify))
            if (profile.has("scopeRevision") && withContext(agentStorageIo) { profiles.scopeApplied(profile) })
                channelRevision++
            actual
        }
        showConfirmed(target, requested, projection)
    }

    suspend fun refreshModel(session: String?, online: Boolean, current: (String) -> Boolean) = mutations.withLock {
        showSelection()
        permission = "" to ""
        var restoring = false
        try {
            if (online) syncScopes()
            if (!session.isNullOrBlank() && !current(session)) return@withLock
            val pending = waitingFor(session)
            val pick = receipt(session)
            restoring = pick != null || pending != null
            when {
                pick != null -> showConfirmed(pick.session, pick.selection, verifier(current).verify(pick, sending = false))
                pending != null -> restoreWaiting(pending, session, current)
                !session.isNullOrBlank() -> readSelectionStatus(session)
                else -> Unit
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: DshSelectionChanged) {
            showSelection(status = DshModelStatus.CHANGED)
        } catch (_: Exception) {
            if (restoring && currentProvider.isBlank()) modelIssue = "渠道同步失败，请点切换模型重试"
        }
    }

    fun modelFrame(session: String?, checking: Boolean): Frame =
        modelStatus.frame(currentModel, currentProvider, checking) + mapOf(
            "modelIssue" to if (checking) "" else modelIssue,
            "currentPermission" to permission.second.takeIf { !checking && permission.first == session }.orEmpty()
        )

    fun frame(s: Snapshot, guide: Boolean, space: Long, preparation: String): Frame {
        val picker = runtime.backends.picker()
        val actual = picker.decision.active
        return mapOf(
            "channelRevision" to channelRevision,
            "localExtensions" to (!agents.remote && s.remote.usingPhone),
            "phoneInventory" to (!agents.remote && s.remote.usingPhone && !s.operationActive &&
                !runtime.backends.stopped && picker.canInspectPhone(actual)),
            "localDshExtensions" to (!agents.remote && s.remote.usingPhone && s.service == ServiceState.RUNNING),
            "agentToolsAvailable" to (!agents.remote && s.remote.usingPhone &&
                agents.current?.let { it.program in com.tanuki.agents.DeviceToolPolicy.supported &&
                    (it.program != AgentProgram.ANTIGRAVITY || it.channel != null && agents.managedAntigravityReady)
                } == true),
            "preferences" to revision, "simple" to prefs.getBoolean("simple", true),
            "reduceMotion" to prefs.getBoolean("reduceMotion", false), "needsGuide" to guide,
            "runtimeStopped" to runtime.backends.stopped,
            "runtimeControls" to true,
            "engineManual" to picker.manualActive, "engineFallback" to picker.fallback,
            "engineUnavailable" to (actual == null),
            "engineRecommended" to (actual != null && actual == picker.decision.recommended),
            "engineVerified" to picker.decision.activeVerified,
            "space" to space, "prepare" to preparation, "engine" to actual.orEmpty(),
            "engines" to picker.options.map { option -> mapOf("name" to option.id,
                "label" to runtime.backends.find(option.id).title,
                "restriction" to option.reason.takeUnless { option.available }) },
            "ubuntu" to s.ubuntu, "node" to s.node, "dsh" to s.dsh, "candidate" to s.candidate,
            "dshUpdate" to s.update.name,
            "updateAvailable" to (s.update == UpdateState.AVAILABLE && s.candidate.isNotBlank()),
            "cancelBatch" to s.cancelBatch, "preparingComponents" to s.preparingComponents, "phasePercent" to s.phasePercent,
            "serviceStarting" to (s.remote.usingPhone && s.service == ServiceState.STARTING),
            "serviceStopping" to (s.remote.usingPhone && s.service == ServiceState.STOPPING),
            "serviceFailed" to (s.remote.usingPhone && s.service in setOf(ServiceState.FAILED, ServiceState.INTERRUPTED)),
            "autoStart" to launchDsh,
            "stage" to currentLocalStage(s), "failure" to (s.failure?.title ?: ""),
            "received" to (s.download?.received ?: s.bytes), "total" to (s.download?.total ?: s.total),
            "elapsed" to if (s.operationActive && s.timing.startedAtMillis > 0)
                (SystemClock.elapsedRealtime() - s.timing.startedAtMillis).coerceAtLeast(0) / 1000 else 0
        )
    }

    suspend fun handle(call: MethodCall, selected: String?, command: (String) -> Unit,
                       modelCurrent: (String) -> Boolean, permissionAvailable: () -> Boolean,
                       grantCurrent: (() -> Boolean)? = null): Any? {
        if (call.method == "hubRecovery") return recover(call)
        if (call.method == "hubCustomCli") return agents.customScripts(requireNotNull(call.arguments as? Map<*, *>))
        if (call.method in setOf("hubExtEditReview","hubExtEditApply","hubExtEditDismiss")) {
            val args = call.arguments as? Map<*, *> ?: return "draft_expired"
            val fields = if (call.method == "hubExtEditApply") setOf("id","draftId","preview") else setOf("id","draftId")
            if (args.keys != fields) return "draft_expired"
            return agents.reviewEdit(call.method,args["id"] as? String ?: return "draft_expired",
                args["draftId"] as? String ?: return "draft_expired", args["preview"] as? String)
        }
        if (call.method == "hubExtDecision") {
            check(!agents.remote && runtime.state.value.remote.usingPhone)
            val thread = requireNotNull(agents.current)
            return runtime.extensions.approvals.decide(thread.id,requireNotNull(call.argument<String>("request")),
                call.argument<Boolean>("allow") == true)
        }
        if (call.method.startsWith("hubExtLocal")) {
            check(!agents.remote && runtime.state.value.remote.usingPhone)
            return runtime.extensions.manage(call.method, call.arguments as? Map<*, *> ?: emptyMap<String,Any>())
        }
        if (call.method == "hubExtDevices" || call.method == "hubExtAccess") return withContext(agentStorageIo) {
            check(!agents.remote && runtime.state.value.remote.usingPhone)
            val registry = runtime.deviceTools
            if (call.method == "hubExtAccess") {
                val program = AgentProgram.valueOf(requireNotNull(call.argument<String>("program")))
                registry.change(program, requireNotNull(call.argument<String>("kind")),
                    requireNotNull(call.argument<String>("mode")), requireNotNull(call.argument<Number>("revision")).toLong())
            }
            registry.list()
        }
        if (call.method == "hubRuntime") {
            check(!agents.remote && runtime.state.value.remote.usingPhone)
            val action = requireNotNull(call.argument<String>("action"))
            val result = runtimeStop.handle(action, call.arguments as Map<*, *>)
            if (action !in setOf("read", "sample", "projects", "usage")) revision++
            return result
        }
        if (call.method.startsWith("hubDeepSeek")) {
            check(!agents.remote && runtime.state.value.remote.usingPhone)
            return (runtime.context.applicationContext as com.tanuki.TanukiApp).deepSeekAccounts.perform(activity,call)
        }
        if (call.method.startsWith("hubPlan")) {
            check(!agents.remote && runtime.state.value.remote.usingPhone)
            val plans = (runtime.context.applicationContext as com.tanuki.TanukiApp).planAccounts
            if (call.method == "hubPlanCatalog") {
                val thread = agents.current
                val program = thread?.program?.name ?: ChannelAccess.DSH
                require(program == call.argument<String>("program"))
                require(program != ChannelAccess.agy || agents.managedAntigravityReady)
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
        fun selection() = CliSelection.checked(
            call.argument("scope"), agents.scopeId, arg("profileId"),
            call.argument("revision"), call.argument("model"), call.argument<Boolean>("useDefault") == true
        )
        return when (call.method) {
            "hubAccountState", "hubAccountStart", "hubAccountCancel" -> {
                check(!agents.remote && runtime.state.value.remote.usingPhone)
                if (call.method == "hubAccountState") {
                    val generation = checkNotNull(localAccountGeneration())
                    kotlinx.coroutines.withTimeoutOrNull(6000) {
                        val view = account.state()
                        check(localAccountGeneration() == generation)
                        val result = synchronizeAccount(view, generation = generation)
                        if (view["status"] == "ready") scannedGeneration = generation
                        result
                    } ?: mapOf("status" to "unavailable")
                } else {
                    val generation = runtime.startRequestGeneration()
                    val result = if (call.method == "hubAccountStart") account.start() else account.cancel()
                    synchronizeAccount(result, generation = generation)
                }
            }
            "hubOption" -> {
                val key = arg("key")
                require(key in setOf("simple", "reduceMotion", "autoStart"))
                val enabled = call.argument<Boolean>("enabled") == true
                if (key == "autoStart") changeDshLaunch(enabled)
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
                check(!agents.remote && runtime.state.value.remote.usingPhone)
                runtime.backends.select(arg("value"))
                revision++
                null
            }
            "hubCheck", "hubStop" -> {
                check(!agents.remote && runtime.state.value.remote.usingPhone)
                command(call.method)
                null
            }
            "hubCancel" -> {
                val expected = when (val batch = (call.arguments as? Map<*, *>)?.get("batch")) {
                    is Long -> batch
                    is Int -> batch.toLong()
                    else -> return null
                }
                runtime.cancelOperation(expected)
                null
            }
            "hubGuide", "hubNext", "hubBack", "hubSkip", "hubDone", "hubPrepare", "hubInstallDsh", "hubRemote" -> {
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
                mutations.withLock {
                    syncScopes()
                    // 目录刷新可能刚好重放了离线修改，不能让当前栏仍显示「等待同步」。
                    if (modelStatus == DshModelStatus.SYNCING && !agents.remote && runtime.state.value.remote.usingPhone) {
                        val status = selectionStatus(currentProvider, currentModel)
                        if (status != DshModelStatus.SYNCING) showSelection(currentModel, currentProvider, status)
                    }
                }
                hostCatalog()
            }
            "hubSelectModel" -> mutations.withLock {
                require(agents.current == null && selected != null)
                val choice = DshModelSelection(arg("provider"), arg("model"), call.argument<String>("effort"))
                require(choice.provider.isNotBlank() && choice.model.isNotBlank())
                require(selectionStatus(choice.provider, choice.model, call) == DshModelStatus.READY)
                val projection = if (agents.remote) {
                    transport.selectAndConfirm(selected, choice) {
                        if (!modelCurrent(selected)) throw DshSelectionChanged()
                    }
                } else {
                    if (prefs.contains("pendingModel")) waitingFor(selected)
                    val pick = DshModelAck(selected, choice, call.argument("profileId"), call.argument("revision"))
                    verifier(modelCurrent).select(pick) { verify -> transport.selectAndConfirm(selected, choice, verify) }
                }
                showConfirmed(selected, choice, projection)
                null
            }
            "hubModelSpec", "hubSetModelSpec" -> {
                val current = requireNotNull(grantCurrent)
                val scope = arg("scope")
                val model = arg("modelId")
                fun selected() = !agents.remote && runtime.state.value.remote.usingPhone &&
                    scope.isNotBlank() && scope == agents.scopeId && current()
                require(selected() && call.argument<Int>("v") == 1)
                val result = mutations.withLock {
                    withContext(agentStorageIo) {
                        val row = profiles.get(arg("profileId"))
                        require(ModelSpecStore.supports(row) &&
                            (!row.optBoolean("account") || row.optBoolean("signedIn")) &&
                            row.getString("revision") == arg("revision") &&
                            ChannelAccess.editRevision(row) == arg("editRevision"))
                        check(isActive && selected())
                        if (call.method == "hubModelSpec") profiles.specs.read(row, model, scope)
                        else profiles.specs.set(row, model, scope, arg("editRevision"), arg("specRevision"),
                            requireNotNull(call.argument<Map<*, *>>("patch")))
                    }
                }
                check(selected())
                result
            }
            "hubChannelUsage" -> {
                val current = requireNotNull(grantCurrent)
                val scope = arg("scope")
                fun selected() = !agents.remote && runtime.state.value.remote.usingPhone &&
                    scope.isNotBlank() && scope == agents.scopeId && current()
                require(selected())
                val report = withContext(agentStorageIo) {
                    check(selected())
                    profiles.usageSummary(arg("profileId"), arg("revision"), arg("editRevision"),
                        requireNotNull(call.argument<Int>("days")))
                }
                check(selected())
                report
            }
            "hubGrantModel" -> {
                val pick = CliModelGrant.read(requireNotNull(call.arguments as? Map<*, *>))
                val current = requireNotNull(grantCurrent)
                require(!agents.remote && runtime.state.value.remote.usingPhone && pick.scope == agents.scopeId &&
                    current())
                mutations.withLock {
                    withContext(agentStorageIo) {
                        profiles.grantModel(pick) {
                            agents.scopeId.takeIf {
                                isActive && current() && runtime.state.value.remote.usingPhone
                            }
                        }
                    }
                }
                null
            }
            "hubBindAgent" -> mutations.withLock {
                require(!agents.remote && runtime.state.value.remote.usingPhone)
                val program = AgentProgram.valueOf(arg("program"))
                val choice = selection()
                withContext(agentStorageIo) {
                    check(runtime.state.value.remote.usingPhone)
                    check(program != AgentProgram.ANTIGRAVITY || choice.pick == null || agents.managedAntigravityReady)
                    profiles.applySelection(program, choice)
                }
                null
            }
            "hubSelectCli" -> {
                // 始终按本次对话的身份操作。先占用本轮选模入口，再异步复核账号，不写长期默认值。
                agents.chooseModel(arg("id"), arg("modelTicket"), selection(),
                    requireNotNull(call.argument<Boolean>("keepConversation")))
                null
            }
            "hubCancelCliModel" -> {
                require(arg("scope") == agents.scopeId)
                agents.cancelModel(arg("id"), arg("ticket"))
                null
            }
            "hubLaunchOptions" -> {
                require(!agents.remote && runtime.state.value.remote.usingPhone && arg("scope") == agents.scopeId)
                val options = withContext(agentStorageIo) { profiles.launchOptions() }
                check(runtime.state.value.remote.usingPhone)
                val agy = agents.managedAntigravityReady
                val custom = agents.customScripts(mapOf("op" to "state", "scope" to agents.scopeId, "id" to arg("id")))
                mapOf("profiles" to options, "compatible" to AccountProfiles.forHost(agy),
                    "managedAntigravity" to agy, "customCli" to custom,
                    "dshStartId" to runtime.startRequestGeneration().toString())
            }
            "hubProfiles" -> profileView()
            "hubTestModel" -> {
                val data = requireNotNull(call.arguments as? Map<*, *>)
                val pick = ModelProbePick.read(data)
                modelProbes.test(pick) {
                    !agents.remote && runtime.state.value.remote.usingPhone && pick.scope == agents.scopeId
                }
            }
            "hubCancelModelTest" -> {
                modelProbes.cancel(arg("lookup"))
                null
            }
            "hubAccess" -> mutations.withLock {
                require(!agents.remote && runtime.state.value.remote.usingPhone)
                val id=arg("profileId")
                val patch=requireNotNull(call.argument<Map<String, Any?>>("access"))
                val scope = arg("scope")
                val revision = arg("revision")
                require(scope == agents.scopeId && revision.isNotBlank())
                val saved = withContext(agentStorageIo) {
                    check(runtime.state.value.remote.usingPhone && scope == agents.scopeId)
                    profiles.changeAccess(id, patch, revision)
                }
                val preview = if (saved.has("scopeRevision")) {
                    syncScopes(id)
                    withContext(agentStorageIo) { profiles.get(id) }
                } else saved
                if (preview.isHosted()) ChannelHost.refreshPlans()
                // 暂停不是删除。保存原始选择，恢复时仍要核对本机、目标会话和模型权限。
                val waiting = if (agents.current == null) waitingFor(selected) else null
                val pick = if (agents.current == null) receipt(selected) else null
                if (pick?.id == id || pick == null && waiting?.id == id) {
                    try {
                        if (pick != null) showConfirmed(pick.session, pick.selection,
                            verifier(modelCurrent).verify(pick, sending = false))
                        else restoreWaiting(requireNotNull(waiting), selected, modelCurrent)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        showSelection(status = DshModelStatus.UNAVAILABLE)
                        modelIssue = "渠道同步失败，请点切换模型重试"
                    }
                } else if (currentProvider == channelRoute(preview)) {
                    showSelection(currentModel, currentProvider, DshModelStatus.of(preview, currentModel))
                }
                null
            }
            "hubSave" -> mutations.withLock {
                val data = requireNotNull(call.argument<Map<String, Any?>>("profile"))
                val useDsh = call.argument<Boolean>("useDsh") == true
                require(!useDsh || (!agents.remote && runtime.state.value.remote.usingPhone))
                var updatedSpecs = true
                val id = withContext(agentStorageIo) {
                    val saved = profiles.saveFromEditor(data, useDsh)
                    val row = profiles.get(saved)
                    val result = modelSpecReceipts.take(call.argument("catalogLookup"), agents.scopeId,
                        (data["id"] as? String).orEmpty(), (data["revision"] as? String).orEmpty(), row)
                    if (result != null && ModelSpecStore.supports(row)) {
                        try { profiles.specs.refresh(row, result.specs, result.complete) }
                        catch (_: IllegalStateException) { updatedSpecs = false }
                    }
                    saved
                }
                if (useDsh) {
                    try { applyChannel(id, selected, false, modelCurrent) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        modelIssue = "已保存，请在切换模型中重新应用"
                        return@withLock "saved"
                    }
                } else if (agents.current == null && !agents.remote && runtime.state.value.remote.usingPhone) {
                    // 跳过本次同步时不覆盖原预选。密钥轮换须保留失效标志，不能落回主机默认账号。
                    val status = withContext(agentStorageIo) {
                        profiles.waiting.peek(id, selected)?.status(profiles.find(id))
                    }
                    if (status != null && status != DshModelStatus.READY) showSelection(status = status)
                }
                if (updatedSpecs) "ok" else "savedSpecsUnavailable"
            }
            "hubSavedModels" -> {
                require(!agents.remote && runtime.state.value.remote.usingPhone)
                val id = arg("profileId")
                val program = call.argument<String>("program") ?: agents.current?.program?.name ?: ChannelAccess.DSH
                suspend fun checkedProfile(): JSONObject {
                    val current = withContext(agentStorageIo) { profiles.get(id) }
                    if (agents.remote || !runtime.state.value.remote.usingPhone ||
                        call.argument<String>("scope") != agents.scopeId ||
                        !current.matchesChannelRevision(id, call.argument("revision"))) throw DshSelectionChanged()
                    require(program != ChannelAccess.agy || agents.managedAntigravityReady)
                    require(ChannelAccess.allowed(current, program))
                    return current
                }
                val profile = checkedProfile()
                if (profile.has("models") || profile.optJSONObject("modelAccess")?.has(program) == true)
                    ChannelAccess.filter(profile, program)
                else withContext(Dispatchers.IO) {
                    modelCatalog.read(profile) {
                        // 旧版渠道在翻页期间可能已变为限选，不能再交付供应商的全部结果。
                        val current = checkedProfile()
                        if (current.has("models") || current.optJSONObject("modelAccess")?.has(program) == true)
                            throw DshSelectionChanged()
                    }.wire()
                }
            }
            "hubModels" -> {
                val data = requireNotNull(call.argument<Map<String, Any?>>("profile"))
                val lookup = arg("lookup")
                val scope = agents.scopeId
                val source = (data["id"] as? String).orEmpty()
                val edit = (data["revision"] as? String).orEmpty()
                modelCatalog.preview(lookup, { row, result ->
                    modelSpecReceipts.remember(lookup, scope, source, edit, row, result)
                }) {
                    withContext(agentStorageIo) {
                        if (source.isNotEmpty() && edit.isNotEmpty())
                            require(ChannelAccess.editRevision(profiles.get(source)) == edit)
                        profiles.preview(data)
                    }
                }
            }
            "hubCancelModels" -> {
                modelCatalog.cancel(arg("lookup"))
                modelSpecReceipts.drop(arg("lookup"))
                null
            }
            "hubApplyDsh", "hubRemoveDsh", "hubDelete" -> mutations.withLock {
                val id = arg("profileId")
                val edit = arg("revision")
                val scope = arg("scope")
                fun checkOrigin() {
                    check(!agents.remote && runtime.state.value.remote.usingPhone && scope.isNotBlank() &&
                        scope == agents.scopeId && edit.isNotBlank())
                }
                if (call.method == "hubDelete") {
                    val deleted = withContext(agentStorageIo) {
                        checkOrigin()
                        profiles.remove(id,edit)
                    }
                    if (prefs.getString("pendingModel", "") == id) prefs.edit().remove("pendingModel").apply()
                    if (currentProvider == channelRoute(deleted)) showSelection(status = DshModelStatus.UNSELECTED)
                } else {
                    if (call.method == "hubApplyDsh") {
                        require(agents.current == null && !agents.remote && runtime.state.value.remote.usingPhone)
                        val pick = try { selection().pick ?: throw DshSelectionChanged() }
                            catch (_: IllegalArgumentException) { throw DshSelectionChanged() }
                        val profile = withContext(agentStorageIo) {
                            check(runtime.state.value.remote.usingPhone)
                            profiles.chooseDsh(pick)
                        }
                        applyProfile(profile, selected, false, modelCurrent)
                    } else {
                        val profile = withContext(agentStorageIo) {
                            checkOrigin()
                            profiles.forDetach(id,edit)
                        }
                        checkOrigin()
                        applyProfile(profile, selected, true)
                    }
                }
                null
            }
            else -> error("未知操作")
        }
    }
}
