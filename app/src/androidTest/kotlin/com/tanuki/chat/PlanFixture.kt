package com.tanuki.chat

import com.tanuki.TanukiApp
import com.tanuki.runtime.*
import com.tanuki.tools.TeamPromptDenied
import com.tanuki.tools.ToolsApi
import com.tanuki.web.*
import java.io.Closeable
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** 只在显式选择的隔离模拟器测试进程替代上游。真实 DSH 与官方 CLI 仍通过正式宿主通道请求。 */
internal class PlanFixture(
    private val app: TanukiApp,
    private val refuseRequests: Boolean = false,
) : Closeable {
    private val privateDetail = "private-plan-" + UUID.randomUUID()
    private val id = "plan-" + UUID.randomUUID().toString().replace("-", "")
    private val model = "gpt-5.2"
    private val other = "gpt-fixture-extra"
    private val vault =
        object : SecretVault {
            private val data = mutableMapOf<String, String>()

            override fun get(name: String) = data[name]

            override fun put(name: String, value: String) {
                data[name] = value
            }

            override fun remove(name: String) {
                data.remove(name)
            }
        }
    val profiles = AccountProfiles(vault)
    private val calls = AtomicInteger()
    private val api =
        object : PlanApi {
            override fun exchange(form: Map<String, String>): JSONObject = error("合成测试不做授权")

            override fun keys(): JSONObject = error("合成测试不请求签名密钥")

            override fun revoke(form: Map<String, String>) = Unit

            override fun list(token: String): JSONObject {
                check(token == "fixture-access")
                return JSONObject()
                    .put(
                        "models",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("slug", model)
                                    .put("display_name", "测试模型")
                                    .put("visibility", "list")
                            )
                            .put(
                                JSONObject()
                                    .put("slug", other)
                                    .put("display_name", "另一模型")
                                    .put("visibility", "list")
                            )
                            .put(JSONObject().put("slug", "hidden").put("visibility", "hide")),
                    )
            }

            override suspend fun stream(
                token: String,
                payload: ByteArray,
                started: () -> Unit,
                output: OutputStream,
            ) {
                check(token == "fixture-access")
                val request = JSONObject(payload.toString(Charsets.UTF_8))
                check(
                    request.getString("model") == model &&
                        request.getBoolean("stream") &&
                        !request.getBoolean("store")
                )
                check(request.has("input") && !request.has("previous_response_id"))
                check(!request.toString().contains("fixture-access"))
                calls.incrementAndGet()
                if (refuseRequests) {
                    // 仅替代最终 HTTPS 请求。正式宿主、套接字和 DSH 全部保留。
                    check("sessionTag" !in request.toString() && "failureScope" !in request.toString())
                    throw PlanApiFailure(403).apply { initCause(IllegalStateException(privateDetail)) }
                }
                started()
                var sequence = 0
                fun event(type: String, fields: JSONObject) {
                    val value = fields.put("sequence_number", sequence++).put("type", type)
                    output.write("event: $type\ndata: $value\n\n".toByteArray())
                    output.flush()
                }
                val result =
                    JSONObject()
                        .put("id", "resp_fixture")
                        .put("object", "response")
                        .put("status", "in_progress")
                        .put("created_at", System.currentTimeMillis() / 1000)
                        .put("model", model)
                        .put("output", JSONArray())
                val message =
                    JSONObject()
                        .put("id", "msg_fixture")
                        .put("type", "message")
                        .put("role", "assistant")
                        .put("status", "in_progress")
                        .put("content", JSONArray())
                val content =
                    JSONObject()
                        .put("type", "output_text")
                        .put("text", "")
                        .put("annotations", JSONArray())
                fun part() =
                    JSONObject()
                        .put("output_index", 0)
                        .put("content_index", 0)
                        .put("item_id", "msg_fixture")
                event("response.created", JSONObject().put("response", result))
                event("response.in_progress", JSONObject().put("response", result))
                event(
                    "response.output_item.added",
                    JSONObject().put("output_index", 0).put("item", message),
                )
                event("response.content_part.added", part().put("part", content))
                for (chunk in listOf("DOUYA_", "OK")) event(
                    "response.output_text.delta",
                    part().put("delta", chunk),
                )
                event("response.output_text.done", part().put("text", "DOUYA_OK"))
                content.put("text", "DOUYA_OK")
                event("response.content_part.done", part().put("part", content))
                message.put("status", "completed").put("content", JSONArray().put(content))
                event(
                    "response.output_item.done",
                    JSONObject().put("output_index", 0).put("item", message),
                )
                result
                    .put("status", "completed")
                    .put("output", JSONArray().put(message))
                    .put(
                        "usage",
                        JSONObject()
                            .put("input_tokens", 2)
                            .put("output_tokens", 3)
                            .put("total_tokens", 5),
                    )
                event("response.completed", JSONObject().put("response", result))
            }
        }
    private val service = PlanBroker(vault, api, changed = { ChannelHost.refreshPlans() })

    suspend fun connect() {
        check(app.runtime.state.value.remote.usingPhone)
        val now = System.currentTimeMillis() / 1000
        val grant =
            JSONObject()
                .put("access_token", "fixture-access")
                .put("refresh_token", "fixture-renew")
                .put("token_type", "Bearer")
                .put("scope", "resource.invoke $PLAN_USE")
                .put("expires_in", 3600)
        PlanRegistration("oaiapp_fixture", "synthetic")
            .withTokens(grant, now, rotating = false)
            .write(vault, id)
        profiles.plan(id, null, "获取中", renewed = true)
        PlanPort.attach(app.runtime, service)
        check(service.refresh(id).isBlank())
        val view = profiles.list().single()
        check((view["models"] as List<*>).toSet() == setOf(model, other))
        check((view["visible"] as List<*>).isEmpty())
        check("fixture-access" !in view.toString() && "fixture-renew" !in view.toString())
    }

    fun binding(agent: AgentProgram): ChannelBinding {
        profiles.changeAccess(
            id,
            mapOf("visible" to listOf(agent.name), "antigravity" to (agent == AgentProgram.ANTIGRAVITY)),
        )
        profiles.assign(agent, id, model)
        val binding = checkNotNull(profiles.binding(agent))
        check(binding.plan && binding.model == model)
        return binding
    }

    fun checkRequests() = check(calls.get() > 0) { "没有经过宿主的方案请求服务" }

    suspend fun exercise(client: DshNativeClient, team: Boolean = false) = coroutineScope {
        val admin = DshSessionAdminClient(DshAdminTransportAdapter(client::call, client::reset))
        val route = planProviderId(id)
        suspend fun expectCatalog(expected: Set<String>) {
            ChannelHost.refreshPlans()
            withTimeout(20_000) {
                while (true) {
                    val group = admin.models().getOrThrow().groups.singleOrNull { it.id == route }
                    if (group?.models?.map { it.id }?.toSet().orEmpty() == expected) break
                    delay(200)
                }
            }
        }
        check(ChannelHost.ready(20_000)) { "DSH 适配器没有注册" }
        expectCatalog(emptySet())
        profiles.changeAccess(id, mapOf("visible" to listOf("DSH")))
        expectCatalog(setOf(model, other))
        profiles.changeAccess(id, mapOf("modelAccess" to mapOf("DSH" to listOf(model))))
        expectCatalog(setOf(model))
        val session = admin.createSession().getOrThrow()
        admin.selectModel(session, DshModelSelection(route, model, null)).getOrThrow()
        var sent = 0
        val tools = ToolsApi { method, request ->
            if (method == "session/prompt" || method == "subagents/prompt") sent++
            client.call(method, request)
        }
        suspend fun delegate() {
            tools.prompt(session, null, "queue", "Return DOUYA_OK only. No tools.") { parent, child, send ->
                client.submitLocalTeam(profiles, parent, child, { parent == session && child == null }, send)
            }
        }
        suspend fun verifyDenied() {
            val before = calls.get()
            val submitted = sent
            try {
                delegate()
                error("未确认的团队渠道被放行")
            } catch (_: TeamPromptDenied) {
                check(sent == submitted && calls.get() == before)
            }
        }
        if (team) {
            // 真实主机还停在旧选择。发起但未确认的选模必须阻止委派，重新选中并拿到回执后才能继续。
            val choice = DshModelSelection(route, model)
            val revision = profiles.get(id).getString("revision")
            profiles.waiting.begin(DshModelAck(session, DshModelSelection(route, other), id, revision))
            verifyDenied()
            val pick = DshModelAck(session, choice, id, revision)
            profiles.waiting.begin(pick)
            profiles.waiting.confirm(pick, client.selectAndConfirm(session, choice).sequence)
        }
        val ready = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Boolean>()
        val reader = launch {
            client.live(session).collect { event ->
                when (event) {
                    is DshLiveEvent.Snapshot -> ready.complete(Unit)
                    is DshLiveEvent.Message ->
                        if (
                            event.message.role == DshMessageRole.ASSISTANT &&
                                "DOUYA_OK" in event.message.text
                        )
                            answered.complete(true)
                    is DshLiveEvent.Failure -> {
                        ready.complete(Unit)
                        answered.complete(false)
                    }
                    else -> Unit
                }
            }
        }
        try {
            withTimeout(20_000) { ready.await() }
            if (team) {
                val before = checkNotNull(profiles.waiting.receipt(session))
                delegate()
                check(sent == 1 && profiles.waiting.receipt(session) == before)
            } else client.send(session, "Return DOUYA_OK only. No tools.").getOrThrow()
            if (withTimeoutOrNull(40_000) { answered.await() } != true) {
                throw AssertionError("模型回答未送达，合成服务收到 ${calls.get()} 个有效请求")
            }
            checkRequests()
            val rows = client.messages(session).getOrThrow().messages
            check(rows.any { it.role == DshMessageRole.ASSISTANT && it.text.trim() == "DOUYA_OK" })
        } finally {
            reader.cancelAndJoin()
        }
        profiles.changeAccess(id, mapOf("enabled" to false))
        if (team) verifyDenied()
        expectCatalog(emptySet())
        profiles.changeAccess(id, mapOf("enabled" to true))
        expectCatalog(setOf(model))
        check(service.logout(id))
        expectCatalog(emptySet())
    }

    /** 第二次先选好模型再撤权，模拟 DSH 目录尚未刷新时手机必须拒绝旧选择。 */
    suspend fun exerciseFailures(client: DshNativeClient): List<String> {
        check(refuseRequests && ChannelHost.ready(20_000))
        val admin = DshSessionAdminClient(DshAdminTransportAdapter(client::call, client::reset))
        val route = planProviderId(id)
        profiles.changeAccess(id, mapOf("visible" to listOf(ChannelAccess.DSH)))
        ChannelHost.refreshPlans()
        withTimeout(20_000) {
            while (admin.models().getOrThrow().groups.none { group ->
                    group.id == route && group.models.any { it.id == model }
                }) delay(150)
        }
        val sessions = mutableListOf<String>()
        for (revoke in listOf(false, true)) {
            val session = admin.createSession().getOrThrow()
            check(session !in sessions)
            sessions.add(session)
            admin.renameSession(session, "测试会话 ${sessions.size}").getOrThrow()
            val permissions = SessionPermissions(client::call)
            val preset = permissions.read(session)["current"] as String
            if (preset != "read-only") permissions.select(session, preset, "read-only", false) { true }
            check(permissions.read(session)["current"] == "read-only")
            val chosen = admin.selectModel(session, DshModelSelection(route, model)).getOrThrow()
            check(chosen.provider == route && chosen.model == model)
            if (revoke) {
                // 仅修改内存测试账号，刻意不通知目录刷新，确保重新核验发生在宿主本轮请求中。
                val row = profiles.changeAccess(id, mapOf("enabled" to false))
                check(!ChannelAccess.allowed(row, ChannelAccess.DSH, model))
            }
            val failure = listenAndSend(client, session)
            check(!failure.terminal && privateDetail !in failure.message)
            if (revoke) {
                check("授权" in failure.message && "403" !in failure.message && "ChatGPT" !in failure.message)
            } else {
                check("ChatGPT" in failure.message && "403" in failure.message)
            }
            check(PlanPort.consumeIssue(session) == null)
            check(calls.get() == 1)
            verifyFailureHistory(client, session)
        }
        return sessions
    }

    private suspend fun listenAndSend(client: DshNativeClient, session: String): DshLiveEvent.Failure =
        coroutineScope {
            val ready = CompletableDeferred<Unit>()
            val result = CompletableDeferred<DshLiveEvent.Failure>()
            val reader = launch {
                client.live(session).collect { event ->
                    when (event) {
                        is DshLiveEvent.Snapshot -> ready.complete(Unit)
                        is DshLiveEvent.Failure -> {
                            result.complete(event)
                            ready.complete(Unit)
                        }
                        else -> Unit
                    }
                }
            }
            try {
                withTimeout(20_000) { ready.await() }
                check(!result.isCompleted)
                client.send(session, "Reply with OK. Do not use any tools.").getOrThrow()
                withTimeout(40_000) { result.await() }
            } finally {
                reader.cancelAndJoin()
            }
        }

    /** 用官方 RPC 读取原始记录，既查本轮失败也查重启后的持久化记录。切勿把响应写进断言。 */
    suspend fun verifyFailureHistory(client: DshNativeClient, session: String) {
        check(refuseRequests)
        withTimeout(20_000) {
            while (true) {
                val page = client.call("session/page", JSONObject().put("request", JSONObject()
                    .put("address", JSONObject().put("kind", "session").put("sessionId", session))
                    .put("maxMessages", 120))) as JSONObject
                val text = page.toString()
                check(listOf(privateDetail, "fixture-access", "fixture-renew", "sessionTag",
                    "failureScope", "douya-llm-", "douya-host-", "403R-P").none { it in text })
                check(!page.getBoolean("hasMore"))
                val records = page.getJSONArray("records")
                val events = List(records.length()) { records.getJSONObject(it).getJSONObject("event") }
                val ends = events.filter { it.getString("type") == "turn/end" }
                if (ends.isNotEmpty()) {
                    val reason = ends.single().getJSONObject("data").getJSONObject("reason")
                    check(reason.getString("kind") == "error")
                    check(reason.getJSONObject("error").getString("message") == "本机账号请求未完成")
                    check(events.count { it.getString("type") == "turn/start" } == 1)
                    check(events.count { it.getString("type") == "assistant/attempt" } == 1)
                    check(events.none { it.getString("type") == "assistant/message" })
                    break
                }
                delay(120)
            }
        }
        check(calls.get() == 1)
    }

    override fun close() {
        PlanPort.attach(app.runtime, app.planAccounts.broker)
        if (!refuseRequests) ChannelHost.refreshPlans()
    }
}
