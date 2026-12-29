package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 整条账号链只接合成平台。测试没有 Android 上下文，也没有安装过 DSH 或 Codex。 */
class DeepSeekAccountTest {
    private val vault = InMemoryPlanVault()
    private val profiles = AccountProfiles(vault)
    private val model = "deepseek-example"
    private val grant = "fixture-credential-001"
    private val service = object : DeepSeekApi {
        var status = 200
        var revoked = 0
        var requests = 0
        var profileCalls = 0
        var identity: String? = null
        var offline = false
        var onRequest: suspend () -> Unit = {}
        var received: JSONObject? = null
        override fun profileId(token: String): String? {
            profileCalls++
            if (offline) throw java.io.IOException()
            return identity
        }
        override fun initialize(data: JSONObject) = error("测试不联网")
        override fun exchange(data: JSONObject) = error("测试不联网")
        override fun cancel(data: JSONObject) = Unit
        override fun list(token: String): JSONObject {
            assertEquals(grant,token)
            if (status != 200) throw PlanApiFailure(status)
            return JSONObject("""{"data":[{"id":"$model"},{"id":"deepseek-second","name":"第二个模型"},{"id":"../bad"},{"id":"image","output_modalities":["image"]},{"id":"$model"}]}""")
        }
        override fun logout(token: String) { assertEquals(grant,token);revoked++ }
        override suspend fun stream(token:String, data:DeepSeekMessages, started:()->Unit, output:OutputStream) {
            assertEquals(grant,token)
            val request = JSONObject(String(data.body))
            received = request
            assertEquals(model,request.getString("model"))
            assertFalse(request.has("headers"))
            assertTrue(request.getBoolean("stream"))
            if (status != 200) throw PlanApiFailure(status)
            requests++
            onRequest()
            started()
            output.write("ok".toByteArray())
        }
    }
    private val broker = DeepSeekBroker(vault,service)
    private val body = """{"model":"$model","messages":[{"role":"user","content":"你好"}],"headers":{"evil":true}}""".toByteArray()

    @Test fun 授权限本次回调且不接受伪造地址() {
        val flow = DeepSeekAuthorization(15780)
        val init = flow.initialize("zh_CN")
        assertEquals("http://127.0.0.1:15780/oauth/callback", init.getString("redirect_uri"))
        assertEquals("S256",init.getString("code_challenge_method"))
        assertFalse(init.has("code_verifier"))
        val state = init.getString("state")
        val path = "/oauth/callback?code=fiction&state=$state"
        assertNull(flow.callback(path))
        assertThrows(Exception::class.java) {
            flow.accept(JSONObject("""{"authorize_id":"x","expires_in":30,"authorize_url":"https://other.invalid/dsh/authorize"}"""))
        }
        val url = "https://platform.deepseek.com/dsh/authorize?authorize_id=xx"
        flow.accept(JSONObject().put("authorize_url",url).put("authorize_id","xx").put("expires_in",300))
        for (invalid in listOf("https://bad.test$path",path+"a",path+"&state=$state",path+"&code=x",path+"#bad",path.replace("callback","other"))) {
            assertNull(flow.callback(invalid))
        }
        val result = requireNotNull(flow.callback(path))
        assertNull(flow.callback(path))
        val payload = flow.exchange(result,"test","test","test")
        assertEquals("fiction",payload.getString("code"))
        assertEquals(init.getString("redirect_uri"),payload.getString("redirect_uri"))
        assertEquals(payload.getString("code_verifier"),flow.cancellation()!!.getString("code_verifier"))
        assertThrows(Exception::class.java) {
            flow.grant(JSONObject().put("token",grant).put("authorized_url","https://invalid.test/dsh/authorized"))
        }
    }

    @Test fun 登录和获取模型不依赖任何程序并能分给未登录的Codex() = runBlocking {
        val id = broker.connect(grant)
        assertTrue(validDeepSeekId(id))
        val profile = profiles.list().single()
        assertEquals(listOf(model,"deepseek-second"),profile["models"])
        assertFalse(profile.toString().contains(grant))
        assertNull(profiles.binding(AgentProgram.CODEX))
        assertEquals(emptyList<String>(), profile["visible"])
        assertTrue(runCatching { profiles.assign(AgentProgram.CODEX, id, model) }.isFailure)
        profiles.changeAccess(id,mapOf("visible" to listOf("CODEX")))
        profiles.assign(AgentProgram.CODEX,id,model)
        val binding = requireNotNull(profiles.binding(AgentProgram.CODEX))
        assertTrue(binding.hosted)
        assertTrue(binding.config().getBoolean("managed"))
        assertFalse(binding.config().toString().contains(grant))
        val selection = PlanSelection(id,binding.revision,model,"CODEX")
        val out = ByteArrayOutputStream()
        broker.stream(selection,body,{},out)
        assertEquals("ok",out.toString("UTF-8"))
        assertEquals(1,service.requests)
        profiles.changeAccess(id,mapOf("enabled" to false))
        assertTrue(runCatching { broker.stream(selection,body,{},out) }.isFailure)
        profiles.changeAccess(id,mapOf("enabled" to true,"visible" to listOf("DSH")))
        assertTrue(runCatching { broker.stream(selection,body,{},out) }.isFailure)
        assertTrue(runCatching { broker.stream(selection.copy(agent="DSH",model="deepseek-second"),body,{},out) }.isFailure)
        assertEquals(1,service.requests)
        assertTrue(broker.logout(id))
        assertEquals(1,service.revoked)
        assertFalse(profiles.get(id).optBoolean("signedIn"))
        assertTrue(runCatching { broker.stream(selection.copy(agent="DSH"),body,{},out) }.isFailure)
    }

    @Test fun 撤回Codex在用模型会取消生成但不影响同账号另一助手() = runBlocking {
        withTimeout(5000) {
            val id = broker.connect(grant)
            profiles.changeAccess(id, mapOf("visible" to listOf("CLAUDE", "CODEX")))
            val route = PlanSelection(id, profiles.get(id).getString("revision"), model, "CODEX")
            val both = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val entered = java.util.concurrent.atomic.AtomicInteger()
            service.onRequest = {
                if (entered.incrementAndGet() == 2) both.complete(Unit)
                try { release.await() } finally { stopped.complete(Unit) }
            }
            val first = ByteArrayOutputStream()
            val second = ByteArrayOutputStream()
            val codex = async { runCatching { broker.stream(route, body, {}, first) } }
            val claude = async { runCatching { broker.stream(route.copy(agent="CLAUDE"), body, {}, second) } }
            try {
                both.await()
                withContext(agentStorageIo) {
                    profiles.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("deepseek-second"))))
                }
                assertNotNull(withTimeoutOrNull(1500) { stopped.await() })
                assertTrue(codex.await().isFailure)
                assertFalse(claude.isCompleted)
                assertEquals(0, first.size())
            } finally { release.complete(Unit) }
            assertTrue(claude.await().isSuccess)
            assertEquals("ok", second.toString("UTF-8"))
        }
    }

    @Test fun 服务401应原样报告并中断同一旧授权的另一请求而403保留账号() = runBlocking {
        withTimeout(5000) {
            val id = broker.connect(grant)
            val row = profiles.changeAccess(id, mapOf("visible" to listOf("CLAUDE", "CODEX")))
            val selected = PlanSelection(id, row.getString("revision"), model, "CLAUDE")
            suspend fun send(choice: PlanSelection) = runCatching {
                broker.stream(choice, body, {}, ByteArrayOutputStream())
            }
            service.status = 403
            val refusal = send(selected).exceptionOrNull()
            assertTrue(refusal is PlanApiFailure && refusal.status == 403)
            assertTrue(profiles.get(id).optBoolean("signedIn"))

            val entered = CompletableDeferred<Unit>()
            service.status = 200
            service.onRequest = {
                entered.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
            val other = async { send(selected.copy(agent = "CODEX")) }
            try {
                entered.await()
                service.status = 401
                val expired = send(selected).exceptionOrNull()
                assertTrue(expired is PlanApiFailure && expired.status == 401)
                assertFalse(profiles.get(id).optBoolean("signedIn"))
                assertNull(vault.get("auth_$id"))
                assertTrue(other.await().exceptionOrNull() is kotlinx.coroutines.CancellationException)
            } finally { other.cancel() }
        }
    }

    @Test fun 旧请求迟到的401不能注销已重连的同一账号() = runBlocking {
        withTimeout(5_000) {
            val id = broker.connect(grant, "fixture-user")
            val row = profiles.changeAccess(id, mapOf("visible" to listOf("CODEX")))
            val choice = PlanSelection(id, row.getString("revision"), model, "CODEX")
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            // 模拟已经读到响应码、但关闭旧连接与重新授权先完成的情况。
            service.onRequest = {
                withContext(kotlinx.coroutines.NonCancellable) {
                    started.complete(Unit)
                    release.await()
                    throw PlanApiFailure(401)
                }
            }
            val old = async { runCatching { broker.stream(choice,body,{},ByteArrayOutputStream()) } }
            try {
                started.await()
                assertTrue(broker.logout(id))
                assertEquals(id,broker.connect(grant,"fixture-user",renewal(id)))
                val fresh = profiles.get(id).getString("revision")
                assertNotEquals(choice.revision, fresh)
                release.complete(Unit)
                assertTrue(old.await().isFailure)
                assertTrue(profiles.get(id).getBoolean("signedIn"))
                assertEquals(fresh, profiles.get(id).getString("revision"))
                assertEquals(grant, vault.get("auth_$id"))
            } finally { release.complete(Unit) }
        }
    }

    @Test fun 独立账号拒绝后只提示同一旧授权且保留两个窗口各自的失败与草稿() = runBlocking {
        val id = broker.connect(grant, inlineId = "fixture-user")
        val row = profiles.changeAccess(id, mapOf("visible" to listOf("CLAUDE", "CODEX")))
        val revision = row.getString("revision")
        fun binding(program: AgentProgram, selected: String) =
            checkNotNull(profiles.launchBinding(program, AgentModelChoice(id,revision,selected)))
        val source = binding(AgentProgram.CODEX, model)
        val shared = binding(AgentProgram.CLAUDE, "deepseek-second")
        val prior = checkNotNull(CliHistoryAccess.read(shared, row))
        fun window(link: ChannelBinding, status: String) = AgentThread(link.agent).apply {
            connection = "test"
            channel = link
            activeModel = link.model
            live = true
            loading = false
            error = status
            draft = "草稿-$status"
        }
        val codex = window(source, "401")
        val claude = window(shared, "403").also { it.models.connected(prior) }
        val other = window(shared.copy(id = "deepseek-" + "a".repeat(32)), "无关")
        val next = window(source.copy(revision = "new"), "新授权")
        val choice = PlanSelection(id, revision, model, "CODEX")
        suspend fun send(status: Int) {
            service.status = status
            val error = runCatching { broker.stream(choice,body,{},ByteArrayOutputStream()) }.exceptionOrNull()
            assertTrue(error is PlanApiFailure && error.status == status)
        }
        send(403)
        assertFalse(source.confirmedDeepSeekLogout(profiles.get(id)))
        send(401)
        val expired = profiles.get(id)
        assertTrue(source.confirmedDeepSeekLogout(expired))
        assertFalse(source.confirmedDeepSeekLogout(null))
        assertFalse(other.channel!!.confirmedDeepSeekLogout(expired))
        val changedHistory = listOf(codex,claude,other,next).filter { it.showDeepSeekLogout(source) }
        assertEquals(listOf(claude), changedHistory)
        assertFalse(claude.showDeepSeekLogout(source))
        for ((thread,status) in listOf(codex to "401",claude to "403",other to "无关",next to "新授权")) {
            val affected = thread === codex || thread === claude
            val frame = thread.frame()
            assertEquals(affected, frame["agentChannelBlocked"])
            assertEquals(if (affected) "" else thread.activeModel, frame["currentModel"])
            assertEquals(affected, "重新登录" in thread.channelIssue)
            assertEquals(status, thread.error)
            assertEquals("草稿-$status", thread.draft)
            assertTrue(thread.live)
        }
        service.status = 200
        val renewal = DeepSeekRenewal(id,expired.getString("revision"))
        assertEquals(id,broker.connect(grant,"fixture-user",renewal))
        assertFalse(source.confirmedDeepSeekLogout(profiles.get(id)))
    }

    @Test fun 暂时断网保留缓存而拒绝授权会使既有会话失效() = runBlocking {
        val id = broker.connect(grant)
        profiles.changeAccess(id,mapOf("visible" to listOf("CODEX")))
        profiles.assign(AgentProgram.CODEX,id,model)
        val binding = profiles.binding(AgentProgram.CODEX)!!
        service.status = 403
        assertTrue("403" in broker.refresh(id))
        assertTrue(profiles.get(id).getBoolean("signedIn"))
        assertEquals("",binding.issue(profiles))
        service.status = 503
        assertTrue(broker.refresh(id).isNotEmpty())
        assertEquals("",binding.issue(profiles))
        service.status = 401
        assertTrue(broker.refresh(id).isNotEmpty())
        assertFalse(profiles.get(id).getBoolean("signedIn"))
        assertTrue(binding.issue(profiles).isNotEmpty())
    }

    @Test fun 首次读取目录被拒绝时保留授权并可以再次刷新() = runBlocking {
        service.status = 403
        val id = broker.connect(grant)
        val account = profiles.get(id)
        assertTrue(account.getBoolean("signedIn"))
        assertFalse(ChannelAccess.available(account))
        assertTrue("403" in account.getString("issue"))
        val issue = ChannelAccess.issue("fetch failed: HTTP 403 private-body")
        assertTrue("403" in issue)
        assertFalse("登录" in issue || "private-body" in issue)
        assertTrue("登录" in ChannelAccess.issue("HTTP 401"))
        service.status = 200
        assertEquals("", broker.refresh(id))
        assertTrue(ChannelAccess.available(profiles.get(id)))
    }

    @Test fun 空目录可重试且不将示例账号或密钥送到别的地址() = runBlocking {
        service.status = 500
        val id = broker.connect(grant)
        assertFalse(ChannelAccess.available(profiles.get(id)))
        assertTrue(profiles.get(id).optBoolean("signedIn"))
        service.status = 200
        assertEquals("",broker.refresh(id))
        assertTrue(ChannelAccess.available(profiles.get(id)))
        assertTrue(runCatching { broker.connect("dsh_mock_test") }.isFailure)
    }

    private fun renewal(id: String) = DeepSeekRenewal(id, profiles.get(id).getString("revision"))

    @Test fun 账号仅核对官方稳定标识且只在授权时访问个人资料端点() = runBlocking {
        val candidate = JSONObject().put("id", "fixture-account-A").put("email", "ignored@example.invalid")
        assertNull(deepSeekSubject(JSONObject().put("email", "ignored@example.invalid")))
        for (bad in listOf(null, true, 1, 0L, " ", "x\n", "x".repeat(1025))) {
            assertNull(deepSeekSubject(JSONObject().put("id", bad)))
        }
        val id = broker.connect(grant, deepSeekSubject(candidate))
        assertEquals(0, service.profileCalls)
        val public = profiles.list().single()
        assertEquals(true, public["canRenew"])
        assertFalse(public.toString().contains("fixture-account-A"))
        assertFalse(public.containsKey("subjectDigest"))
        assertFalse(profiles.get(id).toString().contains("fixture-account-A"))
        assertFalse(profiles.get(id).toString().contains("ignored@example.invalid"))
        val digest = profiles.get(id).getString("subjectDigest")
        assertFalse(public.toString().contains(digest))
        val other = InMemoryPlanVault()
        val anotherId = DeepSeekBroker(other, service).connect(grant, "fixture-account-A")
        assertNotEquals(digest, AccountProfiles(other).get(anotherId).getString("subjectDigest"))
        broker.refresh(id)
        assertEquals(0, service.profileCalls)
    }

    @Test fun 同一账号重连保留渠道与限制并使旧会话失效() = runBlocking {
        service.identity = "fixture-account-A"
        val id = broker.connect(grant)
        assertEquals(1, service.profileCalls)
        profiles.changeAccess(id,mapOf("visible" to listOf("CODEX"),
            "modelAccess" to mapOf("CODEX" to listOf("deepseek-second"))))
        profiles.assign(AgentProgram.CODEX, id, "deepseek-second")
        profiles.renamePlan(id,"原名称")
        val original = requireNotNull(profiles.binding(AgentProgram.CODEX))
        assertTrue(broker.logout(id))
        val renew = renewal(id)
        val reopened = DeepSeekBroker(vault, service)
        assertEquals(id, reopened.connect(grant, "fixture-account-A", renew))
        val row = profiles.list().single()
        assertEquals("原名称", row["name"])
        assertEquals(listOf("CODEX"), row["visible"])
        assertEquals(listOf("CODEX"), row["agents"])
        val selected = requireNotNull(profiles.binding(AgentProgram.CODEX))
        assertEquals("deepseek-second", selected.model)
        assertNotEquals(original.revision, selected.revision)
        assertTrue(original.issue(profiles).isNotEmpty())
        assertFalse(ChannelAccess.allowed(profiles.get(id), "CODEX", model))
        assertTrue(runCatching { reopened.connect(grant, "fixture-account-A", renew) }.isFailure)
        assertEquals("", selected.issue(profiles))
        assertTrue(reopened.logout(id))
        assertTrue(runCatching { reopened.connect(grant, "fixture-account-A", renew) }.isFailure)
        assertFalse(profiles.get(id).getBoolean("signedIn"))
    }

    @Test fun 退回新授权只注销尚未落盘的独立令牌() = runBlocking {
        assertTrue(runCatching { broker.connect(grant) { false } }.isFailure)
        assertEquals(1, service.revoked)
        val id = broker.connect(grant, "fixture-account-A")
        assertTrue(runCatching { broker.connect(grant) { false } }.isFailure)
        assertEquals(1, service.revoked)
        assertEquals(grant, vault.get("auth_$id"))
        assertTrue(broker.logout(id))
        val renewal = renewal(id)
        assertTrue(runCatching { broker.connect(grant, "fixture-account-B", renewal) }.isFailure)
        assertEquals(3, service.revoked)
        assertNull(vault.get("auth_$id"))
    }

    @Test fun 拒绝其他主体缺失身份网络失败和过期请求且不触碰原记录() = runBlocking {
        val id = broker.connect(grant, "fixture-account-A")
        profiles.changeAccess(id, mapOf("visible" to listOf("PI"),"enabled" to false))
        assertTrue(broker.logout(id))
        val renew = renewal(id)
        val original = profiles.get(id).toString()
        assertTrue(runCatching { broker.connect(grant, "fixture-account-B", renew) }.isFailure)
        assertTrue(runCatching { broker.connect(grant, null, renew) }.isFailure)
        service.offline = true
        assertTrue(runCatching { broker.connect(grant, null, renew) }.isFailure)
        assertTrue(runCatching { broker.connect(grant, "fixture-account-A", renew) { false } }.isFailure)
        assertEquals(original, profiles.get(id).toString())
        assertNull(vault.get("auth_$id"))
        assertEquals(1, profiles.list().size)
        assertEquals(id, broker.connect(grant, "fixture-account-A", renew))
        assertFalse(ChannelAccess.enabled(profiles.get(id)))
        assertEquals(listOf("PI"), ChannelAccess.visible(profiles.get(id)))
    }

    @Test fun 旧授权没有身份时仅允许新增并留空范围() = runBlocking {
        service.offline = true
        val old = broker.connect(grant)
        assertFalse(profiles.list().single()["canRenew"] as Boolean)
        profiles.changeAccess(old, mapOf("visible" to listOf("CODEX")))
        profiles.assign(AgentProgram.CODEX, old, model)
        assertTrue(broker.logout(old))
        val previous = profiles.get(old).toString()
        assertTrue(runCatching { broker.connect(grant, "fixture-account-A", renewal(old)) }.isFailure)
        val added = broker.connect(grant, "fixture-account-A")
        assertNotEquals(old, added)
        assertEquals(previous, profiles.get(old).toString())
        assertTrue(ChannelAccess.visible(profiles.get(added)).isEmpty())
        assertTrue(runCatching { profiles.binding(AgentProgram.CODEX) }.isFailure)
        assertEquals(0, service.requests)
    }

    @Test fun 仅受管Codex按官方协议回传本次思考块且不改变计费账号() = runBlocking {
        val id = broker.connect(grant)
        profiles.changeAccess(id, mapOf("visible" to listOf("CODEX", "DSH", "GOOSE")))
        val selected = PlanSelection(id, profiles.get(id).getString("revision"), model, "CODEX")
        val input = JSONObject(String(body))
            .put("thinking", JSONObject().put("type", "enabled"))
            .put("output_config", JSONObject().put("effort", "high").put("ignored", true))
        suspend fun send(route: PlanSelection = selected) {
            broker.stream(route, input.toString().toByteArray(), {}, ByteArrayOutputStream())
        }
        send()
        val initial = requireNotNull(service.received)
        assertEquals("enabled", initial.getJSONObject("thinking").getString("type"))
        assertEquals("high", initial.getJSONObject("output_config").getString("effort"))
        assertFalse(initial.getJSONObject("output_config").has("ignored"))
        val thought = JSONObject().put("type", "thinking").put("thinking", "fixture")
            .put("signature", "fixture-proof")
        val block = JSONObject().put("type", "tool_use").put("name", "weather").put("id", "A")
            .put("input", JSONObject())
        val answer = JSONObject().put("type", "tool_result").put("tool_use_id", "A").put("content", "ok")
        input.getJSONArray("messages")
            .put(JSONObject().put("role", "assistant").put("content", JSONArray().put(thought).put(block)))
            .put(JSONObject().put("role", "user").put("content", JSONArray().put(answer)))
        send()
        assertEquals("fixture-proof", service.received!!.getJSONArray("messages")
            .getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("signature"))
        for (other in listOf("DSH", "GOOSE")) {
            assertTrue(runCatching { send(selected.copy(agent=other)) }.isFailure)
        }
        thought.put("signature", "")
        assertTrue(runCatching { send() }.isFailure)
        thought.put("signature", "ok").put("url", "https://invalid.test")
        assertTrue(runCatching { send() }.isFailure)
        thought.remove("url")
        input.getJSONObject("output_config").put("effort", "unknown")
        assertTrue(runCatching { send() }.isFailure)
        input.getJSONObject("thinking").put("type", "disabled")
        assertTrue(runCatching { send() }.isFailure)
        assertEquals(2, service.requests)
        assertEquals(id, profiles.list().single()["id"])
    }

    @Test fun 工具不能夹带其他渠道或外部资源() {
        fun send(message: String) = deepSeekRequest(model,JSONObject(String(body))
            .put("messages",JSONArray(message)).toString().toByteArray(), allowThinking = false)
        assertThrows(Exception::class.java) { send("""[{"role":"system","content":"x"}]""") }
        assertThrows(Exception::class.java) { send("""[{"role":"user","content":[{"type":"image","source":{"type":"url","url":"https://invalid.test"}}]}]""") }
        assertThrows(Exception::class.java) { deepSeekRequest("other",body, allowThinking = false) }
    }

    @Test fun 普通账号模式只接受紧随工具调用的完整回执() = runBlocking {
        val id = broker.connect(grant)
        val row = profiles.changeAccess(id, mapOf("visible" to listOf("CLAUDE")))
        val selected = PlanSelection(id, row.getString("revision"), model, "CLAUDE")
        fun turn(role: String, vararg blocks: JSONObject) = JSONObject().put("role",role)
            .put("content",JSONArray(blocks.toList()))
        fun call(id: String) = JSONObject().put("type","tool_use").put("name","weather")
            .put("id",id).put("input",JSONObject())
        fun result(id: String) = JSONObject().put("type","tool_result")
            .put("tool_use_id",id).put("content","synthetic")
        val note = JSONObject().put("type","text").put("text","note")
        val one = turn("assistant",call("a"))
        val two = turn("assistant",call("a"),call("b"))
        val first = turn("user",result("a"))
        suspend fun send(vararg turns: JSONObject) {
            val request = JSONObject(String(body))
            turns.forEach { request.getJSONArray("messages").put(it) }
            broker.stream(selected, request.toString().toByteArray(), {}, ByteArrayOutputStream())
        }
        suspend fun denied(vararg turns: JSONObject) {
            val failure = runCatching { send(*turns) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        }
        denied(first)
        denied(one)
        denied(two,first)
        denied(one,turn("user",result("b")))
        denied(one,turn("user",result("a"),result("a")))
        denied(turn("assistant",call("a"),call("a")),first)
        denied(one,turn("user",note),first)
        denied(one,turn("assistant",note),first)
        denied(two,turn("user",result("b"),note,result("a")))
        denied(two,turn("user",result("b")),first)
        assertEquals(0,service.requests)
        // 并行结果顺序、失败回执和另一次独立调用复用编号均不应影响合法历史。
        send(two,turn("user",result("b").put("is_error",true),result("a"),note),one,first)
        assertEquals(1,service.requests)
    }

    @Test fun 搜索只能在成功的回执里引用本次已声明的客户端工具() {
        val name = "mcp__douya__browser_view"
        fun request() = JSONObject("""{
          "model":"$model","messages":[
            {"role":"user","content":"搜索"},
            {"role":"assistant","content":[{"type":"tool_use","id":"find","name":"ToolSearch","input":{}}]},
            {"role":"user","content":[{"type":"tool_result","tool_use_id":"find","content":[
              {"type":"tool_reference","tool_name":"$name"},
              {"type":"image","source":{"type":"base64","media_type":"image/png","data":"MQ=="}}
            ]}]}
          ],"tools":[{"name":"ToolSearch","input_schema":{}},{"name":"$name","defer_loading":true,"input_schema":{}}]
        }""")
        fun answer(input: JSONObject) = input.getJSONArray("messages").getJSONObject(2).getJSONArray("content").getJSONObject(0)
        fun ref(input: JSONObject) = answer(input).getJSONArray("content").getJSONObject(0)
        fun send(input: JSONObject) = JSONObject(String(deepSeekRequest(model,input.toString().toByteArray(),false).body))
        fun denied(change: (JSONObject) -> Unit) {
            val input = request()
            change(input)
            assertThrows(Exception::class.java) { send(input) }
        }
        val result = send(request())
        assertEquals(name,ref(result).getString("tool_name"))
        assertTrue(result.getJSONArray("tools").getJSONObject(1).getBoolean("defer_loading"))
        assertEquals("image",answer(result).getJSONArray("content").getJSONObject(1).getString("type"))
        denied { ref(it).put("tool_name",name.uppercase()) }
        denied { ref(it).put("url","https://invalid.test") }
        denied { answer(it).put("is_error",true) }
        denied { answer(it).put("tool_use_id","unknown") }
        denied { it.getJSONArray("tools").remove(1) }
        denied { it.getJSONArray("tools").put(it.getJSONArray("tools").getJSONObject(1)) }
        denied { it.getJSONArray("tools").getJSONObject(1).put("type","deepseek_web_search") }
        denied { it.getJSONArray("messages").getJSONObject(0).put("content",JSONArray().put(ref(it))) }
        denied { it.put("system",JSONArray().put(ref(it))) }
        denied { it.getJSONArray("messages").getJSONObject(1).put("content",JSONArray().put(ref(it))) }
    }

    @Test fun 官方账号仅对通过校验的会话内工具追加声明兼容能力() {
        val flash = "deepseek-flash"
        val beta = "mid-conversation-tool-changes-2026-07-01"
        val version = "anthropic-version" to "2023-06-01"
        val fixed = "anthropic-beta" to "fixed-fixture"
        val tools = listOf("mcp__douya__browser_action", "mcp__douya__browser_view")
        val message = JSONObject("""{
            "model":"$flash","headers":{"anthropic-beta":"forged","anthropic-version":"forged"},
            "anthropic-beta":"$beta","messages":[{"role":"user","content":"tool_addition $beta"}]
        }""")
        fun headers(): List<Pair<String,String>> {
            val checked = deepSeekRequest(flash,message.toString().toByteArray(),false,true)
            val body = JSONObject(String(checked.body))
            assertFalse(body.has("headers") || body.has("anthropic-beta"))
            val sent = mutableListOf(fixed)
            OfficialDeepSeekApi.messageHeaders(checked) { name,value -> sent.add(name to value) }
            return sent
        }
        assertEquals(listOf(fixed,version),headers())
        val declared = JSONArray("""[{"name":"ToolSearch","input_schema":{"type":"object"}}]""")
        val updates = JSONArray()
        for (name in tools) {
            declared.put(JSONObject("""{"name":"$name","input_schema":{"type":"object"},"defer_loading":true}"""))
            updates.put(JSONObject("""{"type":"tool_addition","tool":{"type":"tool_reference","name":"$name"}}"""))
        }
        message.put("tools",declared)
        assertEquals(listOf(fixed,version),headers())
        val messages = message.getJSONArray("messages")
        messages.put(JSONObject().put("role","system").put("content",updates))
        val expected = listOf(fixed,version,"anthropic-beta" to beta)
        assertEquals(expected,headers())
        messages.put(JSONObject("""{"role":"assistant","content":[
            {"type":"tool_use","name":"${tools.first()}","id":"nav","input":{}}]}"""))
        messages.put(JSONObject("""{"role":"user","content":[
            {"type":"tool_result","tool_use_id":"nav","content":"已打开"}]}"""))
        assertEquals(expected,headers())
        updates.getJSONObject(1).getJSONObject("tool").put("name","unlisted")
        assertThrows(LocalDeepSeekFormat::class.java) { headers() }
        repeat(3) { messages.remove(1) }
        assertEquals(listOf(fixed,version),headers())
    }

    @Test fun 只有已授权的Claude可在Flash会话中按原序加载已声明的延迟工具() = runBlocking {
        val flash = "deepseek-flash"
        val name = "mcp__douya__browser_view"
        fun request() = JSONObject("""{
          "model":"$flash","system":"初始说明","messages":[
            {"role":"user","content":"查看"},
            {"role":"assistant","content":[{"type":"tool_use","id":"a","name":"ToolSearch","input":{}}]},
            {"role":"user","content":[{"type":"tool_result","tool_use_id":"a","content":"已完成"}]},
            {"role":"system","content":[{"type":"text","text":"仅本轮"},
              {"type":"tool_addition","tool":{"type":"tool_reference","name":"$name"}}]},
            {"role":"user","content":"继续"}
          ],"tools":[{"name":"ToolSearch","input_schema":{"type":"object"}},
            {"name":"$name","defer_loading":true,"input_schema":{"type":"object"}}]
        }""")
        val received = mutableListOf<JSONObject>()
        val simulated = object : DeepSeekApi by service {
            override fun list(token: String) = JSONObject("""{"data":[{"id":"$flash"},{"id":"deepseek-v4-pro"}]}""")
            override suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: OutputStream) {
                assertEquals(grant, token)
                received.add(JSONObject(String(data.body)))
                started()
            }
        }
        val account = DeepSeekBroker(vault,simulated)
        val id = account.connect(grant)
        val row = profiles.changeAccess(id,mapOf("visible" to listOf("CLAUDE","CODEX")))
        val route = PlanSelection(id,row.getString("revision"),flash,"CLAUDE")
        suspend fun send(data: JSONObject, target: PlanSelection = route) =
            account.stream(target,data.toString().toByteArray(),{},ByteArrayOutputStream())
        fun system(data: JSONObject) = data.getJSONArray("messages").getJSONObject(3)
        fun addition(data: JSONObject) = system(data).getJSONArray("content").getJSONObject(1)
        fun tool(data: JSONObject) = data.getJSONArray("tools").getJSONObject(1)
        suspend fun denied(change: (JSONObject) -> Unit) {
            val data = request()
            change(data)
            assertTrue(runCatching { send(data) }.isFailure)
        }
        send(request())
        val saved = received.single()
        assertEquals("初始说明",saved.getString("system"))
        assertEquals("仅本轮",system(saved).getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(name,addition(saved).getJSONObject("tool").getString("name"))
        assertEquals("继续",saved.getJSONArray("messages").getJSONObject(4).getString("content"))
        assertTrue(tool(saved).getBoolean("defer_loading"))
        denied { it.put("system",system(it).getJSONArray("content")) }
        denied { system(it).put("role","user") }
        denied { it.getJSONArray("messages").put(0,system(it)) }
        denied { it.getJSONArray("messages").put(2,system(it)) }
        denied { tool(it).getJSONObject("input_schema").put("properties",JSONArray()) }
        denied { tool(it).getJSONObject("input_schema").put("required","name") }
        denied { tool(it).put("model","other") }
        denied { it.getJSONArray("tools").getJSONObject(0).put("name","deepseek_read_url") }
        denied {
            it.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(0).put("name",name)
        }
        denied {
            val result = it.getJSONArray("messages").getJSONObject(2).getJSONArray("content").getJSONObject(0)
            result.put("content",JSONArray("""[{"type":"tool_reference","tool_name":"ToolSearch"}]"""))
        }
        denied { addition(it).put("type","tool_removal") }
        denied { addition(it).put("definition",tool(it)) }
        denied { addition(it).getJSONObject("tool").put("type","tool_definition") }
        denied { addition(it).getJSONObject("tool").put("name",name.uppercase()) }
        denied { addition(it).getJSONObject("tool").put("tool_name",name) }
        denied { addition(it).getJSONObject("tool").remove("name") }
        denied { addition(it).getJSONObject("tool").put("name","ToolSearch") }
        denied { tool(it).put("type","deepseek_web_search") }
        denied { tool(it).remove("input_schema") }
        denied { tool(it).put("defer_loading",false) }
        denied { tool(it).put("defer_loading","true") }
        denied { it.getJSONArray("tools").put(tool(it)) }
        denied { it.getJSONArray("tools").remove(0) }
        denied { it.put("tool_choice",JSONObject().put("type","none")) }
        assertTrue(runCatching { send(request(),route.copy(agent="CODEX")) }.isFailure)
        val pro = route.copy(model="deepseek-v4-pro")
        assertTrue(runCatching { send(request().put("model",pro.model),pro) }.isFailure)
        profiles.changeAccess(id,mapOf("visible" to listOf("CODEX")))
        assertTrue(runCatching { send(request()) }.isFailure)
        assertEquals(1,received.size)
    }

    @Test fun 预算冲突不可触发账号推理且不会扩大可用范围() = runBlocking {
        val id = broker.connect(grant)
        profiles.changeAccess(id, mapOf("visible" to listOf("CLAUDE")))
        profiles.assign(AgentProgram.CLAUDE, id, model)
        val row = profiles.get(id)
        val route = PlanSelection(id, row.getString("revision"), model, "CLAUDE")
        val read = profiles.specs.read(row, model, "test")
        profiles.specs.set(row, model, "test", ChannelAccess.editRevision(row),
            read.getValue("specRevision") as String, mapOf("outputCap" to 256))
        val sent = ByteArrayOutputStream()
        fun parse(value: String) = RebuiltBudget.read("plan cli2 one think=$value 100".split(' '), 4)
        for (value in listOf("1024", "256", "invalid")) {
            val error = runCatching { broker.stream(route, body, {}, sent, parse(value)) }.exceptionOrNull()
            assertTrue(error is MagpieCodec.OutputCapConflict)
            assertEquals("422C", hostedStatus(error as Exception, verified = true, negotiated = true))
            assertEquals(0, service.requests)
        }
        broker.stream(route, body, {}, sent, parse("255"))
        assertEquals(1, service.requests)
        assertEquals("ok", sent.toString("UTF-8"))
        assertFalse(checkNotNull(service.received).has("think"))
        profiles.changeAccess(id, mapOf("enabled" to false))
        assertTrue(runCatching { broker.stream(route, body, {}, sent, parse("1")) }.isFailure)
        assertEquals(1, service.requests)
    }

    @Test fun 旧版控制行可用且预算字段不可重复或夹带其他配置() {
        assertNull(RebuiltBudget.read("key once chat true 20".split(' '), 5))
        assertNull(RebuiltBudget.read("plan cli2 once 20".split(' '), 4))
        val present = checkNotNull(RebuiltBudget.read("key once chat true think=5 20".split(' '), 5))
        present.checkLimit(null)
        present.checkLimit(6)
        assertThrows(MagpieCodec.OutputCapConflict::class.java) { present.checkLimit(5) }
        for (text in listOf("other=1", "think=1 think=2", "think=00", "think=-1", "think=+5", "think=2147483648")) {
            assertThrows(IllegalArgumentException::class.java) {
                RebuiltBudget.read("key once chat true $text 20".split(' '), 5)
            }
        }
    }
}
