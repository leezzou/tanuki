package com.tanuki.runtime

import android.content.Context
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 进程、终端与管理操作的唯一入口。后端只收到宿主构造的参数，不接收 Android shell 命令。 */
internal class RuntimeCoordinator(val manager: RuntimeManager) {
    private val context get() = manager.context
    private val paths get() = manager.paths
    private val root get() = paths.root.absolutePath
    private val prefs get() = context.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE)
    val changes = RuntimeChanges(leases, root, ::reap)
    internal val workspaceGeneration: StateFlow<Long> get() = changes.workspaceGeneration
    val tracking = RuntimeTracking { RuntimeTracking.checkNative(context.applicationInfo.nativeLibraryDir) }
    val compatible = PRootBackend(this)
    val rootAccess = RootSession(changes::invalidateWorkspace)
    private val registry = listOf<RuntimeBackend>(
        DroidSpacesBackend(this), ChrootBackend(this), TawcrootBackend(this), DirectBackend(this), compatible
    ).let { entries ->
        entries.associateBy { it.id }.also { check(it.size == entries.size) { "运行方式标识重复" } }
    }
    // 所有装载器共用同一套宿主目录。每个已注册实例单独持有文件视图，切换后旧票据无法继续使用。
    private val workspaces by lazy { registry.mapValues { paths.appWorkspace(manager::workspaceActivity) } }

    internal fun workspaceFor(backend: RuntimeBackend): RuntimeWorkspace {
        check(registry[backend.id] === backend) { "未注册的运行方式" }
        return workspaces.getValue(backend.id)
    }

    private val access by lazy {
        registry.mapValues { (id, backend) ->
            backend.registration.also {
                check(it.id == id && it.supervisor == backend.getCapabilities().supervisor) {
                    "运行方式的注册信息与监护协议不一致"
                }
            }
        }.also { validateRegistrations(it.values) }
    }
    internal fun accessOf(backend: RuntimeBackend): BackendRegistration {
        check(workspaceFor(backend) === backend.workspace) { "运行方式未使用已分配的工作区" }
        return access.getValue(backend.id)
    }
    private fun visible(backend: RuntimeBackend) =
        accessOf(backend).visible(rootAccess.allowed, backend::restriction)

    private suspend fun checkedProbe(backend: RuntimeBackend): BackendProbe {
        val entry = accessOf(backend)
        check(visible(backend)) { "当前运行方式未获授权或与设备不兼容" }
        return entry.checked(backend.probe())
    }
    val backends: List<RuntimeBackend> get() = registry.values.filter(::visible)
    fun find(id: String): RuntimeBackend = requireNotNull(registry[id]) { "未知运行方式" }
    fun options(): List<BackendProbe> {
        val measured = results
        return backends.map { backend ->
            accessOf(backend).option(backend.restriction(), measured.firstOrNull { it.id == backend.id })
        }
    }
    fun decision(options: List<BackendProbe> = options()) =
        pickerFor(options).decision

    private fun pickerFor(options: List<BackendProbe>) =
        EngineLaunchPreferences.snapshot(context).picker(options,rootAccess.allowed,leases.activeWork(root))

    private fun pickerOptions(): List<BackendProbe> {
        val arm64 = "arm64-v8a" in android.os.Build.SUPPORTED_64_BIT_ABIS
        return options().map { probe ->
            if (arm64) probe else probe.copy(available = false, elapsedMillis = null, reason = "需要 ARM64")
        }
    }

    fun picker(): RuntimePicker = pickerFor(pickerOptions())

    internal fun stopSelection() = EngineLaunchPreferences.snapshot(context).stopSelection(
        pickerOptions(), rootAccess.allowed, leases.activeWork(root), compatible.id,
    )

    // 无可用方式时仍保留安装和修复入口，普通任务在 launch 中拒绝。
    val current: RuntimeBackend get() = decision().active?.let(::find) ?: compatible
    val stopped get() = prefs.getBoolean("stopped", false)
    val project get() = prefs.getString("project", null)
    private val mapping = ProjectMapping(
        { ProjectPreference(project, prefs.getString("projectPin", null)) },
        { prefs.edit().putString("project", it.name).putString("projectPin", it.proof).commit() },
        changes::invalidateWorkspace,
    )
    init {
        manager.scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { workspaceGeneration.collect { mapping.expireBefore(it) } }
            finally { mapping.close() }
        }
    }
    private val live = ConcurrentHashMap<Child, Closeable>()
    private val metrics = GuestMetrics(manager)
    private data class Measurements(val profile: String, val samples: List<BackendProbe>)
    @Volatile private var measurements: Measurements? = null
    // 同一个进程内也可能单独重装 Ubuntu 或 Node，旧版测量不能沿用到新组件。
    var results: List<BackendProbe>
        get() = measurements?.takeIf { it.profile == fingerprint() }?.samples.orEmpty()
        private set(value) { measurements = Measurements(fingerprint(), value) }
    val recommended get() = decision().recommended
    @Synchronized fun rootLost(expected: RootKernel) {
        if (!rootAccess.lost(expected)) return
        results = results.filterNot { it.privileged }
        manager.event(if (picker().fallback) "Root 授权失效，请重新选择运行方式" else "Root 授权失效，可使用免 Root 环境")
    }
    private fun fingerprint(): String {
        val base = manager.components.state.value
        return listOf(com.tanuki.BuildConfig.VERSION_CODE, android.os.Build.VERSION.SDK_INT,
            System.getProperty("os.version"), base.ubuntuVersion, base.nodeVersion).joinToString("|")
    }

    /** 只记录免 Root 耗时和失败标记。换系统、镜像、Node 或豆芽版本后失效。 */
    @Synchronized private fun remember(probes: List<BackendProbe>) {
        val previous = decision().active
        val key = fingerprint()
        val saved = org.json.JSONObject()
        for (p in probes) if (p.available && !p.privileged && p.elapsedMillis != null) saved.put(p.id,p.elapsedMillis)
        val failed = probes.filter { !it.available && !it.privileged }.map { it.id }.toSet()
        prefs.edit().putString("deviceProfile",key).putString("probeTimes",saved.toString())
            .putStringSet("probeFailures", failed).apply()
        results = probes
        if (decision().active != previous) changes.invalidateWorkspace()
    }

    @Synchronized fun restoreMeasurements() {
        if (results.isNotEmpty() || !current.maintenance.baseReady() || prefs.getString("deviceProfile",null) != fingerprint()) return
        val saved = runCatching { org.json.JSONObject(prefs.getString("probeTimes", null) ?: return) }.getOrNull() ?: return
        val failed = runCatching { prefs.getStringSet("probeFailures", emptySet()) }.getOrNull().orEmpty()
        results = backends.mapNotNull { backend ->
            restoredProbe(backend.id, accessOf(backend).privileged,
                saved.optLong(backend.id, -1L), backend.id in failed)
        }
    }

    /** 同版本重装也会替换实际文件。在组件事务的独占锁内清理检测结果，保留选择与启停偏好。 */
    @Synchronized internal fun discardComponentChecks() {
        val previous = decision().active
        // 旧失败记录须先落盘失效，避免在目录替换后进程退出又恢复原记录。
        check(prefs.edit().remove("deviceProfile").remove("probeTimes").remove("probeFailures").commit()) {
            "无法清除旧的运行方式检测记录，请检查存储空间后重试"
        }
        measurements = null
        terminalChecks = null
        metrics.invalidate()
        if (decision().active != previous) changes.invalidateWorkspace()
    }

    internal companion object {
        private val leases = FilesystemLeases(RuntimeLock::acquire)

        // 文件管理器也使用同一张登记表。先排除本进程租约，才能安全打开环境锁。
        fun reserveWorkspaceWrite(paths: Paths): Closeable = leases.reserveTransition(paths.root.absolutePath)
    }

    internal fun checkWorkspaceReady() {
        reap()
        changes.requireReady()
    }

    val bootCount by lazy {
        runCatching {
            android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
    }

    fun reconcileBoot() = leases.exclusive(root) { RuntimeLock.reconcile(root,bootCount) }

    /** 租约先于任何目录准备和进程创建。取消、自然退出及启动失败只归还一次。 */
    fun launch(backend: RuntimeBackend, loader: RuntimeBackend, command: GuestCommand, create: () -> Child): Child {
        reap()
        val lease = leases.acquire(root, accessOf(backend).leaseOwner(accessOf(loader)),work = command.kind.mapsProject)
        try {
            changes.requireReady()
            check(!Files.isSymbolicLink(paths.root.toPath())) { "系统目录被重定向" }
            check(visible(backend)) { "本次运行方式需要重新授权" }
            if (command.kind != CommandKind.PROBE) {
                if (!installation.permits(manager.mutation, command.kind)) requireEnabled()
                if (command.kind != CommandKind.MAINTENANCE) {
                    check(options().any { it.id == backend.id && it.available }) {
                        "运行方式不可用，请重新检测或修复环境"
                    }
                }
            }
            val child = create()
            child.backendId = backend.id
            if (child.supervisor.guardForcedStop) child.beforeForcedStop = {
                lease.withGuard { guard -> if (child.process.isAlive) RuntimeLock.markUntracked(guard,bootCount) }
            }
            live[child] = lease
            manager.scope.launch(Dispatchers.IO + NonCancellable) {
                while (child.process.isAlive) delay(250)
                retire(child)
            }
            return child
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
    }

    private fun requireEnabled() = check(!stopped) { "运行环境已停止，请先启动" }
    private fun requireCurrent(backend: RuntimeBackend) = check(current.id == backend.id) { "运行方式已变化，请刷新" }
    private fun reap() = live.keys.forEach(::retire)
    fun retire(child: Child) {
        if (!child.process.isAlive) live.remove(child)?.close()
    }
    fun requireIdle() = changes.commit { }

    /** 调用方持有本次审批专属的 mutation，临界区内仍由调用方复核项目授权及原件。 */
    internal fun <T> withProjectEdit(owner: Any, block: () -> T): T =
        changes.withProjectEdit(owner, manager.mutation, manager.fileTransfers, {
            !manager.hasLiveChild && !manager.busyForSwitch()
        }) {
            RuntimeLock.requireTracked(root)
            block()
        }

    fun attach(backend: RuntimeBackend): Closeable {
        val registration = accessOf(backend)
        val lease = leases.acquire(root, registration.leaseOwner(registration))
        try {
            changes.requireReady()
            requireEnabled()
            check(visible(backend) && decision().active == backend.id) { "当前运行方式不可用或已发生变化" }
            check(backend.maintenance.baseReady()) { "请先安装基础环境" }
            return lease
        } catch (e: Throwable) { lease.close(); throw e }
    }

    /** 文件传输开始与设置提交共享同一个短临界区，探测和磁盘扫描不占用文件传输锁。 */
    private fun transition(invalidateWorkspace: Boolean = false, block: () -> Unit) {
        reap()
        synchronized(manager.fileTransfers) {
            check(manager.fileTransfers.state.value.isEmpty()) { "请等待文件操作完成" }
            leases.transition(root) {
                try { block() } catch (error: LaunchSaveFailed) {
                    if (error.uncertain) changes.invalidateWorkspace()
                    throw error
                }
                if (invalidateWorkspace) changes.invalidateWorkspace()
            }
        }
    }

    private suspend fun <T> exclusive(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        check(manager.awaitInitialized()) { "正在恢复本机环境" }
        check(manager.mutation.tryLock()) { "正在修改运行环境，请稍后重试" }
        try {
            check(!manager.hasLiveChild && !manager.busyForSwitch()) { "请先关闭本机 Agent、终端和安装任务" }
            check(manager.fileTransfers.state.value.isEmpty()) { "请等待文件操作完成" }
            requireIdle()
            block()
        } finally { manager.mutation.unlock() }
    }

    fun prepare(backend: RuntimeBackend, minimal: Boolean, repair: Boolean = false) {
        manager.installBase(backend, minimal, repair)
    }

    val installation = BaseInstallation()

    fun beforeInstall() {
        check(manager.mutation.holdsLock(installation))
        tracking.requireAvailable()
        transition { discardComponentChecks() }
    }

    // 运行在 IO 线程的独占事务内。返回成功前必须写盘，否则进程重建后会重新读出旧的启停状态。
    private fun saveStopped(value: Boolean) = synchronized(manager.control) {
        val old = stopped
        val serial = manager.control.bootGeneration
        // 用户停机后即便马上手动启动，也不能执行之前排队的开机任务。
        val edit = prefs.edit().putBoolean("stopped", value)
        if (value) edit.putLong("bootGeneration", serial + 1)
        if (!edit.commit()) {
            prefs.edit().putBoolean("stopped", old).putLong("bootGeneration", serial).commit()
            error("运行状态保存失败，请检查可用空间")
        }
    }

    internal fun canConfirmStop() = leases.inspectLive(root, RuntimeLock::stoppable)

    internal fun clientOnly(backend: RuntimeBackend) = backend.maintenance.npmMissing &&
        backend.maintenance.clientOnly(manager.state.value, manager.components.state.value,
            manager.localStopBusy || manager.components.journalPending())

    suspend fun activate(backend: RuntimeBackend, restart: Boolean = false) = exclusive {
        requireCurrent(backend)
        manager.components.reconcileNpmLocked()
        if (!backend.maintenance.baseReady()) {
            check(!restart && stopped && clientOnly(backend)) { "请先安装基础环境" }
            // 只检测原方式，不借用兼容装载器，不改自动选择、工具回执或 DSH 安全状态。
            val grant = rootAccess.kernel
            val selected = picker().launchTarget(workspaceGeneration.value)
            check(selected.id == backend.id && visible(backend) && backend.checkClient()) { "客户端自检未通过" }
            currentCoroutineContext().ensureActive()
            transition {
                check(stopped && grant === rootAccess.kernel && visible(backend) &&
                    selected == picker().launchTarget(workspaceGeneration.value) && clientOnly(backend))
                saveStopped(false)
            }
            manager.event("${backend.title} 客户端检查通过，npm 仍需修复")
            return@exclusive
        }
        if (restart) transition(invalidateWorkspace = true) { saveStopped(true) }
        requireStartProbe(backend)
        transition { saveStopped(false) }
        manager.event("${backend.title} 启动检查通过")
    }

    private suspend fun requireStartProbe(backend: RuntimeBackend) {
        val probe = checkedProbe(backend)
        check(probe.available && probe.elapsedMillis != null) { probe.reason.ifBlank { "环境自检未通过" } }
    }

    suspend fun pause(backend: RuntimeBackend) = exclusive { commitPause(backend) { true } }

    // 批量确认在关闭指定会话前就持有 mutation。回收完成后仍须取得独占物理租约，不能凭计数清零提交。
    internal fun pauseConfirmed(selection: RuntimeStopSelection, owner: Any, valid: () -> Boolean) {
        check(manager.mutation.holdsLock(owner) && !manager.hasLiveChild && !manager.localStopBusy)
        // 与单独停机共用 transition 的独占检查。项目写入另有更严格的完整追踪要求。
        commitPause(find(selection.idle)) {
            manager.mutation.holdsLock(owner) && !manager.hasLiveChild && !manager.localStopBusy &&
                valid() && selection.drained(stopSelection())
        }
    }

    private fun commitPause(backend: RuntimeBackend, valid: () -> Boolean) {
        transition(invalidateWorkspace = true) {
            requireCurrent(backend)
            check(valid())
            saveStopped(true)
        }
        manager.event("已停止 ${backend.title}")
    }

    suspend fun select(id: String) = exclusive {
        val target = find(id)
        val probe = checkedProbe(target)
        check(probe.available) { probe.reason }
        transition(invalidateWorkspace = current.id != id || !EngineLaunchPreferences.manual(context) ||
            EngineLaunchPreferences.preferredId(context) != id) {
            EngineLaunchPreferences.store(context,id,automatic = false)
        }
        // 单次切换的自检不覆盖整轮基准，避免一次冷启动改变推荐顺序。
        remember(backends.mapNotNull { b ->
            val previous = results.firstOrNull { it.id == b.id }
            if (b.id == id && previous?.elapsedMillis == null) probe else previous
        })
    }

    /** 从手选恢复到自动。整个过程不申请权限、不重发任务，也不改变启停状态。 */
    suspend fun selectAutomatic(includeRoot: Boolean) = exclusive {
        val permission = rootAccess.kernel.takeIf { includeRoot && rootAccess.allowed }
        val measured = benchmark(includeRoot = permission != null)
        transition(invalidateWorkspace = true) {
            val granted = permission != null && rootAccess.allowed && rootAccess.kernel === permission
            val usable = measured.filter { granted || !it.privileged }
            val id = checkNotNull(automaticBackend(usable,current.maintenance.baseReady(),granted)) {
                "本次未检测到可用方式"
            }
            EngineLaunchPreferences.store(context,id,automatic = true)
            remember(usable)
        }
    }

    /** 免 Root 后端轮换顺序测三轮。特权后端仅在用户主动允许后做一次真实运行检查。 */
    private suspend fun benchmark(includeRoot: Boolean = true): List<BackendProbe> {
        val candidates = backends.filter { includeRoot || !accessOf(it).privileged }
        val samples = candidates.associate { it.id to mutableListOf<BackendProbe>() }
        val ready = current.maintenance.baseReady()
        for (round in 0 until if (ready) 3 else 1) {
            for (index in candidates.indices) {
                val backend = candidates[(index + round) % candidates.size]
                val slot = samples.getValue(backend.id)
                if ((round > 0 && accessOf(backend).privileged) || slot.lastOrNull()?.available == false) continue
                if (!visible(backend)) continue
                slot += checkedProbe(backend)
            }
        }
        return backends.mapNotNull { backend ->
            samples[backend.id]?.takeIf { it.isNotEmpty() }?.let(::medianProbe)
        }
    }

    private fun applyRecommendation(measured: List<BackendProbe>) {
        remember(measured)
        val selection = EngineLaunchPreferences.snapshot(context)
        if (selection.uncertain) throw LaunchSaveFailed(true)
        val manual = selection.manual
        val id = installationBackend(measured, selection.id, rootAccess.allowed, manual)
            ?: error("没有可用的运行方式，请执行环境诊断")
        if (!manual) transition(invalidateWorkspace = current.id != id) {
            EngineLaunchPreferences.store(context, id, automatic = true)
        }
    }

    /** 仅由用户在本机运行环境页主动触发。拒绝、停止使用或撤销后均不在后台重试。 */
    suspend fun authorizeRoot(enable: Boolean) = exclusive {
        if (enable) {
            val permission = RootPermission.request(context)
            rootAccess.complete(permission)
            if (rootAccess.allowed) {
                try {
                    val measured = benchmark()
                    // 探测中途被拒或超时时仅更新免 Root 成绩，不改写本次授权前的选择。
                    if (rootAccess.allowed && rootAccess.kernel === permission) applyRecommendation(measured)
                    else remember(measured.filterNot { it.privileged })
                } catch (e: Throwable) {
                    rootAccess.disable()
                    results = results.filterNot { it.privileged }
                    throw e
                }
                return@exclusive
            }
        } else rootAccess.disable()
        // 禁用、拒绝授权时只切换本次实际方式。手动偏好与授权分开，重新授权前只可用免 Root。
        results = results.filterNot { it.privileged }
    }

    /** 安装事务已持有环境锁，首次准备后再依据相同命令的实际表现自动选择一次。 */
    suspend fun evaluateInstalled() = applyRecommendation(benchmark())

    private data class TerminalChecks(val profile: String, val root: RootKernel?, val values: Map<String,Boolean>)
    @Volatile private var terminalChecks: TerminalChecks? = null
    internal fun terminalStatus(id: String): Boolean? {
        val checks = terminalChecks ?: return null
        if (checks.profile != fingerprint() || checks.root !== rootAccess.kernel) return null
        return checks.values[id]
    }

    suspend fun inspect() = exclusive {
        manager.components.reconcileNpmLocked()
        terminalChecks = null
        val measured = benchmark()
        remember(measured)
        if (current.maintenance.baseReady()) {
            val profile = fingerprint()
            val grant = rootAccess.kernel
            val verified = mutableMapOf<String,Boolean>()
            for (result in measured) {
                val backend = find(result.id)
                if (!result.available || result.elapsedMillis == null || !visible(backend)) continue
                verified[result.id] = try {
                    manager.launcher.checkTerminal(backend)
                } catch (e: CancellationException) { throw e }
                catch (e: EngineProbeCleanupFailure) { throw e }
                catch (_: Exception) { false }
            }
            terminalChecks = TerminalChecks(profile,grant,verified)
        }
        Unit
    }

    /** 和手动启动共用启动探针。无常驻进程的后端在此完成完整工具与桥接复核，供首次打开直接使用。 */
    suspend fun activateAtBoot(ticket: BootActivation): BootResult = exclusive {
        val control = manager.control
        val backend = registry[ticket.target] ?: return@exclusive BootResult(BootStatus.CHANGED)
        if (accessOf(backend).privileged) return@exclusive BootResult(BootStatus.UNAVAILABLE)
        val workspace = workspaceGeneration.value
        fun refusal(): BootStatus? {
            val state = manager.state.value
            return when {
                !control.accepts(ticket) -> BootStatus.INTERRUPTED
                state.update.protectsData || changes.recoveryPending || manager.components.journalPending() ->
                    BootStatus.RECOVERING
                !state.remote.usingPhone || manager.localStopBusy || manager.hasLiveChild ||
                    manager.fileTransfers.state.value.isNotEmpty() -> BootStatus.BUSY
                workspace != workspaceGeneration.value || picker().bootCandidate() != backend.id -> BootStatus.CHANGED
                state.environment != EnvironmentState.READY || !backend.maintenance.baseReady() -> BootStatus.NOT_READY
                else -> null
            }
        }
        prepareBootActivation(backend.id, ::refusal, preflight = {
            requireStartProbe(backend)
            true
        }, activate = {
            manager.components.verification.verifyForBoot(backend::checkInstalledBase) { passed, sign ->
                var accepted = false
                transition {
                    synchronized(control) {
                        if (refusal() == null) {
                            if (passed) {
                                manager.publishRequiredTools(emptyList())
                                check(manager.components.toolsMatch())
                                saveStopped(false)
                            }
                            sign()
                            accepted = true
                        }
                    }
                }
                accepted
            }
        })
    }

    suspend fun inspectAtBoot(allowed: () -> Boolean): BootResult = exclusive {
        val id = bootBackend(picker().options, EngineLaunchPreferences.preferredId(context))
            ?: return@exclusive BootResult(BootStatus.UNAVAILABLE)
        val backend = find(id)
        check(!accessOf(backend).privileged)
        if (!backend.maintenance.baseReady()) return@exclusive BootResult(BootStatus.NOT_READY)
        if (stopped || !allowed()) return@exclusive BootResult(BootStatus.INTERRUPTED)
        val status = if (backend.healthCheck()) BootStatus.PASSED else BootStatus.FAILED
        BootResult(status, id)
    }

    suspend fun setMount(backend: RuntimeBackend, mapping: RuntimeMount) = exclusive {
        requireCurrent(backend)
        transition {
            if (this.mapping.select(backend.workspace, workspaceGeneration.value, mapping)) {
                changes.invalidateWorkspace()
            }
        }
    }

    fun projectChoices(backend: RuntimeBackend) = mapping.offer(backend.workspace) { workspaceGeneration.value }

    fun projectStatus(backend: RuntimeBackend) = mapping.status(backend.workspace)

    fun bindings(command: GuestCommand, workspace: RuntimeWorkspace): List<String> {
        if (!command.kind.mapsProject ||
            command.projects != workspace.projectsRoot() || command.home != paths.home) return emptyList()
        // 已选择的映射必须核对原目录。直接省略绑定会让用户写到 Ubuntu 的同名占位目录。
        val source = mapping.resolve(workspace, workspaceGeneration.value) ?: return emptyList()
        val mount = File(paths.root, "mnt")
        check(!Files.isSymbolicLink(mount.toPath())) { "映射目录被重定向" }
        Files.createDirectories(mount.toPath())
        val alias = File(mount, "project")
        check(!Files.isSymbolicLink(alias.toPath())) { "映射入口被重定向" }
        Files.createDirectories(alias.toPath())
        return listOf("-b", "${source.absolutePath}:/mnt/project")
    }

    suspend fun measure(refreshStorage: Boolean): RuntimeMetrics {
        reap()
        return metrics.sample(live.keys.toList(), refreshStorage)
    }
}
