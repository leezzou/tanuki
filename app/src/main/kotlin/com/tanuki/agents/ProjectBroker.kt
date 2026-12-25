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
private object ProjectFiles {
    init { System.loadLibrary("douya-project") }
    external fun base(absolute: ByteArray): Int
    external fun child(parent: Int, name: ByteArray, file: Boolean): Int
    external fun matches(parent: Int, name: ByteArray, fd: Int): Boolean
    external fun absent(parent: Int, name: ByteArray): Boolean
    external fun stamp(fd: Int): LongArray?
    external fun read(fd: Int): ByteArray?
    external fun list(fd: Int): ByteArray?
    external fun stage(base: Int, scratch: ByteArray, data: ByteArray): Int
    external fun publish(base: Int, scratch: ByteArray, parent: Int, name: ByteArray, draft: Int): Boolean
    external fun discard(base: Int, scratch: ByteArray, draft: Int)
    external fun release(fd: Int)
}

private fun refused(code: String) = JSONObject().put("ok", false)
    .put("error", JSONObject().put("code", code))

/** 项目选择来自本机。授权时固定整个目录链，拒绝链接、目标变更和跨目录替换。 */
private class ProjectLease(val request: ProjectRequest) : Closeable {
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
            val file = request.method == "read" && index == segments.lastIndex
            val fd = ProjectFiles.child(current, name, file)
            if (fd < 0) return null
            chain.add(Pin(current, name, fd))
        }
        if (request.method == "create" && !ProjectFiles.absent(current, leaf)) return null
        if (request.method != "read") return request
        val before = ProjectFiles.stamp(current) ?: return null
        version = before
        return request.copy(bytes = before.first().toInt())
    }

    private fun unchanged(): Boolean = chain.all { ProjectFiles.matches(it.parent, it.name, it.fd) } &&
        (version?.let { it.contentEquals(ProjectFiles.stamp(current)) } ?: true)

    fun perform(valid: () -> Boolean, changed: () -> Unit): JSONObject {
        if (!valid()) return refused("tool_disabled")
        if (!unchanged()) return refused("project_changed")
        val result = JSONObject().put("project", request.project).put("path", request.path)
        when (request.method) {
            "read" -> {
                val bytes = ProjectFiles.read(current) ?: return refused("project_changed")
                val text = bytes.toString(Charsets.UTF_8)
                if (!text.toByteArray().contentEquals(bytes) || !ProjectRules.textAllowed(text))
                    return refused("unsupported_text")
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
                val draft = ProjectFiles.stage(parent, name, checkNotNull(request.text).toByteArray())
                if (draft < 0) return refused("create_unavailable")
                try {
                    if (!valid()) return refused("tool_disabled")
                    if (!unchanged()) return refused("project_changed")
                    if (!ProjectFiles.publish(parent, name, current, leaf, draft)) return refused("create_failed")
                    changed()
                    if (!ProjectFiles.matches(current, leaf, draft)) return refused("project_changed")
                } finally {
                    ProjectFiles.discard(parent, name, draft)
                }
                result.put("created", true).put("bytes", request.bytes)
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
                    lease.perform(::valid, changed)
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
