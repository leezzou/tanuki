package com.tanuki.runtime

import java.io.File

/** 位定义与 douya-root/runtime_root.h 相同。授权成功、特权功能可用、实际工具可运行分别判断。 */
internal data class RootKernel(val bits: Int) {
    fun supports(mask: Int) = bits and mask == mask
    val chroot get() = supports(1 or 2 or 128 or 256 or 1024 or 4096)
    // PID 命名空间和挂载私有 proc 是两个独立检查。没有后者时绝不挂入宿主进程目录。
    val privateProc get() = supports(2 or 4 or 128 or 8192)
    val container get() = chroot && privateProc && supports(8 or 16 or 512)
    val network get() = supports(32)
    val cgroupV2 get() = supports(2048)
    val namespaces get() = listOf(2 to "mnt",4 to "pid",8 to "ipc",16 to "uts",32 to "net",64 to "cgroup")
        .mapNotNull { (flag,name) -> name.takeIf { supports(flag) } }
    companion object {
        fun decode(raw: String): RootKernel? {
            val flag = Regex("""DOUYA_ROOT_V1 ([1-9]\d{0,4})""").matchEntire(raw.trim())
                ?.groupValues?.get(1)?.toIntOrNull() ?: return null
            return RootKernel(flag).takeIf {
                flag <= 16383 && it.supports(1) && (!it.supports(8192) || it.privateProc)
            }
        }
    }
}

/** 授权只在本进程有效。偏好、历史测量和发现 su 都不能授予权限。 */
internal class RootSession(private val accessChanged: () -> Unit = {}) {
    enum class Status { UNASKED, DENIED, AVAILABLE, INCOMPATIBLE, DISABLED, REVOKED }
    private data class Grant(val status: Status,val kernel: RootKernel?)
    @Volatile private var grant = Grant(Status.UNASKED,null)
    val status get() = grant.status
    val kernel get() = grant.kernel
    val allowed get() = grant.status == Status.AVAILABLE
    @Synchronized fun complete(result: RootKernel?) {
        val previouslyAllowed = allowed
        grant = when {
            result == null -> Grant(Status.DENIED,null)
            NativeRootMode.entries.any { it.restriction(result) == null } -> Grant(Status.AVAILABLE,result)
            else -> Grant(Status.INCOMPATIBLE,result)
        }
        if (previouslyAllowed || allowed) accessChanged()
    }
    /** 只撤回启动此请求的授权。相同内核位图下的新授权也不能被旧进程迟到的拒绝撤回。 */
    @Synchronized fun lost(expected: RootKernel? = kernel): Boolean {
        if (!allowed || expected == null || grant.kernel !== expected) return false
        grant = Grant(Status.REVOKED, null)
        accessChanged()
        return true
    }
    @Synchronized fun disable() {
        val previouslyAllowed = allowed
        grant = Grant(Status.DISABLED, null)
        if (previouslyAllowed) accessChanged()
    }
}

/**
 * APK 内置管理组件只理解这两个协议。原生监护者直接按模式号锁定对应字节，
 * 所以锁位、运行参数和内核要求必须来自同一项，不能按名称猜测兼容协议。
 */
internal enum class NativeRootMode(
    val id: String,
    val title: String,
    protocol: Int,
    priority: Int,
) {
    DROIDSPACES(RootLaunch.CONTAINER, "DroidSpaces", protocol = 2, priority = 200),
    CHROOT(RootLaunch.COMPAT, "chroot", protocol = 1, priority = 100);

    val registration = BackendRegistration(id, RuntimeSupervisor.privileged(protocol), priority)

    fun restriction(kernel: RootKernel?): String? {
        if (kernel == null) return "需要本次授权"
        return when (this) {
            DROIDSPACES -> if (kernel.container) null else "缺少容器所需的命名空间或根目录切换能力"
            CHROOT -> if (kernel.chroot) null else "内核未通过隔离挂载与降权检查"
        }
    }

    fun namespaces(kernel: RootKernel?): List<String> {
        if (kernel == null || restriction(kernel) != null) return emptyList()
        return when (this) {
            DROIDSPACES -> listOf("mnt", "pid", "ipc", "uts")
            CHROOT -> if (kernel.privateProc) listOf("mnt", "pid") else listOf("mnt")
        }
    }

    fun description(kernel: RootKernel?): String = when (this) {
        DROIDSPACES -> "内置容器，独立进程和挂载空间"
        CHROOT -> if (kernel?.privateProc == true) "独立挂载和进程目录，仅运行可信程序"
            else "独立挂载，进程目录受限，仅运行可信程序"
    }

    fun flags(kernel: RootKernel): Int {
        require(restriction(kernel) == null) { "内核未通过所选运行方式的检查" }
        return when (this) {
            DROIDSPACES -> 0
            CHROOT -> if (kernel.privateProc) 32 else 0
        }
    }
}

/** 与本机私有管理组件之间只传枚举、单个项目名和独立的客体参数向量。 */
internal object RootLaunch {
    const val CONTAINER = "DROIDSPACES"
    const val COMPAT = "CHROOT"
    const val TOOL = "libdouya-runtime.so"
    private val mappings = mapOf("/home/tanuki" to "userdata/home","/dev/shm" to "shared-memory",
        "/workspaces" to "workspaces","/opt/download-cache" to "downloads/npm",
        "/opt/node" to "runtime/node","/opt/pnpm" to "runtime/pnpm","/opt/node-cache" to "runtime/node-cache",
        "/opt/engines" to "engines","/tmp" to "guest-tmp","/opt/tanuki" to "browser-tools",
        "/opt/tanuki-phone" to "phone-tools","/opt/tanuki-startup" to "dsh-startup-tools")

    fun plan(
        layout: GuestLayout, packageName: String, registration: BackendRegistration, kernel: RootKernel,
        offline: Boolean = false,
    ): EngineLaunchPlan = with(layout) {
        val mode = requireNotNull(NativeRootMode.entries.singleOrNull { it.registration == registration }) {
            "未注册的原生监护协议"
        }
        var flags = mode.flags(kernel)
        if (offline) flags = flags or 16
        require(root==File(base,"runtime/ubuntu") && workspace==File(base,"workspaces"))
        require(packageName.matches(Regex("""com\.tanuki\.modern(?:\.rewrite)?(?:\.workspacecheck)?""")))
        require(base.parentFile?.name==packageName && base.name=="files")
        require(argv.firstOrNull() in setOf("/opt/node/bin/node","/usr/bin/python3"))
        require(binds.size%2==0 && binds.size<=64 && environment.size<=512 && argv.size<=512)
        require((environment+argv).all { '\u0000' !in it } && environment.all { it.indexOf('=')>0 })
        val targets = mutableSetOf<String>()
        var project=""
        val store=File(base,"link-store").absolutePath
        for (index in binds.indices step 2) {
            require(binds[index]=="-b")
            val spec=binds[index+1]
            val host=spec.substringBefore(':')
            val guest=spec.substringAfter(':',host)
            require(targets.add(guest))
            when (guest) {
                "/dev","/sys","/proc",store -> require(host==guest)
                "/dsh-data" -> when (host) {
                    File(base,"userdata/dsh").absolutePath -> flags=flags or 1
                    else -> require(host==File(base,"runtime/cli-data").absolutePath)
                }
                "/mnt/project" -> {
                    project=host.substringAfterLast('/')
                    require(host==File(workspace,project).absolutePath && project.toByteArray().size in 1..150 &&
                        project !in setOf(".","..") && project.none { it.isISOControl() || it in "/\\:" })
                }
                else -> {
                    require(host==File(base, requireNotNull(mappings[guest])).absolutePath)
                    flags=flags or when (guest) {
                        "/opt/tanuki" -> 2
                        "/opt/tanuki-phone" -> 4
                        "/opt/tanuki-startup" -> 8
                        else -> 0
                    }
                }
            }
        }
        require("/dsh-data" in targets && "/workspaces" in targets)
        require(flags and 14 == 0 || flags and 1 != 0)
        val wrapper = listOf("$library/libsupervisor.so","$library/$TOOL",packageName,
            mode.registration.supervisor.slot.toString(),flags.toString(),project,environment.size.toString())
        EngineLaunchPlan(wrapper + environment + argv,base)
    }
}
