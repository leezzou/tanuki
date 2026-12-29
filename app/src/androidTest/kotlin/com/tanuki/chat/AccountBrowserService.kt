package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** 平台操作仅限本用例的内存身份。即使账号选错也不能访问官方服务、另一个账号或 API Key。 */
internal class AccountBrowserService(
    vault: SecretVault, private val relay: BrowserLoopbackRelay, private val refused: Boolean,
    private val stage: (String) -> Unit
) : DeepSeekApi {
    private object DisabledPlan : PlanApi {
        override fun exchange(form: Map<String, String>): JSONObject = error("未授权")
        override fun keys(): JSONObject = error("未授权")
        override fun list(token: String): JSONObject = error("未授权")
        override fun revoke(form: Map<String, String>) = error("未授权")
        override suspend fun stream(token: String, payload: ByteArray, started: () -> Unit, output: OutputStream) =
            error("未授权")
    }

    val service = PlanBroker(vault, DisabledPlan, deepSeekApi = this)
    val model = AccountBrowserProtocol.MODEL
    private val models = listOf("deepseek-v4-pro", model)
    private val calls = AtomicInteger()
    private val listed = AtomicInteger()
    private val logoutAttempts = AtomicInteger()
    private class Identity {
        val id = UUID.randomUUID().toString()
        val code = UUID.randomUUID().toString()
        val token = "fixture-" + UUID.randomUUID()
        var challenge: String? = null
        var redirect: String? = null
        var exchanged = false
    }
    private val identities = listOf(Identity(), Identity())
    private lateinit var otherId: String

    override fun initialize(data: JSONObject): JSONObject {
        val identity = identities[listed.get()]
        check(identity.challenge == null && data.opt("code_challenge_method") == "S256")
        check(!data.has("code_verifier") && data.getString("state").isNotBlank())
        identity.challenge = data.getString("code_challenge")
        identity.redirect = data.getString("redirect_uri")
        // 仅交给正式 URL 校验器，不对这两个字符串发起网络请求。
        return JSONObject().put("authorize_id", identity.id).put("expires_in", 60)
            .put("authorize_url", "https://platform.deepseek.com/dsh/authorize?authorize_id=${identity.id}")
    }

    override fun exchange(data: JSONObject): JSONObject {
        val identity = identities[listed.get()]
        check(!identity.exchanged && data.opt("code") == identity.code && data.opt("redirect_uri") == identity.redirect)
        val hash = MessageDigest.getInstance("SHA-256").digest(data.getString("code_verifier").toByteArray())
        check(Base64.getUrlEncoder().withoutPadding().encodeToString(hash) == identity.challenge)
        identity.exchanged = true
        return JSONObject().put("authorized_url", "https://platform.deepseek.com/dsh/authorized")
            .put("token", identity.token).put("user", JSONObject().put("id", identity.id))
    }

    override fun profileId(token: String): String = error("授权响应已包含合成用户身份")
    override fun cancel(data: JSONObject) = error("不应取消本次授权")
    override fun logout(token: String) {
        logoutAttempts.incrementAndGet()
        error("403 不应触发退出登录")
    }

    override fun list(token: String): JSONObject {
        val identity = identities[listed.getAndIncrement()]
        check(identity.exchanged && token == identity.token)
        val data = JSONArray()
        for (name in models) {
            data.put(JSONObject().put("id", name).put("name", name).put("max_output_tokens", 1536)
                .put("api_capabilities", JSONObject().put("anthropic_messages", JSONObject())))
        }
        return JSONObject().put("data", data.put(JSONObject().put("id", "embedding")
            .put("api_capabilities", JSONObject().put("embeddings", JSONObject()))))
    }

    // 浏览器授权页由本机测试代替。只向本次 PlanLoopback 端口写入一次合成回调。
    private suspend fun connect(identity: Identity): String = PlanLoopback().use { loop ->
        val auth = DeepSeekAuthorization(loop.port)
        val request = auth.initialize("zh_CN")
        auth.accept(initialize(request))
        check(identity.redirect == "http://127.0.0.1:${loop.port}/oauth/callback")
        val target = "/oauth/callback?code=${identity.code}&state=" + request.getString("state")
        val answer = withTimeout(8_000) {
            val receipt = async(Dispatchers.IO) {
                Socket(Proxy.NO_PROXY).use { socket ->
                    socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), loop.port), 2_000)
                    socket.soTimeout = 4_000
                    val line = "GET $target HTTP/1.1\r\nHost: 127.0.0.1:${loop.port}\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(line.toByteArray())
                    check(socket.getInputStream().bufferedReader().readLine() == "HTTP/1.1 200 OK")
                }
            }
            val callback = loop.await(auth::callback)
            receipt.await()
            callback
        }
        loop.close()
        check(auth.callback(target) == null)
        val reply = exchange(auth.exchange(answer, service.deepSeek.deviceId(), "fixture", "fixture"))
        val user = checkNotNull(deepSeekSubject(reply.optJSONObject("user")))
        check(user == identity.id)
        service.deepSeek.connect(auth.grant(reply), user)
    }

    suspend fun login(profiles: AccountProfiles, program: AgentProgram): String {
        check(withContext(agentStorageIo) { profiles.list().isEmpty() })
        otherId = connect(identities.first())
        val selected = connect(identities.last())
        check(otherId != selected && listed.get() == 2)
        withContext(agentStorageIo) {
            val rows = profiles.list()
            check(rows.size == 2 && profiles.binding(program) == null)
            for (row in rows) {
                check(row["provider"] == DEEPSEEK_PROVIDER && row["account"] == true && row["signedIn"] == true)
                check(row["hasKey"] == false && row["available"] == true && row["models"] == models)
                check(row["visible"] == emptyList<String>() && row["agents"] == emptyList<String>())
                check(identities.none { it.token in row.toString() || it.id in row.toString() })
            }
        }
        withContext(agentStorageIo) {
            val row = profiles.get(selected)
            val view = profiles.specs.read(row, model, "fixture")
            check((view["effective"] as Map<*, *>)["outputCapLimit"] == 1536)
            profiles.specs.set(row, model, "fixture", ChannelAccess.editRevision(row),
                view["specRevision"] as String, mapOf("outputCap" to 768))
            check(profiles.specs.outputCap(profiles.get(otherId), model) == null)
        }
        stage("account-specs-isolated")
        stage("two-synthetic-accounts-listed")
        return selected
    }

    override suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: OutputStream) {
        val turn = calls.incrementAndGet()
        check(turn in 1..3 && token == identities.last().token && data.model == model)
        // 复用官方 Messages 出站前的同协议校正，不借用密钥渠道的协议或账号。
        check(data.outputCap == 768)
        val wire = MagpieCodec.prepare(DEEPSEEK_PROVIDER, model, "messages", true, data.body, data.outputCap)
        check(wire.protocol == "messages" && wire.stream)
        val body = wire.bytes.toString(Charsets.UTF_8)
        check(identities.none { it.token in body || it.id in body } && (relay.marker in body) == (turn == 3))
        val request = JSONObject(body)
        check(request.getJSONObject("thinking").opt("type") == "disabled")
        val input = AccountBrowserProtocol.request(request, relay)
        stage("account-request-$turn")
        val limit = JSONObject(body).getInt("max_tokens")
        check(limit == minOf(768, JSONObject(data.body.toString(Charsets.UTF_8)).getInt("max_tokens")))
        stage("account-cap-verified-$turn")
        val result = relay.accountExchange(input, refused, limit)
        AccountBrowserProtocol.stream(result, started, output)
    }

    suspend fun verify(profiles: AccountProfiles, route: ChannelBinding) {
        check(calls.get() == 3 && listed.get() == 2 && logoutAttempts.get() == 0)
        relay.verify(refused)
        withContext(agentStorageIo) {
            check(route.id != otherId && ChannelAccess.visible(profiles.get(otherId)).isEmpty())
            check(profiles.list().all { it["signedIn"] == true } && profiles.binding(route.agent) == route)
            check(route.issue(profiles).isEmpty() && ChannelAccess.filter(profiles.get(route.id), route.agent.name) == listOf(model))
            // 端到端核对已选账号的三次上游请求（含拒绝），另一个账号的用量保持为空。
            fun report(id: String): Frame {
                val row = profiles.get(id)
                return profiles.usageSummary(id, row.getString("revision"), ChannelAccess.editRevision(row), 7)
            }
            val usage = report(route.id)
            check(usage["requests"] == 3L && usage["tests"] == 0L && report(otherId)["requests"] == 0L)
            check(usage["success"] == (if (refused) 2L else 3L))
            check(usage["failed"] == (if (refused) 1L else 0L))
            check(usage["lastStatus"] == (if (refused) 403 else 200))
            check(usage["health"] == (if (refused) "FORBIDDEN" else "SUCCESS"))
            val group = (usage["groups"] as List<*>).single() as Map<*, *>
            check(group["model"] == model && group["client"] == route.agent.name)
            stage("account-usage-confirmed")
        }
    }
}
