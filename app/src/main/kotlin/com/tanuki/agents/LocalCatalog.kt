package com.tanuki.agents

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** 地址、命令、参数、技能正文只存于宿主密文。列表和普通会话帧只投影可显示的元数据。 */
internal class LocalEntry private constructor(
    val name: String,
    val agents: Set<String>,
    val enabled: Boolean,
    val server: String?,
    val description: String?,
    val body: String?,
) {
    val skill get() = server == null
    val http get() = server != null && JSONObject(server).getString("transport") == "streamable-http"

    fun visibleTo(program: AgentProgram) = enabled && program.name in agents

    fun summary(): Map<String, Any> = buildMap {
        put("name",name)
        put("enabled",enabled)
        put("agents",agents.sorted())
        if (server != null) put("http", http)
        if (description != null) put("description", description)
    }

    fun encode() = JSONObject().put("name",name).put("enabled",enabled).put("agents", JSONArray(agents.toList()))
        .put("server",server).put("description",description).put("body",body)

    fun change(args: Map<*, *>): LocalEntry {
        val next = if (args["op"] == "access") programs(args["agents"]) else agents
        val on = when (args["op"]) {
            "access" -> enabled && next.isNotEmpty()
            "enabled" -> args["enabled"] as Boolean
            else -> error("无效设置")
        }
        require(!on || next.isNotEmpty())
        return LocalEntry(name,next,on,server,description,body)
    }

    companion object {
        private val validName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        private val commandName = Regex("[A-Za-z0-9_+/.-]{1,2048}")
        private fun name(value: String) = value.also {
            require(validName.matches(it) && it.lowercase() !in setOf("constructor","prototype","__proto__"))
        }

        private fun programs(values: Any?): Set<String> {
            val list = values as List<*>
            val supported = DeviceToolPolicy.supported.map { it.name }.toSet()
            require(list.size <= supported.size)
            return list.map { (it as String).also { id -> require(id in supported) } }.toSet()
        }

        private fun text(raw: Any?, limit: Int) = (raw as String).also {
            require(it.isNotBlank() && '\u0000' !in it && it.toByteArray().size <= limit)
        }

        private fun config(input: Map<*, *>): String {
            val http = input["http"] as Boolean
            return if (http) {
                val address = text(input["url"],2048)
                val uri = URI(address)
                require(!uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawQuery == null &&
                    uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535))
                require(uri.scheme.equals("https",true) || uri.scheme.equals("http",true) &&
                    uri.host.lowercase() in setOf("localhost","127.0.0.1","[::1]","::1"))
                JSONObject().put("transport","streamable-http").put("url",address).toString()
            } else {
                val cmd = text(input["command"],2048)
                require(commandName.matches(cmd) && cmd.split('/').none { it == ".." })
                val arguments = input["args"] as List<*>
                require(arguments.size <= 64)
                val strings = arguments.map { text(it,4096) }
                require(strings.sumOf { it.toByteArray().size } <= 32768)
                JSONObject().put("transport","stdio").put("command",cmd).put("args",JSONArray(strings)).toString()
            }
        }

        fun create(skill: Boolean, args: Map<*, *>): LocalEntry {
            val id = name(args["name"] as String)
            val allowed = programs(args["agents"])
            val enabled = allowed.isNotEmpty()
            if (!skill) return LocalEntry(id,allowed,enabled,config(args),null,null)
            val description = text(args["description"],1024)
            require(description.length <= 256 && description.none { it.isISOControl() })
            return LocalEntry(id,allowed,enabled,null,description,text(args["body"],16384))
        }

        fun decode(row: JSONObject): LocalEntry {
            val allowed = row.getJSONArray("agents")
            val args = mutableMapOf<String,Any>("name" to row.getString("name"),
                "agents" to List(allowed.length()) { allowed.getString(it) })
            if (row.has("server")) {
                val s = JSONObject(row.getString("server"))
                when (s.getString("transport")) {
                    "streamable-http" -> { args["http"] = true; args["url"] = s.getString("url") }
                    "stdio" -> {
                        args["http"] = false
                        args["command"] = s.getString("command")
                        val fields = s.getJSONArray("args")
                        args["args"] = List(fields.length()) { fields.getString(it) }
                    }
                    else -> error("无效连接方式")
                }
            } else {
                args["body"] = row.getString("body")
                args["description"] = row.getString("description")
            }
            return create(!row.has("server"),args).change(mapOf("op" to "enabled","enabled" to row.getBoolean("enabled")))
        }
    }
}

/** 仅限设置页手动检测。使用已保存的传输方式，不能影响服务启用、分配或调用授权。 */
internal enum class LocalProbeAccess {
    BLOCKED, SELECTION, HTTP_ONLY, READY;

    val httpReady get() = this == HTTP_ONLY || this == READY

    fun permits(entry: LocalEntry) = !entry.skill && (this == READY || this == HTTP_ONLY && entry.http)
}

internal class LocalLibrary(val revision: Long, val rows: List<LocalEntry>) {
    fun find(skill: Boolean, name: String) = rows.singleOrNull { it.skill == skill && it.name == name }
    fun visible(program: AgentProgram, skill: Boolean) = rows.filter { it.skill == skill && it.visibleTo(program) }
    fun view(access: LocalProbeAccess) = mapOf(
        "revision" to revision, "ready" to (access == LocalProbeAccess.READY),
        "httpReady" to access.httpReady,
        "probeIssue" to "selection".takeIf { access == LocalProbeAccess.SELECTION },
        "agents" to DeviceToolPolicy.supported.map { mapOf("program" to it.name,"title" to it.title) },
        "servers" to rows.filterNot { it.skill }.map { it.summary() },
        "skills" to rows.filter { it.skill }.map { it.summary() },
    )
    fun check(args: Map<*, *>) {
        require((args["revision"] as? Number)?.toLong() == revision) { "设置已变化，请刷新" }
    }
}

/** 仅在后台读写。先写入原子密文，再替换内存快照，旧授权不会被过期表单重新打开。 */
internal class LocalCatalog(private val vault: SecretVault) {
    @Volatile private var loaded: LocalLibrary? = null
    val current get() = loaded

    @Synchronized fun read(): LocalLibrary {
        loaded?.let { return it }
        val value = vault.get(KEY)
        val library = if (value == null) LocalLibrary(0, emptyList()) else {
            val state = JSONObject(value)
            val entries = state.getJSONArray("entries")
            require(entries.length() <= 96)
            LocalLibrary(state.getLong("revision"),List(entries.length()) { LocalEntry.decode(entries.getJSONObject(it)) })
        }
        loaded = library
        return library
    }

    @Synchronized fun mutate(skill: Boolean, args: Map<*, *>) {
        val original = read()
        original.check(args)
        val name = args["name"] as String
        val rows = original.rows.toMutableList()
        val existing = original.find(skill,name)
        when (args["op"]) {
            "create" -> {
                require(rows.size < 96 && rows.none { it.skill == skill && it.name.equals(name,true) })
                rows.add(LocalEntry.create(skill,args))
            }
            "remove" -> check(rows.remove(requireNotNull(existing)))
            "access", "enabled" -> {
                val row = requireNotNull(existing)
                rows[rows.indexOf(row)] = row.change(args)
            }
            else -> error("无效操作")
        }
        val library = LocalLibrary(Math.addExact(original.revision,1), rows.toList())
        val entries = JSONArray()
        rows.forEach { entries.put(it.encode()) }
        val value = JSONObject().put("revision",library.revision).put("entries",entries).toString()
        require(value.toByteArray().size <= 768 * 1024)
        vault.put(KEY,value)
        loaded = library
    }
    private companion object { const val KEY = "local-extensions-v1" }
}
