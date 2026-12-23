package com.tanuki.chat

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.tanuki.runtime.RecoveryMode
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.usingPhone
import com.tanuki.runtime.operationActive
import com.tanuki.web.DshTransport
import io.flutter.plugin.common.MethodCall
import java.io.Closeable
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 设置和技能均归当前主机。传给 Flutter 的列表不含 URL、环境变量、参数或凭据。 */
internal class ExtensionManager(
    private val runtime: RuntimeManager,
    private val transport: DshTransport,
    private val remote: Boolean,
) {
    suspend fun handle(call: MethodCall, sessionId: String?): Any? = withContext(Dispatchers.IO) {
        fun canWrite() = remote || runtime.state.value.let {
            it.remote.usingPhone && it.recovery.mode == RecoveryMode.NORMAL && !it.operationActive
        }
        val local = if (!remote && canWrite()) LocalSkillFiles(
            runtime.paths.dshData.toPath(),
            runtime.context.noBackupFilesDir.toPath().resolve("douya-skills")
        ) else null
        val service = HubExtensions(transport::call, local, ::canWrite)
        val args = call.arguments as? Map<*, *> ?: emptyMap<String, Any?>()
        if (call.method == "hubExtSkill") {
            check(!remote && runtime.mutation.tryLock())
            try {
                service.handle(call.method, args, sessionId)
            } finally {
                runtime.mutation.unlock()
            }
        } else service.handle(call.method, args, sessionId)
    }
}

private const val MCP = "mcp-manager"
private fun Map<*, *>.string(key: String) = this[key] as? String ?: error("参数类型不符")
private fun validServerName(name: String) =
    name.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}")) &&
        name.lowercase() !in setOf("constructor", "prototype", "__proto__")

private data class Servers(
    val revision: Long, val writable: Boolean, val entries: JSONObject,
    val user: JSONObject, val base: JSONObject,
) {
    fun own(name: String) = user.has(name) && !base.has(name)

    fun rows() = entries.keys().asSequence().sorted().mapNotNull { name ->
        val entry = entries.optJSONObject(name) ?: return@mapNotNull null
        mapOf(
            "name" to name, "http" to (entry.optString("transport") == "streamable-http"),
            "enabled" to entry.optBoolean("enabled", true), "own" to own(name),
            "editable" to validServerName(name),
        )
    }.toList()
}

internal class HubExtensions(
    private val rpc: suspend (String, JSONObject) -> Any?,
    private val local: LocalSkillFiles?,
    private val canWrite: () -> Boolean,
) {
    suspend fun handle(method: String, args: Map<*, *>, sessionId: String?): Any? = when (method) {
        "hubExtList" -> inventory(sessionId)
        "hubExtServer" -> server(args)
        "hubExtSkill" -> {
            check(canWrite() && local != null)
            val name = args.string("name")
            when (args.string("op")) {
                "create" -> local.add(name, args.string("description"), args.string("body"))
                "remove" -> local.remove(name)
                else -> error("未知技能操作")
            }
            true
        }
        else -> error("未知扩展操作")
    }

    private suspend fun describe(): Servers? {
        val result = rpc("settings/describe", JSONObject()) as JSONObject
        val namespaces = result.getJSONArray("namespaces")
        val view = (0 until namespaces.length()).asSequence().mapNotNull { namespaces.optJSONObject(it) }
            .firstOrNull { it.optString("ns") == MCP } ?: return null
        fun entries(key: String) = view.optJSONObject(key)?.optJSONObject("servers") ?: JSONObject()
        val revision = view.optLong("revision", -1)
        return Servers(revision, result.optBoolean("writable", true) && revision >= 0,
            entries("value"), entries("user"), entries("base"))
    }

    // 未开启 MCP 插件、会话不可用和本地文件异常互不阻断，其错误内容不得带入用户界面。
    private suspend fun <T> available(block: suspend () -> T): T? = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private suspend fun inventory(sessionId: String?): Map<String, Any?> {
        val managed = if (local == null) null else available { local.owned() }
        val servers = available { describe() }
        val skills = if (sessionId.isNullOrBlank()) null else available {
            val request = JSONObject().put("request", JSONObject().put("sessionId", sessionId))
            val list = (rpc("skills/list", request) as JSONObject).getJSONArray("skills")
            (0 until list.length()).mapNotNull { index ->
                val row = list.optJSONObject(index) ?: return@mapNotNull null
                val name = row.optString("name").takeIf(String::isNotBlank) ?: return@mapNotNull null
                mapOf("name" to name, "description" to row.optString("description").take(512))
            }
        }
        return mapOf(
            "servers" to servers?.rows(), "revision" to servers?.revision,
            "writable" to (servers?.writable == true && canWrite()),
            "managed" to managed, "skills" to skills,
        )
    }

    // 提交前重读用户层和基础层，使用主机版本号避免覆盖其他设备的更新。
    private suspend fun server(args: Map<*, *>): Any {
        val name = args.string("name")
        require(validServerName(name))
        val op = args.string("op")
        val servers = checkNotNull(describe())
        check(canWrite() && servers.revision >= 0 && servers.revision == (args["revision"] as? Number)?.toLong())
        val add = op == "create"
        if (add) {
            check(listOf(servers.entries, servers.user, servers.base).none { entries ->
                entries.keys().asSequence().any { it.equals(name, ignoreCase = true) }
            })
        } else check(servers.entries.optJSONObject(name) != null)
        val request = JSONObject().put("name", name)
        if (op == "probe") {
            val probe = rpc("mcpManager/probe", request) as JSONObject
            return mapOf("ok" to probe.getBoolean("ok"), "ms" to probe.optLong("durationMs"),
                "count" to (probe.optJSONArray("toolNames")?.length() ?: 0))
        }
        if (op == "restart") {
            rpc("mcpManager/restart", request)
            return true
        }
        check(servers.writable)
        val path = JSONArray().put("servers").put(name)
        val change = JSONObject().put("op", "set").put("path", path)
        when (op) {
            "create" -> change.put("value", newServer(args))
            "enabled" -> {
                path.put("enabled")
                change.put("value", args["enabled"] as Boolean)
            }
            "remove" -> {
                check(servers.own(name))
                change.put("op", "unset")
            }
            else -> error("未知服务器操作")
        }
        rpc("settings/mutate", JSONObject().put("ns", MCP).put("expectedRevision", servers.revision)
            .put("ops", JSONArray().put(change)))
        return true
    }

    private fun newServer(args: Map<*, *>): JSONObject {
        // 新增后保持停用，只有用户授权开启或检测时主机才会连接或启动该命令。
        val entry = JSONObject().put("enabled", false)
        if (args["http"] == true) {
            val url = args.string("url").trim()
            val uri = URI(url)
            require(url.length <= 2048 && !uri.host.isNullOrEmpty() && uri.userInfo == null &&
                uri.fragment == null && uri.rawQuery == null &&
                (uri.scheme == "https" || (uri.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1", "[::1]"))))
            return entry.put("transport", "streamable-http").put("url", url)
        }
        val command = args.string("command").trim()
        require(command.length in 1..512 && command.none(Char::isISOControl))
        val values = args["args"] as List<*>
        require(values.size <= 64 && values.all { it is String && it.length <= 1024 && it.none(Char::isISOControl) })
        return entry.put("transport", "stdio").put("command", command).put("args", JSONArray(values))
    }
}

/** 每一层的读取都从上层已打开的目录描述符出发，避免检查后被调包为链接。 */
internal class SkillDirectory(val path: Path, private val handle: Closeable? = null) : Closeable {
    override fun close() { handle?.close() }
}

private fun pinSkillDirectory(path: Path): SkillDirectory {
    val fd = Os.open(path.toString(), OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0)
    try {
        check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
        val handle = ParcelFileDescriptor.dup(fd)
        return SkillDirectory(path.fileSystem.getPath("/proc/self/fd/${handle.fd}"), handle)
    } finally {
        Os.close(fd)
    }
}

/** 所有权记录单独放在应用私有目录。仅创建新目录，删除前核对原始内容及全部目录项。 */
internal class LocalSkillFiles(
    private val data: Path,
    private val records: Path,
    private val pin: (Path) -> SkillDirectory = ::pinSkillDirectory,
) {
    private val valid = Regex("[a-z][a-z0-9-]{0,47}")

    private fun directory(path: Path): SkillDirectory {
        check(Files.isDirectory(path, NOFOLLOW_LINKS))
        return pin(path)
    }

    private fun <T> access(create: Boolean, block: (Path, Path) -> T): T? {
        // 只读浏览不会为没有安装过技能的用户创建目录。
        directory(data.parent).use { parent ->
            directory(parent.path.resolve(data.fileName)).use { dsh ->
                val skills = dsh.path.resolve("skills")
                for (dir in listOf(skills, records)) {
                    if (Files.notExists(dir, NOFOLLOW_LINKS)) {
                        if (!create) return null
                        Files.createDirectory(dir)
                    }
                }
                directory(skills).use { root ->
                    directory(records).use { owners -> return block(root.path, owners.path) }
                }
            }
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun bytes(path: Path, limit: Int): ByteArray {
        check(Files.isRegularFile(path, NOFOLLOW_LINKS))
        return Files.newByteChannel(path, READ, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteBuffer.allocate(limit + 1)
            while (buffer.hasRemaining() && input.read(buffer) > 0) Unit
            check(buffer.position() <= limit)
            buffer.array().copyOf(buffer.position())
        }
    }

    private fun matches(dir: Path, record: Path): Boolean {
        val skill = dir.resolve("SKILL.md")
        if (Files.newDirectoryStream(dir).use { it.singleOrNull() } != skill) return false
        return bytes(record, 32).contentEquals(digest(bytes(skill, 65536)))
    }

    fun owned(): List<String> = access(create = false) { skills, owners ->
        Files.newDirectoryStream(owners).use { stream ->
            stream.map { it.fileName.toString() }.filter { name ->
                valid.matches(name) && runCatching {
                    directory(skills.resolve(name)).use { matches(it.path, owners.resolve(name)) }
                }.getOrDefault(false)
            }.sorted()
        }
    }.orEmpty()

    fun add(name: String, description: String, body: String) {
        require(valid.matches(name) && description.isNotBlank() && description.length <= 256 &&
            description.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
            body.isNotBlank() && '\u0000' !in body)
        val content = "---\nname: $name\ndescription: ${JSONObject.quote(description)}\n---\n\n$body\n".toByteArray()
        require(content.size <= 65536)
        access(create = true) { skills, owners ->
            val dir = skills.resolve(name)
            val record = owners.resolve(name)
            check(Files.notExists(record, NOFOLLOW_LINKS))
            Files.createDirectory(dir)
            directory(dir).use { pinned ->
                // 先写登记，再发布技能。失败时不递归清空目录，也不覆盖并发创建的文件。
                Files.write(record, digest(content), WRITE, CREATE_NEW, NOFOLLOW_LINKS)
                try {
                    Files.write(pinned.path.resolve("SKILL.md"), content, WRITE, CREATE_NEW, NOFOLLOW_LINKS)
                } catch (error: Exception) {
                    Files.deleteIfExists(record)
                    throw error
                }
            }
        }
    }

    fun remove(name: String) {
        require(valid.matches(name))
        checkNotNull(access(create = false) { skills, owners ->
            val dir = skills.resolve(name)
            val record = owners.resolve(name)
            directory(dir).use { pinned ->
                check(matches(pinned.path, record))
                Files.delete(pinned.path.resolve("SKILL.md"))
                if (Files.isSameFile(pinned.path, dir)) Files.delete(dir)
            }
            Files.delete(record)
        })
    }
}
