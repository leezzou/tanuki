package com.tanuki.runtime

import android.content.Context
import android.content.Intent
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class RuntimeBlocker(val text: String) {
    TERMINAL("有终端正在运行，请先结束对应标签。"),
    FILES("文件正在传输，请等待传输完成。"),
    CLIENTS("助手或本机工具正在使用此环境。"),
    DSH("本机 DSH 正在运行。"),
    SERVICE_START("DSH 正在启动，请稍后重试。"),
    SERVICE_STOP("正在停止 DSH。"),
    MAINTENANCE("运行环境正在使用，请稍后重试。"),
}

// 供页面定位占用方，收到操作后仍在运行环境锁内确认，不能用这份状态直接结束进程。
internal fun runtimeBlocker(
    service: ServiceState, terminals: Int, clients: Int, transfer: Boolean, maintenance: Boolean,
): RuntimeBlocker? = when {
    terminals > 0 -> RuntimeBlocker.TERMINAL
    transfer -> RuntimeBlocker.FILES
    clients > 0 -> RuntimeBlocker.CLIENTS
    service == ServiceState.RUNNING -> RuntimeBlocker.DSH
    service == ServiceState.STARTING -> RuntimeBlocker.SERVICE_START
    service == ServiceState.STOPPING -> RuntimeBlocker.SERVICE_STOP
    maintenance -> RuntimeBlocker.MAINTENANCE
    else -> null
}

// 数据恢复优先，未完成的组件事务仍可修复。损坏的 Ubuntu 只能经组件卡单独确认重装。
internal fun canRepairBase(inventory: ComponentInventory, ready: Boolean, journal: Boolean, restore: Boolean): Boolean =
    !restore && (journal || !inventory.incompleteUbuntu &&
        (ready || inventory.incompleteNode || inventory.nodeInstalled || inventory.ubuntuInstalled))

// 重启先持久化停止，再检查客体。失败不表示回到了操作前，回传实际启停和授权状态。
// 只允许已知的保存错误提供固定文案，不传递诊断输出、进程参数或路径。
internal fun runtimeActionFailure(
    action: String, failure: Exception, blocker: RuntimeBlocker?, stopped: Boolean,
    rootStatus: RootSession.Status, ready: () -> Boolean,
): Map<String, Any?> {
    val error = blocker?.text ?: when {
        failure is LaunchSaveFailed -> checkNotNull(failure.message)
        action == "restart" && stopped -> "重启未完成，环境已停止。请检查运行方式后再启动。"
        action == "boot" || action == "bootStart" -> "未能保存开机设置，请重试。"
        action == "root" -> "Root 环境未通过检查，仍可使用免 Root 模式。"
        action == "mount" -> "项目已变化，请重新选择。"
        action == "select" -> "此运行方式未通过检查，已保留当前选择。"
        action == "automatic" -> "未能自动选择运行方式，已保留原设置。请检查环境诊断。"
        !ready() -> "请先安装基础环境。"
        else -> "运行检查未通过，可在诊断中查看环境状态。"
    }
    return mapOf("error" to error, "occupied" to (blocker != null), "blocker" to blocker?.name,
        "stopped" to stopped, "rootStatus" to rootStatus.name)
}

/** 透传实际可用的能力说明与失败原因。监护协议、锁位和内部排序不进入界面。 */
internal fun BackendProbe.runtimeOption(title: String, description: String): Map<String, Any?> = mapOf(
    "id" to id, "label" to title, "ms" to elapsedMillis,
    "available" to available, "privileged" to privileged,
    "description" to description.takeIf { available }, "detail" to reason,
)

/** 仅传递显示所需的设备信息和已校验的项目名。错误不向页面返回 URL、宿主路径或命令。 */
internal class RuntimeControl(private val runtime: RuntimeManager) {
    private val owner get() = runtime.backends
    private val context get() = runtime.context
    private val prefs get() = context.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE)
    val boot get() = prefs.getBoolean("boot", false)
    private val bootTarget get() = prefs.getString("bootTarget", null).takeIf { boot }
    internal val bootGeneration get() = prefs.getLong("bootGeneration", 0L)
    internal fun bootAllowed(generation: Long) = mayRunBootCheck(boot, owner.stopped, generation, bootGeneration)

    @Synchronized internal fun accepts(ticket: BootActivation) =
        ticket.current(bootTarget, bootGeneration, owner.bootCount, owner.stopped)

    /** 只在已打开开机检查时允许升级为启动。关闭父开关要一并撤回启动授权。 */
    @Synchronized private fun configureBoot(enabled: Boolean, target: String? = null) {
        if (target != null) check(boot && enabled && !owner.stopped)
        if (boot == enabled && bootTarget == target) return
        val old = boot
        val oldTarget = bootTarget
        val serial = bootGeneration
        if (!prefs.edit().putBoolean("boot", enabled).putString("bootTarget", target)
                .putLong("bootGeneration", serial + 1).remove("bootStatus").remove("bootBackend").commit()) {
            prefs.edit().putBoolean("boot", old).putString("bootTarget", oldTarget)
                .putLong("bootGeneration", serial).commit()
            error("开机设置保存失败")
        }
        // 即使系统未来得及取消，旧任务也无法再通过代次检查。
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(BOOT_CHECK) }
    }

    /** 先写入本次开机编号，进程意外退出或广播重送都不重复启动。 */
    @Synchronized private fun claim(ticket: BootActivation): Boolean {
        if (!accepts(ticket) || prefs.getInt("bootClaim", -1) == ticket.boot) return false
        return prefs.edit().putInt("bootClaim", ticket.boot)
            .putString("bootStatus", BootStatus.INTERRUPTED.name).remove("bootBackend").commit()
    }

    @Synchronized internal fun recordBoot(generation: Long, result: BootResult) {
        if (!bootAllowed(generation)) return
        prefs.edit().putString("bootStatus", result.status.name).putString("bootBackend", result.backend).apply()
    }

    private fun bootSummary(): String? {
        if (!boot) return null
        val status = BootStatus.entries.firstOrNull { it.name == prefs.getString("bootStatus", null) } ?: return null
        val id = prefs.getString("bootBackend", null)
        val label = owner.backends.firstOrNull { it.id == id && !it.getCapabilities().privileged }?.title
        return if (label == null) status.label else "$label ${status.label}"
    }

    internal suspend fun runBootCheck(generation: Long, bootNumber: Int) {
        val ticket = bootTarget?.let { BootActivation(it, generation, bootNumber) }
        if (!bootAllowed(generation)) return
        if (ticket != null) {
            if (bootNumber < 0 || owner.bootCount < 0) {
                recordBoot(generation, BootResult(BootStatus.NO_BOOT_ID))
                return
            }
            if (!claim(ticket)) return
        }
        val allowed = { bootAllowed(generation) && (ticket == null || accepts(ticket)) }
        performBootCheck(allowed, runtime::awaitInitialized, inspect = {
            val state = runtime.state.value
            when {
                state.update.protectsData || owner.changes.recoveryPending || runtime.components.journalPending() ->
                    BootResult(BootStatus.RECOVERING)
                !state.remote.usingPhone || runtime.busyForSwitch() || runtime.hasLiveChild ||
                    runtime.mutation.isLocked || runtime.fileTransfers.state.value.isNotEmpty() ->
                    BootResult(BootStatus.BUSY)
                !owner.current.maintenance.baseReady() -> BootResult(BootStatus.NOT_READY)
                ticket != null -> owner.activateAtBoot(ticket)
                else -> owner.inspectAtBoot(allowed)
            }
        }, deadlineMs = if (ticket == null) 18_000L else 90_000L)?.let { recordBoot(generation, it) }
    }

    val background get() = backgroundState.value
    val backgroundState = kotlinx.coroutines.flow.MutableStateFlow(prefs.getBoolean("background", false))
    private val device by lazy { DeviceFeatures.inspect(context, "未申请") }
    private val rootEntry by lazy { device.arm64 && RootPermission.canAsk(context) }

    fun watchClients() {
        if (!background || runtime.localAgentCount < 1) return
        try { service("CLIENTS") }
        catch (_: Exception) { runtime.event("系统未允许前台通知，请保持豆芽在前台") }
    }

    private fun service(action: String) {
        context.startForegroundService(Intent(context, RuntimeService::class.java).setAction(action))
    }

    // 这里只指向既有组件卡。版本、占用与权限由用户确认后走原组件入口复核。
    private fun canOfferUbuntuReinstall(maintenance: BackendMaintenance) =
        runtime.components.state.value.incompleteUbuntu && !runtime.state.value.update.protectsData &&
            ComponentOperation.REINSTALL in maintenance.controls.ubuntu &&
            !owner.changes.recoveryPending && !runtime.components.journalPending()

    private fun blocker(terminals: Int) = runtimeBlocker(
        runtime.state.value.service, terminals, runtime.localAgentCount,
        runtime.fileTransfers.state.value.isNotEmpty(),
        runtime.hasLiveChild || runtime.busyForSwitch() || runtime.mutation.isLocked,
    )

    suspend fun handle(
        action: String, value: String?, enabled: Boolean?, activeRequest: () -> Boolean = { false },
    ): Map<String,Any?> = withContext(Dispatchers.IO) {
        check(runtime.state.value.remote.usingPhone)
        check(runtime.awaitInitialized())
        val current = owner.current
        val rootReview = try {
            val target = if (action == "select") owner.find(requireNotNull(value)) else current
            val review = RootBaseReview.forAction(action, owner.accessOf(target), owner.rootAccess, activeRequest)
            when (action) {
                "read", "usage" -> runtime.components.reconcileNpmIfIdle()
                "sample" -> Unit
                "inspect" -> owner.inspect()
                "automatic" -> owner.selectAutomatic(includeRoot = enabled == true)
                "root" -> owner.authorizeRoot(requireNotNull(enabled))
                "select" -> owner.select(requireNotNull(value))
                "stop" -> current.stop()
                "start" -> current.start()
                "restart" -> current.restart()
                "repair" -> {
                    if (runtime.state.value.update == UpdateState.RECOVERY_REQUIRED)
                        return@withContext mapOf("error" to "请先在运行状态与恢复中完成数据恢复。")
                    if (canOfferUbuntuReinstall(current.maintenance))
                        return@withContext mapOf("error" to UBUNTU_REPAIR_NOTICE, "ubuntuReinstall" to true)
                    check(current.maintenance.canRepair(current.maintenance.baseReady()))
                    check(!runtime.hasLiveChild && !runtime.busyForSwitch() && runtime.fileTransfers.state.value.isEmpty())
                    service("RUNTIME_REPAIR")
                }
                "mount" -> current.mount(RuntimeMount(null, choice = requireNotNull(value)))
                "projects" -> return@withContext owner.projectChoices(current)
                "boot" -> {
                    // 打开普通检查不会沿用过去的启动授权。
                    if (enabled != boot) configureBoot(requireNotNull(enabled))
                }
                "bootStart" -> {
                    val target = if (requireNotNull(enabled)) {
                        val candidate = owner.picker().bootCandidate()
                        if (candidate == null || candidate != value || !boot || !activeRequest() ||
                            owner.stopped || owner.bootCount < 0 || !current.maintenance.baseReady() ||
                            current.id != candidate || runtime.state.value.update.protectsData ||
                            owner.changes.recoveryPending || runtime.components.journalPending())
                            return@withContext mapOf("error" to "请确认已就绪的免 Root 方式，再开启开机启动。")
                        candidate
                    } else null
                    if (boot) configureBoot(true, target)
                }
                "background" -> {
                    prefs.edit().putBoolean(action, requireNotNull(enabled)).apply()
                    backgroundState.value = enabled
                    watchClients()
                }
                else -> throw IllegalArgumentException()
            }
            review
        } catch (e: CancellationException) { throw e }
        catch (failure: Exception) {
            val blocker = blocker(runtime.terminals.list().count { it["state"] == "running" })
            val mapping = if (action == "mount") owner.projectStatus(current) else emptyMap()
            return@withContext mapping + runtimeActionFailure(action, failure, blocker, owner.stopped,
                owner.rootAccess.status) {
                current.maintenance.baseReady() || (action == "start" && owner.clientOnly(current))
            }
        }
        // 从停止或手动选择失效恢复时，页面仍在前台也应有一次离线复核机会。
        if (rootReview != null || action == "inspect") {
            // 主动检测等待真实工具复核完成再返回。启动和切换只补查缺失或未通过的回执。
            // 特权复核仅在原请求内执行，首次申请授权不追加检查。
            runtime.checkExistingBase(retry = true, rootReview = rootReview, force = action == "inspect")
        } else if (action in setOf("start", "restart", "select", "automatic") ||
            (action == "read" && enabled == true && !current.maintenance.npmMissing)) {
            runtime.scope.launch { runtime.checkExistingBase() }
        }
        val picker = owner.picker()
        val checks = picker.options
        val decision = picker.decision
        val selected = decision.active?.let(owner::find) ?: owner.compatible
        val metrics = selected.getMetrics(action == "usage")
        val terminals = runtime.terminals.list().count { it["state"] == "running" }
        val blocker = blocker(terminals)
        val stats = mapOf("baseStatus" to runtime.components.verification.status.value.name,
            "stopped" to owner.stopped, "requested" to picker.requested,
            "boot" to boot, "bootStart" to (bootTarget != null), "bootTarget" to bootTarget,
            "bootResult" to bootSummary(), "cpu" to metrics.cpu, "rss" to metrics.residentBytes, "count" to metrics.processes,
            "storage" to metrics.storageBytes, "online" to metrics.online, "free" to metrics.freeBytes,
            "memory" to metrics.memoryBytes, "occupied" to (blocker != null), "terminals" to terminals,
            "blocker" to blocker?.name, "blockerText" to blocker?.text)
        val rootStatus = owner.rootAccess.status
        val mapping = owner.projectStatus(selected)
        if (action == "sample") return@withContext stats + mapping +
            mapOf("rootStatus" to rootStatus.name, "active" to decision.active)
        val root = owner.rootAccess.kernel
        val authorization = when (rootStatus) {
            RootSession.Status.UNASKED -> if (rootEntry) "未申请" else "未检测到可用授权入口"
            RootSession.Status.AVAILABLE -> "本次已授权"
            RootSession.Status.INCOMPATIBLE -> "内核不兼容"
            RootSession.Status.DENIED -> "未获授权"
            RootSession.Status.DISABLED -> "已停用"
            RootSession.Status.REVOKED -> "授权失效"
        }
        val options = checks.map { probe ->
            val backend = owner.find(probe.id)
            probe.runtimeOption(backend.title, backend.description)
        }
        val caps = selected.getCapabilities()
        val ready = selected.maintenance.baseReady()
        stats + mapping + mapOf(
            "ready" to ready, "repairable" to selected.maintenance.canRepair(ready),
            "clientOnly" to (!ready && decision.active != null && !picker.fallback && owner.clientOnly(selected)),
            "ubuntuReinstall" to canOfferUbuntuReinstall(selected.maintenance),
            "npmMissing" to selected.maintenance.npmMissing, "active" to decision.active,
            "title" to (if (decision.active != null) selected.title else "无可用方式"),
            "engines" to options, "recommended" to decision.recommended,
            "verified" to decision.activeVerified,
            "recommendationVerified" to decision.recommendationVerified,
            "hasChecks" to owner.results.any { it.elapsedMillis != null || !it.available },
            "pty" to caps.terminalEngine, "ptyChecked" to caps.interactive.takeIf { decision.active != null },
            "requiredNamespaces" to caps.requiredNamespaces.takeIf { decision.active != null },
            "tools" to caps.maintenanceEngine, "mounts" to caps.mounts,
            "canBootStart" to (ready && owner.bootCount >= 0 && !owner.stopped &&
                picker.bootCandidate() == selected.id && !runtime.state.value.update.protectsData &&
                !owner.changes.recoveryPending && !runtime.components.journalPending()),
            "background" to background, "clients" to runtime.localAgentCount,
            "android" to device.android, "abi" to device.abi, "kernel" to device.kernel,
            "selinux" to device.selinux, "ns" to device.namespaces.filterValues { it }.keys.toList(),
            "cgroups" to (if (root?.cgroupV2 == true) "v2" else device.cgroups), "overlay" to device.overlay,
            "root" to authorization, "rootStatus" to rootStatus.name, "canAskRoot" to rootEntry,
            "rootEnabled" to owner.rootAccess.allowed, "rootNamespaces" to root?.namespaces,
            "rootContainer" to root?.container, "rootNetwork" to root?.network,
            "rootPrivateProc" to root?.privateProc,
            "activePrivateProc" to caps.privateProc.takeIf {
                decision.active != null && caps.privileged && owner.rootAccess.allowed
            },
        )
    }
}
