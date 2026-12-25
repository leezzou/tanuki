package com.tanuki.agents

import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 仅在宿主加载，所有描述符均为当前进程所有，均不传入 CLI。 */
internal object ProjectFiles {
    init { System.loadLibrary("douya-project") }
    external fun base(absolute: ByteArray): Int
    external fun child(parent: Int, name: ByteArray, file: Boolean): Int
    external fun matches(parent: Int, name: ByteArray, fd: Int): Boolean
    external fun absent(parent: Int, name: ByteArray): Boolean
    external fun stamp(fd: Int): LongArray?
    external fun identity(fd: Int): LongArray?
    external fun read(fd: Int): ByteArray?
    external fun list(fd: Int): ByteArray?
    // 仅供本机用户导入自定义脚本，工具调用不走这两个接口。
    external fun userScriptList(parent: Int): ByteArray?
    external fun userScriptRead(parent: Int, name: ByteArray): ByteArray?
    external fun stage(base: Int, scratch: ByteArray, data: ByteArray): Int
    external fun receipt(base: Int, scratch: ByteArray, encrypted: ByteArray): Int
    external fun finishReceipt(base: Int, scratch: ByteArray, receipt: Int)
    external fun candidates(base: Int): ByteArray?
    external fun residual(base: Int, scratch: ByteArray, receipt: Boolean): Int
    external fun residualMatches(base: Int, scratch: ByteArray, receipt: Boolean, fd: Int): Boolean
    external fun publish(base: Int, scratch: ByteArray, parent: Int, name: ByteArray, draft: Int): Int
    external fun prepareEdit(base: Int, scratch: ByteArray, draft: Int, original: Int): Boolean
    external fun exchange(base: Int, scratch: ByteArray, parent: Int, name: ByteArray, draft: Int,
                          original: Int, stamp: LongArray, before: ByteArray, after: ByteArray): Int
    external fun retire(base: Int, scratch: ByteArray, original: Int, before: ByteArray): Boolean
    external fun discard(base: Int, scratch: ByteArray, draft: Int)
    external fun release(fd: Int)
}

private fun refused(code: String) = JSONObject().put("ok", false)
    .put("error", JSONObject().put("code", code))

/** 只调用一次发布。目标可能已存在时刷新用量，既不重试，也不将错误详情或文件内容发给助手。 */
internal fun projectCreateError(publish: () -> Int, changed: () -> Unit, verify: () -> Boolean): String? =
    try {
        val state = publish()
        if (state == 0) "create_failed" else {
            changed()
            if (state == 1 && verify()) null else "create_uncertain"
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: LinkageError) {
        "create_uncertain"
    } catch (_: Exception) {
        "create_uncertain"
    }

/** 项目选择来自本机。授权时固定整个目录链，拒绝链接、目标变更和跨目录替换。 */
internal class ProjectLease(private val request: ProjectRequest) : Closeable {
    private class Pin(val parent: Int, val name: ByteArray, val fd: Int)
    private val chain = mutableListOf<Pin>()
    private val current get() = chain.last().fd
    private val leaf = request.path.substringAfterLast('/').toByteArray()
    private var version: LongArray? = null

    fun open(workspaces: File): ProjectRequest? {
        check(workspaces.name == "workspaces" && workspaces.isAbsolute)
        val base = workspaces.parentFile!!.absolutePath.toByteArray()
        val dir = ProjectFiles.base(base)
        if (dir < 0) return null
        chain.add(Pin(-1, base, dir))
        val path = if (request.path.isEmpty()) emptyList() else request.path.split('/')
        val segments = listOf(workspaces.name, request.project) +
            (if (request.method == "create") path.dropLast(1) else path)
        for ((index, part) in segments.withIndex()) {
            val name = part.toByteArray()
            val file = request.method in setOf("read", "propose_edit") && index == segments.lastIndex
            val fd = ProjectFiles.child(current, name, file)
            if (fd < 0) return null
            chain.add(Pin(current, name, fd))
        }
        if (request.method == "create" && !ProjectFiles.absent(current, leaf)) return null
        if (request.method !in setOf("read", "propose_edit")) return request
        val before = ProjectFiles.stamp(current) ?: return null
        version = before
        return request.copy(bytes = before.first().toInt())
    }

    private fun unchanged(): Boolean = chain.all { ProjectFiles.matches(it.parent, it.name, it.fd) } &&
        (version?.let { it.contentEquals(ProjectFiles.stamp(current)) } ?: true)

    private fun identity(): List<List<Long>>? = chain.map {
        ProjectFiles.identity(it.fd)?.toList() ?: return null
    }

    // 不依赖时间戳或字符串哈希单独判断。目录链、最终文件身份和全部原始字节都必须一致。
    fun matches(original: ProjectRevision): Boolean =
        request.project == original.project && request.path == original.path &&
            version?.toList() == original.stamp && identity() == original.identity &&
            ProjectFiles.read(current)?.contentEquals(original.text.toByteArray()) == true && unchanged()

    /** 仅在宿主独占工作区且收到用户对这份内存草稿的明确确认后调用。 */
    fun applyEdit(original: ProjectRevision, journal: RecoveryJournal, authorize: () -> Boolean): String {
        if (request.method != "propose_edit" || !matches(original)) return "project_changed"
        val data = checkNotNull(request.text).toByteArray()
        val before = original.text.toByteArray()
        val base = chain.first().fd
        val name = ("douya-project-" + java.util.UUID.randomUUID().toString().replace("-", "")).toByteArray()
        val draft = ProjectFiles.stage(base, name, data)
        if (draft < 0) return "edit_unavailable"
        var receipt = -1
        try {
            if (!ProjectFiles.prepareEdit(base, name, draft, current)) return "edit_unavailable"
            val identity = ProjectFiles.identity(draft)?.toList() ?: return "edit_unavailable"
            val encrypted = journal.seal(name.toString(Charsets.UTF_8),original,identity,data)
            receipt = ProjectFiles.receipt(base,name,encrypted)
            if (receipt < 0) return "edit_unavailable"
            if (!matches(original)) return "project_changed"
            // 刷盘可能耗时。等私有暂存已就绪才消费这次用户确认并复核全部审批条件。
            if (!authorize()) return "draft_expired"
            return when (ProjectFiles.exchange(base, name, chain.last().parent, leaf, draft, current,
                checkNotNull(version), before, data)) {
                1 -> if (chain.dropLast(1).all { ProjectFiles.matches(it.parent, it.name, it.fd) } &&
                    ProjectFiles.matches(chain.last().parent, leaf, draft) &&
                    ProjectFiles.retire(base,name,current,before)) "applied" else "edit_uncertain"
                2 -> "project_changed"
                3 -> "edit_uncertain"
                else -> "edit_unavailable"
            }
        } finally {
            // 交换后私有目录项已是另一 inode。清理函数绝不会按临时文件名盲删。
            ProjectFiles.discard(base, name, draft)
            if (receipt >= 0) ProjectFiles.finishReceipt(base,name,receipt)
        }
    }

    fun perform(valid: () -> Boolean, changed: () -> Unit,
                record: ((ProjectRevision) -> String?)?): JSONObject {
        if (!valid()) return refused("tool_disabled")
        if (!unchanged()) return refused("project_changed")
        val result = JSONObject().put("project", request.project).put("path", request.path)
        when (request.method) {
            "read" -> {
                val bytes = ProjectFiles.read(current) ?: return refused("project_changed")
                val text = bytes.toString(Charsets.UTF_8)
                if (!text.toByteArray().contentEquals(bytes) || !ProjectRules.textAllowed(text))
                    return refused("unsupported_text")
                if (record != null) {
                    val revision = ProjectRevision(request.project, request.path, text, checkNotNull(version).toList(),
                        identity() ?: return refused("project_changed"))
                    if (!valid() || !unchanged()) return refused("project_changed")
                    result.put("version", record(revision) ?: return refused("tool_disabled"))
                }
                result.put("text", text).put("bytes", bytes.size)
            }
            "list" -> {
                val input = ProjectFiles.list(current) ?: return refused("project_unavailable")
                val entries = JSONArray()
                // 第一个字节为截断标志，之后为类型、原始 UTF-8 名与 NUL 结束符。
                var start = 1
                for (index in 1 until input.size) {
                    if (input[index] != 0.toByte()) continue
                    val name = String(input, start + 1, index - start - 1, Charsets.UTF_8)
                    if (ProjectRules.visible(name)) {
                        entries.put(JSONObject().put("name", name).put("directory", input[start] == 1.toByte()))
                    }
                    start = index + 1
                }
                result.put("entries", entries).put("truncated", input[0] != 0.toByte())
            }
            "create" -> {
                // 创建过程不让目标路径指向半写文件，且不存在删除或替换已有条目的回退分支。
                val parent = chain.first().fd
                val name = ("douya-project-" + java.util.UUID.randomUUID().toString().replace("-", "")).toByteArray()
                val data = checkNotNull(request.text).toByteArray()
                val draft = ProjectFiles.stage(parent, name, data)
                if (draft < 0) return refused("create_unavailable")
                try {
                    if (!valid()) return refused("tool_disabled")
                    if (!unchanged()) return refused("project_changed")
                    val issue = projectCreateError({
                        ProjectFiles.publish(parent, name, current, leaf, draft)
                    }, changed) {
                        // 仅核对自己刚发布且仍被固定的新文件，不能再按名称读取替换后的目标。
                        valid() && unchanged() && ProjectFiles.matches(current, leaf, draft) &&
                            ProjectFiles.read(draft)?.contentEquals(data) == true &&
                            ProjectFiles.matches(current, leaf, draft) && unchanged() && valid()
                    }
                    if (issue != null) return refused(issue)
                    result.put("created", true).put("bytes", request.bytes)
                    return JSONObject().put("ok", true).put("result", result)
                } finally {
                    ProjectFiles.discard(parent, name, draft)
                }
            }
            else -> return refused("invalid_project_request")
        }
        if (!valid()) return refused("tool_disabled")
        if (!unchanged()) return refused("project_changed")
        return JSONObject().put("ok", true).put("result", result)
    }

    override fun close() {
        for (pin in chain.asReversed()) ProjectFiles.release(pin.fd)
        chain.clear()
    }
}

/** 用户考虑审批期间不持有环境锁。提交时重新检查授权、容量和目录身份。 */
internal class ProjectBroker(
    private val workspaces: () -> File,
    private val mutation: Mutex,
    private val local: () -> Boolean,
    private val reserve: suspend (Int) -> Boolean,
    private val changed: () -> Unit,
    private val record: ((ProjectRevision) -> String?)? = null,
) {
    constructor(
        workspaces: File, mutation: Mutex, local: () -> Boolean,
        reserve: suspend (Int) -> Boolean, changed: () -> Unit,
    ) : this({ workspaces }, mutation, local, reserve, changed)

    suspend fun invoke(
        name: String,
        method: String,
        params: JSONObject,
        project: String,
        active: () -> Boolean,
        approve: suspend (ProjectRequest) -> Boolean,
    ): JSONObject = withContext(Dispatchers.IO) {
        val job = coroutineContext.job
        fun valid() = job.isActive && local() && active()
        try {
            if (!valid()) return@withContext refused("tool_disabled")
            val request = ProjectRules.parse(name, method, params, project)
                ?: return@withContext refused("invalid_project_request")
            // 提议修改只能经过 ProjectTools 的当轮读取凭据和内存草稿路径。
            if (request.method == "propose_edit") return@withContext refused("invalid_project_request")
            ProjectLease(request).use { lease ->
                val prompt = mutation.withLock {
                    if (!valid()) return@withContext refused("tool_disabled")
                    lease.open(workspaces())
                } ?: return@withContext refused("project_unavailable")
                if (!valid()) return@withContext refused("tool_disabled")
                if (!approve(prompt)) return@withContext refused("permission_denied")
                mutation.withLock {
                    if (!valid()) return@withContext refused("tool_disabled")
                    if (request.method == "create" && !reserve(request.bytes))
                        return@withContext refused("insufficient_storage")
                    lease.perform(::valid, changed, record)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: LinkageError) {
            refused("project_unavailable")
        } catch (_: Exception) {
            refused("project_unavailable")
        }
    }
}
