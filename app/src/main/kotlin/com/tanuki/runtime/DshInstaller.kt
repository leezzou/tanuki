package com.tanuki.runtime

import org.json.JSONObject

/** 仅声明支持官方 DSH 程序布局的后端提供。解析、完整性校验和快照仍由原安装事务负责。 */
internal interface DshInstaller {
    suspend fun prepareTools()
    suspend fun prepare(range: String?, upgradeNode: Boolean)
    fun installedBase(): DshPackageBase
}

/** 保持旧版快照字段，程序版本和激活标记只能由安装事务写入。 */
internal data class DshPackageBase(val image: String, val node: String) {
    fun metadata(version: String, previous: JSONObject = JSONObject()): JSONObject =
        previous.put("ready", true).put("ubuntu", image).put("node", node).put("dsh", version)
}

internal class DshInstallUnavailable(val reason: String) : IllegalStateException(reason)

internal class DshInstallTarget(val installer: DshInstaller, private val maintenance: BackendMaintenance) {
    /** 复核实际安装，不能把可执行 Node 当成 npm 和安装环境已就绪。 */
    fun requireReady() {
        if (!maintenance.baseReady()) throw DshInstallUnavailable("请先准备基础环境")
    }

    /** 备用程序和恢复期同版修复都只验证现有 Node，禁止借用基础环境安装权限。 */
    suspend fun prepare(range: String?, activate: Boolean) =
        installer.prepare(range, upgradeNode = activate && ComponentOperation.REINSTALL in maintenance.controls.node)
}

internal fun selectDshInstaller(stopped: Boolean, selected: () -> BackendMaintenance): DshInstallTarget {
    if (stopped) throw DshInstallUnavailable("运行环境已停止，请在「设置 → 运行环境」中启动环境")
    val maintenance = try { selected() } catch (_: LaunchSelectionRequired) {
        throw DshInstallUnavailable("请先在「设置 → 运行环境」中确认运行方式")
    }
    val installer = maintenance.dshInstaller ?: throw DshInstallUnavailable("当前运行方式不支持安装官方 DSH")
    return DshInstallTarget(installer, maintenance)
}

/** 只在后台持有环境锁时调用。不能用留给基础修复的临时后端替代用户尚未确认的选择。 */
internal fun RuntimeCoordinator.dshInstallTarget() = selectDshInstaller(stopped) {
    val selected = picker().launchTarget(workspaceGeneration.value)
    find(selected.id).maintenance
}
