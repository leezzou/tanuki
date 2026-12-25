package com.tanuki.runtime

import android.content.Context
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 映射只能选择已有、非链接的本机项目。外部文档继续经 Android 授权的文件接口传输。 */
internal fun checkedProject(workspaces: File, project: String): File {
    require(project.toByteArray().size in 1..150 && project !in setOf(".", "..") &&
        project.none { it in "/\\:" || it.isISOControl() }) { "项目名称无效" }
    val source = File(workspaces, project)
    check(!Files.isSymbolicLink(workspaces.toPath()) && !Files.isSymbolicLink(source.toPath()) &&
        source.isDirectory && source.canonicalFile.parentFile == workspaces.canonicalFile) { "项目不存在或已被重定向" }
    return source
}

/** 进程、终端与管理操作的唯一入口。后端只收到宿主构造的参数，不接收 Android shell 命令。 */
internal class RuntimeCoordinator(val manager: RuntimeManager) {
    private val context get() = manager.context
    private val paths get() = manager.paths
    private val root get() = paths.root.absolutePath
    private val prefs get() = context.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE)
    val compatible = PRootBackend(this)
    private val registry = listOf<RuntimeBackend>(TawcrootBackend(this), DirectBackend(this), compatible)
        .associateBy { it.id }
    val backends: List<RuntimeBackend> get() = registry.values.toList()
    fun find(id: String): RuntimeBackend = requireNotNull(registry[id]) { "未知运行方式" }
    val current: RuntimeBackend get() = registry[EngineLaunchPreferences.preferredId(context)]
        ?: backends.firstOrNull { !it.getCapabilities().privileged && it.restriction() == null } ?: compatible
    val stopped get() = prefs.getBoolean("stopped", false)
    val project get() = prefs.getString("project", null)
    private val live = ConcurrentHashMap<Child, Closeable>()
    private val metrics = GuestMetrics(manager)
    @Volatile var results: List<BackendProbe> = emptyList()
        private set
    val recommended get() = if (results.size < backends.size) null else recommendBackend(results, rootAllowed = false)
    private fun fingerprint(): String {
        val base = manager.components.state.value
        return listOf(com.tanuki.BuildConfig.VERSION_CODE, android.os.Build.VERSION.SDK_INT,
            System.getProperty("os.version"), base.ubuntuVersion, base.nodeVersion).joinToString("|")
    }

    /** 只缓存已经成功的本机耗时。换系统、镜像、Node 或豆芽版本后失效，绝不由缓存授权 Root。 */
    @Synchronized private fun remember(probes: List<BackendProbe>) {
        val key = fingerprint()
        val saved = org.json.JSONObject()
        for (p in probes) if (p.available && !p.privileged && p.elapsedMillis != null) saved.put(p.id,p.elapsedMillis)
        prefs.edit().putString("deviceProfile",key).putString("probeTimes",saved.toString()).apply()
        results = probes
    }

    @Synchronized fun restoreMeasurements() {
        if (results.isNotEmpty() || !manager.components.baseReady() || prefs.getString("deviceProfile",null) != fingerprint()) return
        val saved = runCatching { org.json.JSONObject(prefs.getString("probeTimes", null) ?: return) }.getOrNull() ?: return
        results = backends.mapNotNull { backend ->
            if (backend.getCapabilities().privileged || backend.restriction() != null) null
            else saved.optLong(backend.id,-1L).takeIf { it in 1..60_000L }?.let {
                BackendProbe(backend.id, true, it, privileged = false)
            }
        }
    }

    private companion object {
        val leases = FilesystemLeases()
    }

    /** 租约先于任何目录准备和进程创建。取消、自然退出及启动失败只归还一次。 */
    fun launch(backend: RuntimeBackend, command: GuestCommand, create: () -> Child): Child {
        reap()
        val lease = leases.acquire(root, backend.id)
        try {
            check(!Files.isSymbolicLink(paths.root.toPath())) { "系统目录被重定向" }
            if (command.kind != CommandKind.PROBE) requireEnabled()
            val child = create()
            child.backendId = backend.id
            live[child] = lease
            manager.scope.launch(Dispatchers.IO + NonCancellable) {
                while (child.process.isAlive) delay(250)
                retire(child)
            }
            return child
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
    }

    private fun requireEnabled() = check(!stopped) { "运行环境已停止，请先启动" }
    private fun requireCurrent(backend: RuntimeBackend) = check(current.id == backend.id) { "运行方式已变化，请刷新" }
    private fun reap() = live.keys.forEach(::retire)
    fun retire(child: Child) {
        if (!child.process.isAlive) live.remove(child)?.close()
    }
    fun requireIdle() {
        reap()
        check(leases.count(root) == 0) { "运行环境正在使用，请先关闭进程并等待文件操作完成" }
    }
    fun attach(backend: RuntimeBackend): Closeable {
        val lease = leases.acquire(root, backend.id)
        try {
            requireEnabled()
            requireCurrent(backend)
            check(manager.components.baseReady()) { "请先安装基础环境" }
            return lease
        } catch (e: Throwable) { lease.close(); throw e }
    }

    /** 文件传输开始与设置提交共享同一个短临界区，探测和磁盘扫描不占用文件传输锁。 */
    private fun transition(block: () -> Unit) {
        reap()
        synchronized(manager.fileTransfers) {
            check(manager.fileTransfers.state.value.isEmpty()) { "请等待文件操作完成" }
            leases.transition(root, block)
        }
    }

    private suspend fun <T> exclusive(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        check(manager.awaitInitialized()) { "正在恢复本机环境" }
        check(manager.mutation.tryLock()) { "正在修改运行环境，请稍后重试" }
        try {
            check(!manager.hasLiveChild && !manager.busyForSwitch()) { "请先关闭本机 Agent、终端和安装任务" }
            check(manager.fileTransfers.state.value.isEmpty()) { "请等待文件操作完成" }
            requireIdle()
            block()
        } finally { manager.mutation.unlock() }
    }

    fun prepare(backend: RuntimeBackend, minimal: Boolean, repair: Boolean = false) {
        requireCurrent(backend)
        manager.installBase(minimal, repair)
    }

    fun beforeInstall() {
        transition {
            prefs.edit().putBoolean("stopped", false).apply()
            remember(emptyList())
            metrics.invalidate()
        }
    }

    fun uninstall(backend: RuntimeBackend) {
        requireCurrent(backend)
        manager.components.uninstall(RuntimeComponent.UBUNTU)
    }

    suspend fun activate(backend: RuntimeBackend, restart: Boolean = false) = exclusive {
        requireCurrent(backend)
        check(manager.components.baseReady()) { "请先安装基础环境" }
        if (restart) transition { prefs.edit().putBoolean("stopped", true).apply() }
        val probe = backend.probe()
        check(probe.available && probe.elapsedMillis != null) { probe.reason.ifBlank { "环境自检未通过" } }
        transition { prefs.edit().putBoolean("stopped", false).apply() }
        manager.event("${backend.title} 启动检查通过")
    }

    suspend fun pause(backend: RuntimeBackend) = exclusive {
        requireCurrent(backend)
        transition { prefs.edit().putBoolean("stopped", true).apply() }
        manager.event("已停止 ${backend.title}")
    }

    suspend fun select(id: String) = exclusive {
        val target = find(id)
        val probe = target.probe()
        check(probe.available) { probe.reason }
        transition { EngineLaunchPreferences.store(context,id,automatic = false) }
        remember(backends.mapNotNull { b -> if (b.id == id) probe else results.firstOrNull { it.id == b.id } })
    }

    /** 安装事务已持有环境锁，首次准备后再依据相同命令的实际表现自动选择一次。 */
    suspend fun evaluateInstalled() {
        val measured = backends.map { it.probe() }
        remember(measured)
        val id = recommendBackend(measured, rootAllowed = false) ?: error("没有可用的运行方式，请执行环境诊断")
        if (!EngineLaunchPreferences.manual(context)) transition {
            EngineLaunchPreferences.store(context,id,automatic = true)
        }
    }

    suspend fun inspect() = exclusive { remember(backends.map { it.probe() }) }

    suspend fun setMount(backend: RuntimeBackend, mapping: RuntimeMount) = exclusive {
        requireCurrent(backend)
        mapping.project?.let { checkedProject(paths.workspaces, it) }
        transition { prefs.edit().putString("project", mapping.project).apply() }
    }

    fun projects(): List<String> = paths.workspaces.list().orEmpty().asSequence().filter {
        !it.startsWith('.') && runCatching { checkedProject(paths.workspaces, it) }.isSuccess
    }.sorted().toList()

    fun bindings(command: GuestCommand): List<String> {
        if (command.kind in setOf(CommandKind.CLIENT, CommandKind.MAINTENANCE, CommandKind.PROBE) ||
            command.projects != paths.workspaces || command.home != paths.home) return emptyList()
        val name = project ?: return emptyList()
        // 已被删掉的项目不能阻止启动，也不能自动映射到其他目录。
        val source = runCatching { checkedProject(paths.workspaces, name) }.getOrNull() ?: return emptyList()
        val mount = File(paths.root, "mnt")
        check(!Files.isSymbolicLink(mount.toPath())) { "映射目录被重定向" }
        Files.createDirectories(mount.toPath())
        val alias = File(mount, "project")
        check(!Files.isSymbolicLink(alias.toPath())) { "映射入口被重定向" }
        Files.createDirectories(alias.toPath())
        return listOf("-b", "${source.absolutePath}:/mnt/project")
    }

    suspend fun measure(refreshStorage: Boolean): RuntimeMetrics {
        reap()
        return metrics.sample(live.keys.toList(), refreshStorage)
    }
}
