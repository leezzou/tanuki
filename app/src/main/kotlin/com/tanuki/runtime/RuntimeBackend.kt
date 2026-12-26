package com.tanuki.runtime

import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CancellationException

/** 启动扩展由宿主随会话提供，不从命令文本、配置文件或插件请求中反序列化。 */
internal sealed interface GuestSessionTools {
    data class Launch(
        val bindings: List<String>,
        val environment: List<String>,
        val arguments: List<String>
    )
    fun resolve(root: File, arguments: List<String>, enablePhoneTools: Boolean): Launch?
}

/** 参数只由宿主构造。外部页面、模型与插件不能在这里指定 Android 路径或可执行文件。 */
internal data class GuestCommand(
    val root: File,
    val args: List<String>,
    val home: File,
    val guestData: File,
    val projects: File,
    val engines: File,
    val node: File? = null,
    val phoneFiles: Boolean = false,
    val sessionTools: GuestSessionTools? = null,
    val kind: CommandKind = CommandKind.MAINTENANCE,
    val managed: AgentProgram? = null
) {
    init { require(sessionTools == null || kind == CommandKind.SESSION) }
}

internal enum class CommandKind {
    MAINTENANCE, SESSION, BRIDGE, CLIENT, INVENTORY, ONLINE_INVENTORY, TERMINAL, PROBE,
    // 与当前运行方式一致的固定检查。与启动前的能力探针不同，停机时不可执行。
    DIAGNOSTIC;
    val isInventory get() = this == INVENTORY || this == ONLINE_INVENTORY
    val mapsProject get() = this == SESSION || this == BRIDGE || this == TERMINAL
}

internal data class GuestLayout(
    val library: String, val base: File, val root: File, val workspace: File,
    val binds: List<String>, val environment: List<String>, val argv: List<String>
)
internal data class RuntimeCapabilities(
    val interactive: Boolean?, val supervisor: RuntimeSupervisor, val nativeNode: Boolean,
    val terminalEngine: String, val maintenanceEngine: String,
    val mounts: List<String> = listOf("/workspaces", "/home/tanuki"),
    val privateProc: Boolean = false,
    val requiredNamespaces: List<String> = emptyList(),
) {
    val privileged get() = supervisor.privileged

    // 内核探测之外，再由真正的普通用户客体检查目录句柄和 PID。失败时不得转成宿主映射。
    fun processFileProbe(): String = when {
        !privileged -> ""
        privateProc -> """
            if (process.pid !== 2 || process.ppid !== 1 || fs.readlinkSync('/proc/self') !== '2') process.exit(9)
            const directory = fs.openSync('/workspaces', fs.constants.O_DIRECTORY | fs.constants.O_RDONLY)
            try {
                const link = '/proc/self/fd/' + directory
                const first = fs.fstatSync(directory, { bigint: true })
                const second = fs.statSync(link, { bigint: true })
                if (fs.readlinkSync(link) !== '/workspaces' ||
                    first.dev !== second.dev || first.ino !== second.ino) process.exitCode = 9
            } finally { fs.closeSync(directory) }
        """.trimIndent()
        else -> "if (fs.existsSync('/proc/self') || fs.existsSync('/proc/1/root')) process.exit(9)"
    }
}
internal data class RuntimeMount(val project: String?, val choice: String? = null)
internal data class RuntimeMetrics(
    val processes: Int, val cpu: Double?, val residentBytes: Long?,
    val storageBytes: Long?, val online: Boolean?, val freeBytes: Long, val memoryBytes: Long
)

/**
 * 各后端独占与 Linux 相关的选择和进程创建。生命周期命令不以任何 Agent 是否安装为前提。
 * 安装、修复和卸载沿用宿主的可取消事务，进度和结果由 RuntimeManager.state 发布。
 */
internal interface RuntimeBackend {
    val id: String
    val title: String
    val description: String
    val registration: BackendRegistration get() = BackendRegistration(id, getCapabilities().supervisor)
    val maintenance: BackendMaintenance get() = BackendMaintenance.Unsupported
    /** 每个后端提供稳定的工作区对象，在后台恢复、首次安装前和停止后也能安全浏览。 */
    val workspace: RuntimeWorkspace
    fun restriction(): String? = null
    suspend fun checkClient(): Boolean = healthCheck()
    suspend fun probe(): BackendProbe
    fun install()
    fun initialize()
    suspend fun start()
    suspend fun stop()
    suspend fun restart()
    suspend fun execute(command: GuestCommand, timeoutMs: Long = 120_000, onLine: (String) -> Unit = {}): CommandResult
    fun spawn(command: GuestCommand): Child
    suspend fun openPty(): AgentPipe
    fun attach(): Closeable
    suspend fun healthCheck(): Boolean
    /** 同一客体中额外核对完整工具清单和离线 npm。不能借用维护装载器。 */
    suspend fun checkInstalledBase(): Boolean
    suspend fun mount(mapping: RuntimeMount)
    fun getCapabilities(): RuntimeCapabilities
    suspend fun getMetrics(refreshStorage: Boolean = false): RuntimeMetrics
    fun repair()
    fun uninstall()
}

/** 环境按需创建进程，无常驻特权守护进程。停止会关闭准入，不创建空闲进程来模拟运行。 */
internal abstract class LinuxBackend(
    protected val owner: RuntimeCoordinator,
    final override val id: String,
    final override val title: String,
    private val routing: LinuxRoutes,
    val mode: EngineLaunchMode? = null
) : RuntimeBackend {
    constructor(owner: RuntimeCoordinator, mode: EngineLaunchMode, routing: LinuxRoutes) :
        this(owner, mode.name, mode.title, routing, mode)
    protected val manager get() = owner.manager
    protected val paths get() = manager.paths
    private val launcher get() = manager.launcher
    protected open val componentSupport get() = manager.components.maintenance
    final override val maintenance by lazy { routing.maintenance(componentSupport) }
    override val workspace: RuntimeWorkspace by lazy { paths.appWorkspace(manager::workspaceActivity) }

    override fun restriction(): String? = owner.tracking.restriction ?:
        mode?.let { EngineLaunchPreferences.restriction(manager.context, it) }
    abstract fun plan(launch: GuestLaunch): EngineLaunchPlan
    /** 同一后端可以提供不同的装载器。跨越特权边界时，维护命令与会话不能共用写入租约。 */
    fun loader(command: GuestCommand): LinuxBackend {
        // 终端探针沿实际终端路由运行，授权和最小映射仍按原探针命令校验。
        val kind = if (TerminalProbe.matches(command)) CommandKind.TERMINAL else command.kind
        return routing.loader(kind, this, owner.compatible)
    }

    override suspend fun probe(): BackendProbe {
        val privileged = getCapabilities().privileged
        restriction()?.let { return BackendProbe(id, false, null, it, privileged) }
        if (!maintenance.baseReady()) return BackendProbe(id, true, null, "安装基础环境后实测", privileged)
        val before = android.os.SystemClock.elapsedRealtime()
        val ok = try {
            manager.launcher.probeBackend(this, cli = true, workload = true)
        } catch (e: CancellationException) { throw e }
        catch (e: EngineProbeCleanupFailure) { throw e }
        catch (_: Exception) { false }
        return if (ok) BackendProbe(id, true, android.os.SystemClock.elapsedRealtime() - before, privileged = privileged)
            else BackendProbe(id, false, null, "运行或子进程检查失败", privileged)
    }

    override fun install() = owner.prepare(this, minimal = true)
    override fun initialize() = owner.prepare(this, minimal = false)
    override suspend fun start() = owner.activate(this)
    override suspend fun stop() = owner.pause(this)
    override suspend fun restart() = owner.activate(this, restart = true)
    override fun attach(): Closeable = owner.attach(this)
    override suspend fun healthCheck() = launcher.readOnlyHealth(this)
    override suspend fun checkInstalledBase() = launcher.readOnlyHealth(this, includeTools = true)
    override suspend fun checkClient() = launcher.probeBackend(this, cli = true)
    override suspend fun mount(mapping: RuntimeMount) = owner.setMount(this, mapping)
    override suspend fun getMetrics(refreshStorage: Boolean) = owner.measure(refreshStorage)
    override fun repair() = owner.prepare(this, minimal = false, repair = true)
    override fun uninstall() = manager.changeComponent(
        ComponentChange(RuntimeComponent.UBUNTU, ComponentOperation.UNINSTALL, backendId = id)
    )

    final override fun spawn(command: GuestCommand): Child {
        val selected = loader(command)
        return owner.launch(this, selected, command) {
            launcher.launchChecked(selected, command, workspace)
        }
    }

    override suspend fun openPty(): AgentPipe = manager.openTerminalPipe(this)

    final override suspend fun execute(command: GuestCommand, timeoutMs: Long, onLine: (String) -> Unit): CommandResult {
        val child = spawn(command)
        return try { withCommandDeadline(timeoutMs) { launcher.collect(child, onLine) } }
        catch (timeout: CommandTimeoutException) {
            if (command.kind == CommandKind.DIAGNOSTIC) child.onProbeTimeout()
            throw timeout
        }
        finally { if (child.process.isAlive) child.stop() }
    }
}

internal class PRootBackend(owner: RuntimeCoordinator) : LinuxBackend(owner, EngineLaunchMode.PROOT, routes) {
    companion object {
        val routes = LinuxRoutes { kind ->
            when (kind) {
                CommandKind.CLIENT, CommandKind.MAINTENANCE -> GuestRoute.COMPATIBLE
                CommandKind.SESSION, CommandKind.BRIDGE, CommandKind.PROBE, CommandKind.DIAGNOSTIC,
                CommandKind.INVENTORY, CommandKind.ONLINE_INVENTORY, CommandKind.TERMINAL -> GuestRoute.SELF
            }
        }
    }
    override val description get() = "兼容运行，不隔离恶意程序"
    override fun getCapabilities() = RuntimeCapabilities(owner.terminalStatus(id), RuntimeSupervisor.APP, false, title, title)
    override fun plan(launch: GuestLaunch) = EngineLaunchPlan.proot(launch.userSpaceMounts())
}

internal class TawcrootBackend(owner: RuntimeCoordinator) : LinuxBackend(owner, EngineLaunchMode.TAWCROOT, routes) {
    override val description get() = "直接装载 Linux 程序"
    override fun getCapabilities() = RuntimeCapabilities(owner.terminalStatus(id), RuntimeSupervisor.APP, false, title, owner.compatible.title)
    companion object {
        // 离线清单只检查本地命令和版本。网络查询、程序安装及登录保持原有兼容装载器。
        val routes = LinuxRoutes { kind ->
            when (kind) {
                CommandKind.MAINTENANCE, CommandKind.CLIENT, CommandKind.ONLINE_INVENTORY -> GuestRoute.COMPATIBLE
                CommandKind.SESSION, CommandKind.BRIDGE, CommandKind.PROBE, CommandKind.DIAGNOSTIC,
                CommandKind.INVENTORY, CommandKind.TERMINAL -> GuestRoute.SELF
            }
        }
    }
    override fun plan(launch: GuestLaunch): EngineLaunchPlan {
        TawcDevices.prepare(paths.base)
        return EngineLaunchPlan.tawcroot(launch.userSpaceMounts())
    }
}

internal class DirectBackend(owner: RuntimeCoordinator) : LinuxBackend(owner, EngineLaunchMode.DIRECT, routes) {
    override val description get() = "直接运行 Node.js，终端使用 ${owner.compatible.title}"
    override fun getCapabilities() =
        RuntimeCapabilities(owner.terminalStatus(id), RuntimeSupervisor.APP, true, owner.compatible.title, owner.compatible.title)
    companion object {
        val routes = LinuxRoutes { kind ->
            when (kind) {
                CommandKind.SESSION, CommandKind.BRIDGE, CommandKind.PROBE, CommandKind.DIAGNOSTIC -> GuestRoute.SELF
                CommandKind.MAINTENANCE, CommandKind.CLIENT, CommandKind.INVENTORY,
                CommandKind.ONLINE_INVENTORY, CommandKind.TERMINAL -> GuestRoute.COMPATIBLE
            }
        }
    }
    override fun plan(launch: GuestLaunch) = with(launch.userSpaceMounts()) {
        DirectEngine.plan(library, base, root, this.workspace, binds, environment, argv,
            DirectEngine.prepare(manager.context, paths, paths.node))
    }
}

/** 文件入口取自宿主已经定义的目录。不会把手机共享卷、账号库、备份或工具授权目录交给后端。 */
internal fun Paths.appWorkspace(activity: () -> WorkspaceActivity) = AndroidWorkspace(
    base, workspaces, home, root, dshData, node, pnpm, engines, guestTmp, activity,
)
