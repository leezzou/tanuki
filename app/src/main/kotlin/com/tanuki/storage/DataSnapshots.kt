package com.tanuki.storage

import com.tanuki.runtime.DshVersions
import com.tanuki.runtime.Paths
import com.tanuki.runtime.RuntimeChanges
import com.tanuki.runtime.RuntimeManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes

object DataSnapshots {
    internal fun cliSessionLogin(paths: Paths, login: String) = SnapshotFormat.login(paths.state, login)

    internal fun restorePhase(paths: Paths): String? = SnapshotFormat.journal(paths.state)?.getString("phase")

    /** 普通启动只读已提交的阶段。中断后的日志修复和目录切换必须处于同一次独占租约内。 */
    internal fun recoverAtStartup(paths: Paths, changes: RuntimeChanges): String? {
        if (!SnapshotFormat.interrupted(paths.state, SnapshotFormat.JOURNAL) &&
            restorePhase(paths) != "prepared") return null
        return changes.commit {
            changes.requireReady()
            SnapshotFormat.settleJournal(paths.state) {
                // 第一次写入在提交前被打断。若目录已有切换迹象，不能把日志缺失视为从未恢复。
                requireData(paths.data)
                check(SnapshotFormat.absent(File(paths.base, SnapshotFormat.RETAINED)) &&
                    SnapshotFormat.absent(File(paths.data, ".tanuki-restore-token"))) {
                    "无法确认上次数据恢复进度，已保留全部副本"
                }
            }
            val journal = SnapshotFormat.journal(paths.state)
            if (journal?.opt("phase") == "prepared" && !journal.optBoolean("baseOnly")) {
                SnapshotFormat.settleInstalled(paths.state)
            }
            recoverPreparedRestore(paths)
        }
    }

    internal fun canResumeAfterRejectedRestore(paths: Paths): Boolean = runCatching {
        val phase = SnapshotFormat.stateJson(paths.state, "update-transaction")?.getString("phase")
        phase in setOf(null, "staging") && restorePhase(paths) in setOf(null, "verified")
    }.getOrDefault(false)

    /** 只有独占期间的调用者能写入标记，写后回读再做下一次目录替换。 */
    internal fun commit(paths: Paths, name: String, value: String) {
        paths.atomic(name, value)
        check(SnapshotFormat.stateText(paths.state, name) == value) { "数据恢复记录写入未完成" }
    }

    /** 只有启动流程核对了同一版本、恢复的目录和数据标识后，才能解除保护。 */
    internal fun requireRestoredDsh(paths: Paths, version: String): JSONObject {
        val journal = checkNotNull(SnapshotFormat.journal(paths.state)) { "数据恢复记录缺失" }
        check(journal.opt("phase") == "switched" && !journal.optBoolean("baseOnly") &&
            SnapshotFormat.stateText(paths.state, "update-transaction") == null &&
            SnapshotFormat.version(current(paths)) == version &&
            SnapshotFormat.text(File(paths.data, ".tanuki-restore-token"), 128) == journal.getString("token")) {
            "无法确认已恢复的数据与当前版本一致，请检查恢复记录"
        }
        return journal
    }

    internal fun verifyRestoredDsh(paths: Paths, version: String) {
        val journal = requireRestoredDsh(paths, version)
        commit(paths, SnapshotFormat.JOURNAL, journal.put("phase", "verified").toString())
    }

    private fun current(paths: Paths): JSONObject {
        check(SnapshotFormat.directory(paths.engines) && SnapshotFormat.directory(paths.backups) &&
            SnapshotFormat.directory(paths.runtime)) { "运行目录异常，已停止操作" }
        val installed = SnapshotFormat.stateJson(paths.state, SnapshotFormat.INSTALLED)
        if (installed != null) {
            checkNotNull(SnapshotFormat.version(installed)) { "本机 DSH 清单损坏" }
            return installed
        }
        check(paths.engines.list()?.isEmpty() == true) { "本机 DSH 版本未确认，已保留原数据" }
        return SnapshotFormat.base(paths.root, paths.node)
    }

    private fun checkTarget(paths: Paths, metadata: JSONObject): String? {
        val version = SnapshotFormat.version(metadata) ?: return null
        // 只留下 .installed 的不完整引擎无法通过恢复验收。先修补程序，再允许替换主目录。
        check(DshVersions.isInstalled(paths.engines, version)) {
            "快照需要完整的 DSH $version，请先在运行组件安装该版本程序"
        }
        return version
    }

    private fun requireData(directory: File) {
        check(SnapshotFormat.directory(directory) && SnapshotFormat.directory(File(directory, "home")) &&
            SnapshotFormat.directory(File(directory, "dsh"))) { "私有数据目录不完整，已停止操作" }
    }

    /** 只在全部复制完成后更换最近快照。既有的备份和中断切换所需的回滚副本都不能被复用。 */
    suspend fun create(paths: Paths): File {
        check(restorePhase(paths) in setOf(null, "verified")) { "请先完成上次数据恢复" }
        val update = SnapshotFormat.stateJson(paths.state, "update-transaction")
        val metadata = current(paths)
        val version = checkTarget(paths, metadata)
        check(update == null || version != null && update.opt("phase") == "staging") { "请先处理上次版本切换" }
        requireData(paths.data)
        val id = "snapshot-${System.currentTimeMillis()}"
        val final = File(paths.backups, id)
        val stage = File(paths.backups, "$id.staging")
        check(SnapshotFormat.absent(final) && stage.mkdir()) { "快照目录已经存在，请重试" }
        try {
            copy(paths.data, File(stage, "userdata"), paths.base)
            val name = if (version == null) SnapshotFormat.INDEPENDENT else SnapshotFormat.INSTALLED
            File(stage, name).writeText(metadata.toString())
            File(stage, "complete").writeText("本机私有数据快照")
            currentCoroutineContext().ensureActive()
            Files.move(stage.toPath(), final.toPath())
            commit(paths, "last-snapshot", id)
            return final
        } finally {
            if (SnapshotFormat.directory(stage)) RuntimeManager.deleteTree(stage)
        }
    }

    private data class Source(val data: File, val metadata: JSONObject, val version: String?)

    private fun source(paths: Paths, id: String): Source {
        check(SnapshotFormat.id.matches(id)) { "无法识别快照编号" }
        val current = current(paths)
        val folder = File(paths.backups, id)
        check(SnapshotFormat.directory(folder) && SnapshotFormat.regular(File(folder, "complete"))) { "快照未完成" }
        val independent = File(folder, SnapshotFormat.INDEPENDENT)
        val installed = File(folder, SnapshotFormat.INSTALLED)
        val baseOnly = SnapshotFormat.absent(installed)
        check(baseOnly != SnapshotFormat.absent(independent)) { "快照类型不明确，已保留原数据" }
        val metadata = SnapshotFormat.json(if (baseOnly) independent else installed)
        SnapshotFormat.match(metadata, current)
        val version = checkTarget(paths, metadata)
        check(baseOnly == (version == null)) { "快照类型和清单不一致" }
        SnapshotFormat.checkUpdate(paths.state, id, baseOnly)
        val data = File(folder, "userdata")
        requireData(data)
        return Source(data, metadata, version)
    }

    /** 返回 DSH 版本表示还需按原规则启动验收。独立 HOME 不写入任何 DSH 安装标记。 */
    suspend fun restore(paths: Paths): String? {
        val prior = restorePhase(paths)
        check(prior == null || prior == "verified") { "上次恢复尚未处理，已保留原数据" }
        // 调用方已持有独占租约。中断的备份不能顶替用户上次成功创建的快照。
        SnapshotFormat.settlePointer(paths.state)
        val id = SnapshotFormat.stateText(paths.state, "last-snapshot") ?: error("没有可恢复快照")
        val selected = source(paths, id)
        requireData(paths.data)
        val token = java.util.UUID.randomUUID().toString()
        val journal = JSONObject().put("snapshot", id).put("token", token)
            .put("baseOnly", selected.version == null).put("phase", "prepared").put("separateStage", true)
        // 首次保留原路径。后续恢复也保留被换下的完整目录，不合并、不删除上一份副本。
        if (prior != null) journal.put("separatePrevious", true)
        check(SnapshotFormat.absent(retained(paths, journal))) { "恢复保留目录已存在，已停止操作" }
        val stage = staging(paths, journal)
        check(stage.mkdir()) { "已有中断的恢复副本，已保留数据" }
        var publishing = false
        try {
            copy(selected.data, stage, paths.base)
            val marker = File(stage, ".tanuki-restore-token")
            check(SnapshotFormat.absent(marker) || SnapshotFormat.regular(marker)) { "恢复标记路径异常" }
            marker.writeText(token)
            currentCoroutineContext().ensureActive()
            publishing = true
            commit(paths, SnapshotFormat.JOURNAL, journal.toString())
            finish(paths, journal, selected)
            return selected.version
        } finally {
            if (!publishing) RuntimeManager.deleteTree(stage)
        }
    }

    // 旧事务的暂存名固定。新事务使用新目录，即使复制时被强制退出也不会覆盖上一份暂存。
    private fun staging(paths: Paths, journal: JSONObject): File {
        val suffix = if (journal.optBoolean("separateStage")) "-" + journal.getString("token") else ""
        return File(paths.base, "userdata.restore" + suffix)
    }

    private fun retained(paths: Paths, journal: JSONObject): File {
        val suffix = if (journal.optBoolean("separatePrevious")) "-" + journal.getString("token") else ""
        return File(paths.base, SnapshotFormat.RETAINED + suffix)
    }

    /** 冷启动只续接原日志明确锁定的快照，不跟随“最近快照”指针，也不重放聊天或项目操作。 */
    fun recoverPreparedRestore(paths: Paths): String? {
        val journal = SnapshotFormat.journal(paths.state)?.takeIf { it.opt("phase") == "prepared" } ?: return null
        val selected = source(paths, journal.getString("snapshot"))
        finish(paths, journal, selected)
        return if (selected.version == null) "已完成上次本机数据恢复，服务保持停止"
            else "已完成上次准备好的数据恢复；服务保持停止，等待启动检查"
    }

    private fun finish(paths: Paths, journal: JSONObject, selected: Source) {
        val independent = selected.version == null
        check(independent == journal.optBoolean("baseOnly")) { "恢复日志与快照类型不一致" }
        val stage = staging(paths, journal)
        val previous = retained(paths, journal)
        fun marked(dir: File): Boolean {
            if (!SnapshotFormat.directory(dir)) return false
            val marker = File(dir, ".tanuki-restore-token")
            return !SnapshotFormat.absent(marker) && SnapshotFormat.text(marker, 128) == journal.getString("token")
        }
        if (!marked(paths.data)) {
            check(marked(stage)) { "恢复暂存数据不完整，已保留全部副本" }
            requireData(stage)
            if (SnapshotFormat.absent(previous)) {
                requireData(paths.data)
                Files.move(paths.data.toPath(), previous.toPath())
            } else {
                // 应用初始化会重建空 home、dsh 目录。只有确认新目录仍为空时才允许续接。
                requireData(previous)
                check(SnapshotFormat.directory(paths.data))
                val scaffold = checkNotNull(paths.data.listFiles())
                check(scaffold.all { it.name in setOf("home", "dsh") && SnapshotFormat.directory(it) &&
                    it.list()?.isEmpty() == true }) { "恢复目录冲突，已停止覆盖" }
                scaffold.forEach { check(it.delete()) }
                check(paths.data.delete())
            }
            Files.move(stage.toPath(), paths.data.toPath())
        }
        requireData(paths.data)
        requireData(previous)
        check(marked(paths.data) && SnapshotFormat.absent(stage)) { "无法确认恢复目录，已保留原数据" }
        if (!independent) {
            commit(paths, SnapshotFormat.INSTALLED, selected.metadata.toString())
            paths.deleteState("update-transaction")
            check(SnapshotFormat.stateText(paths.state, "update-transaction") == null)
        }
        val phase = if (independent) "verified" else "switched"
        commit(paths, SnapshotFormat.JOURNAL, journal.put("phase", phase).toString())
    }

    suspend fun copy(source: File, destination: File, allowedLinkRoot: File = source) {
        val coroutine = currentCoroutineContext()
        val from = source.toPath()
        Files.walkFileTree(from, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                coroutine.ensureActive(); Files.createDirectories(destination.toPath().resolve(from.relativize(dir))); return FileVisitResult.CONTINUE
            }
            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                coroutine.ensureActive()
                val to = destination.toPath().resolve(from.relativize(path))
                val payload = L2sStore.payload(path, allowedLinkRoot.toPath())
                if (payload != null) {
                    check(destination.usableSpace > Files.size(payload) + 64L * 1024 * 1024) { "备份空间不足" }
                    // Snapshot the bytes, never an absolute link to a mutable live inode store.
                    Files.copy(payload, to, StandardCopyOption.COPY_ATTRIBUTES)
                } else if (attrs.isSymbolicLink) {
                    val target = Files.readSymbolicLink(path)
                    val resolved = if (target.isAbsolute) target.normalize() else path.parent.resolve(target).normalize()
                    val guestRoots = listOf("/opt/engines", "/opt/node", "/opt/pnpm", "/opt/node-cache", "/workspaces", "/home/tanuki", "/dsh-data", "/tmp", "/dev/shm").map { java.nio.file.Paths.get(it) }
                    require(resolved.startsWith(allowedLinkRoot.toPath()) || (target.isAbsolute && guestRoots.any { resolved.startsWith(it) })) { "备份拒绝指向应用目录或已知客体映射之外的链接" }
                    Files.createSymbolicLink(to, target)
                } else if (attrs.isRegularFile) {
                    check(destination.usableSpace > attrs.size() + 64L * 1024 * 1024) { "备份空间不足" }
                    Files.copy(path, to, StandardCopyOption.COPY_ATTRIBUTES)
                } else error("备份不支持设备或 socket 文件: ${path.fileName}")
                return FileVisitResult.CONTINUE
            }
        })
    }
}
