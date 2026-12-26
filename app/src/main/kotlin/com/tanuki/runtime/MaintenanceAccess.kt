package com.tanuki.runtime

/** 菜单只读内存里的选择和声明，不能启动探针、读取安装文件或申请权限。 */
data class MaintenanceHints(
    val tools: String? = null, val health: String? = null, val switchDsh: String? = null,
)

internal enum class MaintenanceTask { TOOLS, HEALTH, SWITCH_DSH }
internal class MaintenanceUnavailable(val reason: String) : IllegalStateException(reason)

internal class MaintenanceAccess(private val backend: RuntimeBackend?, val hints: MaintenanceHints) {
    /** 在环境锁下、写事务之前复核。已安装程序的切换只允许核对依赖，不能借机安装它们。 */
    fun requireReady(task: MaintenanceTask): RuntimeBackend {
        val reason = when (task) {
            MaintenanceTask.TOOLS -> hints.tools
            MaintenanceTask.HEALTH -> hints.health
            MaintenanceTask.SWITCH_DSH -> hints.switchDsh
        }
        if (reason != null) throw MaintenanceUnavailable(reason)
        val selected = checkNotNull(backend)
        val ready = if (task == MaintenanceTask.SWITCH_DSH) selected.maintenance.canRunNode()
            else selected.maintenance.baseReady()
        if (!ready) throw MaintenanceUnavailable("请先准备或修复基础环境")
        return selected
    }
}

internal fun selectMaintenance(stopped: Boolean, selected: () -> RuntimeBackend): MaintenanceAccess {
    fun refused(message: String) = MaintenanceAccess(null, MaintenanceHints(message, message, message))
    if (stopped) return refused("运行环境已停止，请到「设置 → 运行环境」点「启动环境」。")
    val backend = try { selected() } catch (_: LaunchSelectionRequired) {
        return refused("请在「设置 → 运行环境」中确认运行方式。")
    }
    val support = backend.maintenance
    return MaintenanceAccess(backend, MaintenanceHints(
        tools = if (support.completeTools == null) "当前运行方式不支持单独补齐基础工具" else null,
        health = if (!support.supportsFixedHealth) "当前运行方式不支持固定健康检查" else null,
        switchDsh = if (support.dshInstaller == null) "当前运行方式不支持切换 DSH 版本" else null,
    ))
}

internal fun RuntimeCoordinator.maintenanceAccess() = selectMaintenance(stopped) {
    val selected = picker().launchTarget(workspaceGeneration.value)
    find(selected.id)
}
