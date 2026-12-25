package com.tanuki.storage

import com.tanuki.runtime.DshVersions
import com.tanuki.runtime.RuntimeCatalog
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import org.json.JSONObject

/** 独立快照使用自己的清单。旧版空对象也可能源于安装清单读取失败，不能推断为未安装 DSH。 */
internal object SnapshotFormat {
    const val BASE = "base-only-v1"
    const val INSTALLED = "installed.json"
    const val INDEPENDENT = "base.json"
    const val JOURNAL = "restore-transaction"
    const val UPDATE = "update-transaction"
    const val RETAINED = "userdata.before-restore"
    val id = Regex("snapshot-[0-9]{1,32}")

    fun absent(file: File) = Files.notExists(file.toPath(), NOFOLLOW_LINKS)
    fun directory(file: File) = Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)
    fun regular(file: File) = Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)
    fun text(file: File, limit: Long = 65536): String {
        check(regular(file) && file.length() in 1..limit) { "快照或组件记录缺失、损坏或被重定向" }
        return file.readText()
    }

    private fun parse(raw: String): JSONObject = try { JSONObject(raw) } catch (_: Exception) {
        error("无法识别快照或恢复记录，已保留原数据")
    }
    fun json(file: File): JSONObject = parse(text(file))

    // AtomicFile.openRead 可能删除并发写入的 .new 文件。会话只读已经提交的记录，遇到中间态拒绝启动。
    fun stateText(state: File, name: String): String? {
        check(directory(state) && absent(File(state, "$name.new")) && absent(File(state, "$name.bak"))) {
            "环境记录尚未提交，请稍后重试"
        }
        val file = File(state, name)
        return if (absent(file)) null else text(file)
    }
    fun stateJson(state: File, name: String) = stateText(state, name)?.let(::parse)

    fun base(ubuntu: File, node: File): JSONObject {
        check(directory(ubuntu) && directory(node) && directory(File(node, "bin")) && regular(File(node, "bin/node"))) {
            "请先准备完整的 Ubuntu 和 Node.js"
        }
        val system = checkNotNull(RuntimeCatalog.ubuntuFromMarker(text(File(ubuntu, ".base-verified"), 256))) {
            "无法确认 Ubuntu 版本"
        }
        val version = text(File(node, ".component-version"), 64).trim()
        val program = checkNotNull(RuntimeCatalog.node.singleOrNull { it.version == version }) { "无法确认 Node.js 版本" }
        return JSONObject().put("format", BASE).put("ubuntu", system.version).put("ubuntuSha256", system.sha256)
            .put("node", program.version).put("nodeSha256", program.sha256)
    }

    fun version(metadata: JSONObject): String? {
        check(listOf("node", "ubuntu").all { (metadata.opt(it) as? String)?.isNotBlank() == true }) {
            "快照缺少组件版本，无法安全恢复"
        }
        if (metadata.opt("format") == BASE) {
            check(!metadata.has("dsh") && !metadata.has("ready") &&
                listOf("ubuntuSha256", "nodeSha256").all { (metadata.opt(it) as? String)?.length == 64 }) {
                "独立快照记录不完整"
            }
            return null
        }
        val version = metadata.opt("dsh") as? String
        check(!metadata.has("format") && metadata.opt("ready") == true && version != null &&
            version.length <= 128 && version.matches(DshVersions.VERSION)) { "无法核对 DSH 安装清单" }
        return version
    }

    fun match(backup: JSONObject, current: JSONObject) {
        val independent = version(backup) == null
        check(independent == (version(current) == null)) { "快照与当前 DSH 安装状态不符，已保留原数据" }
        for (key in listOf("ubuntu", "node")) {
            check(backup.opt(key) == current.opt(key) &&
                (!independent || backup.opt(key + "Sha256") == current.opt(key + "Sha256"))) {
                "快照的 Ubuntu 或 Node.js 版本不匹配，已保留原数据"
            }
        }
    }

    fun checkUpdate(state: File, selected: String, baseOnly: Boolean) {
        val update = stateJson(state, UPDATE) ?: return
        check(!baseOnly && update.opt("phase") == "switching" && update.opt("snapshot") == selected) {
            "存在未完成的版本切换，不能用其他快照覆盖"
        }
    }

    fun interrupted(state: File, name: String) =
        !absent(File(state, "$name.new")) || !absent(File(state, "$name.bak"))

    /**
     * 只在恢复者独占文件系统时调用。旧版 AtomicFile 的 .bak 才是上次提交，
     * 新版的 .new 从未提交，不能因为内容完整就用它选择主目录或快照。
     */
    private fun settle(
        state: File, name: String, initial: () -> Unit, keepUncommittedMain: Boolean = false,
        validate: (String) -> Unit
    ) {
        if (!interrupted(state, name)) return
        val target = File(state, name)
        val backup = File(state, "$name.bak")
        val pending = File(state, "$name.new")
        check(directory(state) && listOf(target, backup, pending).all { absent(it) || regular(it) }) {
            "恢复记录路径异常，已保留原数据"
        }
        val committed = if (absent(backup)) target else backup
        if (absent(committed)) initial() else validate(text(committed))
        // 保存未提交的写入供离线排查，不接触相关用户目录或其他备份。
        fun isolate(file: File) {
            if (absent(file)) return
            val orphan = File(state, "$name.uncommitted-" + java.util.UUID.randomUUID())
            check(absent(orphan))
            Files.move(file.toPath(), orphan.toPath(), ATOMIC_MOVE)
        }
        if (committed == backup) {
            // 更新意图可能已写完但还未提交。先隔离它，此处退出仍有 .bak 可以续接。
            if (keepUncommittedMain) isolate(target)
            Files.move(backup.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
        isolate(pending)
        check(!interrupted(state, name))
    }

    fun settleUpdate(state: File, validate: (String) -> Unit) =
        settle(state, UPDATE, {}, keepUncommittedMain = true, validate = validate)

    fun settleJournal(state: File, initial: () -> Unit) =
        settle(state, JOURNAL, initial) { checkJournal(parse(it)) }

    fun settlePointer(state: File) = settle(state, "last-snapshot", {}) {
        check(id.matches(it)) { "上次快照标识异常，已停止恢复" }
    }

    fun settleInstalled(state: File) =
        settle(state, INSTALLED, { error("无法确认原安装清单，已保留数据") }) {
            checkNotNull(version(parse(it))) { "无法确认原安装清单，已保留数据" }
        }

    /** 仅用于独占、已核实的首次切换。绝不提交 .new，也不替换旧版已提交清单。 */
    fun isolateFirstInstall(state: File) =
        settle(state, INSTALLED, {}) { error("发现已提交的安装清单，已保留切换记录") }

    fun journal(state: File): JSONObject? {
        val journal = stateJson(state, JOURNAL)
        if (journal == null) {
            check(absent(File(state.parentFile, RETAINED))) { "先前恢复状态不明，已保留全部副本" }
            return null
        }
        return checkJournal(journal)
    }

    private fun checkJournal(journal: JSONObject): JSONObject {
        check(journal.opt("phase") in setOf("prepared", "switched", "verified") &&
            journal.opt("snapshot") is String && id.matches(journal.optString("snapshot")) &&
            journal.opt("token") is String && journal.optString("token").matches(Regex("[a-zA-Z0-9-]{1,96}")) &&
            (!journal.has("baseOnly") || journal.opt("baseOnly") is Boolean) &&
            (!journal.has("separateStage") || journal.opt("separateStage") is Boolean) &&
            (!journal.has("separatePrevious") || journal.opt("separatePrevious") is Boolean)) {
            "无法确认数据恢复进度，已保留全部副本"
        }
        return journal
    }

    /** HOME 中的 CLI 登录可能已随恢复换人。只记录每次恢复的新身份摘要，不把恢复标记写进对话。 */
    fun login(state: File, previous: String): String {
        val record = journal(state) ?: return previous
        check(record.opt("phase") == "verified") { "数据恢复尚未完成，暂不能恢复旧登录" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("douya-cli-home-v1\u0000${record.getString("token")}\u0000$previous".toByteArray())
        return "home-" + digest.joinToString("") { "%02x".format(it) }
    }
}
