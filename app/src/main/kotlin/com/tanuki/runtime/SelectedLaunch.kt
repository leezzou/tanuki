package com.tanuki.runtime

/** 只向界面返回固定文案，探测失败的原始参数和错误不能穿过聊天通道。 */
internal const val LAUNCH_SELECTION_REQUIRED = "本次启动已停止，请在「设置 → 运行环境」中确认运行方式。"
internal const val PROJECT_SELECTION_REQUIRED = "项目映射已失效，请在「设置 → 运行环境 → 项目映射」中重新选择或取消映射。"
internal class LaunchSelectionRequired(val project: Boolean = false) :
    IllegalStateException(if (project) PROJECT_SELECTION_REQUIRED else LAUNCH_SELECTION_REQUIRED) {
    val notice get() = checkNotNull(message)
}

/** 一次启动绑定选定的后端和工作区代次。仅自动选择的免 Root 方式允许在首次启动前换兼容装载器。 */
internal data class SelectedLaunch(
    val id: String, val privileged: Boolean, val manual: Boolean, val generation: Long,
    val inUse: Boolean = false,
) {
    val mayFallback get() = !manual && !privileged && !inUse

    fun requireCurrent(current: Long) {
        if (generation != current) throw LaunchSelectionRequired()
    }

    /** 登录、安装和清单走后端已有的维护装载器，不能自行换工作区，也不必再运行聊天探针。 */
    suspend fun <T> forAgent(
        kind: CommandKind, preferred: T, compatible: T, restriction: String?,
        current: () -> Long, probe: suspend () -> Boolean
    ): T {
        if (kind == CommandKind.BRIDGE) return checked(preferred,compatible,restriction,current,probe)
        require(kind == CommandKind.CLIENT || kind == CommandKind.INVENTORY)
        requireCurrent(current())
        if (restriction != null) throw LaunchSelectionRequired()
        return preferred
    }

    suspend fun <T> checked(
        preferred: T, compatible: T, restriction: String?, current: () -> Long, probe: suspend () -> Boolean
    ): T {
        requireCurrent(current())
        val result = verifiedBackend(preferred, compatible, restriction, probe)
        requireCurrent(current())
        if (result != preferred && !mayFallback) throw LaunchSelectionRequired()
        return result
    }
}

/** 检测列表可展示暂用方式，不能把它当成本次任务的手动确认。 */
internal fun RuntimePicker.launchTarget(generation: Long): SelectedLaunch {
    if (fallback) throw LaunchSelectionRequired()
    val actual = options.singleOrNull { it.id == decision.active && it.available } ?: throw LaunchSelectionRequired()
    return SelectedLaunch(actual.id, actual.privileged, manualActive, generation, inUse)
}

/** 安全模式与数据恢复检查保留兼容装载器。后台重试不能发起新的特权请求。 */
internal fun dshLaunch(
    safe: Boolean, restore: Boolean, automatic: Boolean, early: Boolean, choose: () -> SelectedLaunch,
): SelectedLaunch? {
    if (safe || restore) return null
    val selected = choose()
    if ((early || automatic) && selected.privileged) throw LaunchSelectionRequired()
    return selected.takeUnless { automatic && it.mayFallback }
}

/** 避免首次拒绝降级后，重试计时器又用另一个后端启动用户配置。安全救援有独立目录。 */
internal fun RecoveryDecision.forLaunch(selected: SelectedLaunch?): RecoveryDecision =
    if (!autoRestart || selected?.mayFallback != false || state.mode == RecoveryMode.SAFE) this
    else copy(autoRestart = false, restartDelayMillis = 0, summary = "助手已停止，请检查所选运行方式后重试。")
