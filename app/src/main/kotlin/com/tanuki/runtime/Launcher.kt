package com.tanuki.runtime

import android.os.Process as AndroidProcess
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object Redact {
    fun text(value: String): String = value
        .replace(Regex("(?i)([?&](?:token|auth|key|code)=)[^\\s&#]+"), "$1[REDACTED]")
        .replace(Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+"), "$1[REDACTED]")
        .replace(Regex("(?im)^(set-cookie:).*"), "$1 [REDACTED]")
        .replace(Regex("sk-[A-Za-z0-9_-]{8,}"), "[REDACTED]")
        .replace(Regex("(?i)((?:api[_-]?key|password|secret|token)[\\\"']?\\s*[:=]\\s*[\\\"']?)[^\\s,\\\"'}]+"), "$1[REDACTED]")
}
class EventLog(private val paths: Paths, scope: CoroutineScope) {
    val recent = kotlinx.coroutines.flow.MutableStateFlow<List<String>>(emptyList())
    val activityAtMillis = kotlinx.coroutines.flow.MutableStateFlow(0L)
    // A bounded diagnostic ring must not block input behind disk I/O or grow with guest output.
    private val diskQueue = kotlinx.coroutines.channels.Channel<String>(512, kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    private var writeFailed = false
    init {
        scope.launch(Dispatchers.IO) {
            for (first in diskQueue) {
                val batch = StringBuilder(first)
                repeat(63) { diskQueue.tryReceive().getOrNull()?.let { batch.append(it) } }
                val file = File(paths.logs, "runtime.log")
                try {
                    if (file.length() > 1024 * 1024) {
                        val previous = File(paths.logs, "runtime.previous.log")
                        previous.delete()
                        if (!file.renameTo(previous)) throw java.io.IOException("log rotation failed")
                    }
                    file.appendText(batch.toString())
                    writeFailed = false
                } catch (_: java.io.IOException) {
                    if (!writeFailed) android.util.Log.w("TANUKI_RUNTIME", "Private log storage unavailable")
                    writeFailed = true
                }
            }
        }
    }
    @Synchronized fun append(line: String) {
        val safe = Redact.text(line)
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - activityAtMillis.value >= 500) activityAtMillis.value = now
        recent.value = (recent.value + safe.take(400)).takeLast(16)
        diskQueue.trySend("${java.time.Instant.now()} ${safe.take(12000)}\n")
        if (line.startsWith("app start ") || line.startsWith("stderr TANUKI_IDENTITY ") || line.startsWith("exit=")) android.util.Log.i("TANUKI_RUNTIME", safe)
    }
    fun tail():String = runCatching {
        val file=File(paths.logs,"runtime.log")
        if(!file.exists())return@runCatching "暂无日志"
        java.io.RandomAccessFile(file,"r").use { input ->
            val size=minOf(input.length(),24000).toInt();input.seek(input.length()-size)
            val bytes=ByteArray(size);input.readFully(bytes);bytes.toString(Charsets.UTF_8)
        }
    }.getOrDefault("日志暂时无法读取")
}
data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String)

/** 返回本次读取的字节数。0 表示下轮再查，-1 表示已读完。 */
internal inline fun readCommandPipe(input: java.io.InputStream, buffer: ByteArray, isAlive: () -> Boolean): Int {
    var ready = input.available()
    if (ready == 0) {
        if (isAlive()) return 0
        // 空管道检查和进程退出之间可能写入最后一段。确认退出后重新查询，不能直接判定已读完。
        ready = input.available()
        if (ready == 0) return -1
    }
    // 只读已到达的字节，避免后代持有管道时阻塞取消和进程回收。
    return input.read(buffer, 0, minOf(buffer.size, ready))
}

class Child internal constructor(
    val process: java.lang.Process, private val log: EventLog, val label: String,
    val launchMode: EngineLaunchMode? = EngineLaunchMode.PROOT,
    internal val supervisor: RuntimeSupervisor = RuntimeSupervisor.APP
) {
    internal var backendId = launchMode?.name.orEmpty()
    private var onRootDenied: (() -> Unit)? = null
    internal var beforeForcedStop: (() -> Unit)? = null
    @Volatile private var guest: Pair<Int, Long>? = null

    /** 仅限特权启动器的第二行。得到的 PID 只用于统计，停止流程始终验证宿主进程组。 */
    internal fun watchRoot(denied: () -> Unit): Child = apply { onRootDenied = denied }
    internal fun metricIdentity(): Pair<Int, Long>? = if (!supervisor.privileged) identity() else
        guest?.takeIf { (id, stamp) -> process.isAlive && birth(id)?.toLongOrNull() == stamp }

    @Volatile var stopping: Boolean = false
        private set
    private val pid = AtomicInteger(0)
    @Volatile private var startTime: String? = null
    internal val identified: Boolean get() = pid.get() > 1 && startTime != null
    internal fun identity(): Pair<Int, Long>? {
        val id = pid.get()
        val born = startTime ?: return null
        return if (process.isAlive && birth(id) == born) id to born.toLong() else null
    }
    private fun birth(id: Int): String? = runCatching {
        File("/proc/$id/stat").readText().substringAfterLast(") ").split(' ')[19]
    }.getOrNull()
    private val protocol = SupervisorProtocol(AndroidProcess.myPid(), AndroidProcess.myUid())
    @Synchronized internal fun onProbeTimeout() {
        if (protocol.abandonPendingRequest()) onRootDenied?.invoke()
    }
    fun observe(line: String) { observeFrame(line) }

    @Synchronized internal fun observeFrame(line: String): SupervisorFrame? {
        val frame = protocol.accept(line)
        when (frame) {
            is SupervisorFrame.Owner -> {
                // 不能获取启动时间时不建立进程组身份；下一行仍可报告本次请求被拒绝。
                startTime = birth(frame.pid)
                if (startTime != null) pid.set(frame.pid)
            }
            is SupervisorFrame.Ready -> {
                if (onRootDenied == null || identity() == null) return null
                // 部分 Android 版本限制读取客体进程统计。就绪证据来自协议，不依赖监测权限。
                birth(frame.pid)?.toLongOrNull()?.let { stamp -> guest = frame.pid to stamp }
            }
            SupervisorFrame.Denied -> onRootDenied?.invoke()
            null -> Unit
        }
        return frame
    }
    suspend fun stop() = withContext(NonCancellable + Dispatchers.IO) {
        stopping = true
        val id = pid.get()
        // 子进程存活且启动时间一致时，才可以向已核实的进程发信号。
        val owned = process.isAlive && id > 1 && startTime != null && birth(id) == startTime
        var signalError:android.system.ErrnoException?=null
        fun signal(target:Int,value:Int) {
            try { android.system.Os.kill(target,value) }
            catch(error:android.system.ErrnoException) {
                if(error.errno!=android.system.OsConstants.ESRCH)signalError=error
            }
        }
        fun stat(candidate:Int):List<String>?=runCatching {
            File("/proc/$candidate/stat").readText().substringAfterLast(") ").split(' ')
        }.getOrNull()
        fun parent(candidate:Int):Int?=stat(candidate)?.getOrNull(1)?.toIntOrNull()
        // 即便组长先退出，升级信号前仍须核对原组成员启动时间。
        val members=buildMap<Int,String> {
            if(owned) {
                startTime?.let { put(id,it) }
                File("/proc").list()?.forEach { name ->
                    name.toIntOrNull()?.let { member ->
                        stat(member)?.takeIf { it.getOrNull(2)?.toIntOrNull()==id }?.getOrNull(19)?.let { put(member,it) }
                    }
                }
            }
        }
        fun groupAlive():Boolean=members.any { (member,born) ->
            stat(member)?.let { it.getOrNull(19)==born && it.getOrNull(2)?.toIntOrNull()==id && it.firstOrNull()!="Z" }==true
        }
        if (owned && supervisor.guardForcedStop) {
            // 普通环境由监护者收养并回收脱离进程组的后代。勿先杀组长或随机选一个后台任务。
            signal(id, 15)
        } else if (owned) {
            // 特权客户端有独立的回收协议。部分内核省略 children，回退到已核实的成员。
            val guest = runCatching { File("/proc/$id/task/$id/children").readText().trim().split(' ').firstOrNull()?.toIntOrNull() }.getOrNull()
                ?: members.keys.firstOrNull { it!=id && parent(it)==id }
            if (guest != null && guest > 1 && parent(guest)==id) signal(guest,15)
            withTimeoutOrNull(3000) { while (process.isAlive) delay(50) }
            if (groupAlive()) signal(-id,15)
        } else if (process.isAlive) process.destroy()
        // 普通监护者需要 1150 毫秒完成清理或持久化未确认标记，额外留出调度与刷盘时间。
        val grace = if (supervisor.guardForcedStop) 2500L else 1000L
        withTimeoutOrNull(grace) { while (process.isAlive || groupAlive()) delay(50) }
        if (supervisor.guardForcedStop && process.isAlive) checkNotNull(beforeForcedStop).invoke()
        if(groupAlive())signal(-id,9)
        if (process.isAlive) {
            if (id > 1 && startTime != null && birth(id) == startTime) signal(id,9)
            else process.destroyForcibly()
        }
        withTimeoutOrNull(1000) { while(process.isAlive || groupAlive())delay(25) }
        check(!process.isAlive && !groupAlive()) { "运行进程未能停止，请重试停止后再操作组件" }
        signalError?.let { throw it }
        log.append("$label stopped; exit=${process.exitValue()}")
    }
}
class Launcher(private val manager: RuntimeManager) {
    private val paths get() = manager.paths
    private val log get() = manager.log
    private val context get() = manager.context
    private val backends get() = manager.backends
    private companion object {
        // Linux PDEATHSIG follows the creating thread. Coroutine workers may retire
        // while a guest is still running, so all native children share a lasting owner.
        val processOwner=Executors.newSingleThreadExecutor { task ->
            Thread(task,"tanuki-process-owner").apply { isDaemon=true }
        }
        fun spawn(builder:ProcessBuilder):java.lang.Process {
            val pending=processOwner.submit<java.lang.Process> { builder.start() }
            var interrupted=false
            try {
                // Complete ownership handoff before returning, including on interrupt.
                while(true) {
                    try { return pending.get() }
                    catch(_:InterruptedException) { interrupted=true }
                    catch(error:ExecutionException) { throw error.cause ?: error }
                }
            } finally { if(interrupted)Thread.currentThread().interrupt() }
        }
    }
    /** 只在尚未打开对话桥以前检查兼容性。收到任何用户输入后都不能自动重启 CLI。 */
    internal suspend fun spawnSelectedAgent(
        args: List<String>, setup: AgentSetupRequest?,
        preferred: EngineLaunchMode? = null,
        expectedGeneration: Long = backends.workspaceGeneration.value,
        report: (EngineLaunchMode) -> Unit = {}
    ): LocalAgentChild {
        val target = preferred?.let { SelectedLaunch(it.name, false, true, expectedGeneration) }
            ?: backends.picker().launchTarget(expectedGeneration)
        val selected = backends.find(target.id)
        val backend = target.forAgent(setup?.kind ?: CommandKind.CLIENT, selected, backends.compatible, selected.restriction(),
            { backends.workspaceGeneration.value }) { selected.checkClient() }
        currentCoroutineContext().ensureActive()
        if (backend !== selected) log.append("${selected.title} 未通过 CLI 检查，本次使用 ${backend.title}")
        if (backend is LinuxBackend) backend.mode?.let(report)
        target.requireCurrent(backends.workspaceGeneration.value)
        return spawnAgent(args, setup, backend)
    }

    /** 仅由 RuntimeManager 持有本机租约后调用。CLI 原始管道不进入 DSH 日志收集器。 */
    internal fun spawnAgent(
        program: List<String>, setup: AgentSetupRequest? = null, backend: RuntimeBackend = backends.current
    ): LocalAgentChild {
        val args = AgentProcess.checked(program)
        val data = File(paths.runtime, "cli-data")
        check(!java.nio.file.Files.isSymbolicLink(data.toPath())) { "Agent 数据目录被重定向" }
        val target = AgentProgram.entries.single { it.argv == args }
        require(setup == null || setup.program == target)
        val command = GuestCommand(paths.root, setup?.localArgs() ?: args, paths.home, data,
            backend.workspace.projectsRoot(), paths.engines, kind = setup?.kind ?: CommandKind.CLIENT,
            managed = if (setup == null) target else null)
        return pipe(backend.spawn(command))
    }

    /** 只从 APK 加载协议适配器。用户服务器参数由受控管道传入，绝不拼接到引擎命令中。 */
    internal fun extension(backend: RuntimeBackend): LocalAgentChild {
        val data = File(paths.runtime, "cli-data")
        check(!java.nio.file.Files.isSymbolicLink(data.toPath()))
        val bridge = context.assets.open("cli/mcp-session.cjs").bufferedReader().use { it.readText() }
        val args = listOf("/opt/node/bin/node","-e",bridge)
        return pipe(backend.spawn(GuestCommand(paths.root,args,paths.home,data,
            // 与对话桥使用同一装载器和项目映射。安装、登录等维护命令仍使用兼容装载器。
            backend.workspace.projectsRoot(), paths.engines, kind = CommandKind.BRIDGE)))
    }

    internal fun terminal(backend: RuntimeBackend): LocalAgentChild {
        val data = File(paths.runtime, "cli-data")
        check(!java.nio.file.Files.isSymbolicLink(data.toPath())) { "终端数据目录被重定向" }
        return pipe(backend.spawn(GuestCommand(paths.root, AgentSetupRequest.terminalArgs(context), paths.home,
            data, backend.workspace.projectsRoot(), paths.engines, kind = CommandKind.TERMINAL)))
    }

    private fun pipe(child: Child): LocalAgentChild {
        return LocalAgentChild(child.process, child::stop) {
            val privileged = child.supervisor.privileged
            val handshake = LocalPipeHandshake(privileged)
            Thread({
                try {
                    AgentProcess.drain(child.process.errorStream, privileged) {
                        handshake.observe(child.observeFrame(it))
                    }
                } catch (_: java.io.IOException) {
                    // 进程退出会关闭流，适配器结果仅由调用方的 CLI 管道判定。
                } finally {
                    handshake.end()
                }
            }, "tanuki-agent-stderr").apply { isDaemon = true }.start()
            // 交给调用方前确认进程组归属，避免用户立即停止时只结束 PRoot 领头进程。
            handshake.await({ child.identified },child::onProbeTimeout)
        }
    }

    internal fun start(root: File, args: List<String>, home: File = paths.home, dshHome: File = paths.dshData,
              workspace: File = backends.current.workspace.projectsRoot(), engineHome: File = paths.engines, nodeHome: File? = null,
              phoneFiles: Boolean = false, sessionTools: GuestSessionTools? = null,
              launchMode: EngineLaunchMode? = null): Child {
        val backend = launchMode?.let { backends.find(it.name) } ?: backends.current
        return backend.spawn(GuestCommand(root, args, home, dshHome, workspace, engineHome, nodeHome,
            phoneFiles, sessionTools, if (launchMode == null) CommandKind.MAINTENANCE else CommandKind.SESSION))
    }

    internal fun launchChecked(loader: LinuxBackend, command: GuestCommand, files: RuntimeWorkspace): Child {
        val (root, args, home, dshHome, workspace, engineHome, nodeHome, phoneFiles,
            _, kind, managed) = command
        // 兼容装载器不改变项目归属。用于维护测试的独立工作区仍按原规则隔离。
        val shared = files.projectsRoot()
        check(shared == paths.workspaces) { "当前安卓装载器只允许应用内的项目目录" }
        val launchMode = loader.mode
        val supervisor = backends.accessOf(loader).supervisor
        val agent = kind.isInventory || kind in setOf(CommandKind.BRIDGE, CommandKind.CLIENT,
            CommandKind.PROBE, CommandKind.DIAGNOSTIC, CommandKind.TERMINAL)
        val lib = context.applicationInfo.nativeLibraryDir
        val node = nodeHome ?: paths.node
        val pnpm = paths.pnpm
        for (dir in listOf(node, pnpm, File(root, "opt"), File(root, "opt/node"), File(root, "opt/pnpm"))) {
            check(!java.nio.file.Files.isSymbolicLink(dir.toPath())) { "组件目录被重定向，已停止启动" }
        }
        check(!java.nio.file.Files.isSymbolicLink(paths.downloads.toPath()) &&
            !java.nio.file.Files.isSymbolicLink(paths.npmArchives.toPath())) { "下载缓存目录被重定向" }
        listOf(paths.npmArchives, File(root,"opt/download-cache"), node, pnpm, paths.nodeCache, home, dshHome, workspace, File(root, "opt/node"), File(root, "opt/pnpm"), File(root, "opt/node-cache"), File(root, "opt/engines"), File(root, "workspaces"), File(root, "home/tanuki"), File(root, "dsh-data")).forEach { it.mkdirs() }
        com.tanuki.storage.L2sStore.prepare(paths)
        for (directory in listOf(paths.guestTmp, paths.prootTmp, paths.sharedMemory)) {
            check(!java.nio.file.Files.isSymbolicLink(directory.toPath())) { "运行临时目录被重定向，已停止启动" }
            java.nio.file.Files.createDirectories(directory.toPath())
            check(java.nio.file.Files.isDirectory(directory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "运行临时路径不是目录" }
            android.system.Os.chmod(directory.absolutePath, 448)
        }
        val browserTools = com.tanuki.browser.BrowserIntegration.directory(paths)
        val browserBinding = if (home == paths.home && dshHome == paths.dshData && workspace == shared &&
            browserTools.isDirectory && !java.nio.file.Files.isSymbolicLink(browserTools.toPath())) {
            File(root, "opt/tanuki").mkdirs()
            listOf("-b", "${browserTools.absolutePath}:/opt/tanuki")
        } else emptyList()
        // 只为实际 DSH 暴露受控客户端；手机卷不直接挂入客体，写入由原生独立授权。
        val phoneTools = com.tanuki.storage.PhoneFileIntegration.directory(paths)
        val phoneBinding = if (phoneFiles && home == paths.home && dshHome == paths.dshData && workspace == shared &&
            phoneTools.isDirectory && !java.nio.file.Files.isSymbolicLink(phoneTools.toPath())) {
            val mount = File(root, "opt/tanuki-phone").toPath()
            check(!java.nio.file.Files.isSymbolicLink(mount)) { "手机文件工具入口被重定向，已停止启动" }
            java.nio.file.Files.createDirectories(mount)
            listOf("-b", "${phoneTools.absolutePath}:/opt/tanuki-phone")
        } else emptyList()
        val phoneEnvironment = if (phoneBinding.isEmpty()) emptyList() else listOf("TANUKI_PHONE_FILES=/opt/tanuki-phone")
        // 只有会话可以提供额外资源。准备失败时沿用原始参数，不留下半套环境变量。
        val session = command.sessionTools?.let {
            try {
                it.resolve(root, args, !agent && phoneFiles && dshHome == paths.dshData)
            } catch (failure: Exception) {
                log.append("会话启动支持不可用，使用原始参数：${failure.javaClass.simpleName}")
                null
            }
        }
        val startupBinding = session?.bindings.orEmpty()
        val startupEnvironment = session?.environment.orEmpty()
        val effectiveArgs = session?.arguments ?: args
        val binds = browserBinding + phoneBinding + startupBinding + backends.bindings(command, files) + listOf(
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "${paths.guestTmp.absolutePath}:/tmp",
            // link2symlink writes host-absolute targets; the same guest path must resolve to this store.
            "-b", "${paths.linkStore.absolutePath}:${paths.linkStore.absolutePath}",
            "-b", "${paths.sharedMemory.absolutePath}:/dev/shm", "-b", "${home.absolutePath}:/home/tanuki",
            "-b", "${dshHome.absolutePath}:/dsh-data", "-b", "${workspace.absolutePath}:/workspaces",
            "-b", "${paths.npmArchives.absolutePath}:/opt/download-cache",
            "-b", "${engineHome.absolutePath}:/opt/engines", "-b", "${node.absolutePath}:/opt/node", "-b", "${pnpm.absolutePath}:/opt/pnpm", "-b", "${paths.nodeCache.absolutePath}:/opt/node-cache")
        val prefix = managed?.bin("/home/tanuki")?.let { "$it:" }.orEmpty()
        val agentBin = if (agent) ":/home/tanuki/.local/bin" else ""
        val environment = listOf(
            "HOME=/home/tanuki", "DSH_HOME=/dsh-data", "PATH=${prefix}/opt/pnpm/${RuntimeManager.PNPM}/bin:/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin$agentBin",
            "TMPDIR=/tmp", "LANG=C.UTF-8", "TERM=xterm-256color", "DEBIAN_FRONTEND=noninteractive",
            "DPKG_DEB_THREADS_MAX=1", "XZ_DEFAULTS=-T1", "ZSTD_NBTHREADS=1", "UV_THREADPOOL_SIZE=4",
            if (kind == CommandKind.PROBE || kind == CommandKind.DIAGNOSTIC || kind.isInventory) "NODE_DISABLE_COMPILE_CACHE=1"
            else "NODE_COMPILE_CACHE=/opt/node-cache",
            "npm_config_fetch_timeout=60000", "npm_config_fetch_retries=2", "npm_config_fetch_retry_mintimeout=2000", "npm_config_fetch_retry_maxtimeout=10000") + phoneEnvironment + startupEnvironment
        if (launchMode != EngineLaunchMode.PROOT) {
            val regular = !agent && dshHome == paths.dshData && phoneFiles && phoneBinding.isNotEmpty()
            val isolated = agent && dshHome == File(paths.runtime, "cli-data") && !phoneFiles &&
                !java.nio.file.Files.isSymbolicLink(dshHome.toPath()) && browserBinding.isEmpty() &&
                phoneBinding.isEmpty() && startupBinding.isEmpty()
            val nodeEntry = args.firstOrNull() == "/opt/node/bin/node" &&
                (regular || (isolated && args.getOrNull(1) == "-e"))
            val ptyEntry = isolated && (TerminalProbe.matches(command) ||
                kind == CommandKind.TERMINAL && args == AgentSetupRequest.terminalArgs(context))
            check(root == paths.root && workspace == shared && home == paths.home &&
                (nodeEntry || ptyEntry) && engineHome == paths.engines && nodeHome == null) { "启动参数不符合运行方式" }
            check(loader.restriction() == null) { "当前系统不支持所选启动方式" }
        }
        val plan = loader.plan(GuestLayout(lib, paths.base, root, workspace, binds, environment, effectiveArgs))
        val pb = ProcessBuilder(plan.command).directory(plan.directory)
        pb.environment().apply {
            clear()
            if (launchMode == EngineLaunchMode.DIRECT) putAll(plan.environment)
            else put("PATH", "/system/bin")
            if (launchMode == EngineLaunchMode.PROOT) {
                put("PROOT_LOADER", "$lib/libproot-loader.so")
                put("PROOT_TMP_DIR", paths.prootTmp.absolutePath)
                put("PROOT_L2S_DIR", paths.linkStore.absolutePath)
            }
            // 仅交给 APK 自带监护者，启动客体前原生层会移除该变量。
            if (!supervisor.privileged) {
                put("DOUYA_GUEST_LEASE", RuntimeLock.path(paths.root.absolutePath).absolutePath)
                put("DOUYA_GUEST_BOOT", backends.bootCount.toString())
            }
        }
        val grant = if (supervisor.privileged) {
            check(backends.rootAccess.allowed) { "Root 授权已失效" }
            checkNotNull(backends.rootAccess.kernel) { "需要本次授权" }
        } else null
        fun child(label: String): Child = Child(spawn(pb), log, label, launchMode, supervisor).also {
            if (grant != null) it.watchRoot { backends.rootLost(grant) }
        }
        if (agent) return child("CLI")
        // argv 可能含脚本、用户路径与授权参数，仅保留可执行文件名及参数数量。
        val executable = effectiveArgs.firstOrNull()?.substringAfterLast('/')
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_.+-]{1,64}")) } ?: "child"
        log.append("launch [$executable, argc=${effectiveArgs.size}] root=${root.absolutePath} hostUid=${AndroidProcess.myUid()} appPid=${AndroidProcess.myPid()} native=$lib")
        return child(executable)
    }
    /** 只运行固定自检。探测不启动 DSH，不读取用户配置或连接描述，也不访问模型。 */
    internal suspend fun probeEngine(mode: EngineLaunchMode, cli: Boolean = false, workload: Boolean = false): Boolean =
        probeBackend(backends.find(mode.name), cli, workload)

    internal suspend fun readOnlyHealth(backend: RuntimeBackend, includeTools: Boolean = false): Boolean {
        if (backend.restriction() != null || !manager.components.baseReady()) return false
        val data = File(paths.runtime, "cli-data")
        check(!java.nio.file.Files.isSymbolicLink(data.toPath()))
        val program = guestHealthProgram(backend.getCapabilities().processFileProbe(),
            AgentSetupRequest.bridgeProbe(context), includeTools)
        // PROBE 与对话使用同一运行方式。维护命令的兼容装载器不能替代当前客体通过自检。
        val probe = backend.spawn(GuestCommand(paths.root, listOf("/opt/node/bin/node", "-e", program),
            paths.home, data, backend.workspace.projectsRoot(), paths.engines, kind = CommandKind.PROBE))
        return collectProbe(probe, if (includeTools) 60_000 else 12_000)
    }

    private fun diagnostic(backend: RuntimeBackend, program: String): GuestCommand {
        val data = File(paths.runtime, "cli-data")
        check(!java.nio.file.Files.isSymbolicLink(data.toPath()))
        return GuestCommand(paths.root, listOf("/opt/node/bin/node", "-e", program),
            paths.home, data, backend.workspace.projectsRoot(), paths.engines, kind = CommandKind.DIAGNOSTIC)
    }

    internal suspend fun backgroundCheck(backend: RuntimeBackend, onLine: (String) -> Unit): CommandResult {
        val program = BackgroundDiagnostic.program(backend.getCapabilities().processFileProbe())
        return backend.execute(diagnostic(backend, program), 90_000, onLine)
    }

    internal suspend fun probeBackend(
        backend: RuntimeBackend, cli: Boolean = false, workload: Boolean = false, startup: DshSessionCheck? = null
    ): Boolean {
        require(startup == null || (!cli && !workload))
        // PRoot 启动和安全救援不依赖手机工具。其他装载器复用既有会话探针，不增加授权次数。
        if (startup != null && backend === backends.compatible) {
            val command = diagnostic(backend, startup.script + "\nprocess.stdout.write('TANUKI_ENGINE_OK')")
            return collectProbe(backend.spawn(command), 45_000, startup)
        }
        val ioCheck = if (!workload) "" else """
            for (let i = 0; i < 48; i++) {
                const name=dir + '/probe-' + i
                fs.writeFileSync(name, bytes, {flag:'wx'})
                if(!fs.readFileSync(name).equals(bytes)) process.exitCode = 7
            }
            const retry = require('node:child_process').spawnSync('/bin/sh',
                ['-c','test -d /workspaces && uname -m'], {timeout: 2500})
            if(retry.status!==0 || retry.stdout.toString().trim()!=='aarch64') process.exitCode = 8
        """.trimIndent()
        val checkTools = if (cli) "if (process.env.TANUKI_PHONE_FILES) process.exit(5)"
            else "fs.accessSync('/opt/tanuki-phone/tanuki-phone.mjs', fs.constants.R_OK)"
        val checkSession = if (cli) "" else """
            // 使用一次性目录复现 DSH 首次提交和并发冲突，不枚举或更改已有会话。
            const home = fs.mkdtempSync('/dsh-data/.douya-test-')
            process.env.DSH_HOME = home
            try {
                const parent = home + '/sessions/project/session'
                fs.mkdirSync(parent, {recursive: true, mode: 0o700})
                const dest = parent + '/session.v1.jsonl'
                const tmp = dest + '.0123456789ab.tmp'
                const link = (await import('node:fs/promises')).link
                fs.writeFileSync(tmp, 'first', {flag: 'wx', mode: 0o600})
                await link(tmp, dest)
                fs.rmSync(tmp, {force: true})
                if (!fs.lstatSync(dest).isFile()) throw Error('log type')
                fs.writeFileSync(tmp, 'second', {flag: 'wx', mode: 0o600})
                try { await link(tmp, dest); throw Error('collision') }
                catch (e) { if (e.code !== 'EEXIST') throw e }
                if (fs.readFileSync(dest, 'utf8') !== 'first' || fs.readFileSync(tmp, 'utf8') !== 'second')
                    throw Error('log changed')
            } finally { fs.rmSync(home, {recursive: true, force: true}) }
        """.trimIndent()
        val program = """
            ;(async () => {
            const fs = require('node:fs')
            if (process.cwd() !== '/workspaces' || process.env.DSH_HOME !== '/dsh-data') process.exit(2)
            $checkTools
            ${backend.getCapabilities().processFileProbe()}
            ${startup?.script.orEmpty()}
            for (const path of ['/home/tanuki', '/dsh-data', '/opt/engines'])
                fs.accessSync(path, fs.constants.R_OK)
            const dir = fs.mkdtempSync('/dev/shm/douya-')
            try {
                const sample = dir + '/sample'
                const fd = fs.openSync('/dev/urandom', 'r')
                const bytes = Buffer.alloc(8)
                try { if (fs.readSync(fd, bytes) !== 8) process.exitCode = 4 } finally { fs.closeSync(fd) }
                $ioCheck
                fs.writeFileSync(sample, bytes.toString('hex'))
                const sh = require('node:child_process').spawnSync('/bin/sh',
                    ['-c', 'test -d /workspaces && test -c /dev/null && cat "$1"', 'probe', sample], {timeout: 5000})
                if (sh.status !== 0 || sh.stdout?.toString() !== bytes.toString('hex')) process.exitCode = 3
            } finally { fs.rmSync(dir, {recursive: true, force: true}) }
            $checkSession
            process.stdout.write('TANUKI_ENGINE_OK')
            })().catch(() => { process.exitCode = 6 })
        """.trimIndent()
        val args = listOf("/opt/node/bin/node", "-e", program)
        val probe = if (cli) {
            val data = File(paths.runtime, "cli-data")
            check(!java.nio.file.Files.isSymbolicLink(data.toPath()))
            backend.spawn(GuestCommand(paths.root, args, paths.home, data, backend.workspace.projectsRoot(),
                paths.engines, kind = CommandKind.PROBE))
        } else backend.spawn(GuestCommand(paths.root, args, paths.home, paths.dshData, backend.workspace.projectsRoot(),
            paths.engines, phoneFiles = true, sessionTools = DshSessionTools(
                DshStartup.prepare(context, paths) ?: return false, DshStartupConfig(enabled = false)
            ), kind = CommandKind.SESSION))
        return collectProbe(probe, if (startup == null) 12_000 else 45_000, startup)
    }

    internal suspend fun checkTerminal(backend: RuntimeBackend): Boolean {
        val data = File(paths.runtime, "cli-data")
        check(!java.nio.file.Files.isSymbolicLink(data.toPath()))
        return collectProbe(backend.spawn(GuestCommand(paths.root,TerminalProbe.args,
            paths.home,data,backend.workspace.projectsRoot(),paths.engines,kind = CommandKind.PROBE)))
    }

    private suspend fun collectProbe(probe: Child, deadline: Long = 12_000, startup: DshSessionCheck? = null): Boolean {
        return try {
            val result = withCommandDeadline(deadline) { collect(probe) }
            startup?.checkResult(result)
            result.exitCode == 0 && result.stderr.startsWith("TANUKI_IDENTITY ") && result.stdout.trim() == "TANUKI_ENGINE_OK"
        } catch (timeout: CommandTimeoutException) {
            // 自检可能先于原生授权窗口超时。此时取消客户端不会再产生 denied 帧。
            probe.onProbeTimeout()
            throw timeout
        } finally {
            if (probe.process.isAlive) {
                try { probe.stop() }
                catch (error: Exception) { throw EngineProbeCleanupFailure(error) }
            }
        }
    }

    suspend fun collect(child: Child, onLine: (String) -> Unit = {}): CommandResult = coroutineScope {
        fun reader(stream: java.io.InputStream, channel: String) = async(Dispatchers.IO) {
            val text = StringBuilder()
            val line=java.io.ByteArrayOutputStream();var clipped=false
            fun emit() {
                val decoded=line.toString("UTF-8")
                val raw=(if(clipped || decoded.length>12000)"[单行输出已截断] " else "")+decoded.take(12000)
                line.reset();clipped=false
                if(channel=="stderr")child.observe(raw)
                onLine(raw)
                val safe=Redact.text(raw);log.append("$channel $safe")
                text.appendLine(safe.take(12000))
                // Preserve the final apt/dpkg failure instead of only its preamble.
                if(text.length>131072)text.delete(0,text.length-131072)
            }
            try {
                stream.use { input ->
                    val buffer=ByteArray(8192)
                    var waitMs = 4L
                    while(true) {
                        currentCoroutineContext().ensureActive()
                        val count = readCommandPipe(input, buffer) { child.process.isAlive }
                        if (count < 0) break
                        if (count == 0) {
                            delay(waitMs)
                            waitMs = minOf(waitMs * 2, 80L)
                            continue
                        }
                        waitMs = 4L
                        for(i in 0 until count) {
                            val c=buffer[i].toInt() and 255
                            if(c==10 || c==13){if(line.size()>0 || clipped)emit()}
                            else if(line.size()<49152)line.write(c) else clipped=true
                        }
                    }
                    if(line.size()>0 || clipped)emit()
                }
            } catch (e: java.io.IOException) {
                currentCoroutineContext().ensureActive()
                if (!child.stopping) {
                    withTimeoutOrNull(1000) { while (child.process.isAlive) delay(25) }
                    if (child.process.isAlive) throw e
                }
            }
            text.toString()
        }
        val out = reader(child.process.inputStream, "stdout")
        val err = reader(child.process.errorStream, "stderr")
        try {
            var pause = 5L
            while (child.process.isAlive) {
                delay(pause)
                pause = minOf(40L,pause * 2)
            }
            val code = child.process.exitValue()
            CommandResult(code, out.await(), err.await()).also { log.append("exit=$code") }
        } finally {
            if (child.process.isAlive) child.stop()
            backends.retire(child)
        }
    }
    suspend fun run(root: File, args: List<String>, timeoutMs: Long = 120000, home: File = paths.home, dshHome: File = paths.dshData, workspace: File = backends.current.workspace.projectsRoot(), engineHome: File = paths.engines, nodeHome: File? = null, phoneFiles: Boolean = false, onLine: (String) -> Unit = {}): CommandResult {
        return backends.current.execute(GuestCommand(root, args, home, dshHome, workspace, engineHome,
            nodeHome, phoneFiles), timeoutMs, onLine)
    }
}
