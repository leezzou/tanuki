package com.tanuki.runtime

internal enum class GuestRoute { SELF, COMPATIBLE, UNSUPPORTED }

/** 每个 Linux 后端都要声明各类任务的装载方式。选择仅依赖命令类别，不能按外部参数改变权限。 */
internal class LinuxRoutes(select: (CommandKind) -> GuestRoute) {
    private val routes = CommandKind.entries.associateWith(select)

    init {
        // 安装、登录及其专用 PTY 使用兼容装载器的白名单。也可以明确拒绝这两类任务。
        require(routes[CommandKind.MAINTENANCE] != GuestRoute.SELF)
        require(routes[CommandKind.CLIENT] != GuestRoute.SELF)
        // 已选会话与其探针必须使用同一后端，不能在装载层重新决定是否降级。
        for (kind in listOf(CommandKind.SESSION, CommandKind.BRIDGE, CommandKind.PROBE, CommandKind.DIAGNOSTIC))
            require(routes[kind] == GuestRoute.SELF)
    }

    fun <T> loader(kind: CommandKind, self: T, compatible: T): T = when (routes.getValue(kind)) {
        GuestRoute.SELF -> self
        GuestRoute.COMPATIBLE -> compatible
        GuestRoute.UNSUPPORTED -> throw LaunchSelectionRequired()
    }

    /** 不能执行维护命令时只公开已安装环境的读取能力，不能复用共享安装器的写入口。 */
    fun maintenance(shared: BackendMaintenance): BackendMaintenance {
        if (routes[CommandKind.MAINTENANCE] == GuestRoute.COMPATIBLE) return shared
        return object : BackendMaintenance {
            override val supportsFixedHealth get() = shared.supportsFixedHealth
            override val clientInstalled get() = shared.clientInstalled
            override val npmMissing get() = shared.npmMissing
            override fun baseReady() = shared.baseReady()
            override fun canRunNode() = shared.canRunNode()
        }
    }
}
