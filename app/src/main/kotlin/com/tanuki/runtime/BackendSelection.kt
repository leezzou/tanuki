package com.tanuki.runtime

/** 物理监护协议由后端声明。字节 0 只供应用监护者，特权监护者各自保留独立的稳定锁位。 */
internal class RuntimeSupervisor private constructor(val slot: Int) {
    val privileged get() = slot != 0
    val guardForcedStop get() = !privileged

    companion object {
        val APP = RuntimeSupervisor(0)
        fun privileged(slot: Int): RuntimeSupervisor {
            require(slot > 0) { "特权运行方式需要独立锁位" }
            return RuntimeSupervisor(slot)
        }
    }

    override fun equals(other: Any?) = other is RuntimeSupervisor && slot == other.slot
    override fun hashCode() = slot
}

/** 逻辑运行方式负责同一应用内互斥，实际装载器决定跨进程锁和握手。 */
internal data class RuntimeWriter(
    val id: String, val supervisor: RuntimeSupervisor = RuntimeSupervisor.APP, val compatibilityLoader: String? = null
)

internal fun validateRegistrations(entries: Collection<BackendRegistration>) {
    require(entries.map { it.id }.distinct().size == entries.size) { "运行方式标识重复" }
    val slots = entries.filter { it.privileged }.map { it.supervisor.slot }
    require(slots.distinct().size == slots.size) { "多个特权运行方式使用了同一锁位" }
}

/** 权限由注册能力决定。新后端不能因为名称陌生或漏写标记而出现在免 Root 列表。 */
internal data class BackendRegistration(
    val id: String,
    val supervisor: RuntimeSupervisor,
    val priority: Int = 0,
) {
    val privileged get() = supervisor.privileged
    // 同一免 Root 运行方式可以使用兼容装载器。特权环境的登录、维护另持普通锁，
    // 与已挂载的特权工作区双向互斥，不能在撤权后加入另一个运行方式的活动进程。
    fun leaseOwner(loader: BackendRegistration): RuntimeWriter {
        check(!loader.privileged || this == loader) { "不允许借用其他运行方式的特权" }
        return RuntimeWriter(id, loader.supervisor, loader.id.takeIf { privileged && !loader.privileged })
    }

    inline fun visible(rootAllowed: Boolean, restriction: () -> String?) =
        !privileged || (rootAllowed && restriction() == null)

    fun checked(sample: BackendProbe): BackendProbe {
        require(sample.id == id) { "检测结果与注册的运行方式不一致" }
        return sample.copy(privileged = privileged, priority = priority)
    }
}

/** 当前实际可用的方式与推荐方式独立计算。手动偏好由调用方持久保存，检测失败不改写它。 */
internal data class BackendDecision(
    val active: String?,
    val recommended: String?,
    val activeVerified: Boolean,
    val recommendationVerified: Boolean,
)

internal fun decideBackend(options: List<BackendProbe>, requested: String?, rootAllowed: Boolean): BackendDecision {
    val selected = options.firstOrNull {
        it.id == requested && it.available && (rootAllowed || !it.privileged)
    }
    // 权限仅用于用户选中的后端。自动降级始终限定在免 Root 候选，不能因本轮测速悄然提权。
    val active = selected?.id ?: recommendBackend(options, rootAllowed = false)
    val recommended = recommendBackend(options, rootAllowed)
    fun verified(id: String?) = options.any { it.id == id && it.available && it.elapsedMillis != null }
    return BackendDecision(active, recommended, verified(active), verified(recommended))
}

/** 初次评估可采用已获授权的推荐方式。免 Root 后端明确失败时，修复或重测不能代为提权。 */
internal fun installationBackend(
    options: List<BackendProbe>, requested: String?, rootAllowed: Boolean, manual: Boolean
): String? {
    val choice = decideBackend(options, requested, rootAllowed)
    val previous = options.firstOrNull { it.id == requested }
    return if (manual || (previous != null && !previous.available && !previous.privileged)) choice.active
        else choice.recommended
}

/** 旧结果只提供计时和失败原因，不为新后端分配权限或推荐优先级。 */
internal fun BackendRegistration.option(restriction: String?, previous: BackendProbe?) =
    checked(activeProbe(id, privileged, restriction, previous))

/** 当前系统限制优先于旧成绩。特权标记取自注册后端，不能由偏好或缓存决定。 */
internal fun activeProbe(
    id: String, privileged: Boolean, restriction: String?, previous: BackendProbe?
): BackendProbe = when {
    restriction != null -> BackendProbe(id, false, null, restriction, privileged)
    previous?.id == id -> previous.copy(privileged = privileged)
    else -> BackendProbe(id, true, null, privileged = privileged)
}

/** 只有与当前系统和组件版本一致的免 Root 结果可恢复。失败项可在用户重新检测后恢复。 */
internal fun restoredProbe(id: String, privileged: Boolean, millis: Long, failed: Boolean): BackendProbe? = when {
    privileged -> null
    failed -> BackendProbe(id, false, null, "上次检查未通过，可重新检测", false)
    millis in 1..60_000L -> BackendProbe(id, true, millis, privileged = false)
    else -> null
}
