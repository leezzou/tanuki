package com.tanuki.chat

import com.tanuki.agents.ProjectRules
import com.tanuki.runtime.SecretVault
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import org.json.JSONObject

internal class CustomScriptFile(val stamp: String, val bytes: ByteArray)

internal interface CustomScriptSource {
    fun projects(): List<String>
    fun list(project: String, path: String): Map<String, Any?>
    fun read(project: String, path: String): CustomScriptFile
}

/** 只接收可审阅的 UTF-8 单文件。解释器由后缀固定，文件名、路径、首行均不作为启动命令。 */
internal class CustomScript(val name: String, content: ByteArray) {
    companion object {
        private val kinds = mapOf("py" to "python", "js" to "cjs", "cjs" to "cjs", "mjs" to "mjs",
            "sh" to "sh", "bash" to "bash")
        fun kind(name: String) = kinds[name.substringAfterLast('.', "").lowercase()]
    }

    val kind = requireNotNull(kind(name))
    val bytes = content.size
    val body: String
    val sha256: String
    val encoded: String

    init {
        require(ProjectRules.visible(name) && bytes in 1..65536)
        body = content.decodeToString(throwOnInvalidSequence = true)
        require(body.isNotBlank())
        var index = 0
        while (index < body.length) {
            val point = Character.codePointAt(body, index)
            require(Character.getType(point) != Character.FORMAT.toInt())
            require(!Character.isISOControl(point) || point == '\n'.code || point == '\t'.code ||
                point == '\r'.code && body.getOrNull(index + 1) == '\n')
            index += Character.charCount(point)
        }
        sha256 = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
        encoded = Base64.getEncoder().encodeToString(content)
    }

    fun summary() = mapOf("name" to name, "kind" to kind, "bytes" to bytes, "sha256" to sha256)
}

/** revision 绑定当前选择，identity 只在替换程序时变化。停用后重新启用原副本可继续原来的对话。 */
internal class CustomProgram(
    val revision: String = "path",
    val identity: String = "",
    val enabled: Boolean = true,
    val script: CustomScript? = null,
) {
    fun accepts(expected: String?, history: String?) = enabled &&
        (expected == null || revision == expected) && (history == null || identity == history) &&
        (expected != null || history != null || identity.isEmpty())

    fun attach(config: JSONObject) {
        check(enabled)
        val copy = script ?: return
        check(!config.has("apiKey"))
        config.put("customScript", JSONObject().put("kind", copy.kind)
            .put("sha256", copy.sha256).put("source", copy.encoded).put("identity", identity))
    }

    fun summary(): Map<String, Any?> = mapOf("revision" to revision, "enabled" to enabled,
        "installed" to (script != null)) + script?.summary().orEmpty()

    fun encode() = JSONObject().put("revision", revision).put("identity", identity).put("enabled", enabled)
        .put("name", script?.name).put("source", script?.encoded).toString()

    companion object {
        fun decode(record: String): CustomProgram {
            val value = JSONObject(record)
            val rev = UUID.fromString(value.getString("revision")).toString()
            val identity = value.getString("identity")
            require(identity.isEmpty() || UUID.fromString(identity).toString() == identity)
            val copy = if (value.has("name") || value.has("source")) {
                require(identity.isNotEmpty())
                CustomScript(value.getString("name"), Base64.getDecoder().decode(value.getString("source")))
            } else null
            return CustomProgram(rev, identity, value.getBoolean("enabled"), copy)
        }
    }
}

/** 每个本机页面仅保留一张短期确认票据。票据只含身份和摘要，确认时重读，不接受界面发回的代码。 */
internal class CustomCli(
    private val vault: SecretVault,
    private val exists: () -> Boolean,
    private val source: CustomScriptSource,
    private val generation: () -> Pair<Long, Long>,
    private val now: () -> Long,
    private val active: () -> Boolean,
) {
    companion object {
        private const val SLOT = "custom-script-v1"
        private val lock = Any()
        val mutations = setOf("enable", "disable", "remove", "import")
    }

    private class Ticket(
        val scope: String, val id: String, val revision: String, val epoch: Pair<Long, Long>, val created: Long,
        val project: String, val path: String, val stamp: String, val digest: String,
    ) {
        val token = UUID.randomUUID().toString()
    }
    private var ticket: Ticket? = null

    fun load(): CustomProgram = synchronized(lock) {
        val value = vault.get(SLOT)
        if (value != null) CustomProgram.decode(value) else {
            check(!exists())
            CustomProgram()
        }
    }

    fun perform(args: Map<*, *>, current: () -> Boolean = { true }): Map<String, Any?> = synchronized(lock) {
        fun allowed() = active() && current()
        fun field(key: String) = requireNotNull(args[key] as? String)
        val op = field("op")
        val scope = field("scope")
        val id = field("id")
        val prior = if (op == "import" || op == "discard") ticket?.takeIf {
            it.token == args["ticket"] && it.scope == scope && it.id == id && it.revision == args["revision"]
        } else null
        // 退回预览和确认都消费对应票据。旧页面迟到的取消不能撤销一次更新的预览。
        if (prior != null || op == "preview") ticket = null
        check(allowed() && scope.isNotBlank())
        if (op == "discard") return@synchronized emptyMap()
        val before = load()
        if (op == "state") return@synchronized before.summary()
        val fields = setOf("op", "id", "scope", "revision")
        val epoch = generation()
        check(before.revision == field("revision"))
        fun read(project: String, path: String): Pair<String, CustomScript> {
            check(ProjectRules.parse("workspace_read", "read", JSONObject().put("path", path), project) != null)
            check(CustomScript.kind(path) != null && project in source.projects())
            val file = source.read(project, path)
            val script = CustomScript(path.substringAfterLast('/'), file.bytes)
            check(allowed() && generation() == epoch)
            return file.stamp to script
        }
        val rev = UUID.randomUUID().toString()
        val replacement = when (op) {
            "projects" -> {
                require(args.keys == fields)
                val rows = source.projects().filter(ProjectRules::visible)
                check(allowed() && generation() == epoch)
                return@synchronized mapOf("projects" to rows)
            }
            "list", "preview" -> {
                require(args.keys == fields + setOf("project", "path"))
                val project = field("project")
                val path = field("path")
                if (op == "list") {
                    require(ProjectRules.parse("workspace_read", "list", JSONObject().put("path", path), project) != null)
                    check(project in source.projects())
                    val rows = source.list(project, path)
                    check(allowed() && generation() == epoch)
                    return@synchronized rows
                }
                val (stamp, script) = read(project, path)
                val issued = Ticket(scope, id, before.revision, epoch, now(), project, path, stamp, script.sha256)
                ticket = issued
                return@synchronized script.summary() + mapOf("body" to script.body, "ticket" to issued.token)
            }
            "import" -> {
                require(args.keys == fields + "ticket")
                val issued = checkNotNull(prior)
                check(issued.epoch == epoch && now() - issued.created in 0..300_000L)
                val (stamp, script) = read(issued.project, issued.path)
                check(stamp == issued.stamp && issued.digest == script.sha256)
                CustomProgram(rev, UUID.randomUUID().toString(), true, script)
            }
            "remove" -> {
                require(args.keys == fields && before.script != null)
                // 保留一个停用标记，绝不能因移除副本自动启动 PATH 里的其他同名程序。
                CustomProgram(rev, UUID.randomUUID().toString(), false)
            }
            "enable", "disable" -> {
                val enable = op == "enable"
                require(args.keys == fields && enable != before.enabled)
                CustomProgram(rev, before.identity, enable, before.script)
            }
            else -> error("操作无效")
        }
        check(allowed() && generation() == epoch)
        ticket = null
        vault.put(SLOT, replacement.encode())
        check(load().revision == rev)
        replacement.summary()
    }
}
