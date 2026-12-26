package com.tanuki.runtime

/** 设置页仅读取这些声明，不能因为展示组件卡就检查磁盘、运行客体或申请权限。 */
enum class ComponentOperation { INSTALL, REINSTALL, UNINSTALL }

data class ComponentControls(
    val ubuntu: Set<ComponentOperation> = emptySet(),
    val node: Set<ComponentOperation> = emptySet(),
    val nodeRequiresUbuntu: Boolean = false,
) {
    operator fun get(component: RuntimeComponent) = when (component) {
        RuntimeComponent.UBUNTU -> ubuntu
        RuntimeComponent.NODE -> node
    }

    fun canSelect(component: RuntimeComponent, inventory: ComponentInventory): Boolean {
        val replace = when (component) {
            RuntimeComponent.UBUNTU -> inventory.ubuntuInstalled || inventory.incompleteUbuntu
            RuntimeComponent.NODE -> inventory.nodeInstalled || inventory.incompleteNode
        }
        return (if (replace) ComponentOperation.REINSTALL else ComponentOperation.INSTALL) in get(component)
    }

    fun needsUbuntu(component: RuntimeComponent) = component == RuntimeComponent.NODE && nodeRequiresUbuntu

    companion object {
        val UBUNTU_NODE = ComponentControls(ComponentOperation.entries.toSet(), ComponentOperation.entries.toSet(), true)
    }
}

internal const val COMPONENT_BACKEND = "component-backend"

/** 只有这六种已有组件操作能从前台服务进入，版本还须与内置清单一致。 */
internal data class ComponentChange(
    val component: RuntimeComponent,
    val operation: ComponentOperation,
    val version: String? = null,
    val backendId: String? = null,
) {
    val label get() = if (operation == ComponentOperation.UNINSTALL) "component-uninstall-${component.name.lowercase()}"
        else "component-${component.name.lowercase()}"
    val retry get() = FailureRetry("${component.name}_${operation.name}", version, backendId)

    // 重试或服务延迟送达时，不把旧确认改成当前选择。
    fun bind(backend: RuntimeBackend, inventory: ComponentInventory) = copy(
        backendId = backendId ?: backend.id,
        version = if (operation == ComponentOperation.UNINSTALL) null else version ?: when (component) {
            RuntimeComponent.UBUNTU -> inventory.selectedUbuntuVersion
            RuntimeComponent.NODE -> inventory.selectedNodeVersion
        },
    )

    /** 确认前检查一次，执行时必须在环境锁下复核。停机只限制普通任务，组件维护保留原有权限。 */
    fun refusal(backend: RuntimeBackend, state: Snapshot, inventory: ComponentInventory): String? {
        if (backendId != backend.id) return "运行方式已变化，请重新确认"
        val menu = backend.maintenance.controls
        if (operation !in menu[component]) return "当前运行方式不支持这项组件操作"
        if (state.update.protectsData) return "请先完成数据恢复"
        if (state.operationActive || state.service !in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED))
            return "请先停止本机服务并等待当前操作完成"
        if (operation != ComponentOperation.UNINSTALL) {
            if (version == null || RuntimeCatalog.find(component, version) == null) return "请选择清单中的组件版本"
            if (component == RuntimeComponent.UBUNTU && operation == ComponentOperation.INSTALL && inventory.incompleteUbuntu)
                return UBUNTU_REPAIR_NOTICE
            if (menu.needsUbuntu(component) && !inventory.ubuntuInstalled) return "请先安装 Ubuntu，再安装 Node.js"
        }
        return null
    }

    companion object {
        private val commands = RuntimeComponent.entries.flatMap { component ->
            ComponentOperation.entries.map { ComponentChange(component, it) }
        }.associateBy { it.retry.command }

        fun parse(command: String?, version: String? = null, backendId: String? = null) =
            commands[command]?.copy(version = version, backendId = backendId)
    }
}

/** 读就绪标记仅限后台。新后端可只提供就绪检查，不提供组件替换或卸载。 */
internal interface BackendMaintenance {
    val controls: ComponentControls get() = ComponentControls()
    val dshInstaller: DshInstaller? get() = null
    val completeTools: (suspend () -> Unit)? get() = null
    val supportsBaseInstallation: Boolean get() = false
    val supportsFixedHealth: Boolean get() = false
    /** 最近一次清单的展示值，不代替启动前的磁盘复核。 */
    val clientInstalled: Boolean get() = false
    fun baseReady(): Boolean = false
    fun canRunNode(): Boolean = false
    val npmMissing: Boolean get() = false
    fun canRepair(ready: Boolean): Boolean = false
    suspend fun execute(change: ComponentChange) { error("当前运行方式不支持这项组件操作") }

    object Unsupported : BackendMaintenance
}
