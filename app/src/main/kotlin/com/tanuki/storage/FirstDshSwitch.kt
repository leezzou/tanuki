package com.tanuki.storage

import com.tanuki.runtime.DshVersions
import com.tanuki.runtime.Paths
import com.tanuki.runtime.RuntimeChanges
import com.tanuki.storage.SnapshotFormat.UPDATE
import java.io.File
import java.nio.file.Files
import org.json.JSONObject

/** 启动时只消费确认未切换的记录。已切换或旧版无法确认的意图交由原启动验收和快照恢复。 */
internal object FirstDshSwitch {
    enum class Result { NONE, STAGING, FIRST_INSTALL, SWITCHING }

    private const val UNKNOWN = "无法确认上次 DSH 更新进度，已保留数据和版本切换记录"
    private data class Journal(val raw: String, val candidate: String, val kind: Result)

    private fun parse(raw: String): Journal {
        val record = try { JSONObject(raw) } catch (_: Exception) { error(UNKNOWN) }
        val candidate = record.opt("candidate") as? String
        // 只接受安装器实际写出的紧凑格式。Android 的宽松解析器还会吞掉重复键和尾随内容。
        check(record.toString() == raw && candidate != null && candidate.length <= 128 &&
            candidate.matches(DshVersions.VERSION)) { UNKNOWN }
        val kind = when (record.opt("phase") as? String) {
            "staging" -> {
                check(record.length() == 2) { UNKNOWN }
                Result.STAGING
            }
            "switching" -> when {
                record.has("firstInstall") -> {
                    check(record.length() == 3 && record.opt("firstInstall") == true) { UNKNOWN }
                    Result.FIRST_INSTALL
                }
                record.has("snapshot") -> {
                    val snapshot = record.opt("snapshot") as? String
                    check(record.length() == 3 && snapshot != null && SnapshotFormat.id.matches(snapshot)) { UNKNOWN }
                    Result.SWITCHING
                }
                else -> {
                    // 历史版本没有首装标记，缺少快照不能作为自动撤销的证据。
                    check(record.length() == 2) { UNKNOWN }
                    Result.SWITCHING
                }
            }
            else -> error(UNKNOWN)
        }
        return Journal(raw, candidate, kind)
    }

    /** 数据恢复可能依赖更新日志中的快照号，在读取恢复来源前先确认已提交的版本。 */
    fun settleInterrupted(paths: Paths, changes: RuntimeChanges) = settleInterrupted(paths.state, changes)

    internal fun settleInterrupted(state: File, changes: RuntimeChanges) {
        settled(state, changes)
    }

    private fun settled(state: File, changes: RuntimeChanges): Journal? {
        check(SnapshotFormat.directory(state)) { UNKNOWN }
        fun read() = SnapshotFormat.stateText(state, UPDATE)?.let(::parse)
        if (!SnapshotFormat.interrupted(state, UPDATE)) return read()
        return changes.commit {
            changes.requireReady()
            // 先认旧版 .bak，再核对主记录。只有 .new 时只隔离，不从它推断任何安装意图。
            SnapshotFormat.settleUpdate(state) { parse(it) }
            read()
        }
    }

    fun recoverAtStartup(paths: Paths, changes: RuntimeChanges): Result =
        recoverAtStartup(paths.state, paths.engines, paths.dshData, changes)

    internal fun recoverAtStartup(state: File, engines: File, dshData: File, changes: RuntimeChanges): Result {
        val journal = settled(state, changes) ?: return Result.NONE
        if (journal.kind == Result.SWITCHING) return Result.SWITCHING
        // 已提交的清单（包括旧版 AtomicFile 备份）继续走原有启动检查和快照恢复。
        fun committed() = !SnapshotFormat.absent(File(state, SnapshotFormat.INSTALLED)) ||
            !SnapshotFormat.absent(File(state, SnapshotFormat.INSTALLED + ".bak"))
        if (journal.kind == Result.FIRST_INSTALL && committed()) return Result.SWITCHING
        return changes.commit {
            changes.requireReady()
            check(SnapshotFormat.stateText(state, UPDATE) == journal.raw) { UNKNOWN }
            val restore = SnapshotFormat.journal(state)
            if (journal.kind == Result.STAGING) {
                check(restore == null || restore.opt("phase") == "verified") { UNKNOWN }
            } else {
                if (committed()) return@commit Result.SWITCHING
                check(DshVersions.isInstalled(engines, journal.candidate)) { UNKNOWN }
                val data = checkNotNull(dshData.parentFile)
                check(SnapshotFormat.directory(data) && SnapshotFormat.directory(File(data, "home")) &&
                    SnapshotFormat.directory(dshData) && dshData.list()?.isEmpty() == true) { UNKNOWN }
                // 之前已经验收的独立 HOME 可以保留，未完成或属于旧 DSH 的恢复不能当作首次安装。
                val marker = File(data, ".tanuki-restore-token")
                check(if (restore == null) SnapshotFormat.absent(marker) else
                    restore.opt("phase") == "verified" && restore.opt("baseOnly") == true &&
                        SnapshotFormat.text(marker, 128) == restore.opt("token")) { UNKNOWN }

                // 先隔离未提交清单，最后才消费意图。中途退出仍能据同一日志重试。
                SnapshotFormat.isolateFirstInstall(state)
                check(SnapshotFormat.stateText(state, SnapshotFormat.INSTALLED) == null) { UNKNOWN }
            }
            check(SnapshotFormat.stateText(state, UPDATE) == journal.raw) { UNKNOWN }
            Files.delete(File(state, UPDATE).toPath())
            journal.kind
        }
    }
}
