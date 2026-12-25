package com.tanuki.chat

import com.tanuki.TanukiApp
import com.tanuki.runtime.*
import com.tanuki.web.*
import java.io.Closeable
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** 只在显式选择的隔离模拟器测试进程替代上游。真实 DSH 与官方 CLI 仍通过正式宿主通道请求。 */
internal class PlanFixture(private val app: TanukiApp) : Closeable {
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

    suspend fun exercise(client: DshNativeClient) = coroutineScope {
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
            client.send(session, "Return DOUYA_OK only. No tools.").getOrThrow()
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
        expectCatalog(emptySet())
        profiles.changeAccess(id, mapOf("enabled" to true))
        expectCatalog(setOf(model))
        check(service.logout(id))
        expectCatalog(emptySet())
    }

    override fun close() {
        PlanPort.attach(app.runtime, app.planAccounts.broker)
        ChannelHost.refreshPlans()
    }
}
