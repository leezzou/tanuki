package com.tanuki.chat

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.agents.DeviceToolRegistry
import com.tanuki.agents.LocalExtensions
import com.tanuki.agents.RuntimeChecks
import com.tanuki.agents.RuntimeVersion
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.DshVersions
import com.tanuki.runtime.SecretVault
import com.tanuki.runtime.ServiceState
import com.tanuki.runtime.usingPhone
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 只用专用模拟器的临时权限表、空账号库和现有免 Root 基础环境，不依赖模型。 */
class RuntimeChecksDeviceTest {
    @Test fun fixedProgramsAndRevocation(): Unit = runBlocking(Dispatchers.IO) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "clean-base")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as TanukiApp
        check(app.packageName.endsWith(".rewrite.workspacecheck"))
        val runtime = app.runtime
        check(runtime.awaitInitialized() && runtime.state.value.remote.usingPhone)
        check(!runtime.components.state.value.dshInstalled && DshVersions.installedVersions(runtime.paths.engines).isEmpty())
        check(runtime.state.value.service == ServiceState.STOPPED && !runtime.hasLiveChild && !runtime.hasActiveOperation)
        check(runtime.localAgentCount == 0 && runtime.terminals.list().isEmpty() && RuntimeChecks.target(runtime) != null)
        val memory = object : SecretVault {
            override fun get(name: String): String? = null
            override fun put(name: String, value: String) = error("不得写入")
            override fun remove(name: String) = error("不得删除")
        }
        val library = LocalExtensions(runtime,memory)
        val id = "check-" + UUID.randomUUID()
        val registry = DeviceToolRegistry(runtime,app.getSharedPreferences(id,0))
        var same = true
        val tool = RuntimeChecks.NAME
        val program = AgentProgram.CODEX
        val pool = withContext(Dispatchers.Main.immediate) {
            AgentPool(runtime,null,store = AgentSessionStore(memory) { emptyList() })
        }
        suspend fun bind(agent: AgentProgram) =
            checkNotNull(library.bind(agent,id,registry.forAgent(agent) { same },{ same },pool::captureRuntimePage))
        suspend fun start(tools: com.tanuki.agents.DeviceTools) =
            withContext(Dispatchers.Main.immediate) { tools.beginTurn() }
        try {
            val bound = bind(program)
            check(tool !in start(bound))
            registry.change(program,"runtime","confirm",0L)
            check(tool !in bound.names())
            bound.finishTurn()
            val other = bind(AgentProgram.CLAUDE)
            check(tool !in start(other))
            other.finishTurn()
            check(tool in start(bound))
            check(!bound.invoke(tool,"node_version",JSONObject().put("command","other")) { true }.getBoolean("ok"))
            check(library.approvals.state.value.isEmpty())
            suspend fun request(item: RuntimeVersion, allow: Boolean, revoke: Boolean = false): JSONObject {
                val work = async { bound.invoke(tool,item.program + "_version",JSONObject()) { true } }
                val card = withTimeout(4_000L) { library.approvals.state.first { id in it }.getValue(id) }
                check(card["target"] == item.args.joinToString(" ") && card["title"] == "查询 ${item.label} 版本")
                val request = card["request"] as String
                check(!library.approvals.decide("another",request,true))
                if (revoke) {
                    registry.change(program,"runtime","off",1L)
                    registry.change(program,"runtime","confirm",2L)
                } else check(library.approvals.decide(id,request,allow))
                val result = withTimeout(12_000L) { work.await() }
                check(library.approvals.state.value.isEmpty())
                check(!library.approvals.decide(id,request,true))
                return result
            }
            check(request(RuntimeVersion.NODE,false).getJSONObject("error").getString("code") == "user_denied")
            for (item in RuntimeVersion.entries) {
                val reply = request(item,true)
                check(reply.getBoolean("ok")) { "未能完成 ${item.label} 查询" }
                val answer = reply.getJSONObject("result")
                check(answer.length() == 2 && answer.getString("program") == item.program)
                check(answer.getString("version").matches(Regex("v?[0-9]+[.][0-9]+[.][0-9]+")))
            }
            check(!request(RuntimeVersion.GIT,true,true).getBoolean("ok") && tool !in bound.names())
            bound.finishTurn()
            check(tool !in bound.names() && tool in start(bound))
            // 自研电脑连接在切回本机后依然使用同一个手机进程。不能仅依据 sameHost 恢复旧请求。
            val before = pool.scopeId
            val waiting = async { bound.invoke(tool,"node_version",JSONObject()) { true } }
            val pending = withTimeout(4_000L) { library.approvals.state.first { id in it }.getValue(id) }
            val old = pending.getValue("request") as String
            withContext(Dispatchers.Main.immediate) { pool.leavePage() }
            check(same && before != pool.scopeId && tool !in bound.names())
            val refused = withTimeout(3_000L) { waiting.await() }
            check(!refused.getBoolean("ok") && library.approvals.state.value.isEmpty())
            check(!library.approvals.decide(id,old,true))
            check(!bound.invoke(tool,"node_version",JSONObject()) { true }.getBoolean("ok"))
            bound.finishTurn()
            check(tool in start(bound))
            check(!library.approvals.decide(id,old,true))
            check(request(RuntimeVersion.GIT,true).getBoolean("ok"))
            same = false
            check(tool !in bound.names())
            check(!bound.invoke(tool,"node_version",JSONObject()) { true }.getBoolean("ok"))
            bound.finishTurn()
        } finally {
            withContext(Dispatchers.Main.immediate) { pool.close() }
            check(app.deleteSharedPreferences(id))
        }
    }
}
