package com.tanuki.chat

import com.tanuki.agents.DeviceTools
import com.tanuki.agents.DeviceToolPolicy
import com.tanuki.agents.LocalExtensions
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.SecretVault
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

/** 只在指定的无 DSH 模拟器使用。内存配置、合成模型和全新目录，不触碰个人工作区或账号。 */
internal class IndependentToolsScenario(
    runtime: RuntimeManager, private val program: AgentProgram, vault: SecretVault,
    private val stage: (String) -> Unit
) : Closeable {
    private val library = LocalExtensions(runtime,vault)
    private val path = File(runtime.paths.workspaces,"Fixture-"+System.nanoTime())
    private val code = File(path,"sum.js")
    private val rejected = File(path,"declined.js")
    private val source = "const sum = (a,b) => a+b;\nconsole.log(sum(2,3));\n"
    private val thread = "isolated"
    private var worker: Job? = null
    private var prompts = 0
    private val disabled = object : DeviceTools {
        override fun names() = emptySet<String>()
        override suspend fun invoke(name:String,method:String,params:JSONObject,active:()->Boolean):JSONObject =
            error("无手机权限")
    }
    private val server = """
        const lines = require('node:readline').createInterface({input:process.stdin});
        let requests=0;
        lines.on('line',line=>{
          const {id,method,params} = JSON.parse(line);
          if(id==null)return;
          const result=method==='initialize'?{protocolVersion:'2025-06-18',capabilities:{tools:{}}}:
            method==='tools/list'?{tools:[{name:'sum',inputSchema:{type:'object'}}]}:
            method==='tools/call'&&params.name==='sum'&&++requests===1&&params.arguments.a===2&&params.arguments.b===3?
            {content:[{type:'text',text:'MCP_SUM_OK'}]}:{isError:true};
          console.log(JSON.stringify({jsonrpc:'2.0',id,result}));
        });
    """.trimIndent()

    suspend fun setup(scope: CoroutineScope): DeviceTools {
        check(program in DeviceToolPolicy.supported)
        check(path.mkdir())
        val user = listOf(program.name)
        library.manage("hubExtLocalSkill",mapOf("op" to "create","revision" to 0L,"name" to "code",
            "description" to "Code practice","body" to "SKILL_OK","agents" to user))
        library.manage("hubExtLocalServer",mapOf("op" to "create","revision" to 1L,"name" to "math",
            "http" to false,"command" to "/opt/node/bin/node","args" to listOf("-e",server),"agents" to user))
        val probe = library.manage("hubExtLocalServer",mapOf("op" to "probe","revision" to 2L,"name" to "math")) as Map<*,*>
        check(probe["ok"] == true && probe["count"] == 1)
        stage("mcp-probed")
        library.manage("hubExtLocalProject",mapOf("program" to program.name,"revision" to 0L,"project" to path.name))
        val other = if (program == AgentProgram.CLAUDE) AgentProgram.CODEX else AgentProgram.CLAUDE
        val hidden = checkNotNull(library.bind(other,"untrusted",disabled){true})
        check(hidden.beginTurn().isEmpty())
        check(!hidden.invoke("skill_read","read",JSONObject().put("name","code")) { true }.getBoolean("ok"))
        worker = scope.launch {
            library.approvals.state.collect { state ->
                val card = state[thread] ?: return@collect
                val id = card.getValue("request") as String
                val target = card["target"]
                val detail = card["detail"]
                check(!library.approvals.decide("untrusted",id,true))
                val allow = when (++prompts) {
                    1 -> { check(target == "math"); true }
                    2 -> { check(target == "math / sum" && detail == "{\"a\":2,\"b\":3}"); true }
                    3 -> { check(target == path.name + "/sum.js" && detail == source); true }
                    4 -> { check(target == path.name + "/sum.js"); true }
                    5 -> { check(target == path.name + "/declined.js"); false }
                    else -> error("审批次数不符")
                }
                check(library.approvals.decide(thread,id,allow))
                check(!library.approvals.decide(thread,id,!allow))
                stage("approval-$prompts-$allow")
            }
        }
        return checkNotNull(library.bind(program,thread,disabled) { true })
    }

    fun next(turn: Int, input: JSONObject): Pair<String,String>? {
        val tools = input.getJSONArray("tools").objects().map { it.getString("name") }
        fun call(id: String, body: JSONObject = JSONObject()) = tools.single { it.endsWith(id) } to body.toString()
        fun returned(marker: String) {
            val last = input.getJSONArray("messages").objects().flatMap {
                it.optJSONArray("content")?.objects().orEmpty()
            }.last { it.optString("type") == "tool_result" }
            check(marker in last.toString()) { "第 $turn 轮缺少预期结果" }
        }
        stage("extension-$turn")
        return when (turn) {
            1 -> call("skill_list")
            2 -> { returned("Code practice"); call("skill_read",JSONObject().put("name","code")) }
            3 -> { returned("SKILL_OK"); call("mcp_catalog") }
            4 -> { returned("math"); call("mcp_catalog",JSONObject().put("server","math")) }
            5 -> { returned("sum"); call("mcp_call",JSONObject().put("server","math").put("name","sum")
                .put("arguments","{\"a\":2,\"b\":3}")) }
            6 -> { returned("MCP_SUM_OK"); call("workspace_write",JSONObject().put("action","create")
                .put("path","sum.js").put("text",source)) }
            7 -> { returned("created"); call("workspace_read",JSONObject().put("action","read").put("path","sum.js")) }
            8 -> { returned("console.log"); call("workspace_write",JSONObject().put("action","create")
                .put("path","declined.js").put("text","declined")) }
            9 -> { returned("permission_denied"); null }
            else -> error("调用次数超出预期")
        }
    }

    suspend fun verify(runtime: RuntimeManager) {
        check(prompts==5 && code.readText()==source && !rejected.exists())
        val output = runtime.backends.current.execute(
            com.tanuki.runtime.GuestCommand(runtime.paths.root,listOf("/opt/node/bin/node","/workspaces/"+path.name+"/sum.js"),
                runtime.paths.home,File(runtime.paths.runtime,"cli-data"),runtime.paths.workspaces,runtime.paths.engines,
                kind=com.tanuki.runtime.CommandKind.CLIENT)
        )
        check(output.exitCode==0 && output.stdout.trim()=="5")
        stage("sum-confirmed")
    }

    override fun close() {
        worker?.cancel()
        if (code.isFile && code.readText()==source) code.delete()
        if (rejected.isFile && rejected.readText()=="declined") rejected.delete()
        path.delete()
    }
}
