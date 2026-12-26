package com.tanuki.runtime

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import android.util.AtomicFile
import android.webkit.WebView
import com.tanuki.BuildConfig
import com.tanuki.download.Downloader
import com.tanuki.storage.SafeTar
import com.tanuki.storage.DataSnapshots
import com.tanuki.storage.SnapshotFormat
import com.tanuki.storage.FirstDshSwitch
import com.tanuki.storage.WorkspaceStorage
import com.tanuki.storage.WorkspaceCapacity
import com.tanuki.update.OfficialDsh
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.AccessDeniedException
import java.nio.file.LinkOption
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** 冷启动恢复聊天时只等当前手机上的这一次启动。停止、换主机、换轮次和取消都不能在稍后创建进程。 */
internal suspend fun awaitAgentLaunch(state: StateFlow<Snapshot>, limitMillis: Long = 120_000L): Boolean {
    val current = state.value
    if (!current.remote.usingPhone || current.service == ServiceState.STOPPING) return false
    // 独立 CLI 可以在 DSH 关闭时使用。后续准入仍须持锁检查安装与维护状态。
    if (current.service != ServiceState.STARTING) return true
    val attempt = current.startup?.attemptId
    val result = withTimeoutOrNull(limitMillis) {
        state.first { !it.remote.usingPhone || it.startup?.attemptId != attempt || it.service != ServiceState.STARTING }
    } ?: return false
    return result.remote.usingPhone && result.startup?.attemptId == attempt && result.service == ServiceState.RUNNING
}

/** 缺少已校验的基础镜像时才预留整套解包空间。已装环境仍须保留工作区的磁盘余量。 */
internal fun requireUbuntuSpace(free: Long, verified: Boolean) {
    if (!verified) {
        check(free >= 1536L * 1024 * 1024) { "至少需要 1.5GB 可用空间，建议预留 4GB" }
    } else {
        check(free > WorkspaceCapacity.DISK_RESERVE) { "设备剩余空间不足 64 MiB，请先清理存储" }
    }
}

class RuntimeManager(
    val context: Context,
    backgroundRecovery: Boolean = false,
    private val prepareSessionTools: suspend (() -> Boolean) -> Unit = {}
) {
    val paths = Paths(context)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val log = EventLog(paths, scope)
    internal val backends = RuntimeCoordinator(this)
    val launcher = Launcher(this)
    internal val control by lazy { RuntimeControl(this) }
    internal val terminals = com.tanuki.tools.LocalTerminals(scope) { backends.current.openPty() }
    val state = MutableStateFlow(if (backgroundRecovery) Snapshot(environment = EnvironmentState.CHECKING,
        operation = "runtime-recovery", stage = "恢复运行环境状态") else Snapshot())
    private val remoteMachine = RemoteHostMachine()
    private val cookieIsolation = DshCookieIsolation(
        scopeStore = SharedPreferencesKeyValueStore(
            context.getSharedPreferences("remote-host-cookie-scope", Context.MODE_PRIVATE)
        )
    )
    private val remoteProfiles = androidRemoteHostProfileStore(context)
    // 一个进程只保留一套主机目录，屏幕旋转与页面切换均不结束后台会话。
    internal val hosts by lazy { com.tanuki.chat.HostManager(this) }
    val remoteHost = RemoteHostController(
        storage = androidRemoteHostStorage(context, remoteProfiles),
        transport = androidRemoteSshTransport(context),
        scope = scope,
        machine = remoteMachine,
        onStatus = { status ->
            state.update {
                it.copy(
                    remote = status,
                    // Cookie 切换失败时保持页面不可用，不能把上一台主机的认证 Cookie 交给新端点。
                    web = if (status.error.contains("Cookie 隔离失败")) WebState.RENDER_ERROR else it.web
                )
            }
        },
        activateScope = { scopeName -> cookieIsolation.switchTo(scopeName) },
        profileStore = remoteProfiles
    )
    val failurePolicy = RuntimeFailurePolicy()
    private val recoveryState = MutableStateFlow(RuntimeRecoveryState())
    @Volatile private var autoRestartJob: Job? = null
    private var stabilityJob: Job? = null
    @Volatile private var cookieIsolationFailed = false
    val fileTransfers = FileTransfers { android.os.SystemClock.elapsedRealtime() }
    val phoneFiles = com.tanuki.storage.PhoneFileService(context, paths, fileTransfers)
    internal val extensions by lazy { com.tanuki.agents.LocalExtensions(this) }
    internal val deviceTools by lazy { com.tanuki.agents.DeviceToolRegistry(this) }
    val mutation = Mutex()
    private val localAgents = LocalAgentLeases(mutation, scope) {
        event("本机 Agent 正在退出，进程停止前暂缓修改环境")
    }
    /** 版本元数据窄锁：切换、卸载与更新检查串行，避免并发读写 installed.json 与 engines。 */
    val versionGate = DshVersionGate()
    private val stopMutex = Mutex()
    @Volatile private var job: Job? = null
    private val operationRetry = OperationRetry()
    @Volatile private var serverJob: Job? = null
    private var workspaceMonitor: Job? = null
    private var workspaceRefresh: Job? = null
    private val earlyStartGate = EarlyStartGate()
    /** 独立更新管理器（DSH 安装/备用/恢复、APK 更新）的忙碌信号，由 TanukiApp 注入。 */
    @Volatile private var externalBusy: () -> Boolean = { false }
    @Volatile private var stopping = false
    @Volatile private var runtimeGeneration = 0L
    private val foreground = ForegroundGeneration()
    @Volatile private var child: Child? = null
    val workspaceStorage = WorkspaceStorage(paths) { backends.current.workspace }
    internal fun workspaceActivity(): WorkspaceActivity {
        val snapshot = state.value
        return WorkspaceActivity(
            busy = snapshot.operationActive,
            service = snapshot.service !in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED),
            clients = localAgentCount > 0, child = hasLiveChild,
            phone = snapshot.remote.usingPhone, stopped = backends.stopped,
        )
    }
    val requiredTools = MutableStateFlow(RequiredToolsStatus())
    internal val localAgentCount: Int get() = localAgents.count
    internal val localAgentCounts get() = localAgents.counts
    internal val localAgentGeneration get() = localAgents.requestGeneration
    internal val localServiceGeneration get() = runtimeGeneration
    // 这里只看非交互式占用。调用者提交时已持有 mutation，不能把自己的锁当成其他安装任务。
    internal val localStopBusy get() = hasDshService() || job?.isActive == true || busyForSwitch() ||
        backends.changes.recoveryPending || state.value.update == UpdateState.RECOVERY_REQUIRED
    internal val hasLiveChild: Boolean get() = child != null || localAgentCount != 0
    internal val hasPendingAutoRestart: Boolean get() = autoRestartJob?.isActive == true
    val components = RuntimeComponents(this)
    val npmSources = NpmSources(this)
    val hasActiveOperation: Boolean get() = job?.isActive == true || serverJob?.isActive == true || mutation.isLocked
    val authenticatedUrl: String? get() = remoteMachine.authenticatedUrl
    val origin: String? get() = remoteMachine.origin
    private data class RunAttempt(val mode: RecoveryMode, val trace: StartupTrace) {
        @Volatile var readyAtMillis: Long = 0L
    }
    private fun startupTrace(id: Long) = StartupTrace(id, { android.os.SystemClock.elapsedRealtime() }) { progress ->
        state.update { current ->
            if (current.startup?.attemptId == progress.attemptId) current.copy(startup = progress,
                stage = if (progress.outcome == StartupOutcome.CANCELLED) current.stage else progress.stage.label)
            else current
        }
        val last = progress.completedStages.lastOrNull()
        log.append("startup attempt=${progress.attemptId} stage=${progress.stage.name} outcome=${progress.outcome.name} " +
            "elapsed_ms=${progress.elapsedMillis(android.os.SystemClock.elapsedRealtime())} " +
            "phase_ms=${progress.stageElapsedMillis(android.os.SystemClock.elapsedRealtime())} " +
            "previous_stage=${last?.stage?.name ?: "NONE"} previous_ms=${last?.durationMillis ?: 0}")
    }
    private fun restoreInitialState() {
        runCatching { backends.reconcileBoot() }.onFailure { event("暂时无法确认系统重启，保留后台任务保护") }
        val componentRecovery=runCatching { components.recover() }
        val restoreRecovery = runCatching {
            if (componentRecovery.isFailure) {
                // 纯组件故障保留原修复入口。存在另一项未完成事务时，禁止由其推断主目录。
                check(SnapshotFormat.stateText(paths.state, SnapshotFormat.UPDATE) == null &&
                    DataSnapshots.restorePhase(paths) in setOf(null, "verified")) { "请先完成组件修复，再恢复数据" }
                null
            } else {
                FirstDshSwitch.settleInterrupted(paths, backends.changes)
                DataSnapshots.recoverAtStartup(paths, backends.changes)
            }
        }
        val firstSwitch = runCatching {
            if (componentRecovery.isSuccess && restoreRecovery.isSuccess)
                FirstDshSwitch.recoverAtStartup(paths, backends.changes)
            else FirstDshSwitch.Result.NONE
        }
        val meta = paths.metadata()
        val metadataExists=File(paths.state,"installed.json").exists()
        val selectedVersion=meta.optString("dsh")
        val base = components.readBase(meta)
        val dshInstalled = base.clientInstalled && verifiedDshForUse(paths.engines, meta) != null
        val previous = paths.read("service")
        // 进程重启后恢复安全模式/试用状态；试用运行中进程消失视为试用失败，回到安全模式。
        val persistedRecovery = failurePolicy.decode(paths.read("failure-state"))
        val restoredRecovery = failurePolicy.afterProcessRestart(persistedRecovery, previous in setOf("running", "starting", "interrupted"), System.currentTimeMillis())
        recoveryState.value = restoredRecovery
        if (restoredRecovery != persistedRecovery) runCatching { paths.atomic("failure-state", failurePolicy.encode(restoredRecovery)) }
        val processLossNote = restoredRecovery.mode == RecoveryMode.SAFE && persistedRecovery.mode == RecoveryMode.PROBATION
        val initialEnvironment = base.baseEnvironment(backends.changes.recoveryPending,
            unfinished = metadataExists || paths.stage.exists() || paths.read("transaction") != null)
        val initialService = if (!dshInstalled) ServiceState.STOPPED else when (previous) {
            "running", "starting", "interrupted" -> ServiceState.INTERRUPTED
            "failed" -> ServiceState.FAILED
            else -> ServiceState.STOPPED
        }
        val restoredSnapshot = Snapshot(environment = initialEnvironment,
            service = initialService,
            error = restoredRuntimeError(initialEnvironment, initialService, dshInstalled && processLossNote) { paths.read("last-error") },
            confinement = runCatching { Confinement.valueOf(paths.read("confinement") ?: "UNKNOWN") }.getOrDefault(Confinement.UNKNOWN),
            stage = when {
                base.incompleteUbuntu -> UBUNTU_REPAIR_NOTICE
                base.incompleteNode -> "Node.js 需要修复"
                base.npmMissing -> "npm 需要修复"
                base.clientInstalled -> "基础环境已安装"
                else -> "准备 Ubuntu、Node.js 和开发工具"
            },
            ubuntu = base.ubuntuVersion, node = base.nodeVersion, dsh = if (dshInstalled) selectedVersion else "未安装",
            recovery = restoredRecovery)
        // 本地磁盘恢复不能覆盖期间已建立的远程连接或其渲染失败状态。
        state.update { current -> restoredSnapshot.copy(remote = current.remote, web = current.web, events = current.events) }
        when (firstSwitch.getOrNull()) {
            FirstDshSwitch.Result.FIRST_INSTALL -> state.update {
                it.copy(update = UpdateState.FAILED, stage = "上次 DSH 安装未切换，已保留备用程序，可重新安装")
            }
            FirstDshSwitch.Result.STAGING -> state.update {
                it.copy(update = UpdateState.FAILED, error = "上次候选安装或检查已中断，当前版本未切换，可以重试")
            }
            FirstDshSwitch.Result.SWITCHING -> state.update {
                it.copy(update = UpdateState.RECOVERY_REQUIRED, error = "更新中断，请检查当前版本或恢复匹配快照")
            }
            FirstDshSwitch.Result.NONE, null -> Unit
        }
        val restorePhase = runCatching { DataSnapshots.restorePhase(paths) }.getOrDefault("unknown")
        if (restorePhase == "switched" && state.value.update != UpdateState.RECOVERY_REQUIRED) {
            state.update { it.copy(update = UpdateState.RESTORED_PENDING_CHECK,
                stage = restoreRecovery.getOrNull() ?: "数据已恢复，等待启动检查") }
        }
        (restoreRecovery.exceptionOrNull() ?: firstSwitch.exceptionOrNull())?.let { error -> state.update { it.copy(update=UpdateState.RECOVERY_REQUIRED,error=Redact.text(error.message ?: "数据恢复中断")) } }
        if(paths.read("transaction")=="background-probe")state.update { it.copy(stage="上次后台自检未完整结束，未自动重放") }
        componentRecovery.exceptionOrNull()?.let { error -> state.update { it.copy(environment=EnvironmentState.REPAIR,error=Redact.text(error.message ?: "组件恢复未完成")) } }
        components.publishInventory(base, meta, updateEnvironment = false)
        // 在首次终端、对话或后台自检之前恢复测量，打开设置不能改变当前运行方式。
        runCatching { backends.restoreMeasurements() }
        runCatching {
            val marker = components.ubuntuMarker()
            val saved = JSONObject(paths.read("required-tools.json") ?: "{}")
            if (marker.isNotEmpty() && saved.optInt("schema") == RuntimeRequirements.PROFILE && saved.optString("ubuntuMarker") == marker) {
                val missing = saved.getJSONArray("missing")
                val checkedAt = saved.getLong("checkedAt")
                if (checkedAt > 0) requiredTools.value = RequiredToolsStatus(true, List(missing.length()) { missing.getString(it) }, marker, checkedAt)
            }
        }
        // 冷启动只恢复匹配当前安装的完整回执。无记录的旧设备首次进入界面再离线检查。
        components.verification.restore(requiredTools.value.passed && state.value.environment == EnvironmentState.READY)
    }
    private val initialization = RuntimeInitialization(scope, mutation, backgroundRecovery, {
        // 生产入口在 IO 调度器运行。宿主探测失败不能让账号、远程电脑或文件浏览进入恢复模式。
        if (backgroundRecovery) backends.tracking.inspect()
        restoreInitialState()
        // 初始化已持有 mutation。导入恢复和必要的统计完成后再放行，不能二次抢锁。
        try {
            if (workspaceStorage.recoverInterruptedImport()) {
                event("已清理上次未提交的项目导入，现有项目保留")
                workspaceStorage.refresh()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Throwable) { event("项目导入恢复需要处理：${error.message ?: "请检查存储"}") }
    }) { error ->
        state.update { it.copy(environment = EnvironmentState.REPAIR, update = UpdateState.RECOVERY_REQUIRED,
            operation = null, stage = "运行环境恢复未完成", error = Redact.text(error.message ?: "恢复失败，已保留现有数据")) }
    }
    suspend fun awaitInitialized(): Boolean = try {
        initialization.await()
        true
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Throwable) { false }

    init {
        log.append("app start uid=${Process.myUid()} pid=${Process.myPid()} debuggable=${BuildConfig.DEBUG} target=${context.applicationInfo.targetSdkVersion} sdk=${Build.VERSION.SDK_INT}")
        scope.launch {
            val clock = OperationClock()
            combine(state.map { it.operationSignal() }.distinctUntilChanged(), log.activityAtMillis) { signal, output -> signal to output }
                .collect { (signal, output) ->
                    val timing = clock.observe(signal, output, android.os.SystemClock.elapsedRealtime())
                    state.update { if (it.operationSignal() == signal) it.copy(timing = timing) else it }
                }
        }
    }
    fun event(text: String) { log.append(text); state.update { it.copy(events = (it.events + Redact.text(text)).takeLast(12)) } }
    fun fail(t: Throwable) = fail(t, null)
    @Synchronized fun fail(t: Throwable, operation: String?) {
        val detail = when (t) {
            is AccessDeniedException -> "文件访问被拒绝；安装或恢复时无法读取目录：${t.file ?: t.message}"
            else -> t.message ?: t.javaClass.simpleName
        }
        val message = Redact.text(detail)
        val before = state.value
        val publication = runtimeFailureSnapshot(before, t, operation, runtimeGeneration, message, System.currentTimeMillis())
        if (publication === before) {
            log.append("ERROR 过期停止失败仅保留诊断：$message")
            return
        }
        log.append("ERROR ${t.javaClass.simpleName}: $message")
        runCatching { paths.atomic("last-error",message) }
        state.update { it.copy(error = publication.error, failure = publication.failure, failureRevision = it.failureRevision + 1) }
    }
    internal fun phase(label: String, env: EnvironmentState) { state.update { it.copy(stage = label, environment = env, bytes = 0, total = -1, download = null, phasePercent = null) }; event(label) }
    internal val batches = OperationBatches()
    internal fun cancelOperation(expected: Long) = batches.cancel(expected, state.value)
    fun cancel() { job?.cancel() }

    internal val agentAccess = AgentAccess(remoteHost::maintenanceOwner)
    internal suspend fun <T> changeCustom(change: suspend () -> T): T = agentAccess.changeCustom(change)

    internal suspend fun openProgram(program: AgentProgram, connectionId: Int?): AgentPipe {
        val generation = if (connectionId == null) backends.workspaceGeneration.value else null
        val request = withContext(Dispatchers.IO) { AgentSetupRequest.launch(context, program) }
        return agentAccess.open(connectionId, program, null) {
            if (connectionId == null) localAgentPipe(program.argv, request, checkNotNull(generation))
            else remoteHost.openAgentSetup(request, connectionId)
        }
    }

    /** 本机 CLI 共用 Ubuntu、Node、工作区和 HOME。租约覆盖创建进程到实际退出。 */
    suspend fun openLocalAgent(program: List<String>): AgentPipe {
        val args = AgentProcess.checked(program)
        return openProgram(AgentProgram.entries.single { it.argv == args }, null)
    }

    internal suspend fun openSshPty(
        connectionId: Int, cols: Int, rows: Int, pageCurrent: () -> Boolean
    ): SshPty = remoteHost.openSshPty(connectionId, cols, rows) {
        val host = state.value.remote
        host.phase == RemotePhase.SSH_ONLY && host.agentConnectionId == connectionId && pageCurrent()
    }

    internal suspend fun openAgentInventory(connectionId: Int?, online: Boolean = false, only: AgentProgram? = null): AgentPipe {
        val generation = backends.workspaceGeneration.value
        val request = withContext(Dispatchers.IO) { AgentSetupRequest.inventory(context, online, only) }
        return agentAccess.open(connectionId, request.program, false) {
            if (connectionId == null) localAgentPipe(request.program.argv, request, generation)
            else remoteHost.openAgentSetup(request, connectionId)
        }
    }

    internal suspend fun openAgentUpdate(program: AgentProgram, upgrade: AgentUpgrade, connectionId: Int?): AgentPipe {
        val generation = backends.workspaceGeneration.value
        val request = withContext(Dispatchers.IO) { AgentSetupRequest.update(context, program, upgrade) }
        return agentAccess.update(connectionId, program) {
            if (connectionId == null) localAgentPipe(program.argv, request, generation)
            else remoteHost.openAgentSetup(request, connectionId)
        }
    }

    internal suspend fun openAgentSetup(program: AgentProgram, install: Boolean, connectionId: Int?): AgentPipe {
        val generation = backends.workspaceGeneration.value
        val setup = withContext(Dispatchers.IO) { AgentSetupRequest.load(context, program, install) }
        return agentAccess.open(connectionId, program, install) {
            if (connectionId == null) localAgentPipe(program.argv, setup, generation)
            else remoteHost.openAgentSetup(setup, connectionId)
        }
    }

    /** 登录与安装互斥，只使用本机受管 CLI，不向 SSH 通道传递授权。 */
    internal suspend fun openCliLogin(program: AgentProgram): AgentPipe {
        val generation = backends.workspaceGeneration.value
        val request = withContext(Dispatchers.IO) { AgentSetupRequest.login(context, program) }
        return agentAccess.open(null, program, true) {
            localAgentPipe(program.argv, request, generation)
        }
    }

    internal suspend fun openCodexLogin(): AgentPipe {
        val generation = backends.workspaceGeneration.value
        val request = AgentSetupRequest.codexLogin(context)
        return agentAccess.open(null, AgentProgram.CODEX, true) {
            localAgentPipe(AgentProgram.CODEX.argv, request, generation)
        }
    }

    /** 单独打开终端或检测 MCP 也必须服从手动选择。已存在的管道仍归原进程，不在这里改动。 */
    private suspend fun selectedPipe(
        expected: RuntimeBackend?, create: (RuntimeBackend) -> LocalAgentChild
    ): AgentPipe {
        val generation = backends.workspaceGeneration.value
        return localPipe(false) {
            check(!backends.stopped && state.value.remote.usingPhone)
            val selected = backends.picker().launchTarget(generation)
            selected.requireCurrent(backends.workspaceGeneration.value)
            val backend = backends.find(selected.id)
            if (expected != null && backend !== expected) throw LaunchSelectionRequired()
            create(backend)
        }
    }

    /** 只供扩展页判断能否检测，不选择或启动后端。实际发起时仍由 localPipe 持锁复核。 */
    internal fun permitsExtensionProbe(): Boolean {
        val current = state.value
        return initialization.succeeded && !backends.stopped && !stopping && !current.operationActive &&
            !externalBusyActive() && current.permitsLocalClient(components.state.value, hasDshService())
    }

    internal suspend fun openExtension(): AgentPipe = selectedPipe(null, launcher::extension)

    internal suspend fun openTerminalPipe(backend: RuntimeBackend): AgentPipe =
        selectedPipe(backend, launcher::terminal)

    private suspend fun localAgentPipe(
        program: List<String>, setup: AgentSetupRequest?, generation: Long
    ): AgentPipe {
        val args = AgentProcess.checked(program)
        return try {
            localPipe(setup?.chatBridge == true) {
                // 持有本机租约时复查。停止与程序缺失分开回传，避免把恢复操作误引到安装器。
                if (backends.stopped) throw AgentRuntimeBlocked(AgentRuntimeIssue.STOPPED)
                // 宿主可能在选择器打开后才损坏。检查前已持有本机安装租约，绝不跟随被改写的入口。
                if (setup?.needsNpm == true && !npmLauncherReady(paths.node)) {
                    components.state.update { it.copy(npmMissing = true) }
                    throw LocalNpmUnavailable()
                }
                launcher.spawnSelectedAgent(args, setup, expectedGeneration = generation)
            }
        } catch (selection: LaunchSelectionRequired) {
            // AgentPool 只向对话展示固定的本机准入提示，不把后端不可用误报为未登录。
            throw AgentRuntimeBlocked(if (selection.project) AgentRuntimeIssue.PROJECT else AgentRuntimeIssue.SELECTION)
        }
    }

    private suspend fun localPipe(bridge: Boolean, spawn: suspend () -> LocalAgentChild): AgentPipe {
        check(awaitInitialized()) { "运行环境恢复未完成" }
        // 等待不占环境锁和进程租约，安装器及登录请求仍按原有互斥规则处理。
        if (bridge && !awaitAgentLaunch(state)) {
            throw AgentBusy("本机启动已停止或未完成，请重试")
        }
        fun checkReady() {
            val current = state.value
            if (stopping || current.operationActive || externalBusyActive()) throw AgentBusy()
            check(current.permitsLocalClient(components.state.value, dshClaimed = hasDshService())) {
                "本机运行环境暂不可用"
            }
        }
        checkReady()
        return localAgents.open(admit = {
            checkReady()
            workspaceStorage.requireCanStart()
            checkReady()
            // 仅外部 Agent 不需要安装 DSH。在环境锁内核对基础组件的磁盘标记。
            check(backends.current.maintenance.canRunNode()) { "请先准备本机运行环境" }
        }, spawn = spawn).also { control.watchClients() }
    }

    /** 变更环境的调用方在 mutation 内检查，禁止锁外检查后再异步替换组件。 */
    internal fun requireLocalAgentsIdle() = localAgents.requireIdle()

    internal fun rejectLocalAgentMutation(): Boolean {
        if (localAgentCount == 0) return false
        val message = "请先关闭本机 Agent 会话，等待进程退出后再修改环境"
        state.update { it.copy(error = message, stage = "操作未开始：本机 Agent 正在使用环境") }
        event(message)
        return true
    }

    @Synchronized internal fun beginOperationRetry(action: () -> Unit): Long {
        val id = operationRetry.begin(action)
        state.update { it.copy(failedOperation = null) }
        return id
    }

    @Synchronized internal fun recordOperationFailure(id: Long, cancelled: Boolean = false) {
        if (!operationRetry.fail(id)) return
        val elapsed = operationRetry.elapsedMillis(id)
        state.update { snapshot ->
            snapshot.copy(failedOperation = FailedOperation(id, snapshot.stage,
                if (cancelled) "" else snapshot.error, elapsed, cancelled,
                domain = FailureCatalog.operationDomain(snapshot.operation) ?: FailureDomain.UNKNOWN, operation = snapshot.operation))
        }
    }

    internal fun completeOperationRetry(id: Long) = operationRetry.complete(id)

    @Synchronized internal fun invalidateOperationRetry() {
        operationRetry.invalidate()
        state.update { it.copy(failedOperation = it.failedOperation?.copy(retryAvailable = false)) }
    }

    fun retryOperation(id: Long) {
        if (hasActiveOperation || externalBusy() || state.value.operationActive ||
            state.value.failedOperation?.retryId != id || state.value.failedOperation?.retryAvailable != true) return
        // 与第一次执行共用前台服务入口；应用退到后台后，重试仍保持安装通知。
        context.startForegroundService(android.content.Intent(context, RuntimeService::class.java).setAction("KEEPALIVE"))
        operationRetry.retry(id)
    }
    /** 安装、重装和卸载共享原来的事务与进度；只在拿到环境锁并核实目标后交给后端。 */
    internal fun changeComponent(change: ComponentChange) {
        val request = change.bind(backends.current, components.state.value)
        launchPrepared(request.label, request.retry, prepare = {
            val backend = backends.current
            request.refusal(backend, state.value, components.state.value)?.let { throw CheckNotStarted(it) }
            if (stopping || hasDshService() || externalBusyActive() || fileTransfers.state.value.isNotEmpty())
                throw CheckNotStarted("请先停止本机服务并等待文件操作和更新结束")
            backend.maintenance
        }) { it.execute(request) }
    }

    internal fun launchExclusive(label: String, retry: FailureRetry? = null, block: suspend () -> Unit) {
        launchPrepared(label, retry, { Unit }) { block() }
    }

    /** 拿到环境锁后才确认本次目标。拒绝准入不覆盖上次的健康状态、失败记录或重试入口。 */
    private fun <T> launchPrepared(
        label: String, retry: FailureRetry?, prepare: () -> T, block: suspend (T) -> Unit
    ) {
        synchronized(this) {
            if (job?.isActive == true) { event("已有环境操作正在进行"); return }
            job = scope.launch {
                if (!awaitInitialized()) return@launch
                val base = backends.installation.ownerFor(label)
                if (!mutation.tryLock(base)) {
                    event("另一个操作占用环境，请稍后重试")
                    // 不能只写事件日志：版本按钮失败时用户需要看到中文原因。
                    state.update { it.copy(error = "另一个安装、切换、卸载或更新操作正在进行，请稍后重试", stage = "操作未开始：环境正被其他操作占用") }
                    return@launch
                }
                if (components.verification.status.value == BaseStatus.CHECKING) {
                    mutation.unlock(base)
                    val message = "本机环境正在检查，请稍后再操作"
                    event(message)
                    state.update { it.copy(error = message) }
                    return@launch
                }
                if (label !in setOf("background-probe", "service-http-check") && rejectLocalAgentMutation()) {
                    mutation.unlock(base)
                    return@launch
                }
                val target = try {
                    prepare()
                } catch (error: Throwable) {
                    try {
                        if (error is CancellationException) throw error
                        val reason = when (error) {
                            is LaunchSelectionRequired -> error.notice
                            is CheckNotStarted -> error.reason
                            is DshInstallUnavailable -> error.reason
                            is MaintenanceUnavailable -> error.reason
                            else -> "请检查本机运行环境后重试"
                        }
                        val component = label.startsWith("component-")
                        val message = when {
                            component -> "组件操作未开始。$reason"
                            label == "initialize" -> "环境准备未开始。$reason"
                            label == "health" -> "健康检查未开始。$reason"
                            else -> "后台自检未开始。$reason"
                        }
                        state.update { if (component || label == "initialize") it.copy(stage = message, error = message) else it.copy(stage = message) }
                        event(message)
                    } finally { mutation.unlock(base) }
                    return@launch
                }
                val before=state.value
                val retryId = beginOperationRetry(operationRetryAction(
                    request = retry,
                    installComponent = { component, force, version ->
                        changeComponent(ComponentChange(component,
                            if (force) ComponentOperation.REINSTALL else ComponentOperation.INSTALL,
                            version, retry?.backendId))
                    },
                    replay = { launchPrepared(label, retry, prepare, block) },
                ))
                val batch = batches.register(coroutineContext.job)
                state.update { it.copy(operation=label,operationRetry=retry,operationBatch=batch,stage=operationLabel(label),bytes=0,total=-1,download=null,phasePercent=null,error="",failure=null) }
                var hadNode = false
                try {
                    if (label == "initialize") hadNode = components.canRunNode()
                    check(child == null || label in setOf("background-probe", "service-http-check")) { "请先停止服务；可能中断正在执行的任务" }
                    if (label.startsWith("component-")) backends.requireIdle()
                    paths.atomic("transaction", label)
                    if (base == null) block(target) else base.during(mutation) { block(target) }
                    File(paths.state, "transaction").delete()
                    completeOperationRetry(retryId)
                } catch (e: CancellationException) {
                    recordOperationFailure(retryId, cancelled = true)
                    if(label.startsWith("component-")) {
                        components.refresh()
                        state.update { it.copy(stage="组件操作已停止；当前安装状态已刷新",download=null,bytes=0,total=-1) }
                    } else state.update { if(label=="ubuntu-cache")it.copy(environment=before.environment,stage="Ubuntu 缓存整理已取消；已生效的精简策略保留") else if (label == "service-http-check") it else if (label in setOf("health", "background-probe")) it.copy(health = HealthState.UNKNOWN) else it.copy(environment = EnvironmentState.CANCELLED, stage = "已取消，可重试并复用完整下载") }
                    event("操作取消")
                } catch (e: Throwable) {
                    fail(e)
                    recordOperationFailure(retryId)
                    if(label.startsWith("component-")) {
                        components.refresh()
                        state.update { it.copy(stage="组件操作失败，请查看错误信息",download=null,bytes=0,total=-1) }
                    } else state.update { if(label=="ubuntu-cache")it.copy(environment=before.environment,stage="Ubuntu 缓存整理失败，详见错误记录") else if (label == "service-http-check") it.copy(webHealthy = false) else if (label in setOf("health", "background-probe")) it.copy(health = HealthState.FAILED) else it.copy(environment = EnvironmentState.FAILED) }
                } finally {
                    try {
                        components.refresh(false)
                        if (base != null && hadNode) {
                            val hasNode = components.canRunNode()
                            val inventory = components.state.value
                            val unfinished = backends.changes.recoveryPending || components.journalPending()
                            state.update { it.afterMaintenance(hadNode, hasNode, inventory, unfinished) }
                        }
                    } finally {
                        state.update { it.copy(operation=null,operationRetry=null,operationBatch=0L,download=null,bytes=0,total=-1,phasePercent=null) }
                        mutation.unlock(base)
                    }
                }
            }
        }
    }
    fun initialize(baseOnly: Boolean = false) {
        if (baseOnly) backends.current.install() else backends.current.initialize()
    }

    internal fun installBase(backend: RuntimeBackend, baseOnly: Boolean, repair: Boolean) = launchPrepared(
        "initialize", null, prepare = {
            if (backends.current !== backend) throw LaunchSelectionRequired()
            if (!backend.maintenance.supportsBaseInstallation)
                throw MaintenanceUnavailable("当前运行方式不支持安装或修复基础环境")
            if (!backends.changes.recoveryPending && !components.journalPending() &&
                components.readBase(paths.metadata()).incompleteUbuntu)
                throw MaintenanceUnavailable(UBUNTU_REPAIR_NOTICE)
        }
    ) {
        check(state.value.update != UpdateState.RECOVERY_REQUIRED) { "请先在运行状态与恢复中完成数据恢复" }
        backends.beforeInstall()
        if (!baseOnly) components.verification.beginMaintenance()
        if (repair || backends.changes.recoveryPending) {
            phase("恢复未完成的组件事务", EnvironmentState.CHECKING)
            components.recover()
            components.refresh()
        }
        ensureBase()
        configureMinimalUbuntu()
        val probe = launcher.run(paths.root, listOf("/bin/bash", "-c", "cat /etc/os-release; uname -m; printf 'LINUX_APP_OK\\n'"))
        check(probe.exitCode == 0 && probe.stdout.contains("LINUX_APP_OK")) { "App 内 Linux 启动失败 exit=${probe.exitCode}: ${probe.stderr}" }
        if (baseOnly) {
            components.refresh()
            state.update { it.copy(stage = "Ubuntu 启动检查通过") }
            return@launchPrepared
        }
        ensureUbuntuTools()
        components.ensureNode(preparedTools = requiredTools.value, repair = repair)
        components.refresh()
        verifyPreparedBase(evaluateBackends = true)
        state.update { it.copy(environment = EnvironmentState.READY, health = HealthState.HEALTHY,
            stage = "基础环境已就绪", error = "", failure = null) }
    }

    /** 持有环境锁后复核磁盘，不允许从另一个安装入口绕过恢复与启动验收。 */
    internal fun canActivateDsh(): Boolean {
        if (state.value.update.protectsData) return false
        val allowed = runCatching {
            SnapshotFormat.stateText(paths.state, "update-transaction") == null &&
                DataSnapshots.restorePhase(paths) in setOf(null, "verified")
        }.getOrDefault(false)
        if (!allowed) state.update { if (it.update.protectsData) it else it.copy(update = UpdateState.RECOVERY_REQUIRED) }
        return allowed
    }

    /** 只有用户单独确认安装 DSH 才会访问它的发行清单或写入版本元数据。 */
    fun installDsh() = launchPrepared("component-install-dsh", null, prepare = {
        backends.dshInstallTarget().also { it.requireReady() }
    }) { target ->
        check(canActivateDsh()) { "请先处理上次更新恢复或完成启动检查" }
        val existing = if (File(paths.state, "installed.json").exists()) paths.metadata() else null
        val selected = initializationDshVersion(existing, DshVersions.installedVersions(paths.engines), DSH)
        target.installer.prepareTools()
        val latest = if (selected == null) {
            phase("获取官方 npm 最新版 DSH", EnvironmentState.CHECKING)
            OfficialDsh.latest()
        } else null
        val selectedDsh = selected ?: requireNotNull(latest).version
        target.prepare(latest?.node ?: components.dshNodeRequirement(selectedDsh), activate = true)
        phase("准备官方 DSH $selectedDsh，校验依赖锁", EnvironmentState.INSTALLING)
        if (latest != null) installEngine(selectedDsh, latest.integrity) else installEngine(selectedDsh)
        phase("运行检查", EnvironmentState.VERIFYING)
        val result = diagnostics(engineVersion = selectedDsh)
        check(result.exitCode == 0) { "健康检查失败: ${result.stderr}" }
        val installed = target.installer.installedBase()
        backends.changes.withDataFiles {
            paths.atomic("installed.json", installed.metadata(selectedDsh).toString())
        }
        components.refresh()
        state.update { it.copy(environment = EnvironmentState.READY, health = HealthState.HEALTHY, ubuntu = installed.image, node = installed.node, dsh = selectedDsh, stage = "DSH 已安装", error = "", failure = null) }
        start()
    }
    internal fun publishRequiredTools(missing: List<String>) {
        val marker = components.ubuntuMarker()
        val checked = RequiredToolsStatus(true, missing, marker, System.currentTimeMillis())
        paths.atomic("required-tools.json", JSONObject().put("schema",RuntimeRequirements.PROFILE).put("ubuntuMarker",marker)
            .put("checkedAt",checked.checkedAt).put("missing",org.json.JSONArray(missing)).toString())
        requiredTools.value = checked
    }
    internal fun maintenanceHints() = backends.maintenanceAccess().hints

    private fun maintenanceTarget(task: MaintenanceTask): RuntimeBackend {
        val generation = backends.workspaceGeneration.value
        val selected = backends.maintenanceAccess().requireReady(task)
        if (generation != backends.workspaceGeneration.value) throw LaunchSelectionRequired()
        return selected
    }

    internal fun switchDsh(version: String?) = launchPrepared(
        "component-switch-dsh", FailureRetry("DSH_SWITCH", version), prepare = {
            val selected = maintenanceTarget(MaintenanceTask.SWITCH_DSH)
            if (!canActivateDsh()) throw CheckNotStarted("请先处理上次更新恢复，再切换已安装版本")
            selected
        }
    ) { selected -> components.switchDshLocked(version, selected) }

    fun installRequiredTools() = launchPrepared("component-tools", null, prepare = {
        val selected = maintenanceTarget(MaintenanceTask.TOOLS)
        checkNotNull(selected.maintenance.completeTools)
    }) { complete ->
        val before = state.value.environment
        complete()
        state.update { it.copy(stage="基础工具已检查，缺失项已补齐",environment=before,download=null,phasePercent=null) }
    }
    internal suspend fun verifyPreparedBase(evaluateBackends: Boolean) {
        phase("验证 Node.js、npm 与豆芽 Bridge", EnvironmentState.VERIFYING)
        components.verification.verify {
            check(components.toolsMatch()) { "基础工具检查尚未通过" }
            val result = diagnostics(baseOnly = true)
            check(result.exitCode == 0) { "基础环境检查失败：${result.stderr.takeLast(1200)}" }
            if (evaluateBackends) {
                phase("检查可用的运行方式", EnvironmentState.VERIFYING)
                backends.evaluateInstalled()
            }
            components.baseReady() && components.toolsMatch()
        }
    }

    /** 页面与冷启动只复核普通环境。特权复核必须由本次明确操作传入，忙时不排队。 */
    internal suspend fun checkExistingBase(
        retry: Boolean = false, rootReview: RootBaseReview? = null, force: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        if (!awaitInitialized()) return@withContext
        try {
            components.verification.inspectExisting(mutation, retry, wait = rootReview == null, force = force) {
                components.reconcileNpmLocked()
                val current = state.value
                if (!current.remote.usingPhone || current.environment != EnvironmentState.READY ||
                    current.update == UpdateState.RECOVERY_REQUIRED || busyForSwitch() || hasLiveChild ||
                    (force && fileTransfers.state.value.isNotEmpty())) return@inspectExisting null
                val picker = backends.picker()
                val backend = picker.decision.active?.let(backends::find) ?: return@inspectExisting null
                if (picker.fallback || !backend.maintenance.baseReady()) return@inspectExisting null
                fun publishTools() {
                    publishRequiredTools(emptyList())
                    check(components.toolsMatch())
                }
                if (rootReview != null) {
                    return@inspectExisting rootReview.admit(backends.accessOf(backend), backends.stopped, backend::attach,
                        publish = ::publishTools, inspect = backend::checkInstalledBase)
                }
                if (backends.stopped || backend.getCapabilities().privileged) return@inspectExisting null
                if (!backend.maintenance.supportsBaseInstallation) {
                    // 只读环境不执行安装脚本。通过既有的同后端离线工具检查后，才签收完整回执。
                    if (!backend.maintenance.supportsFixedHealth) return@inspectExisting null
                    return@inspectExisting BaseReview(backend.attach(), commit = { receipt ->
                        publishTools()
                        receipt()
                    }, inspect = backend::checkInstalledBase)
                }
                BaseReview(backend.attach()) {
                    RuntimeRequirements(this@RuntimeManager).inspect().isEmpty() &&
                        components.npmWorks() && backend.healthCheck() && components.toolsMatch()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // 复核失败保留工具清单与检查状态，不覆盖对话或其他操作的错误。
        }
    }

    internal suspend fun ensureUbuntuTools() {
        components.verification.beginMaintenance()
        configureMinimalUbuntu()
        RuntimeRequirements(this).ensure()
        ensureWorkspaceSupport()
        checked(listOf("/usr/bin/xdg-user-dir","DOCUMENTS"),30000)
        cleanUbuntuCache()
    }
    internal suspend fun ensureNodeLibraries() {
        RuntimeRequirements(this).ensure(tools=false)
        cleanUbuntuCache()
    }
    private suspend fun ensureWorkspaceSupport() {
        // DSH resolves its default workspace via the standard Linux xdg-user-dir command.
        val binary=File(paths.root,"usr/bin/xdg-user-dir")
        if(!binary.isFile || !binary.canExecute()) {
            requireLocalAgentsIdle()
            state.update { it.copy(stage="补齐工作区基础组件（Ubuntu 签名软件源）") }
            configureMinimalUbuntu()
            checked(listOf("/usr/bin/dpkg","--configure","-a"),600000)
            checked(listOf("/usr/bin/apt-get","update"),600000)
            checked(listOf("/usr/bin/apt-get","install","-y","--no-install-recommends","xdg-user-dirs"),600000)
            cleanUbuntuCache()
        }
        val config=File(paths.home,".config/user-dirs.dirs")
        check(config.canonicalFile.toPath().startsWith(paths.home.canonicalFile.toPath())) { "用户目录配置路径越界，已保留原配置" }
        // Respect existing user choices; new installations keep DSH-created workspaces in the
        // same persistent mount used by project import/export.
        if(!Files.exists(config.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            check(config.parentFile!!.isDirectory || config.parentFile!!.mkdirs()) { "无法创建用户目录配置" }
            val atomic=AtomicFile(config);val output=atomic.startWrite()
            try { output.write("XDG_DOCUMENTS_DIR=\"/workspaces\"\n".toByteArray(Charsets.UTF_8));atomic.finishWrite(output) }
            catch(t:Throwable){atomic.failWrite(output);throw t}
        }
    }
    internal fun configureMinimalUbuntu() {
        fun managed(relative:String,body:String) {
            val file=File(paths.root,relative)
            check(file.canonicalFile.toPath().startsWith(paths.root.canonicalFile.toPath())) { "Ubuntu 配置路径越界" }
            val atomic=AtomicFile(file)
            val output=atomic.startWrite()
            try { output.write(body.toByteArray(Charsets.UTF_8));atomic.finishWrite(output) }
            catch(t:Throwable){atomic.failWrite(output);throw t}
        }
        managed("etc/apt/apt.conf.d/90tanuki-minimal","""
            // Tanuki minimal Ubuntu policy; optional tools remain available via apt.
            APT::Install-Recommends "false";
            APT::Install-Suggests "false";
            Acquire::Languages "none";
            APT::Keep-Downloaded-Packages "false";
            Binary::apt::APT::Keep-Downloaded-Packages "false";
        """.trimIndent()+"\n")
        // Ubuntu Base ships dpkg.cfg.d/excludes: our legal-file exceptions must sort after it.
        managed("etc/dpkg/dpkg.cfg.d/zz-tanuki-minimal","""
            # Keep legal notices; omit optional manual, documentation and translation payloads.
            path-exclude=/usr/share/man/*
            path-exclude=/usr/share/doc/*
            path-include=/usr/share/doc/*/copyright
            path-include=/usr/share/doc/*/LICENSE*
            path-include=/usr/share/doc/*/COPYING*
            path-exclude=/usr/share/locale/*
        """.trimIndent()+"\n")
    }
    private suspend fun cleanUbuntuCache() {
        // Do not run guest apt clean: its configuration/hooks can redirect deletion to a bind.
        val cache=File(paths.root.canonicalFile,"var/cache/apt")
        fun requireDefault(file:File) {
            check(!Files.isSymbolicLink(file.toPath()) && file.canonicalFile==file.absoluteFile) { "Ubuntu 默认缓存路径被重定向，已保留缓存和项目" }
        }
        requireDefault(cache)
        if(!cache.exists())return
        check(cache.isDirectory) { "Ubuntu 默认缓存路径不是目录" }
        val archives=File(cache,"archives")
        requireDefault(archives)
        if(archives.exists()) {
            check(archives.isDirectory) { "Ubuntu 安装包缓存路径不是目录" }
            for(entry in archives.listFiles() ?: error("无法读取 Ubuntu 安装包缓存")) {
                currentCoroutineContext().ensureActive()
                if(entry.name=="lock")continue
                if(Files.isSymbolicLink(entry.toPath()))Files.delete(entry.toPath()) else deleteTree(entry)
                if(entry.name=="partial")check(entry.mkdirs()) { "无法恢复 Ubuntu partial 缓存目录" }
            }
        }
        for(name in listOf("pkgcache.bin","srcpkgcache.bin")) {
            currentCoroutineContext().ensureActive()
            Files.deleteIfExists(File(cache,name).toPath())
        }
    }
    fun slimUbuntu() = launchExclusive("ubuntu-cache") {
        check(components.baseReady()) { "请先完成 Ubuntu 初始化" }
        phase("整理 Ubuntu 可重建安装缓存",EnvironmentState.VERIFYING)
        backends.changes.withDataFiles {
            configureMinimalUbuntu()
            cleanUbuntuCache()
        }
        state.update { it.copy(environment=EnvironmentState.READY,stage="Ubuntu 精简策略已启用，默认 apt 安装包缓存已清理；项目和已安装工具保留") }
        event("Ubuntu Base 按需安装工具；保留版权，后续包不默认安装可选文档和翻译")
    }
    suspend fun ensureBase() {
        check(awaitInitialized()) { "运行环境恢复未完成，请先处理恢复错误" }
        phase("设备检查", EnvironmentState.CHECKING)
        check(Build.SUPPORTED_ABIS.contains("arm64-v8a")) { "第一版仅支持 ARM64：${Build.SUPPORTED_ABIS.toList()}" }
        backends.tracking.requireAvailable()
        event(deviceInfo())
        if (resumeUbuntuBase(paths.root, paths.base.usableSpace, ::finishBaseLinks)) return
        val artifact=components.selected(RuntimeComponent.UBUNTU)
        phase("Ubuntu ${artifact.version} 下载", EnvironmentState.DOWNLOADING)
        state.update { it.copy(download=RuntimeDownloadProgress("ubuntu","正在选择下载源",0,artifact.size,0)) }
        val archive = components.downloadArtifact(RuntimeComponent.UBUNTU)
        phase("Ubuntu 校验与解压", EnvironmentState.INSTALLING)
        deleteTree(paths.stage)
        // 解压总量未知：只上报真实写入量，界面用不定进度 + 已写入 MB，不造百分比。
        var lastExtractReport = 0L
        SafeTar.extract(archive, paths.stage) { written ->
            if (written - lastExtractReport >= 32L * 1024 * 1024) {
                lastExtractReport = written
                state.update { it.copy(stage = "正在解压 Ubuntu（已写入 ${written / (1024 * 1024)} MB）") }
            }
        }
        File(paths.stage, "tmp").mkdirs(); File(paths.stage, "home/tanuki").mkdirs()
        File(paths.stage, "etc/resolv.conf").let { file ->
            Files.deleteIfExists(file.toPath())
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val dns = cm.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty().mapNotNull { it.hostAddress }.filter { ':' !in it }
            file.writeText((dns.ifEmpty { listOf("1.1.1.1", "8.8.8.8") }).joinToString("\n", postfix = "\n") { "nameserver $it" })
        }
        phase("验证暂存 Ubuntu 启动能力", EnvironmentState.VERIFYING)
        val test = launcher.run(paths.stage, listOf("/bin/true"), 30000)
        check(test.exitCode == 0) { "Ubuntu 启动失败 exit=${test.exitCode} ${test.stderr}; target=${context.applicationInfo.targetSdkVersion}" }
        check(Files.notExists(paths.stage.toPath().resolve(".base-verified"), LinkOption.NOFOLLOW_LINKS)) {
            "Ubuntu 暂存镜像存在冲突的校验记录"
        }
        Files.write(paths.stage.toPath().resolve(".base-uncommitted"),
            "${artifact.version} ${artifact.sha256}".toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
        backends.changes.commit {
            check(!paths.root.exists()) { "已有不完整环境，请通过专用修复入口处理" }
            check(paths.stage.renameTo(paths.root)) { "无法提交 Ubuntu 环境" }
        }
        commitPendingUbuntu(paths.root, ::finishBaseLinks)
    }
    private suspend fun finishBaseLinks() {
        val journal = File(paths.root, ".hp-hardlinks.json")
        if (!Files.notExists(journal.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            check(Files.isRegularFile(journal.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Ubuntu 链接恢复记录异常，已保留文件" }
            val links = org.json.JSONArray(journal.readText())
            for (i in 0 until links.length()) {
                val link = links.getJSONObject(i)
                val path = link.getString("path"); val target = link.getString("target")
                SafeTar.entryPath(paths.root.toPath(), path); SafeTar.entryPath(paths.root.toPath(), target)
                checked(listOf("/bin/ln", "-f", "/$target", "/$path"), 30000)
            }
            Files.delete(journal.toPath())
        }
    }
    suspend fun download(url: String, name: String, sha: String, component: String = "", source: String = "", expectedSize: Long = -1): File {
        components.sourceTests.values.forEach { it.cancel() }
        val started=System.nanoTime()
        val target=File(paths.downloads,name)
        val existed=target.isFile && !Files.isSymbolicLink(target.toPath())
        var initial=-1L
        var reused=false
        var reported=false
        var lastReport=0L
        if(component.isNotEmpty())state.update { it.copy(download=RuntimeDownloadProgress(component,source,0,expectedSize,0),phasePercent=null) }
        return Downloader { done,total ->
            if(initial<0) { initial=done;reused=existed && total>0 && done==total }
            val now=System.nanoTime()
            if(!reported || now-lastReport>=100_000_000 || total>0 && done>=total) {
                val elapsed=(now-started)/1_000_000_000.0
                val speed=if(elapsed>=0.25)((done-initial)/elapsed).toLong().coerceAtLeast(0) else 0
                state.update { it.copy(bytes=done,total=total,download=if(component.isNotEmpty())RuntimeDownloadProgress(component,source,done,total,speed,reused) else it.download) }
                reported=true;lastReport=now
            }
        }.fetch(url,target,sha,expectedBytes=expectedSize).also { file ->
            if(reused)event("复用已校验下载缓存：$name")
            if(component.isNotEmpty())state.update { it.copy(bytes=file.length(),total=file.length(),download=RuntimeDownloadProgress(component,source,file.length(),file.length(),0,reused)) }
        }
    }
    suspend fun ensurePnpm(nodeHome:File?=null) {
        check(awaitInitialized()) { "运行环境恢复未完成，请先处理恢复错误" }
        val shared = localAgentCount != 0
        val pnpm = paths.pnpm
        check(!Files.isSymbolicLink(pnpm.toPath())) { "pnpm 组件路径被重定向" }
        val destination=File(pnpm,PNPM)
        val previous=File(pnpm,"$PNPM.previous")
        val stage=File(pnpm,"$PNPM.staging")
        for(directory in listOf(destination,previous,stage))check(!Files.isSymbolicLink(directory.toPath())) { "pnpm 组件路径被重定向" }
        fun verified(directory:File)=File(directory,".verified").takeIf { it.isFile }?.readText()==PNPM_SHA && File(directory,"package/bin/pnpm.cjs").isFile
        if (shared) {
            // 并行启动 DSH 可以使用已验证的现有组件，但不能替换 Agent 正在使用的目录。
            check(nodeHome == null && verified(destination)) { "启动前需准备 pnpm，请先关闭本机 Agent 会话" }
            return
        }
        if (previous.exists()) backends.changes.commit {
            if (previous.exists()) {
                if (verified(destination)) deleteTree(previous)
                else { deleteTree(destination);check(previous.renameTo(destination)) { "pnpm 恢复未完成" } }
            }
        }
        suspend fun probe(versionDirectory:String) {
            val result=launcher.run(paths.root,listOf("/opt/node/bin/node","/opt/pnpm/$versionDirectory/package/bin/pnpm.cjs","--version"),nodeHome=nodeHome)
            check(result.exitCode==0 && result.stdout.trim()==PNPM) { "候选 Node.js 无法运行 pnpm $PNPM，当前 Node 保留：${result.stderr.takeLast(1500)}" }
        }
        if(verified(destination)) { if(nodeHome!=null)probe(PNPM);return }
        state.update { it.copy(stage="准备官方插件管理工具 pnpm $PNPM") }
        event("准备 pnpm $PNPM（官方 npm 发行包）")
        val archive=download("https://registry.npmjs.org/pnpm/-/pnpm-$PNPM.tgz","pnpm-$PNPM.tgz",PNPM_SHA,"node","官方 npm（pnpm）",expectedSize=5736887)
        state.update { it.copy(stage="校验与解压 pnpm $PNPM",download=null,bytes=0,total=-1) }
        deleteTree(stage)
        try {
            SafeTar.extract(archive,stage,128L*1024*1024)
            check(File(stage,"package/bin/pnpm.cjs").isFile) { "pnpm 入口缺失" }
            File(stage,"bin").mkdirs()
            Files.createSymbolicLink(File(stage,"bin/pnpm").toPath(),java.nio.file.Paths.get("../package/bin/pnpm.cjs"))
            probe("$PNPM.staging")
            File(stage,".verified").writeText(PNPM_SHA)
            backends.changes.commit {
                if(destination.exists())check(destination.renameTo(previous)) { "无法保留旧 pnpm" }
                try { check(stage.renameTo(destination)) { "无法提交 pnpm 组件" } }
                catch(t:Throwable) { if(previous.exists())check(previous.renameTo(destination));throw t }
                deleteTree(previous)
            }
        } finally { deleteTree(stage) }
    }
    suspend fun installEngine(version: String, expectedIntegrity: String? = if (version == DSH) DSH_INTEGRITY else null,
                              replaceExisting:Boolean=false, validate:(suspend (File)->Unit)?=null) {
        require(version.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?")))
        val final = File(paths.engines, version)
        fun checkTarget() {
            check(java.nio.file.Files.isDirectory(paths.engines.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                !java.nio.file.Files.isSymbolicLink(final.toPath())) { "DSH 安装目录已变化，请检查本机环境" }
        }
        checkTarget()
        if (!replaceExisting && File(final, ".installed").exists()) {
            val lock = File(final, "package-lock.json")
            require(lock.exists() && Downloader.hash(lock) == File(final, ".installed").readText()) { "已安装 DSH 的依赖锁不一致，请保留用户数据后修复此版本" }
            if (expectedIntegrity != null) {
                val entry = JSONObject(lock.readText()).getJSONObject("packages").getJSONObject("node_modules/@deepseek-ai/dsh")
                require(entry.getString("version") == version && entry.getString("integrity") == expectedIntegrity) {
                    "已安装 DSH 的版本或完整性与官方发布不一致"
                }
            }
            validate?.invoke(final)
            return
        }
        require(expectedIntegrity != null) { "缺少选定 DSH 发布的完整性信息，请刷新版本列表" }
        val container = File(paths.runtime, "engine-install"); deleteTree(container)
        // Keep only isolated public npm metadata and verified/partial archives across retries.
        val isolated = File(paths.runtime, "install-data")
        val stage = NpmPackageDownloads(this).install(version, expectedIntegrity, container, isolated)
        val lock = File(stage, "package-lock.json"); check(lock.exists())
        val integrity = JSONObject(lock.readText()).getJSONObject("packages").getJSONObject("node_modules/@deepseek-ai/dsh").getString("integrity")
        require(expectedIntegrity != null && integrity == expectedIntegrity) { "DSH 完整性与选定版本元数据不一致" }
        File(stage, ".installed").writeText(Downloader.hash(lock))
        validate?.invoke(stage)
        check(File(stage,"node_modules/@deepseek-ai/dsh/lib/bin.js").isFile) { "候选 DSH 程序不完整" }
        checkTarget()
        if(final.exists()) {
            check(replaceExisting) { "候选目录冲突，当前版本保留" }
            components.replaceEngine(version) {
                backends.changes.commit { check(stage.renameTo(final)) { "无法提交候选 DSH" } }
            }
        } else backends.changes.commit {
            checkTarget()
            check(!final.exists() && stage.renameTo(final)) { "候选目录冲突" }
        }
        deleteTree(container); deleteTree(isolated)
    }
    private suspend fun checked(args: List<String>, timeout: Long = 120000) = launcher.run(paths.root, args, timeout).also {
        check(it.exitCode == 0) { "${args.first()} 失败 exit=${it.exitCode}: ${it.stderr.takeLast(5000)}" }
    }
    private val backgroundReportLock = Any()
    private val backgroundReport = "background-diagnostics.json"
    private class CheckNotStarted(val reason: String) : IllegalStateException(reason)

    // AtomicFile.openRead 可能清理正在替换的 .new 文件，设置页与自检必须串行访问同一份报告。
    internal fun readBackgroundReport() = synchronized(backgroundReportLock) { paths.read(backgroundReport) }

    private fun backgroundStoppedHint() = if (backends.stopped)
        "运行环境已停止，请到「设置 → 运行环境」点「启动环境」。" else null

    /** 只在用户展开诊断时读取。点击和通知重试仍需在环境锁内重新校验。 */
    internal fun backgroundProbeHint(): String? {
        backgroundStoppedHint()?.let { return it }
        val picker = backends.picker()
        return if (picker.fallback || picker.decision.active == null)
            "请在「设置 → 运行环境」中确认运行方式。" else null
    }

    fun backgroundProbe() = launchPrepared("background-probe", null, prepare = {
        backgroundStoppedHint()?.let { throw CheckNotStarted(it) }
        val selection = backends.picker().launchTarget(backends.workspaceGeneration.value)
        if (!backends.find(selection.id).maintenance.baseReady()) throw CheckNotStarted("请先完成环境初始化")
        selection.requireCurrent(backends.workspaceGeneration.value)
        selection
    }) { selection ->
        val backend = backends.find(selection.id)
        val total = BackgroundDiagnostic.COUNT
        val title = "${backend.title} 后台自检"
        selection.requireCurrent(backends.workspaceGeneration.value)
        state.update { it.copy(health = HealthState.CHECKING, stage = "$title 0/$total", bytes = 0, total = -1) }
        val result = launcher.backgroundCheck(backend) { line ->
            if (line.startsWith("BACKGROUND_TICK ")) {
                val tick = line.substringAfter(' ').toIntOrNull()
                if (tick != null && tick in 1..total) state.update { it.copy(stage = "$title $tick/$total") }
            }
        }
        val proof = BackgroundDiagnostic.verify(result)
        currentCoroutineContext().ensureActive()
        selection.requireCurrent(backends.workspaceGeneration.value)
        val report = JSONObject().put("backend", backend.id).put("backendTitle", backend.title)
            .put("count", total).put("at", proof.at).put("pid", proof.pid)
            .put("hostUid", Process.myUid()).put("appPid", Process.myPid()).put("debuggable", BuildConfig.DEBUG)
            .put("exit", result.exitCode)
        val text = report.toString(2)
        synchronized(backgroundReportLock) {
            paths.atomic(backgroundReport, text)
            check(paths.read(backgroundReport) == text) { "后台自检已完成，但报告未能保存" }
        }
        state.update { it.copy(health = HealthState.HEALTHY, stage = "$title 完成 $total/$total，详见诊断结果") }
        event("$title 实际完成 $total 次计时与文件写入，exit=0")
    }
    fun healthCheck() {
        val running = synchronized(this) { child?.takeIf { it.process.isAlive }?.let { it to runtimeGeneration } }
        launchPrepared(if (running == null) "health" else "service-http-check", null, prepare = {
            // 已运行助手的 HTTP 检查只核对原进程，不要求安装工具或另选本机后端。
            if (running == null) maintenanceTarget(MaintenanceTask.HEALTH) else null
        }) { target ->
            executeRuntimeHealthCheck(running != null, checkRunning = live@ {
                val (expected, generation) = checkNotNull(running)
                val endpoint = synchronized(this@RuntimeManager) {
                    if (child !== expected || runtimeGeneration != generation || stopping) return@live
                    state.update { it.copy(stage = "检查当前助手的本机连接") }
                    remoteMachine.localOrigin
                }
                probeRunningService(this@RuntimeManager, generation, { runtimeGeneration },
                    { child === expected && !stopping && expected.process.isAlive },
                    probe = { httpReady(endpoint) }, publish = { healthy ->
                        val detail = if (healthy) "助手本机连接正常" else "助手仍在运行，本机连接尚未就绪"
                        state.update { it.copy(webHealthy = healthy, stage = detail,
                            web = if (!healthy && !remoteMachine.remoteActive) WebState.DISCONNECTED else it.web) }
                        event(detail)
                    })
            }, checkStopped = {
                val selected = checkNotNull(target)
                state.update { it.copy(health = HealthState.CHECKING, networkDiagnostic = NetworkDiagnostic(),
                    stage = "检查 ${selected.title} 本机环境") }
                check(selected.healthCheck() && maintenanceTarget(MaintenanceTask.HEALTH) === selected) {
                    "${selected.title} 本机检查未通过，请重新检测或修复环境"
                }
                state.update { it.copy(health = HealthState.HEALTHY, stage = "${selected.title} 本机检查通过") }
            })
        }
    }
    private val sandboxProbeProgram = """
        import {createRequire} from 'node:module';
        import {spawnSync} from 'node:child_process';
        const bwrap = spawnSync('bwrap', ['--ro-bind','/','/','--dev','/dev','--unshare-pid','--proc','/proc','--die-with-parent','--','true'], {timeout:7000,stdio:'pipe'});
        console.log('BWRAP_ENFORCEMENT=' + (bwrap.status === 0 ? 'full' : bwrap.error && bwrap.error.code !== 'ENOENT' ? 'unknown' : 'unusable'));
        try {
            const req = createRequire(process.argv[1]);
            const m = await import(req.resolve('@deepseek-ai/node-addon-system/landlock-run'));
            console.log('LANDLOCK_ENFORCEMENT=' + m.probe(m.launcherPath(), {timeoutMs:5000}));
        } catch (_) { console.log('LANDLOCK_ENFORCEMENT=unknown'); }
    """.trimIndent()
    private fun sandboxCapability(output: String): Confinement = when {
        "BWRAP_ENFORCEMENT=full" in output || "LANDLOCK_ENFORCEMENT=full" in output -> Confinement.FULL
        "LANDLOCK_ENFORCEMENT=partial" in output -> Confinement.PARTIAL
        "BWRAP_ENFORCEMENT=unusable" in output && "LANDLOCK_ENFORCEMENT=unusable" in output -> Confinement.UNAVAILABLE
        else -> Confinement.UNKNOWN
    }
    suspend fun probeSandbox(engineVersion: String, engineHome:File=paths.engines) {
        require(engineVersion.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?")))
        val isolated=File(paths.runtime,"sandbox-probe")
        val guestEngine=if(engineHome==paths.engines)"/opt/engines/$engineVersion" else "/opt/engines"
        val result=try {
            launcher.run(paths.root,listOf("/opt/node/bin/node","--input-type=module","-e",sandboxProbeProgram,"$guestEngine/node_modules/@deepseek-ai/dsh/lib/bin.js"),30000,
                File(isolated,"home"),File(isolated,"dsh"),File(isolated,"workspace"),engineHome=engineHome)
        } finally { deleteTree(isolated) }
        val capability=if(result.exitCode == 0) sandboxCapability(result.stdout) else Confinement.UNKNOWN
        paths.atomic("confinement",capability.name)
        state.update { it.copy(confinement=capability) }
        event(when(capability) {
            Confinement.UNAVAILABLE -> "本机没有可用的命令沙箱；workspace-write 文件工具可用，shell 需在官方 DSH 中明确选择兼容权限模式"
            Confinement.PARTIAL -> "本机命令沙箱提供部分能力，请以 DSH 权限设置的能力提示为准"
            Confinement.FULL -> "本机命令沙箱检测通过"
            Confinement.UNKNOWN -> "命令沙箱能力尚未确认，可在运行检查中重试"
        })
    }
    suspend fun diagnostics(checkNetwork: Boolean = false, engineVersion: String? = null,
                            baseOnly: Boolean = engineVersion == null && !components.state.value.dshInstalled): CommandResult {
        check(awaitInitialized()) { "运行环境恢复未完成，请先处理恢复错误" }
        // 以只编译不执行的方式验证 APK 内的桥和网关，避免读取工作目录或发起登录。
        val bridge = if (baseOnly) AgentSetupRequest.bridgeProbe(context) else null
        val script = """
            set -e
            cat /etc/os-release
            uname -m
            node --version
            npm --version
            ${if (baseOnly) "python3 -I -m pip --version && gcc --version" else "pnpm --version"}
            git --version
            python3 --version
            node -e 'console.log(JSON.stringify({platform:process.platform,arch:process.arch,execPath:process.execPath,cwd:process.cwd()}));const fs=require("fs");fs.writeFileSync(".tanuki-probe","persistent-file");if(fs.readFileSync(".tanuki-probe","utf8")!=="persistent-file")process.exit(2);const r=require("child_process").spawnSync("/bin/sh",["-c","exit 17"]);console.log("child_exit="+r.status);if(r.status!==17)process.exit(3)'
            node --input-type=module -e "${'$'}2" "${'$'}1"
        """.trimIndent()
        val engine = if (baseOnly) "" else engineVersion ?: paths.metadata().optString("dsh", DSH)
        require(baseOnly || engine.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?")))
        check(baseOnly || DshVersions.isLockVerified(paths.engines, engine)) {
            "DSH 依赖锁无法核实，请在组件维护中重新安装 DSH"
        }
        val isolated=File(paths.runtime,"diagnostics-data")
        val result = runRuntimeDiagnostics(
            local = {
                launcher.run(paths.root, listOf("/bin/bash", "-c", script, "diagnostics",
                    if (baseOnly) "" else "/opt/engines/$engine/node_modules/@deepseek-ai/dsh/lib/bin.js", bridge ?: sandboxProbeProgram),
                    home=File(isolated,"home"),dshHome=File(isolated,"dsh"),workspace=File(isolated,"workspace"))
            },
            network = if (checkNetwork) suspend {
                state.update { it.copy(stage = "本地运行检查通过，正在检查公网连接") }
                launcher.run(paths.root, listOf("/usr/bin/curl", "--fail", "--max-time", "30", "--silent", "--show-error",
                    "--head", "--output", "/dev/null", "--write-out", "HTTPS_STATUS=%{http_code}\\n", "https://registry.npmjs.org/"),
                    timeoutMs=40000,home=File(isolated,"home"),dshHome=File(isolated,"dsh"),workspace=File(isolated,"workspace"))
            } else null,
            onNetwork = { diagnostic ->
                state.update { it.copy(networkDiagnostic = diagnostic) }
                when (diagnostic.state) {
                    NetworkDiagnosticState.FAILED -> {
                        state.update { it.copy(stage = "本地运行检查通过；公网连接未通过") }
                        event("本地运行检查通过；${diagnostic.detail}")
                    }
                    NetworkDiagnosticState.REACHABLE -> {
                        state.update { it.copy(stage = "本地运行与公网连接检查通过") }
                        event(diagnostic.detail)
                    }
                    else -> Unit
                }
            },
        )
        val confinement = sandboxCapability(result.stdout)
        state.update { it.copy(confinement = confinement) }
        return result.also {
            paths.atomic("confinement", confinement.name)
            paths.atomic("diagnostics.json", JSONObject().put("device", deviceInfo()).put("uid", Process.myUid()).put("appPid", Process.myPid()).put("debuggable", BuildConfig.DEBUG).put("exit", it.exitCode).put("stdout", it.stdout).put("stderr", it.stderr)
                .put("network", state.value.networkDiagnostic.state.name).put("networkDetail", state.value.networkDiagnostic.detail).toString(2))
        }
    }
    @Synchronized fun refreshWorkspaceStorage() {
        if (workspaceRefresh?.isActive == true) return
        workspaceRefresh = scope.launch { workspaceStorage.refresh() }
    }
    suspend fun configureWorkspaceCapacity(limitBytes: Long?) = mutation.withLock {
        check(!hasLiveChild && state.value.service in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)) { "请先停止 DSH，再调整项目容量预算" }
        workspaceStorage.configure(limitBytes)
        event("项目容量预算已保存；现有文件保留")
        refreshWorkspaceStorage()
    }
    /** 用于拒绝用户停止或主机变化之前排队的启动请求。 */
    @Synchronized fun startRequestGeneration(): Long = runtimeGeneration
    internal fun stopServiceIntent(): Intent =
        Intent(context, RuntimeService::class.java).setAction("STOP")
            .putExtra(STOP_REQUEST_GENERATION, startRequestGeneration())
    fun startServiceIntent(early: Boolean = false): Intent = startServiceIntent(early, startRequestGeneration())
    private fun startServiceIntent(early: Boolean, generation: Long): Intent =
        Intent(context, RuntimeService::class.java).setAction(if (early) "START_EARLY" else "START")
            .putExtra(START_REQUEST_GENERATION, generation)

    /** 冷启动等待恢复完成，热启动等待短暂的检查任务。离开前台或用户手动停止立即作废。 */
    suspend fun requestForegroundStart(enabled: () -> Boolean) {
        val generation = startRequestGeneration()
        if (!enabled() || !awaitInitialized()) return
        withTimeoutOrNull(90_000) {
            while (enabled() && generation == startRequestGeneration()) {
                val conditions = earlyConditions(true)
                if (!conditions.enabled || conditions.environment != EnvironmentState.READY || conditions.liveChild ||
                    conditions.stopping || conditions.service in setOf(ServiceState.STARTING, ServiceState.RUNNING, ServiceState.STOPPING) ||
                    conditions.update == UpdateState.RECOVERY_REQUIRED || autoRestartJob?.isActive == true) return@withTimeoutOrNull
                if (conditions.operationActive) {
                    delay(350)
                    continue
                }
                earlyStartGate.request(conditions,generation) {
                    try {
                        context.startForegroundService(startServiceIntent(early = true, generation = generation))
                        event("打开应用，启动本机 DSH")
                    } catch (error: Exception) {
                        event("系统未接受启动请求，可手动重试")
                        throw error
                    }
                }
                return@withTimeoutOrNull
            }
        }
    }
    /** 由 Application 注入独立更新/恢复任务的忙碌信号；默认不阻塞。 */
    fun registerBusySignal(signal: () -> Boolean) {
        externalBusy = signal
    }
    internal fun busyForSwitch() = stopping || state.value.operationActive || externalBusyActive() ||
        components.verification.status.value == BaseStatus.CHECKING ||
        state.value.service in setOf(ServiceState.STARTING, ServiceState.RUNNING, ServiceState.STOPPING)
    private fun externalBusyActive(): Boolean = runCatching { externalBusy() }.getOrDefault(false)
    private fun earlyConditions(enabled: Boolean): EarlyRuntimeStart.Conditions {
        val snapshot = state.value
        return EarlyRuntimeStart.conditionsFrom(
            enabled = enabled && !backends.stopped && components.state.value.dshInstalled,
            snapshot = snapshot,
            runtimeOperationActive = job?.isActive == true || serverJob?.isActive == true,
            independentOperationActive = externalBusyActive(),
            liveChild = child != null,
            stopping = stopping,
        )
    }
    private fun publishRecovery(recovery: RuntimeRecoveryState) {
        recoveryState.value = recovery
        state.update { it.copy(recovery = recovery) }
        runCatching { paths.atomic("failure-state", failurePolicy.encode(recovery)) }
    }

    private fun failureEvidence(attempt: RunAttempt?, launched: Boolean, timedOut: Boolean, errorText: String, result: CommandResult?): FailureEvidence {
        val output = buildString {
            result?.stderr?.let { append(it) }
            result?.stdout?.let { if (isNotEmpty()) append('\n'); append(it) }
        }
        return FailureEvidence(
            launched = launched,
            failedAtMillis = System.currentTimeMillis(),
            readyAtMillis = attempt?.readyAtMillis?.takeIf { it > 0L },
            // 就绪超时后的退出码来自主动清理，不能作为原始失败证据。
            exitCode = if (timedOut) null else result?.exitCode,
            output = output.takeLast(32_000),
            errorText = Redact.text(errorText).takeLast(4_000),
            timedOut = timedOut,
            diskFreeBytes = runCatching { paths.base.usableSpace }.getOrDefault(-1L)
        )
    }

    /** 记录一次失败并按策略决定是否自动重启；不删除用户数据、不重放任务。 */
    @Synchronized private fun applyFailure(kind: FailureKind, result: CommandResult?, launch: SelectedLaunch?) {
        val nowMillis = System.currentTimeMillis()
        val decision = failurePolicy.onFailure(recoveryState.value, kind, nowMillis, result?.exitCode).forLaunch(launch)
        publishRecovery(decision.state)
        val message = Redact.text(decision.summary)
        runCatching { paths.atomic("last-error", message) }
        runCatching { paths.atomic("service", if (kind == FailureKind.LAUNCH_FAILED || kind == FailureKind.STARTUP_FAILED) "failed" else "interrupted") }
        val failure = FailureCatalog.fromRuntimeFailure(kind, decision.state, message, nowMillis)
        state.update {
            it.copy(
                service = if (kind == FailureKind.LAUNCH_FAILED || kind == FailureKind.STARTUP_FAILED) ServiceState.FAILED else ServiceState.INTERRUPTED,
                webHealthy = false,
                web = if (remoteMachine.remoteActive) it.web else WebState.DISCONNECTED,
                error = message,
                failure = failure,
                failureRevision = it.failureRevision + 1
            )
        }
        event(message)
        if (decision.autoRestart) scheduleAutoRestart(decision.restartDelayMillis, decision.state.mode)
    }

    private fun scheduleAutoRestart(delayMillis: Long, expectedMode: RecoveryMode) {
        autoRestartJob?.cancel()
        val generation = synchronized(this) { runtimeGeneration }
        autoRestartJob = scope.launch {
            if (delayMillis > 0L) delay(delayMillis)
            synchronized(this@RuntimeManager) {
                if (stopping || serverJob?.isActive == true || child != null) return@launch
                if (runtimeGeneration != generation || state.value.service == ServiceState.STOPPED) return@launch
                if (recoveryState.value.mode != expectedMode) return@launch
            }
            val attempt = recoveryState.value.restartAttempts
            val suffix = if (expectedMode == RecoveryMode.SAFE) "，使用安全模式" else ""
            event("按失败策略自动重启（$attempt/${failurePolicy.maxRestartAttempts}）$suffix")
            start(automatic = true, expectedGeneration = generation)
        }
    }

    private fun scheduleStability(c: Child) {
        stabilityJob?.cancel()
        stabilityJob = scope.launch {
            delay(failurePolicy.probationWindowMillis)
            if (child !== c || !c.process.isAlive || stopping) return@launch
            val before = recoveryState.value
            val stable = failurePolicy.onStable(before, System.currentTimeMillis())
            if (stable != before) {
                publishRecovery(stable)
                when {
                    before.mode == RecoveryMode.PROBATION && stable.mode == RecoveryMode.NORMAL -> event("正常模式试用通过，已恢复 normal")
                    stable.mode == RecoveryMode.SAFE -> event("安全模式运行稳定；不会自动切回正常模式，可在界面点击尝试恢复")
                    else -> event("服务稳定运行，启动失败计数已清零")
                }
            }
        }
    }

    /** 用户切换恢复模式的请求同样服从运行环境停机。等待环境锁时不预先覆盖失败记录。 */
    suspend fun tryNormalMode() = changeDshMode(DshStartKind.TRIAL)

    suspend fun returnToSafeMode() = changeDshMode(DshStartKind.SAFE)

    /** 先检查手动选择，防止在权限失效时先停掉仍然可用的安全服务。 */
    internal fun normalModeHint(): String? {
        if (backends.stopped) return DSH_ENVIRONMENT_STOPPED
        return try {
            dshLaunch(safe = false, restore = state.value.update == UpdateState.RESTORED_PENDING_CHECK,
                automatic = false, early = false) { backends.picker().launchTarget(backends.workspaceGeneration.value) }
            null
        } catch (_: LaunchSelectionRequired) {
            "请在「设置 → 运行环境」确认运行方式后再试用正常模式。"
        }
    }

    private suspend fun changeDshMode(kind: DshStartKind) {
        if (kind == DshStartKind.TRIAL) normalModeHint()?.let { event(it); return }
        if (backends.stopped) {
            event(DSH_ENVIRONMENT_STOPPED)
            return
        }
        autoRestartJob?.cancel()
        if (state.value.service in setOf(ServiceState.STARTING, ServiceState.RUNNING, ServiceState.STOPPING) ||
            child != null || serverJob?.isActive == true) {
            stop(userRequested = true)
        }
        startDsh(kind)
    }

    fun start(early: Boolean = false, automatic: Boolean = false, expectedGeneration: Long? = null) {
        val request = if (automatic || early) DshStartKind.AUTOMATIC else DshStartKind.MANUAL
        startDsh(request, early, automatic, expectedGeneration)
    }

    /** 切换检查只能等待本次真正接纳的启动。拒绝时不进入检查态，也不消耗旧恢复记录。 */
    internal fun startForUpdate(expectedGeneration: Long): Long? =
        startDsh(DshStartKind.MANUAL, expectedGeneration = expectedGeneration, verifyUpdate = true)

    /** 停止和退出回收均使用同一把锁。仅允许仍然存活的本次进程提交切换结果。 */
    @Synchronized internal fun commitVerifiedUpdate(attempt: Long, commit: () -> Unit) {
        val current = state.value
        check(!stopping && runtimeGeneration == attempt && child?.process?.isAlive == true &&
            current.verifiesDshSwitch(attempt) && failurePolicy.canVerifyRestoredData(current.recovery.mode)) {
            "当前版本未通过正常启动检查，恢复入口已保留"
        }
        commit()
    }

    private fun startDsh(
        request: DshStartKind, early: Boolean = false, automatic: Boolean = false, expectedGeneration: Long? = null,
        verifyUpdate: Boolean = false,
    ): Long? {
        val generation = expectedGeneration ?: startRequestGeneration()
        if (!initialization.isComplete) {
            if (verifyUpdate) return null
            scope.launch {
                if (awaitInitialized()) startDsh(request, early, automatic, expectedGeneration = generation)
            }
            return null
        }
        if (!initialization.succeeded || !components.state.value.dshInstalled) return null
        withStartAdmission(this, generation, { runtimeGeneration }, { stopping }) {
            if (backends.stopped) {
                if (request != DshStartKind.AUTOMATIC) event(DSH_ENVIRONMENT_STOPPED)
                return null
            }
            // 早启动请求到达时，重新检查授权、安装和服务状态。
            if (early && !EarlyRuntimeStart.shouldStart(earlyConditions(
                    context.getSharedPreferences("runtime",0).getBoolean(EarlyRuntimeStart.PREFERENCE,true)))) return null
            if (stopping || state.value.service == ServiceState.STOPPING) { event("服务正在停止，请稍后启动"); return null }
            if (serverJob?.isActive == true || child != null) return null
            if (verifyUpdate && state.value.update !in setOf(UpdateState.SWITCHING, UpdateState.RECOVERY_REQUIRED)) return null
            if (!automatic) autoRestartJob?.cancel()
            val attemptId = ++runtimeGeneration
            val trace = startupTrace(attemptId)
            val workspaceGeneration = backends.workspaceGeneration.value
            state.update {
                it.copy(service = ServiceState.STARTING, startup = trace.snapshot(), stage = StartupStage.QUEUED.label,
                    update = if (verifyUpdate && it.update == UpdateState.RECOVERY_REQUIRED) UpdateState.TESTING else it.update)
            }
            serverJob = scope.launch {
                mutation.withLock {
                    val (beforeStart, prepared) = synchronized(this@RuntimeManager) {
                        if (stopping || runtimeGeneration != attemptId) {
                            trace.finish(StartupOutcome.CANCELLED)
                            return@withLock
                        }
                        val previous = recoveryState.value
                        val prepared = request.prepare(failurePolicy, previous, backends.stopped, System.currentTimeMillis())
                        if (prepared == null) {
                            trace.finish(StartupOutcome.CANCELLED)
                            state.update { it.copy(service = ServiceState.STOPPED, stage = DSH_ENVIRONMENT_STOPPED) }
                            if (request != DshStartKind.AUTOMATIC) event(DSH_ENVIRONMENT_STOPPED)
                            return@withLock
                        }
                        previous to prepared
                    }
                    val attempt = RunAttempt(prepared.mode, trace)
                    var completion: Deferred<CommandResult>? = null
                    var launchedChild: Child? = null
                    var launched = false
                    var selection: SelectedLaunch? = null
                    var timedOut = false
                    try {
                        attempt.trace.phase(StartupStage.CHECKING)
                        check(state.value.environment == EnvironmentState.READY) { "请先完成初始化" }
                        check(state.value.update != UpdateState.RECOVERY_REQUIRED) { "请先恢复匹配快照或完成中断版本检查" }
                        val safe = attempt.mode == RecoveryMode.SAFE
                        selection = dshLaunch(safe, state.value.update == UpdateState.RESTORED_PENDING_CHECK,
                            automatic, early) { backends.picker().launchTarget(workspaceGeneration) }
                        selection?.requireCurrent(backends.workspaceGeneration.value)
                        val selected = selection?.let { backends.find(it.id) } ?: backends.compatible
                        check(selected.maintenance.baseReady()) { "运行环境已变化，请重新检查基础组件" }
                        workspaceStorage.requireCanStart()
                        // 排队期间程序记录可能失效。启动计数和安全模式保持原状，不为坏锁准备插件或排队重启。
                        fun currentDsh(): String = verifiedDshForUse(paths.engines, paths.metadata()) ?: run {
                            components.refresh()
                            throw DshRepairRequired()
                        }
                        val v = currentDsh()
                        // 排队期间设备授权可能已变。复核选择和工作区后才提交本次试用或重启计数。
                        synchronized(this@RuntimeManager) {
                            if (stopping || runtimeGeneration != attemptId) throw CancellationException("启动请求已失效")
                            if (prepared != beforeStart) publishRecovery(prepared)
                            when (request) {
                                DshStartKind.TRIAL -> event("开始试用正常模式，两分钟内失败会自动回到安全模式")
                                DshStartKind.SAFE -> event("已退出正常模式试用，回到安全模式")
                                else -> Unit
                            }
                            state.update { it.copy(error = "", recovery = prepared, failedOperation = null, download = null,
                                bytes = 0, total = -1, phasePercent = null) }
                        }
                        state.update { it.copy(service = ServiceState.STARTING, web = if (remoteMachine.remoteActive) it.web else WebState.DISCONNECTED, webHealthy = false, error = "") }; paths.atomic("service", "starting")
                        attempt.trace.phase(StartupStage.PNPM)
                        ensurePnpm()
                        attempt.trace.phase(StartupStage.WORKSPACE)
                        ensureWorkspaceSupport()
                        clearLocalEndpoint()
                        // 准备工作可能耗时，不能在等待后执行已变更的程序。
                        if (currentDsh() != v) {
                            components.refresh()
                            throw DshRepairRequired()
                        }
                        if (!safe && state.value.update == UpdateState.RESTORED_PENDING_CHECK) {
                            DataSnapshots.requireRestoredDsh(paths, v)
                        }
                        attempt.trace.phase(StartupStage.COMPATIBILITY)
                        val sessionCheck = DshSessionCheck(v, components.dshNodeRequirement(v))
                        check(paths.base.usableSpace > WorkspaceCapacity.DISK_RESERVE) { "设备剩余空间不足 64 MiB，请先清理存储" }
                        // 启动期只读路径缓存只覆盖官方 web 启动；准备失败时按原生方式启动。
                        attempt.trace.phase(StartupStage.TOOLS)
                        val tools = DshStartup.prepare(context, paths)?.let {
                            DshSessionTools(it, DshStartupConfig.fromEnvironment())
                        }
                        val safeDshData = paths.safeDshData
                        val rescueProfileExists = File(safeDshData, "profiles/rescue").isDirectory
                        val dshArguments = failurePolicy.startArguments(v, safe, rescueProfileExists)
                        // 正常模式只给客体受控客户端；安全模式不加载用户插件/配置，也不挂载手机写入工具。
                        if (!safe) phoneFiles.start()
                        attempt.trace.phase(StartupStage.PROCESS)
                        fun isCurrent() = runtimeGeneration == attemptId && !stopping
                        var sessionToolsChecked = false
                        var fallback = ""
                        suspend fun launchAndAwait(mode: RuntimeBackend): Pair<Child, Deferred<CommandResult>> {
                            currentCoroutineContext().ensureActive()
                            if (!isCurrent()) throw CancellationException("启动请求已失效")
                            selection?.requireCurrent(backends.workspaceGeneration.value)
                            if (mode !== backends.compatible) {
                                fallback = mode.restriction().orEmpty()
                                check(fallback.isEmpty())
                                fallback = "${mode.title} 兼容性检查未通过"
                                EngineLaunchPreferences.report("正在检查 ${mode.title} 的兼容性")
                            }
                            // 助手只提供本次要核对的依赖，探针仍由本次选中的后端创建和回收。
                            check(launcher.probeBackend(mode, startup = sessionCheck)) { "启动前检查未通过" }
                            currentCoroutineContext().ensureActive()
                            if (!isCurrent()) throw CancellationException("启动请求已失效")
                            if (mode !== backends.compatible) {
                                fallback = "${mode.title} 未能启动助手"
                                EngineLaunchPreferences.report("正在使用 ${mode.title} 启动助手")
                            }
                            selection?.requireCurrent(backends.workspaceGeneration.value)
                            if (!safe && !sessionToolsChecked) {
                                sessionToolsChecked = true
                                try {
                                    prepareSessionTools(::isCurrent)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    event("浏览器工具未就绪，请检查 WebView 和同名 Skill。其余功能可以继续使用。")
                                }
                                currentCoroutineContext().ensureActive()
                                if (!isCurrent()) throw CancellationException("启动请求已失效")
                                selection?.requireCurrent(backends.workspaceGeneration.value)
                            }
                            val c = mode.spawn(GuestCommand(
                                paths.root, listOf("/opt/node/bin/node") + dshArguments,
                                home = if (safe) paths.safeHome else paths.home,
                                guestData = if (safe) safeDshData else paths.dshData,
                                projects = mode.workspace.projectsRoot(), engines = paths.engines,
                                phoneFiles = !safe, sessionTools = tools,
                                kind = CommandKind.SESSION
                            ))
                            launchedChild = c
                            synchronized(this@RuntimeManager) {
                                if (runtimeGeneration != attempt.trace.snapshot().attemptId || stopping) {
                                    throw CancellationException("启动请求已停止，未登记旧进程")
                                }
                                child = c
                                launched = true
                                monitorWorkspace(c)
                            }
                            // 日志采集独立于 Activity；等待方同时观察其失败，不能空等就绪期限。
                            attempt.trace.phase(StartupStage.OUTPUT)
                            val comp = scope.async {
                                launcher.collect(c) { raw ->
                                    val accepted = captureUrl(raw, c, attempt.trace.snapshot().attemptId) { attempt.trace.phase(StartupStage.ENDPOINT) }
                                    synchronized(this@RuntimeManager) {
                                        if (accepted && child === c && runtimeGeneration == attempt.trace.snapshot().attemptId &&
                                            !stopping && attempt.readyAtMillis == 0L) {
                                            attempt.readyAtMillis = System.currentTimeMillis()
                                        }
                                    }
                                }
                            }
                            completion = comp
                            awaitStartupReady(comp, alive = { c.process.isAlive },
                                endpointPublished = { attempt.readyAtMillis != 0L },
                                httpReady = { httpReady(remoteMachine.localOrigin) },
                                onHttpWait = { attempt.trace.phase(StartupStage.HTTP) },
                                checkEndpoint = { check(!cookieIsolationFailed) { "主机 Cookie 隔离失败，已停止加载；请重启应用" } })
                            return c to comp
                        }
                        val (c, comp) = try {
                            launchAndAwait(selected)
                        } catch (error: Exception) {
                            currentCoroutineContext().ensureActive()
                            // 必须在首次端点发布前，且用户没有停止。清理和旧输出完成后再检查一次，
                            // 绝不对已经可见的会话或已失效的启动代次重放启动。
                            fun canRetry() = permitEngineRetry(selected !== backends.compatible &&
                                selection?.mayFallback == true,
                                attempt.trace.snapshot().stage >= StartupStage.ENDPOINT, isCurrent(),
                                error is CancellationException && error !is TimeoutCancellationException)
                            if (error is EngineProbeCleanupFailure || error.localLaunchNotice != null ||
                                error is DshPrerequisiteFailure) throw error
                            if (!launched && selection?.mayFallback == false &&
                                (error !is CancellationException || error is TimeoutCancellationException))
                                throw LaunchSelectionRequired()
                            if (!canRetry()) throw error
                            launchedChild?.stop()
                            completion?.join()
                            synchronized(this@RuntimeManager) {
                                if (!canRetry() || child !== launchedChild) throw error
                                child = null
                                workspaceMonitor?.cancel()
                                workspaceMonitor = null
                                launchedChild = null
                                completion = null
                                launched = false
                            }
                            val message = "$fallback，改用 PRoot"
                            EngineLaunchPreferences.report(message)
                            event(message)
                            launchAndAwait(backends.compatible)
                        }
                        val preparedReady = synchronized(this@RuntimeManager) {
                            if (child !== c || runtimeGeneration != attempt.trace.snapshot().attemptId || stopping) {
                                throw CancellationException("启动请求已停止，未发布就绪状态")
                            }
                            val readyNow = System.currentTimeMillis()
                            val readyRecovery = failurePolicy.onReady(recoveryState.value, readyNow)
                            File(paths.engines, "$v/.web-verified").writeText("${Build.MODEL}; API ${Build.VERSION.SDK_INT}; target ${context.applicationInfo.targetSdkVersion}; debug ${BuildConfig.DEBUG}")
                            commitDshReady(paths, attempt.trace) {
                                publishRecovery(readyRecovery)
                                state.update { it.copy(service = ServiceState.RUNNING, webHealthy = true,
                                    recovery = readyRecovery, error = "", failure = null) }
                            }
                            EngineLaunchPreferences.report(if (c.backendId == selected.id)
                                "上次启动使用 ${selected.title}" else "$fallback，上次启动改用 PRoot")
                            event(if (readyRecovery.mode == RecoveryMode.SAFE) "DSH 已用安全模式启动：独立最小配置，未加载用户插件与配置" else "DSH 本机服务已就绪")
                            scheduleStability(c)
                            readyRecovery
                        }
                        if(state.value.update==UpdateState.RESTORED_PENDING_CHECK) {
                            if (failurePolicy.canVerifyRestoredData(preparedReady.mode)) {
                                DataSnapshots.verifyRestoredDsh(paths, v)
                                state.update { it.copy(update=UpdateState.SUCCESS) }
                                event("恢复后的版本已通过本机启动检查，可在聊天中核对会话内容")
                            } else {
                                event("安全模式使用独立配置，未加载恢复的用户数据；恢复检查仍待正常模式完成")
                            }
                        }
                        scope.launch {
                            while (child === c && c.process.isAlive) {
                                delay(10000)
                                if (child !== c || !c.process.isAlive) break
                                val healthy = httpReady(remoteMachine.localOrigin)
                                synchronized(this@RuntimeManager) {
                                    if (child === c && runtimeGeneration == attempt.trace.snapshot().attemptId && !stopping) {
                                        state.update { it.copy(webHealthy = healthy, web = if (!healthy && !remoteMachine.remoteActive) WebState.DISCONNECTED else it.web) }
                                    }
                                }
                            }
                        }
                        scope.launch {
                            val result = try { comp.await() } catch (t: Throwable) {
                                synchronized(this@RuntimeManager) {
                                    if (child === c && runtimeGeneration == attempt.trace.snapshot().attemptId && !stopping) fail(t)
                                }
                                if (c.process.isAlive) c.stop()
                                CommandResult(-1, "", Redact.text(t.message ?: "日志管道异常"))
                            }
                            synchronized(this@RuntimeManager) {
                                if (child === c && runtimeGeneration == attempt.trace.snapshot().attemptId && !stopping) {
                                    stabilityJob?.cancel()
                                    phoneFiles.stop()
                                    workspaceMonitor?.cancel()
                                    child = null; clearLocalEndpoint()
                                    val stopped = state.value.service == ServiceState.STOPPING
                                    if (stopped) {
                                        state.update { it.copy(service = ServiceState.STOPPED, webHealthy = false, web = if (remoteMachine.remoteActive) it.web else WebState.DISCONNECTED) }
                                        paths.atomic("service", "stopped")
                                    } else {
                                        val kind = failurePolicy.classify(failureEvidence(attempt, true, false, "", result))
                                        applyFailure(kind, result, selection)
                                    }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        val errorText = Redact.text(t.message ?: t.javaClass.simpleName)
                        timedOut = t is TimeoutCancellationException
                        EngineLaunchPreferences.report(if (t is CancellationException && !timedOut)
                            "上次启动已取消" else "上次启动未完成，请查看运行记录")
                        attempt.trace.finish(if (t is CancellationException && !timedOut) StartupOutcome.CANCELLED else StartupOutcome.FAILED)
                        val cleanup = runCatching {
                            withContext(NonCancellable) {
                                launchedChild?.stop()
                                synchronized(this@RuntimeManager) {
                                    if (runtimeGeneration == attempt.trace.snapshot().attemptId && (child == null || child === launchedChild)) {
                                        phoneFiles.stop()
                                        child = null; clearLocalEndpoint()
                                        workspaceMonitor?.cancel(); workspaceMonitor = null
                                    }
                                }
                            }
                        }.exceptionOrNull()
                        if (runtimeGeneration != attempt.trace.snapshot().attemptId || stopping) {
                            throw CancellationException("启动代次已失效，未发布旧失败").apply { initCause(t) }
                        }
                        if (t is CancellationException && t !is TimeoutCancellationException) {
                            cleanup?.let(::fail)
                            throw t // 用户停止拥有最终状态，取消不作为运行失败。
                        }
                        cleanup?.let(t::addSuppressed)
                        val result = completion?.let { runCatching { withTimeoutOrNull(3000) { it.await() } }.getOrNull() }
                        val evidence = failureEvidence(attempt, launched, timedOut, errorText, result)
                        val kind = failurePolicy.classify(evidence)
                        synchronized(this@RuntimeManager) {
                            if (runtimeGeneration == attempt.trace.snapshot().attemptId && !stopping) {
                                val blocked = t.localStartupBlock(launched, cleanup != null, System.currentTimeMillis())
                                if (blocked != null) {
                                    // 选择被拒或维护尚未结束都不计为 DSH 崩溃。不自动换后端或重启。
                                    if (!launched && recoveryState.value != beforeStart) publishRecovery(beforeStart)
                                    val message = blocked.reason
                                    EngineLaunchPreferences.report(message)
                                    runCatching { paths.atomic("service", "failed") }
                                    runCatching { paths.atomic("last-error", message) }
                                    state.update { it.copy(service = ServiceState.FAILED, webHealthy = false,
                                        error = message, failure = blocked, failureRevision = it.failureRevision + 1) }
                                    event(message)
                                } else if (!launched && t is com.tanuki.storage.WorkspaceBudgetExceeded) {
                                    // 本机配额需要用户主动调整。保留具体原因，不触发故障重启或安全模式。
                                    val message = checkNotNull(t.message)
                                    val problem = AppFailure(
                                        FailureDomain.FILE, FailureCause.DISK, "项目空间超出预算", message, message,
                                        FailureAction(FailureActionKind.OPEN_STORAGE, "查看存储占用"),
                                        occurredAtMillis = System.currentTimeMillis()
                                    )
                                    runCatching { paths.atomic("service", "failed") }
                                    runCatching { paths.atomic("last-error", message) }
                                    state.update { it.copy(service = ServiceState.FAILED, webHealthy = false,
                                        error = message, failure = problem, failureRevision = it.failureRevision + 1) }
                                    event(message)
                                } else {
                                    fail(t)
                                    applyFailure(kind, result, selection)
                                }
                            }
                        }
                    }
                }
            }.also { startupJob ->
                startupJob.invokeOnCompletion { cause ->
                    if (cause is CancellationException) trace.finish(StartupOutcome.CANCELLED)
                }
            }
            return attemptId
        }
        return null
    }
    /** 原生连接仍须确认本机和远端处于正确的认证作用域。 */
    fun cookieReady(): Boolean = cookieIsolation.currentScope() == remoteMachine.status.cookieScope
    /** 仅设备测试使用：注入本地端点，避免反射访问已移除的字段。 */
    internal fun attachLocalEndpointForTesting(origin: String, authenticatedUrl: String = "$origin/") {
        remoteMachine.localConnected(origin, authenticatedUrl)
        state.update { it.copy(remote = remoteMachine.status) }
    }
    /** 只清理本地 DSH 端点；远程隧道仍在时保持远程 origin。 */
    private fun clearLocalEndpoint() {
        remoteMachine.localCleared()
        state.update { it.copy(remote = remoteMachine.status) }
    }
    private fun captureUrl(line: String, expected: Child, attemptId: Long, onEndpoint: () -> Unit): Boolean {
        fun current() = child === expected && runtimeGeneration == attemptId && !stopping && !expected.stopping
        if (!current() || !line.contains("dsh web:")) return false
        val candidate = Regex("http://127\\.0\\.0\\.1:\\d+/[^\\s\\u001B]*").find(line)?.value ?: return false
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return false
        if (uri.host != "127.0.0.1" || uri.port !in 1..65535 || uri.userInfo != null || uri.rawQuery == null) return false
        onEndpoint()
        // Cookie 切换可能等待主线程回调，不能在此持有停止入口的同步锁。
        val switched = remoteMachine.remoteActive || runCatching { cookieIsolation.switchTo(DshCookieIsolation.LOCAL_SCOPE) }.isSuccess
        return synchronized(this) {
            // 与 stop 的代次失效共用同步边界；旧输出不能在清理后复活本地端点。
            if (!current()) return@synchronized false
            cookieIsolationFailed = !switched
            if (!switched) {
                event("主机 Cookie 隔离失败，已拒绝加载本地端点；请重启应用")
                state.update { it.copy(web = WebState.RENDER_ERROR, error = "主机 Cookie 隔离失败，请重启应用") }
                return@synchronized false
            }
            remoteMachine.localConnected("http://127.0.0.1:${uri.port}", candidate)
            state.update { it.copy(remote = remoteMachine.status) }
            true
        }
    }
    /** 本地就绪检查必须绑定本地端点；远程模式不能拿远程 origin 冒充本地进程健康。 */
    private fun httpReady(endpoint: String?): Boolean = runCatching {
        val c = URL("${endpoint ?: return false}/").openConnection() as HttpURLConnection
        c.connectTimeout = 2000; c.readTimeout = 2000; c.instanceFollowRedirects = false
        try { c.responseCode in 200..399 || c.responseCode == 401 } finally { c.disconnect() }
    }.getOrDefault(false)
    private fun monitorWorkspace(expected: Child) {
        workspaceMonitor?.cancel()
        workspaceMonitor = scope.launch {
            while (child === expected && expected.process.isAlive) {
                delay(15000)
                if (child !== expected || !expected.process.isAlive) break
                try {
                    if (enforceWorkspaceBudget(expected)) return@launch
                } catch (error: CancellationException) { throw error }
                catch (_: Throwable) {
                    event("空间保护未能停止全部进程，将在下次检查时重试；也可使用停止入口")
                }
            }
        }
    }
    internal suspend fun enforceWorkspaceBudget(expected: Child): Boolean {
        if (child !== expected || !expected.process.isAlive || !expected.identified) return false
        val reason = workspaceStorage.runtimeViolation() ?: return false
        stopRuntime(userRequested = false, expected = expected, reason = reason)
        return true
    }
    @Synchronized internal fun foregroundAttached() = foreground.attach()

    private fun hasDshService() = child != null || serverJob?.isActive == true || hasPendingAutoRestart ||
        state.value.service in setOf(ServiceState.STARTING, ServiceState.RUNNING)

    internal fun foregroundDetached(owner: Long, idleExit: Boolean) {
        val generation = synchronized(this) {
            if (!foreground.detach(owner) || idleExit || !hasDshService()) return
            runtimeGeneration
        }
        scope.launch {
            // 给系统替换服务的回调留出时间，执行时在锁内再次确认原服务仍未被接管。
            delay(500)
            try { stopRuntime(userRequested = false, expectedGeneration = generation, missingOwner = owner) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { fail(error) }
        }
    }

    internal suspend fun stopServiceRequest(generation: Long) =
        stopRuntime(userRequested = true, expectedGeneration = generation)

    suspend fun stop(userRequested: Boolean = true) = stopRuntime(userRequested)
    private suspend fun stopRuntime(
        userRequested: Boolean, expected: Child? = null, reason: String? = null,
        expectedGeneration: Long? = null, missingOwner: Long? = null,
    ) = stopMutex.withLock {
        val caller = currentCoroutineContext()[Job]
        // 先捕获当前错误身份并使旧代次失效，再发布 STOPPING；不能用停止后的文本猜归属。
        val (stopState, stopGeneration) = synchronized(this) {
            if (expected != null && child !== expected) return@withLock
            if (expectedGeneration != null && !acceptServiceStop(expectedGeneration, runtimeGeneration, hasDshService())) return@withLock
            if (missingOwner != null && !foreground.lost(missingOwner)) return@withLock
            val previous = UserStopState(state.value)
            stopping = true
            // 停止入口优先于自动重启/试用计时，避免用户停止后又被后台拉起。
            runtimeGeneration++
            autoRestartJob?.cancel(); autoRestartJob = null
            stabilityJob?.cancel(); stabilityJob = null
            phoneFiles.setWriteAllowed(false)
            state.update { it.copy(service = ServiceState.STOPPING) }
            previous to runtimeGeneration
        }
        withContext(NonCancellable) {
            try {
                // 恢复不能取消；先等它发布完快照，避免成功停止后又被恢复结果覆盖。
                awaitInitialized()
                synchronized(this@RuntimeManager) {
                    if (runtimeGeneration == stopGeneration) state.update { it.copy(service = ServiceState.STOPPING) }
                }
                val observer = workspaceMonitor
                if (observer != caller) observer?.cancelAndJoin()
                val stopWasRequested = userRequested || paths.read("service") == "stopping-user"
                if (stopWasRequested) runCatching { paths.atomic("service", "stopping-user") }
                serverJob?.cancelAndJoin()
                serverJob = null
                child?.stop()
                phoneFiles.stop()
                child = null
                workspaceMonitor = null
                clearLocalEndpoint()
                val final = if (stopWasRequested) ServiceState.STOPPED else when (stopState.serviceBefore) {
                    ServiceState.RUNNING, ServiceState.STARTING, ServiceState.STOPPING -> ServiceState.INTERRUPTED
                    else -> stopState.serviceBefore
                }
                val interrupted = reason?.let { "$it；DSH 已停止，任务可能中断，不会自动重放。请调整预算或清理空间后手动启动" }
                val stopFailure = interrupted?.let { text ->
                    FailureCatalog.describe(
                        FailureInput(
                            message = text,
                            operation = "runtime-stop",
                            stage = state.value.stage,
                            service = final,
                            recovery = recoveryState.value,
                            domainHint = FailureDomain.RUNTIME,
                            componentId = "dsh",
                            occurredAtMillis = System.currentTimeMillis()
                        )
                    )
                }
                synchronized(this@RuntimeManager) {
                    if (runtimeGeneration == stopGeneration) {
                        var persistedRuntimeError: String? = null
                        state.update { current ->
                            if (stopWasRequested) {
                                val result = stopState.finish(current, confirmedStopped = true, userRequested = true,
                                    sameGeneration = true, remoteActive = remoteMachine.remoteActive)
                                persistedRuntimeError = result.persistedRuntimeError
                                result.snapshot
                            } else current.copy(service = final, webHealthy = false,
                                web = if (remoteMachine.remoteActive) current.web else WebState.DISCONNECTED,
                                error = interrupted ?: current.error, failure = stopFailure ?: current.failure,
                                failureRevision = if (stopFailure != null) current.failureRevision + 1 else current.failureRevision)
                        }
                        runCatching { paths.atomic("service", when (final) { ServiceState.STOPPED -> "stopped"; ServiceState.FAILED -> "failed"; else -> "interrupted" }) }
                            .onFailure { error ->
                                if (stopWasRequested) fail(IllegalStateException("助手已停止，但停止状态未能保存", error), "runtime-stop")
                            }
                        // 这里只清当前错误镜像，事件日志、恢复历史及诊断文件保持原样。
                        persistedRuntimeError?.let { expectedError ->
                            if (paths.read("last-error") == expectedError) {
                                runCatching { paths.atomic("last-error", "") }.onFailure { error ->
                                    fail(IllegalStateException("服务已停止，但当前错误状态未能保存", error), "runtime-stop")
                                }
                            }
                        }
                        if (interrupted != null && !stopWasRequested) {
                            paths.atomic("last-error", interrupted)
                            event(interrupted)
                        } else if (stopWasRequested) event("用户停止服务；不自动恢复任务")
                    }
                }
            } catch (error: Throwable) {
                // 进程终止未确认时保留停止入口，并发布本次真实停止失败，不能执行成功清理。
                val stopError = RuntimeStopException("${reason ?: "停止服务"}：未能确认进程已全部停止", error, stopGeneration)
                synchronized(this@RuntimeManager) {
                    if (runtimeGeneration == stopGeneration) {
                        fail(stopError, "runtime-stop")
                        state.update { it.copy(service = ServiceState.RUNNING, webHealthy = false) }
                    }
                }
                throw stopError
            } finally { synchronized(this@RuntimeManager) { if (runtimeGeneration == stopGeneration) stopping = false } }
        }
    }
    fun deviceInfo(): String = "${Build.MANUFACTURER} ${Build.MODEL}; Android ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}; ABI=${Build.SUPPORTED_ABIS.toList()}; uid=${Process.myUid()} pid=${Process.myPid()}; target=${context.applicationInfo.targetSdkVersion}; debuggable=${BuildConfig.DEBUG}; free=${paths.base.usableSpace}; WebView=${WebView.getCurrentWebViewPackage()?.versionName}"
    companion object {
        const val UBUNTU = "24.04.5"
        const val UBUNTU_URL = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"
        const val UBUNTU_SHA = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
        const val NODE = "24.24.0"
        const val NODE_SHA = "b6f6681e3560e4d61ffbcd6686e25640624276f4b6b28015647bbeee0fb9a5a8"
        const val PNPM = "11.28.5"
        const val PNPM_SHA = "1ef4e447a68713656064f3f174c0f44719960a043a3fe2299169d08cf1dbf8ee"
        // 预置依赖锁的版本；首次安装和自动升级都从官方 latest 获取目标。
        const val DSH = BundledDshLock.VERSION
        const val DSH_INTEGRITY = BundledDshLock.INTEGRITY
        /** Only for an app-owned tree whose guest processes have been stopped; never follows links. */
        fun deleteTree(file: File) {
            val root = file.toPath()
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
            val retried = HashSet<Path>()
            fun makeTraversable(path: Path) {
                val stat = android.system.Os.lstat(path.toString())
                check(android.system.OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid()) {
                    "无法清理非应用所有的目录：${path.fileName}"
                }
                // PRoot may leave bind placeholders at mode 000. Only relax directories being removed,
                // never the persistent bind source or a symlink target.
                if (stat.st_mode and 448 != 448) android.system.Os.chmod(path.toString(), (stat.st_mode and 4095) or 448)
            }
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                    makeTraversable(path)
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(path: Path, exc: java.io.IOException): FileVisitResult {
                    if (exc !is AccessDeniedException || !retried.add(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw exc
                    makeTraversable(path)
                    // walkFileTree opens a directory before preVisitDirectory; retry once after restoring access.
                    Files.walkFileTree(path, this)
                    return FileVisitResult.CONTINUE
                }
                override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult { Files.delete(path); return FileVisitResult.CONTINUE }
                override fun postVisitDirectory(path: Path, exc: java.io.IOException?): FileVisitResult { if (exc != null) throw exc; Files.delete(path); return FileVisitResult.CONTINUE }
            })
        }
    }
}
