package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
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
        override fun initialize(data: JSONObject) = error("测试不联网")
        override fun exchange(data: JSONObject) = error("测试不联网")
        override fun cancel(data: JSONObject) = Unit
        override fun list(token: String): JSONObject {
            assertEquals(grant,token)
            if (status != 200) throw PlanApiFailure(status)
            return JSONObject("""{"data":[{"id":"$model"},{"id":"deepseek-second","name":"第二个模型"},{"id":"../bad"},{"id":"image","output_modalities":["image"]},{"id":"$model"}]}""")
        }
        override fun logout(token: String) { assertEquals(grant,token);revoked++ }
        override fun stream(token:String, data:ByteArray, started:()->Unit, output:OutputStream) {
            assertEquals(grant,token)
            val request = JSONObject(String(data))
            assertEquals(model,request.getString("model"))
            assertFalse(request.has("headers"))
            assertTrue(request.getBoolean("stream"))
            if (status != 200) throw PlanApiFailure(status)
            requests++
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

    @Test fun 暂时断网保留缓存而拒绝授权会使既有会话失效() = runBlocking {
        val id = broker.connect(grant)
        profiles.assign(AgentProgram.CODEX,id,model)
        val binding = profiles.binding(AgentProgram.CODEX)!!
        service.status = 503
        assertTrue(broker.refresh(id).isNotEmpty())
        assertEquals("",binding.issue(profiles))
        service.status = 401
        assertTrue(broker.refresh(id).isNotEmpty())
        assertFalse(profiles.get(id).getBoolean("signedIn"))
        assertTrue(binding.issue(profiles).isNotEmpty())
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

    @Test fun 工具不能夹带其他渠道或外部资源() {
        fun send(message: String) = deepSeekRequest(model,JSONObject(String(body))
            .put("messages",JSONArray(message)).toString().toByteArray())
        assertThrows(Exception::class.java) { send("""[{"role":"system","content":"x"}]""") }
        assertThrows(Exception::class.java) { send("""[{"role":"user","content":[{"type":"image","source":{"type":"url","url":"https://invalid.test"}}]}]""") }
        assertThrows(Exception::class.java) { deepSeekRequest("other",body) }
    }
}
