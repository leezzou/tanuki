package com.tanuki.agents

import com.tanuki.chat.AgentFiles
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.AndroidKeystoreVault
import com.tanuki.runtime.BackendMaintenance
import com.tanuki.runtime.LaunchSelectionRequired
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.launchTarget
import com.tanuki.runtime.RuntimeWriterConflict
import com.tanuki.runtime.usingPhone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 列表与手动检测按同一选择判断。只有 HTTP 检测允许在缺 npm 时使用内置 Node。 */
internal fun localProbeAccess(selected: () -> BackendMaintenance): LocalProbeAccess {
    val maintenance = try { selected() } catch (_: LaunchSelectionRequired) {
        return LocalProbeAccess.SELECTION
    }
    return when {
        maintenance.baseReady() -> LocalProbeAccess.READY
        maintenance.clientInstalled && maintenance.canRunNode() -> LocalProbeAccess.HTTP_ONLY
        else -> LocalProbeAccess.BLOCKED
    }
}

/** 本机工具独立于聊天服务。主机选择由调用方与此处共同校验，不接受远端连接转发。 */
internal class LocalExtensions(private val runtime: RuntimeManager, store: com.tanuki.runtime.SecretVault? = null) {
    private val catalog by lazy { LocalCatalog(store ?: AndroidKeystoreVault(AgentFiles(runtime.context),"douya.tools.v1")) }
    val approvals = LocalApprovals()
    val projects = ProjectSelections()
    val projectTools by lazy { ProjectTools(runtime,projects::current) }
    private val probes = Semaphore(1)
    private fun local() = runtime.state.value.remote.usingPhone

    private fun probeAccess(): LocalProbeAccess {
        if (!runtime.permitsExtensionProbe()) return LocalProbeAccess.BLOCKED
        val owner = runtime.backends
        return localProbeAccess {
            val selected = owner.picker().launchTarget(owner.workspaceGeneration.value)
            owner.find(selected.id).maintenance
        }
    }

    fun projectView(program: AgentProgram): Map<String, Any?> {
        val grant = projects.current(program.name)
        return mapOf("project" to grant.name,"projectRevision" to grant.revision)
    }

    private fun choices() = runtime.backends.current.workspace.projects().filter(ProjectRules::visible).take(512)

    suspend fun manage(method: String, args: Map<*, *>): Any = withContext(Dispatchers.IO) {
        check(local())
        if (method == "hubExtLocalProjects" || method == "hubExtLocalProject") {
            val program = AgentProgram.valueOf(args["program"] as String)
            require(program in DeviceToolPolicy.supported)
            val names = choices()
            if (method == "hubExtLocalProject") {
                val selected = args["project"] as String?
                require(selected == null || selected in names)
                check(local())
                projects.grant(program.name,(args["revision"] as Number).toLong(),selected)
                projectTools.revokeProgram(program.name)
            }
            return@withContext projectView(program) + mapOf("projects" to names)
        }
        val library = catalog.read()
        if (method == "hubExtLocalList") return@withContext library.view(probeAccess())
        val skill = when (method) {
            "hubExtLocalSkill" -> true
            "hubExtLocalServer" -> false
            else -> error("未知扩展类型")
        }
        library.check(args)
        when (args["op"]) {
            "read" -> {
                require(skill)
                val entry = requireNotNull(library.find(true,args["name"] as String))
                check(local() && catalog.current === library)
                mapOf("body" to entry.body)
            }
            "probe" -> {
                require(!skill)
                val entry = requireNotNull(library.find(false,args["name"] as String))
                val access = probeAccess()
                if (access == LocalProbeAccess.SELECTION)
                    return@withContext mapOf("ok" to false, "issue" to "selection")
                require(access.permits(entry))
                check(probes.tryAcquire())
                val start = System.nanoTime()
                try {
                    val active = { local() && catalog.current === library }
                    check(active())
                    val link = McpLink(runtime.openExtension())
                    val count = try {
                        link.open(requireNotNull(entry.server),active).getJSONArray("tools").length()
                    } finally { link.finish() }
                    mapOf("ok" to true,"count" to count,"ms" to ((System.nanoTime()-start)/1_000_000))
                } catch (e: CancellationException) { throw e }
                catch (selection: LaunchSelectionRequired) {
                    mapOf("ok" to false, "issue" to if (selection.project) "project" else "selection")
                }
                catch (conflict: RuntimeWriterConflict) {
                    if (conflict.launchBlockedByMaintenance) mapOf("ok" to false, "issue" to "maintenance")
                    else mapOf("ok" to false)
                }
                catch (_: Exception) { mapOf("ok" to false) }
                finally { probes.release() }
            }
            else -> {
                check(local())
                catalog.mutate(skill,args)
                true
            }
        }
    }

    /** 不在主线程解密。扩展设置损坏不应阻碍对话或原生工具。 */
    suspend fun bind(program: AgentProgram, thread: String, device: DeviceTools?, sameHost: () -> Boolean): DeviceTools? =
        bind(program,thread,device,sameHost) { null }

    suspend fun bind(program: AgentProgram, thread: String, device: DeviceTools?, sameHost: () -> Boolean,
                     capturePage: () -> (() -> Boolean)?): DeviceTools? {
        if (device == null || program !in DeviceToolPolicy.supported) return null
        val target = withContext(Dispatchers.IO) {
            try { catalog.read() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
            if (sameHost() && local()) RuntimeChecks.target(runtime) else null
        }
        return Bound(program,thread,device,sameHost,target,capturePage)
    }

    private class RuntimePermission(val revision: Long, val currentPage: () -> Boolean)

    private inner class Bound(
        val program: AgentProgram, val thread: String, val device: DeviceTools, val sameHost: () -> Boolean,
        val target: com.tanuki.runtime.SelectedLaunch?, val capturePage: () -> (() -> Boolean)?
    ) : DeviceTools {
        private val connections = mutableMapOf<LocalEntry, Pair<McpLink, JSONObject>>()
        private var issued: LocalLibrary? = null
        private var issuedProject: SelectedProject? = null
        private var projectTurn: ProjectTurn? = null
        @Volatile private var runtimePermission: RuntimePermission? = null

        override fun beginTurn(): Set<String> {
            runtimePermission = if (target == null || !sameHost() || !local()) null else
                device.runtimeRevision()?.let { revision -> capturePage()?.let { RuntimePermission(revision,it) } }
            issued = catalog.current
            issuedProject = projects.current(program.name)
            projectTurn = projectTools.begin(thread,program.name,issuedProject)
            return names()
        }

        private fun granted() = issued?.takeIf { catalog.current === it }
        private fun selected() = issuedProject?.takeIf { projects.current(program.name) == it }?.name

        override fun names(): Set<String> = buildSet {
            if (!sameHost() || !local()) return@buildSet
            addAll(device.names())
            val permit = runtimePermission
            if (target != null && permit != null && permit.currentPage() && permit.revision == device.runtimeRevision() &&
                target.generation == runtime.backends.workspaceGeneration.value && !runtime.backends.stopped)
                add(RuntimeChecks.NAME)
            val library = granted()
            if (library != null && library.visible(program,true).isNotEmpty()) {
                add("skill_list")
                add("skill_read")
            }
            if (library != null && library.visible(program,false).isNotEmpty()) {
                add("mcp_catalog")
                add("mcp_call")
            }
            if (selected() != null && projectTurn != null) {
                add("workspace_read")
                add("workspace_write")
            }
        }

        override suspend fun finishTurn() {
            runtimePermission = null
            issued = null
            issuedProject = null
            projectTools.finish(projectTurn)
            projectTurn = null
            val clients = connections.values.toList()
            connections.clear()
            clients.forEach { it.first.finish() }
        }

        private fun result(value: Any) = JSONObject().put("ok",true).put("result",value)
        private fun error(code: String = "tool_disabled") = DeviceToolPolicy.error(code)

        override suspend fun invoke(name: String, method: String, params: JSONObject, active: () -> Boolean): JSONObject {
            fun valid() = active() && name in names()
            if (!valid()) return error()
            try {
                if (name == RuntimeChecks.NAME) {
                    val launch = target ?: return error()
                    val permit = runtimePermission ?: return error()
                    fun current() = permit === runtimePermission && valid()
                    return RuntimeChecks.run(method,params,::current,{ check ->
                        approvals.ask(thread,"查询 ${check.label} 版本",check.args.joinToString(" "),
                            "只向本次对话返回版本号。",::current)
                    }) { check -> RuntimeChecks.execute(runtime,launch,check,::current) }
                }
                if (name in setOf("workspace_read","workspace_write")) {
                    val project = selected() ?: return error()
                    return projectTools.invoke(name,method,params,project,::valid,projectTurn) { request ->
                        val title = when (request.method) {
                            "list" -> "浏览项目目录"
                            "read" -> "读取项目文件"
                            else -> "新建项目文件"
                        }
                        val detail = request.text ?: "内容将返回给当前助手和所选模型。"
                        approvals.ask(thread,title,request.project+"/"+request.path,detail,::valid)
                    }
                }
                if (name !in setOf("skill_list","skill_read","mcp_catalog","mcp_call"))
                    return device.invoke(name,method,params,active)
                val library = granted() ?: return error()
                val keys = params.keys().asSequence().toSet()
                val response = when (name) {
                    "skill_list" -> {
                        require(method == "list" && keys.isEmpty())
                        val items = JSONArray()
                        library.visible(program,true).forEach {
                            items.put(JSONObject().put("name",it.name).put("description",it.description))
                        }
                        result(JSONObject().put("skills",items))
                    }
                    "skill_read" -> {
                        require(method == "read" && keys == setOf("name"))
                        val skill = library.find(true,params.getString("name"))?.takeIf { it.visibleTo(program) }
                            ?: return error()
                        result(JSONObject().put("name",skill.name).put("body",skill.body))
                    }
                    "mcp_catalog" -> {
                        require(method == "catalog" && keys.all { it == "server" })
                        if (!params.has("server")) {
                            val servers = library.visible(program,false).map { it.name }
                            result(JSONObject().put("servers",JSONArray(servers)))
                        } else {
                            val entry = library.find(false,params.getString("server"))?.takeIf { it.visibleTo(program) }
                                ?: return error()
                            if (entry !in connections && !approvals.ask(thread,"连接 MCP 服务器",entry.name,
                                "将启动已配置的命令或连接服务器，获取工具列表。",::valid)) return error("user_denied")
                            result(connection(entry,::valid).second)
                        }
                    }
                    else -> {
                        require(method == "call" && keys == setOf("server","name","arguments"))
                        val entry = library.find(false,params.getString("server"))?.takeIf { it.visibleTo(program) }
                            ?: return error()
                        val tool = params.getString("name")
                        require(tool.matches(Regex("[A-Za-z0-9_.-]{1,128}")))
                        val arguments = params.getString("arguments")
                        require(arguments.toByteArray().size <= 16384)
                        val body = JSONObject(arguments)
                        if (!approvals.ask(thread,"调用 MCP 工具",entry.name+" / "+tool,body.toString(),::valid))
                            return error("user_denied")
                        val (client,available) = connection(entry,::valid)
                        val tools = available.getJSONArray("tools")
                        if ((0 until tools.length()).none { tools.getJSONObject(it).getString("name") == tool })
                            return error("unknown_tool")
                        result(client.call(tool,body,::valid))
                    }
                }
                return if (valid()) response else error()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { return error("tool_unavailable") }
        }

        private suspend fun connection(entry: LocalEntry, active: () -> Boolean): Pair<McpLink, JSONObject> {
            check(active())
            connections[entry]?.let { return it }
            check(connections.size < 3)
            val client = McpLink(runtime.openExtension())
            return try {
                val pair = client to client.open(requireNotNull(entry.server),active)
                check(active())
                connections[entry] = pair
                pair
            } catch (failure: Throwable) {
                client.close()
                throw failure
            }
        }
    }
}
