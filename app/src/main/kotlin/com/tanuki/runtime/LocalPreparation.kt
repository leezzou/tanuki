package com.tanuki.runtime

import org.json.JSONObject

/** 引导点击时重新决定动作，不以页面曾经显示 READY 作为安装或导航依据。 */
enum class LocalPreparationAction { BUSY, INITIALIZE, TOOLS, CHOOSE_AGENT, START, HEALTH, OPEN_CHAT, RECOVERY }

/** 建连过程中没有连接 ID，也不能把当前主机当成手机。 */
internal val RemoteHostStatus.usingPhone: Boolean
    get() = agentConnectionId == null && (phase == RemotePhase.LOCAL || phase == RemotePhase.FALLBACK)

/** 已签收的工具必须对应整条官方镜像身份，不能只比较版本前缀。只访问已加载的内存状态。 */
internal fun ComponentInventory.toolsMatch(tools: RequiredToolsStatus) =
    tools.passed && RuntimeCatalog.ubuntuFromMarker(tools.ubuntuMarker)?.version == ubuntuVersion

internal fun ComponentInventory.verifiedFor(snapshot: Snapshot, tools: RequiredToolsStatus, status: BaseStatus) =
    snapshot.remote.usingPhone && !snapshot.update.protectsData && status == BaseStatus.VERIFIED &&
        developmentReady && snapshot.environment == EnvironmentState.READY && toolsMatch(tools)

fun localPreparationAction(snapshot: Snapshot, components: ComponentInventory, tools: RequiredToolsStatus): LocalPreparationAction {
    if (!snapshot.remote.usingPhone || snapshot.operationActive) return LocalPreparationAction.BUSY
    if (snapshot.update == UpdateState.RECOVERY_REQUIRED) return LocalPreparationAction.RECOVERY
    val installed = components.developmentReady &&
        snapshot.environment == EnvironmentState.READY
    if (!installed) return LocalPreparationAction.INITIALIZE
    if (!components.toolsMatch(tools)) return LocalPreparationAction.TOOLS
    if (!components.dshInstalled) return LocalPreparationAction.CHOOSE_AGENT
    if (snapshot.service == ServiceState.RUNNING) {
        return if (snapshot.webHealthy) LocalPreparationAction.OPEN_CHAT else LocalPreparationAction.HEALTH
    }
    return LocalPreparationAction.START
}

/** 首次安装返回空值以查询官方 latest。已有会话必须先修复其匹配的程序。 */
internal fun initializationDshVersion(metadata: JSONObject?, installedVersions: Set<String>, defaultVersion: String): String? {
    if (metadata == null) return null
    check(metadata.optBoolean("ready") && listOf("dsh", "node", "ubuntu").all(metadata::has)) {
        "安装元数据损坏，已保留所有数据；请恢复匹配快照，不能自动选择旧程序读取现有会话"
    }
    val selected = metadata.getString("dsh")
    check(selected.matches(DshVersions.VERSION)) { "安装元数据中的 DSH 版本无效，已保留所有数据" }
    check(selected == defaultVersion || selected in installedVersions) {
        "选定的 DSH $selected 程序缺失；请在组件设置中刷新官方版本列表并修复该版本，现有会话已保留，不会改装默认版本"
    }
    return selected
}
