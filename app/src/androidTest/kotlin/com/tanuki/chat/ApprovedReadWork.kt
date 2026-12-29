package com.tanuki.chat

import com.tanuki.agents.DeviceTools
import com.tanuki.agents.LocalExtensions
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.SecretVault
import com.tanuki.runtime.usingPhone
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.json.JSONObject

/** 仅在独立测试回合提供一个无参数工具。命令仅可读取合成标准输入，模型没有文件、进程或终端权限。 */
internal class ApprovedReadWork(
    private val runtime: RuntimeManager, vault: SecretVault, private val stage: (String) -> Unit
) {
    private val library = LocalExtensions(runtime, vault)
    private val generation = runtime.backends.workspaceGeneration.value
    private val thread = UUID.randomUUID().toString()
    private val challenge = UUID.randomUUID().toString()
    val marker = "PROOF" + MessageDigest.getInstance("SHA-256").digest(challenge.toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }
    val prompt = "Use only mcp_call exactly once with server proof, name read_once and arguments the string {}. " +
        "Return just the exact PROOF word from its result. Never use any other tool or command."
    private val service = """
        const lines = require('node:readline').createInterface({input:process.stdin});
        let used=false;
        lines.on('line',line=>{
          const {id,method,params}=JSON.parse(line);
          if(id==null)return;
          let result={isError:true};
          if(method==='initialize')result={protocolVersion:'2025-06-18',capabilities:{tools:{}}};
          else if(method==='tools/list')result={tools:[{name:'read_once',
            inputSchema:{type:'object',properties:{},additionalProperties:false}}]};
          else if(method==='tools/call'&&!used&&params.name==='read_once'&&JSON.stringify(params.arguments)==='{}'){
            used=true;
            const digest=require('node:child_process').execFileSync('/usr/bin/sha256sum',['--','-'],
              {input:'$challenge',encoding:'utf8',shell:false,env:{},timeout:4000,maxBuffer:256,stdio:['pipe','pipe','ignore']});
            if(/^[0-9a-f]{64}  -\n$/.test(digest))result={content:[{type:'text',text:'PROOF'+digest.slice(0,16)}]};
          }
          console.log(JSON.stringify({jsonrpc:'2.0',id,result}));
        });
    """.trimIndent()
    private val approvals = AtomicInteger()
    private val calls = AtomicInteger()
    private var worker: Job? = null

    private fun sameHost() = runtime.state.value.remote.usingPhone && !runtime.backends.stopped &&
        runtime.backends.workspaceGeneration.value == generation && !runtime.backends.current.getCapabilities().privileged

    fun validate(params: JSONObject) {
        check(params.length() == 3 && params.opt("server") == "proof" && params.opt("name") == "read_once" &&
            params.opt("arguments") == "{}")
    }

    fun result(data: JSONObject) {
        check(data.length() == 2 && data.opt("isError") == false)
        val item = data.getJSONArray("content").objects().single()
        check(item.length() == 2 && item.opt("type") == "text" && item.opt("text") == marker)
    }

    suspend fun setup(scope: CoroutineScope): DeviceTools {
        check(sameHost())
        library.manage("hubExtLocalServer", mapOf("op" to "create", "revision" to 0L, "name" to "proof",
            "http" to false, "command" to "/opt/node/bin/node", "args" to listOf("-e",service),
            "agents" to listOf(AgentProgram.CODEX.name)))
        val disabled = object : DeviceTools {
            override fun names() = emptySet<String>()
            override suspend fun invoke(name: String, method: String, params: JSONObject, active: () -> Boolean): JSONObject =
                error("未授权其他工具")
        }
        val bound = checkNotNull(library.bind(AgentProgram.CODEX,thread,disabled,::sameHost))
        worker = scope.launch {
            library.approvals.state.collect { cards ->
                val card = cards[thread] ?: return@collect
                val id = card.getValue("request") as String
                val allow = approvals.incrementAndGet() == 1 && calls.get() == 1 && sameHost() &&
                    card["title"] == "调用 MCP 工具" && card["target"] == "proof / read_once" && card["detail"] == "{}"
                check(!library.approvals.decide("wrong",id,true))
                check(library.approvals.decide(thread,id,allow))
                check(allow && !library.approvals.decide(thread,id,true))
                stage("command-approved")
            }
        }
        return object : DeviceTools by bound {
            override fun names() = bound.names().intersect(setOf("mcp_call"))
            override fun beginTurn(): Set<String> {
                check(calls.get() == 0 && "mcp_call" in bound.beginTurn())
                return names()
            }
            override suspend fun invoke(
                name: String, method: String, params: JSONObject, active: () -> Boolean
            ): JSONObject {
                check(sameHost() && active() && name == "mcp_call" && method == "call" && calls.incrementAndGet() == 1)
                validate(params)
                val reply = bound.invoke(name,method,params,active)
                check(reply.opt("ok") == true && approvals.get() == 1)
                result(reply.getJSONObject("result"))
                stage("cli-command-confirmed")
                return reply
            }
        }
    }

    fun verify() = check(approvals.get() == 1 && calls.get() == 1 && library.approvals.state.value.isEmpty())
    suspend fun cleanup() { worker?.cancelAndJoin() }
}
