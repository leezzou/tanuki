package com.tanuki.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tanuki.TanukiApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 无 Root 环境在需要时创建进程。开机时只恢复基础环境并执行健康检查，不打开任何 Agent。 */
class RuntimeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val runtime = (context.applicationContext as? TanukiApp)?.runtime ?: return
        if (!runtime.control.boot || runtime.backends.stopped) return
        val pending = goAsync()
        runtime.scope.launch {
            try {
                if (runtime.awaitInitialized() && runtime.control.boot && !runtime.backends.stopped &&
                    runtime.components.baseReady() && !runtime.hasLiveChild) {
                    kotlinx.coroutines.withTimeoutOrNull(8000L) { runtime.backends.current.start() }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { runtime.event("开机环境检查未通过，打开运行环境可重新检测") }
            finally { pending.finish() }
        }
    }
}

/** 仅传递显示所需的设备信息和已校验的项目名。错误不向页面返回 URL、宿主路径或命令。 */
internal class RuntimeControl(private val runtime: RuntimeManager) {
    private val owner get() = runtime.backends
    private val context get() = runtime.context
    private val prefs get() = context.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE)
    val boot get() = prefs.getBoolean("boot", false)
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

    suspend fun handle(action: String, value: String?, enabled: Boolean?): Map<String,Any?> = withContext(Dispatchers.IO) {
        check(runtime.state.value.remote.usingPhone)
        check(runtime.awaitInitialized())
        val current = owner.current
        try {
            when (action) {
                "read", "sample", "usage" -> Unit
                "inspect" -> owner.inspect()
                "root" -> owner.authorizeRoot(requireNotNull(enabled))
                "select" -> owner.select(requireNotNull(value))
                "stop" -> current.stop()
                "start" -> current.start()
                "restart" -> current.restart()
                "repair" -> {
                    check(!runtime.hasLiveChild && !runtime.busyForSwitch() && runtime.fileTransfers.state.value.isEmpty())
                    service("RUNTIME_REPAIR")
                }
                "mount" -> current.mount(RuntimeMount(value))
                "projects" -> return@withContext mapOf("projects" to owner.projects())
                "boot", "background" -> {
                    prefs.edit().putBoolean(action, requireNotNull(enabled)).apply()
                    if (action == "background") {
                        backgroundState.value = requireNotNull(enabled)
                        watchClients()
                    }
                }
                else -> throw IllegalArgumentException()
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            val occupied = runtime.hasLiveChild || runtime.fileTransfers.state.value.isNotEmpty() || runtime.busyForSwitch()
            val error = when {
                runtime.terminals.list().any { it["state"] == "running" } -> "请先在终端菜单中结束正在运行的标签。"
                runtime.hasLiveChild -> "请先关闭本机 Agent 和终端，再停止正在运行的服务。"
                runtime.fileTransfers.state.value.isNotEmpty() -> "请等待文件传输结束。"
                runtime.busyForSwitch() || runtime.mutation.isLocked -> "运行环境正在使用，请稍后重试。"
                action == "root" -> "Root 环境未通过检查，仍可使用免 Root 模式。"
                action == "mount" -> "项目已变化，请重新选择。"
                action == "select" -> "此运行方式未通过检查，已保留当前选择。"
                !runtime.components.baseReady() -> "请先安装基础环境。"
                else -> "运行检查未通过，可在诊断中查看环境状态。"
            }
            return@withContext mapOf("error" to error,"occupied" to occupied)
        }
        val checks = owner.options().map { probe ->
            if (device.arm64) probe else probe.copy(available = false, elapsedMillis = null, reason = "需要 ARM64")
        }
        val decision = owner.decision(checks)
        val selected = decision.active?.let(owner::find) ?: owner.compatible
        val metrics = selected.getMetrics(action == "usage")
        val stats = mapOf("cpu" to metrics.cpu, "rss" to metrics.residentBytes, "count" to metrics.processes,
            "storage" to metrics.storageBytes, "online" to metrics.online, "free" to metrics.freeBytes,
            "memory" to metrics.memoryBytes, "occupied" to (runtime.hasLiveChild || runtime.busyForSwitch() ||
                runtime.fileTransfers.state.value.isNotEmpty()), "terminals" to runtime.terminals.list().count { it["state"] == "running" })
        val rootStatus = owner.rootAccess.status
        if (action == "sample") return@withContext stats + mapOf("rootStatus" to rootStatus.name, "active" to decision.active)
        val root = owner.rootAccess.kernel
        val authorization = when (rootStatus) {
            RootSession.Status.UNASKED -> if (rootEntry) "未申请" else "未检测到可用授权入口"
            RootSession.Status.AVAILABLE -> "本次已授权"
            RootSession.Status.INCOMPATIBLE -> "内核不兼容，已使用免 Root"
            RootSession.Status.DENIED -> "未获授权，已使用免 Root"
            RootSession.Status.DISABLED -> "已停用"
            RootSession.Status.REVOKED -> "授权失效，已使用免 Root"
        }
        val options = checks.map { probe ->
            mapOf("id" to probe.id, "label" to owner.find(probe.id).title, "ms" to probe.elapsedMillis,
                "available" to probe.available, "detail" to probe.reason)
        }
        val caps = selected.getCapabilities()
        val requested = EngineLaunchPreferences.preferredId(context)?.takeIf {
            EngineLaunchPreferences.manual(context)
        }
        val ready = runtime.components.baseReady()
        val mapping = owner.project
        stats + mapOf(
            "ready" to ready, "stopped" to owner.stopped, "active" to decision.active,
            "title" to (if (decision.active != null) selected.title else "无可用方式"),
            "engines" to options, "recommended" to decision.recommended,
            "requested" to requested, "verified" to decision.activeVerified,
            "recommendationVerified" to decision.recommendationVerified,
            "hasChecks" to owner.results.any { it.elapsedMillis != null || !it.available },
            "pty" to caps.terminalEngine,
            "tools" to caps.maintenanceEngine, "mounts" to caps.mounts, "mapped" to mapping,
            "mappedExists" to (mapping != null && runCatching {
                checkedProject(runtime.paths.workspaces, mapping)
            }.isSuccess),
            "boot" to boot, "background" to background, "clients" to runtime.localAgentCount,
            "android" to device.android, "abi" to device.abi, "kernel" to device.kernel,
            "selinux" to device.selinux, "ns" to device.namespaces.filterValues { it }.keys.toList(),
            "cgroups" to (if (root?.cgroupV2 == true) "v2" else device.cgroups), "overlay" to device.overlay,
            "root" to authorization, "rootStatus" to rootStatus.name, "canAskRoot" to rootEntry,
            "rootEnabled" to owner.rootAccess.allowed, "rootNamespaces" to root?.namespaces,
            "rootContainer" to root?.container, "rootNetwork" to root?.network,
            "rootPrivateProc" to root?.privateProc,
        )
    }
}
