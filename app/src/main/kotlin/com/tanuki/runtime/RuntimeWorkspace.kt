package com.tanuki.runtime

import com.tanuki.storage.WorkspaceProjectName
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Linux 视图不包含 Android 共享卷和系统文件选择器。它们的授权由宿主逐次提供。 */
internal enum class WorkspaceView { PROJECTS, HOME, SYSTEM }

internal enum class WorkspaceUse { PREVIEW, EDIT, IMPORT, EXPORT, TOOL_READ, TOOL_CREATE }

internal fun workspaceWriteNotice(service: Boolean, clients: Boolean) = when {
    service && clients -> "请先停止 DSH，关闭本机 Agent 和终端，等待工具任务结束"
    clients -> "请先关闭本机 Agent 和终端，等待工具任务结束"
    service -> "请先停止 DSH，再修改工作区文件"
    else -> "请等待本机进程退出，再修改工作区文件"
}

internal data class WorkspaceActivity(
    val busy: Boolean = false, val service: Boolean = false, val clients: Boolean = false,
    val child: Boolean = false, val phone: Boolean = true, val stopped: Boolean = false,
) {
    /** 导入只允许以新目录发布。工具创建只允许在已逐次授权并钉住目录的通道内执行。 */
    fun refusal(use: WorkspaceUse): String? = when {
        use == WorkspaceUse.PREVIEW || use == WorkspaceUse.EXPORT -> null
        busy -> "环境操作正在进行，文件可继续浏览，请等待操作完成后再写入。"
        use == WorkspaceUse.IMPORT -> null
        use == WorkspaceUse.TOOL_CREATE || use == WorkspaceUse.TOOL_READ ->
            if (phone && !stopped) null else "当前本机工具不可用"
        service || clients || child -> workspaceWriteNotice(service, clients)
        else -> null
    }
}

/** 接口只交付普通应用进程能验证的文件视图，不借用特权管理组件，不接受外部传来的宿主路径。 */
internal interface RuntimeWorkspace {
    fun refusal(use: WorkspaceUse): String?
    fun projectsRoot(): File
    fun project(name: String): File
    fun projects(): List<String>
    fun resolve(view: WorkspaceView, relative: String): Path
    fun visibleMounts(view: WorkspaceView): Set<String>
    fun allowsPayload(view: WorkspaceView, target: Path): Boolean
}

/** 后端切换后，旧请求不能借新后端继续审批或发布。排队前后、审批前后均重新检查即时状态。 */
internal class WorkspaceTicket(
    private val selected: () -> RuntimeWorkspace, private val use: WorkspaceUse,
) {
    val workspace = selected()
    fun valid() = selected() === workspace && workspace.refusal(use) == null
    fun checkAccess() {
        check(selected() === workspace) { "运行方式已变化，请刷新后重试" }
        workspace.refusal(use)?.let { error(it) }
    }
}

internal class WorkspaceRootPin(private val workspace: RuntimeWorkspace) {
    val root = workspace.projectsRoot()
    private fun identity() = Files.readAttributes(root.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        .takeIf { it.isDirectory && !it.isSymbolicLink }?.fileKey()

    private val key = checkNotNull(identity()) { "无法确认工作区身份" }
    fun checkCurrent(): File {
        check(root == workspace.projectsRoot() && key == identity()) { "工作区目录已变化，请刷新后重试" }
        return root
    }
}

internal fun RuntimeWorkspace.pinRoot() = WorkspaceRootPin(this)

internal fun checkedProject(workspaces: File, project: String): File {
    require(project.toByteArray().size in 1..150 && project !in setOf(".", "..") &&
        project.none { it in "/\\:" || it.isISOControl() }) { "项目名称无效" }
    val source = File(workspaces, project)
    check(!Files.isSymbolicLink(workspaces.toPath()) && !Files.isSymbolicLink(source.toPath()) &&
        source.isDirectory && source.canonicalFile.parentFile == workspaces.canonicalFile) { "项目不存在或已被重定向" }
    return source
}

private val internalLinkName = Regex("^\\.(?:proot\\.)?l2s\\..*")
internal fun reservedWorkspaceEntry(name: String) =
    internalLinkName.matches(name) || name.startsWith(".workspace-tmp-")

internal fun requireWorkspaceSegment(name: String) {
    require(name.isNotBlank() && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == '\u0000' } && !reservedWorkspaceEntry(name)) {
        "名称无效或属于内部存储条目"
    }
}

/** 普通应用目录是当前四种运行方式共用的持久层。只把明确声明的目录映射到文件管理器。 */
internal class AndroidWorkspace(
    base: File,
    private val projects: File,
    private val home: File,
    ubuntu: File, data: File, node: File, pnpm: File, engines: File, temporary: File,
    private val activity: () -> WorkspaceActivity,
) : RuntimeWorkspace {
    private val logicalBase = base.toPath().toAbsolutePath().normalize()
    private val system = mapOf("" to ubuntu, "workspaces" to projects, "home/tanuki" to home,
        "dsh-data" to data, "opt/node" to node, "opt/pnpm" to pnpm, "opt/engines" to engines, "tmp" to temporary)

    init {
        require(projects.toPath() == logicalBase.resolve("workspaces"))
        require(system.values.all { dir ->
            val path = dir.toPath()
            path.isAbsolute && path == path.normalize() && path != logicalBase && path.startsWith(logicalBase)
        })
    }

    override fun refusal(use: WorkspaceUse) = activity().refusal(use)

    private fun mounts(view: WorkspaceView) = when (view) {
        WorkspaceView.PROJECTS -> mapOf("" to projects)
        WorkspaceView.HOME -> mapOf("" to home)
        WorkspaceView.SYSTEM -> system
    }

    private fun physical(dir: File): Path {
        var current = logicalBase.toRealPath()
        for (part in logicalBase.relativize(dir.toPath())) {
            current = current.resolve(part)
            check(Files.isDirectory(current, NOFOLLOW_LINKS) && !Files.isSymbolicLink(current)) {
                "目录尚未安装、已移除或被重定向"
            }
        }
        return current
    }

    override fun projectsRoot(): File {
        physical(projects)
        return projects
    }

    override fun project(name: String): File {
        require(WorkspaceProjectName.visible(name)) { "项目名无效或属于保留名称" }
        return checkedProject(projectsRoot(), name)
    }

    override fun projects(): List<String> = projectsRoot().list().orEmpty().asSequence()
        .filter { WorkspaceProjectName.visible(it) && runCatching { checkedProject(projects, it) }.isSuccess }
        .sorted().toList()

    override fun resolve(view: WorkspaceView, relative: String): Path {
        if (relative.isNotEmpty()) relative.split('/').forEach(::requireWorkspaceSegment)
        val bindings = mounts(view)
        val mount = bindings.keys.filter { it.isEmpty() || it == relative || relative.startsWith("$it/") }
            .maxBy { it.length }
        var result = physical(bindings.getValue(mount))
        val tail = relative.removePrefix(mount).removePrefix("/")
        if (tail.isNotEmpty()) {
            val parts = tail.split('/')
            for ((index, part) in parts.withIndex()) {
                result = result.resolve(part)
                if (index < parts.lastIndex) check(Files.isDirectory(result, NOFOLLOW_LINKS) &&
                    !Files.isSymbolicLink(result)) { "不能通过链接访问目录" }
            }
        }
        return result
    }

    override fun visibleMounts(view: WorkspaceView) = mounts(view).filter { (name, dir) ->
        name.isNotEmpty() && runCatching { physical(dir) }.isSuccess
    }.keys

    override fun allowsPayload(view: WorkspaceView, target: Path): Boolean {
        if (!target.isAbsolute || target.normalize() != target) return false
        return mounts(view).values.any { dir ->
            runCatching { target.startsWith(physical(dir)) }.getOrDefault(false)
        }
    }
}
