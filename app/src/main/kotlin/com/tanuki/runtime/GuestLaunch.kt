package com.tanuki.runtime

import java.io.File

/** 启动器只提供已核对的资源和数据目录。装载器决定是否需要宿主的虚拟文件系统入口。 */
internal class GuestLaunch(
    private val guest: GuestLayout,
    private val tmp: File,
    private val linkStore: File,
    private val volumes: List<String>,
) {
    // 保持绑定顺序。子目录 /dev/shm 必须在 /dev 之后绑定，临时目录不使用 Android 的 /tmp。
    fun userSpaceMounts() = guest.copy(binds = guest.binds +
        listOf("-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "${tmp.absolutePath}:/tmp",
            "-b", "${linkStore.absolutePath}:${linkStore.absolutePath}") + volumes)

    // 特权监护者只根据内置协议创建自己的设备、进程目录与挂载，不接收宿主系统绑定。
    fun privateMounts() = guest.copy(binds = guest.binds + listOf("-b", "${tmp.absolutePath}:/tmp") + volumes)
}

internal fun GuestCommand.launchWith(paths: Paths, guest: GuestLayout) =
    GuestLaunch(guest, paths.guestTmp, paths.linkStore, listOf(
        "-b", "${paths.sharedMemory.absolutePath}:/dev/shm",
        "-b", "${home.absolutePath}:/home/tanuki",
        "-b", "${guestData.absolutePath}:/dsh-data",
        "-b", "${projects.absolutePath}:/workspaces",
        "-b", "${paths.npmArchives.absolutePath}:/opt/download-cache",
        "-b", "${engines.absolutePath}:/opt/engines",
        "-b", "${(node ?: paths.node).absolutePath}:/opt/node",
        "-b", "${paths.pnpm.absolutePath}:/opt/pnpm",
        "-b", "${paths.nodeCache.absolutePath}:/opt/node-cache",
    ))

/** 只组装，不启动。启动前固定参数和环境快照，不能继承宿主变量或由后端伪造监护者租约。 */
internal fun EngineLaunchPlan.processBuilder(
    library: String, registration: BackendRegistration, root: File, bootCount: () -> Int,
): ProcessBuilder {
    val args = command.toList()
    val extra = environment.toMap()
    require(args.size >= 2 && args[0] == "$library/libsupervisor.so")
    if (registration.privileged) {
        // 原生监护程序按第二个参数的文件名分流。名称、注册协议和锁位必须同时匹配。
        require(extra.isEmpty() && NativeRootMode.entries.any { it.registration == registration })
        require(args[1] == "$library/${RootLaunch.TOOL}" && args.getOrNull(3) == registration.supervisor.slot.toString())
        require(root == File(directory, "runtime/ubuntu") && args[2] == directory.parentFile?.name)
    } else {
        require(args[1].substringAfterLast('/') != RootLaunch.TOOL)
        require(extra.keys.none { it.startsWith("DOUYA_GUEST_") || it.startsWith("LD_") })
    }
    val builder = ProcessBuilder(args).directory(directory)
    builder.environment().apply {
        clear()
        put("PATH", "/system/bin")
        putAll(extra)
        if (!registration.privileged) {
            // 原生监护者在启动客体之前移除这两个变量。始终锁定当前环境，不能使用候选安装目录。
            put("DOUYA_GUEST_LEASE", RuntimeLock.path(root.absolutePath).absolutePath)
            put("DOUYA_GUEST_BOOT", bootCount().toString())
        }
    }
    return builder
}
