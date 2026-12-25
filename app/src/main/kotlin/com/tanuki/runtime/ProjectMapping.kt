package com.tanuki.runtime

import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** 只记录宿主文件身份。项目里不写标记，目录名和身份必须在同一份偏好事务里提交。 */
internal data class ProjectPreference(val name: String? = null, val proof: String? = null)

internal data class MappingDirectory(val key: String, val birth: Long, val change: Long) {
    fun knownDifferent(other: MappingDirectory) =
        key != other.key || (birth > 0 && other.birth > 0 && birth != other.birth)

    fun sameChange(other: MappingDirectory) = change > 0 && change == other.change

    fun json() = JSONObject().put("key", key).put("birth", birth).put("change", change)

    companion object {
        fun from(value: JSONObject) = MappingDirectory(
            value.getString("key"), value.getLong("birth"), value.getLong("change")
        )

        // 部分实现用最后修改时间代替出生时间，或只返回整秒。两者都不能独立证明是原目录。
        private fun precise(value: FileTime) = value.to(TimeUnit.NANOSECONDS)
            .takeIf { it > 0 && it % 1_000_000_000L != 0L } ?: 0L

        fun read(file: File): MappingDirectory {
            val path = file.toPath()
            val attr = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(attr.isDirectory && !attr.isSymbolicLink)
            val key = checkNotNull(attr.fileKey()).toString()
            check(key.length in 1..256)
            val birth = if (attr.creationTime() == attr.lastModifiedTime()) 0L else precise(attr.creationTime())
            val change = runCatching {
                precise(Files.getAttribute(path, "unix:ctime", NOFOLLOW_LINKS) as FileTime)
            }.getOrDefault(0L).takeIf { it > 0 } ?: runCatching {
                // 有些 Android 版本的 NIO 不提供 unix 属性，仍能从本机 stat 读取纳秒。
                if (Build.VERSION.SDK_INT < 27) 0L else {
                    val stamp = Os.lstat(path.toString()).st_ctim
                    if (stamp.tv_nsec == 0L) 0L else stamp.tv_sec * 1_000_000_000L + stamp.tv_nsec
                }
            }.getOrDefault(0L)
            return MappingDirectory(key, birth, change)
        }
    }
}

internal data class MappingIdentity(val root: MappingDirectory, val project: MappingDirectory) {
    fun sameKeys(other: MappingIdentity) =
        !root.knownDifferent(other.root) && !project.knownDifferent(other.project)

    /** 改动项目内文件不改变父目录。仅新增兄弟项目也不改变目标目录。
     * 跨进程不能只认 inode。缺可靠出生时间且两个目录同时变化时，交给用户重新选择。
     */
    fun canRestore(other: MappingIdentity): Boolean = sameKeys(other) &&
        ((project.birth > 0 && project.birth == other.project.birth) ||
            project.sameChange(other.project) || root.sameChange(other.root))

    fun encode(name: String) = JSONObject().put("v", 1).put("name", name)
        .put("root", root.json()).put("dir", project.json()).toString()

    companion object {
        fun decode(pref: ProjectPreference): MappingIdentity? = runCatching {
            val saved = JSONObject(requireNotNull(pref.proof).also { require(it.length <= 4096) })
            require(saved.getInt("v") == 1 && saved.getString("name") == pref.name)
            MappingIdentity(MappingDirectory.from(saved.getJSONObject("root")),
                MappingDirectory.from(saved.getJSONObject("dir")))
        }.getOrNull()
    }
}

/** 不跟随链接，防止目标在检查后换成管道而挂起启动。句柄只用于宿主侧保留 inode。 */
private fun holdDirectory(file: File): Closeable {
    val cloexec = if (Build.VERSION.SDK_INT >= 27) OsConstants.O_CLOEXEC else 0
    val descriptor = Os.open(file.absolutePath,
        OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or cloexec, 0)
    try {
        val opened = Os.fstat(descriptor)
        val named = Os.lstat(file.absolutePath)
        check(OsConstants.S_ISDIR(opened.st_mode) && OsConstants.S_ISDIR(named.st_mode) &&
            opened.st_dev == named.st_dev && opened.st_ino == named.st_ino)
        return Closeable { Os.close(descriptor) }
    } catch (failure: Throwable) {
        Os.close(descriptor)
        throw failure
    }
}

/** 一个宿主最多长期保留已选工作区与项目的两个只读目录句柄，防止本进程内 inode 被复用。
 * 选择器仅保留本次列表的身份快照，不向 Flutter、客体或 Agent 传递文件身份和描述符。
 */
internal class ProjectMapping(
    private val load: () -> ProjectPreference,
    private val save: (ProjectPreference) -> Boolean,
    private val lost: () -> Unit,
    private val open: (File) -> Closeable = ::holdDirectory,
) : Closeable {
    private data class Target(val directory: File, val identity: MappingIdentity)
    private class Hold(
        val workspace: RuntimeWorkspace, val setting: ProjectPreference, val generation: Long,
        private val root: Closeable, private val project: Closeable,
    ) : Closeable {
        override fun close() {
            runCatching { project.close() }
            runCatching { root.close() }
        }
    }
    private data class Menu(
        val workspace: RuntimeWorkspace, val generation: Long,
        val choices: Map<String, Target>, val remove: String,
    )
    private var active: Hold? = null
    private var menu: Menu? = null
    private var invalid: ProjectPreference? = null
    private var closed = false

    private fun inspect(workspace: RuntimeWorkspace, name: String): Target {
        val root = workspace.projectsRoot()
        val before = MappingDirectory.read(root)
        val file = workspace.project(name)
        check(file.parentFile == root && file.name == name)
        val project = MappingDirectory.read(file)
        check(before == MappingDirectory.read(root))
        return Target(file, MappingIdentity(before, project))
    }

    private fun pin(workspace: RuntimeWorkspace, setting: ProjectPreference, target: Target, epoch: Long): Hold {
        val root = open(workspace.projectsRoot())
        try {
            val directory = open(target.directory)
            try {
                check(target == inspect(workspace, requireNotNull(setting.name)))
                return Hold(workspace, setting, epoch, root, directory)
            } catch (failure: Throwable) { directory.close(); throw failure }
        } catch (failure: Throwable) { root.close(); throw failure }
    }

    @Synchronized fun offer(workspace: RuntimeWorkspace, epoch: () -> Long): Map<String, Any?> {
        check(!closed)
        menu = null
        val choices = linkedMapOf<String, Target>()
        val names = runCatching { workspace.projects() }.getOrElse { emptyList() }
        for (name in names) {
            val target = runCatching { inspect(workspace, name) }.getOrNull() ?: continue
            choices[UUID.randomUUID().toString()] = target
        }
        val clear = UUID.randomUUID().toString()
        // 列表显示前再检查一次，防止旧的定时采样为刚刚换入的同名目录打勾。
        val current = status(workspace)
        menu = Menu(workspace, epoch(), choices, clear)
        return current + mapOf("projects" to choices.map { (ticket, target) ->
            mapOf("name" to target.directory.name, "ticket" to ticket)
        }, "remove" to clear)
    }

    /** 只在后端独占区内调用。宿主内部直接选择与 Flutter 的一次性凭据分开。 */
    @Synchronized fun select(workspace: RuntimeWorkspace, epoch: Long, mapping: RuntimeMount): Boolean {
        check(!closed)
        val target = if (mapping.choice == null) mapping.project?.let { inspect(workspace, it) }
        else {
            require(mapping.project == null)
            val offered = checkNotNull(menu)
            check(offered.workspace === workspace && offered.generation == epoch)
            if (offered.remove == mapping.choice) null else {
                val shown = checkNotNull(offered.choices[mapping.choice])
                menu = null
                inspect(workspace, shown.directory.name).also { check(it == shown) }
            }
        }
        menu = null
        val old = load()
        val next = if (target == null) ProjectPreference() else {
            val name = target.directory.name
            ProjectPreference(name, target.identity.encode(name))
        }
        val changed = old.name != next.name || (target != null && !matches(old, target))
        val hold = target?.let { pin(workspace, next, it, if (changed) epoch + 1 else epoch) }
        try {
            check(save(next))
        } catch (failure: Throwable) {
            hold?.close()
            // SharedPreferences 提交失败时内存可能已改动，先还原旧选择，不认领未提交的目标。
            runCatching { save(old) }
            throw failure
        }
        active?.close()
        active = hold
        invalid = null
        return changed
    }

    private fun matches(setting: ProjectPreference, target: Target): Boolean {
        if (invalid == setting) return false
        val proof = MappingIdentity.decode(setting) ?: return false
        return if (active?.setting == setting) proof.sameKeys(target.identity)
        else proof.canRestore(target.identity)
    }

    /** 仅检查状态时不重新打开句柄，避免在用户已停止环境或换后端后重新占用目录。 */
    @Synchronized fun status(workspace: RuntimeWorkspace): Map<String, Any?> {
        val exists = try { lookup(workspace, null) != null } catch (_: LaunchSelectionRequired) { false }
        return mapOf("mapped" to load().name, "mappedExists" to exists)
    }

    @Synchronized fun resolve(workspace: RuntimeWorkspace, epoch: Long) = lookup(workspace, epoch)

    /** 旧版本只有名称的记录保留展示，但不能自动接管同名目录。 */
    private fun lookup(workspace: RuntimeWorkspace, epoch: Long?): File? {
        check(!closed)
        val selected = load()
        val name = selected.name ?: return null
        try {
            val target = inspect(workspace, name)
            check(matches(selected, target))
            if (epoch != null && (active?.setting != selected || active?.generation != epoch)) {
                val hold = pin(workspace, selected, target, epoch)
                active?.close()
                active = hold
            }
            return target.directory
        } catch (_: Exception) {
            active?.close()
            active = null
            if (invalid != selected) {
                invalid = selected
                menu = null
                lost()
            }
            throw LaunchSelectionRequired(project = true)
        }
    }

    /** 编辑项目同时导入兄弟项目，会合理地改变两个目录的变更时间。仅在原来的
     * 两个句柄都还有效时补记同一目录的新证据，不能为名称相同的替代目录续期。
     */
    private fun release() {
        val held = active ?: return
        active = null
        held.use {
            runCatching {
                val setting = held.setting
                val original = MappingIdentity.decode(setting) ?: return
                val name = setting.name ?: return
                val current = inspect(held.workspace, name).identity
                if (!original.sameKeys(current) || original.canRestore(current) ||
                    !current.canRestore(current) || load() != setting) return
                if (!save(setting.copy(proof = current.encode(name)))) save(setting)
            }
        }
    }

    @Synchronized fun expireBefore(epoch: Long) {
        if ((menu?.generation ?: epoch) < epoch) menu = null
        if ((active?.generation ?: epoch) < epoch) release()
    }

    @Synchronized override fun close() {
        release()
        menu = null
        closed = true
    }
}
