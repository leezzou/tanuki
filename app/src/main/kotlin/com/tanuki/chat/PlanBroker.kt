package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class PlanSelection(
    val id: String,
    val revision: String,
    val model: String,
    val agent: String,
)

internal class PlanBroker(
    private val vault: SecretVault,
    private val api: PlanApi,
    private val second: () -> Long = { System.currentTimeMillis() / 1000L },
    private val retry: suspend (Long) -> Unit = { delay(it) },
    private val changed: () -> Unit = {},
    deepSeekApi: DeepSeekApi = OfficialDeepSeekApi,
) {
    val deepSeek = DeepSeekBroker(vault, deepSeekApi, changed)
    private val profiles = AccountProfiles(vault)
    private val locks = ConcurrentHashMap<String, Mutex>()

    private val restricted = MutableStateFlow(emptySet<String>())
    val limits = restricted.asStateFlow()

    private fun usage(id: String, limited: Boolean) {
        restricted.update { if (limited) it + id else it - id }
    }

    private fun lock(id: String): Mutex {
        require(validPlanId(id))
        return locks.computeIfAbsent(id) { Mutex() }
    }

    private fun registration(id: String) = PlanRegistration.read(vault, id)

    suspend fun authorization(
        port: Int,
        id: String?,
        retryClient: String? = null,
    ): PlanAuthorization =
        withContext(agentStorageIo) {
            val issued =
                if (id != null) {
                    require(profiles.get(id).isPlan())
                    registration(id).client
                } else {
                    check(profiles.list().count { it["provider"] == PLAN_PROVIDER } < 32)
                    retryClient
                }
            PlanAuthorization(PlanRegistration.hostId(vault), port, issued)
        }

    suspend fun complete(
        attempt: PlanAuthorization,
        callback: PlanAuthorization.Callback,
        previous: String?,
        current: () -> Boolean,
    ): String =
        withContext(Dispatchers.IO) {
            check(!callback.denied && current())
            val tokens = api.exchange(attempt.exchange(callback))
            val subject =
                PlanIdentity.verify(
                    tokens.getString("id_token"),
                    api.keys(),
                    callback.clientId,
                    attempt.nonce,
                    second(),
                )
            val id = previous ?: "plan-" + UUID.randomUUID().toString().replace("-", "")
            lock(id).withLock {
                check(current())
                val clean = PlanRegistration(callback.clientId, subject)
                val updated =
                    try {
                        clean.withTokens(tokens, second(), rotating = false)
                    } catch (_: PlanPermissionMissing) {
                        null
                    }
                withContext(agentStorageIo) {
                    check(current())
                    if (previous != null) {
                        val old = registration(id)
                        if (old.subject != subject || old.client != callback.clientId)
                            throw PlanAccountMismatch()
                        check(profiles.get(id).isPlan())
                    } else {
                        val entries = profiles.list().filter { it["provider"] == PLAN_PROVIDER }
                        check(
                            entries.size < 32 &&
                                entries.none {
                                    registration(it["id"] as String).client == callback.clientId
                                }
                        )
                    }
                    if (updated == null) {
                        clean.write(vault, id)
                        profiles.plan(
                            id,
                            null,
                            "请重新登录并允许使用 ChatGPT 方案",
                            renewed = true,
                            signedIn = false,
                        )
                    } else {
                        updated.write(vault, id)
                        profiles.plan(id, null, "正在获取模型", renewed = true)
                    }
                }
            }
            usage(id, false)
            changed()
            id
        }

    private suspend fun requireRegistration(id: String): PlanRegistration =
        withContext(agentStorageIo) {
            check(profiles.get(id).let { it.isPlan() && it.optBoolean("signedIn") })
            registration(id).also { check(it.renewable) }
        }

    /** 在同一账号锁内刷新，等待中的请求先回读上一请求刚写入的新凭据。 */
    private suspend fun active(id: String): PlanRegistration {
        val previous = requireRegistration(id)
        if (!previous.nearExpiry(second())) return previous
        return try {
            withContext(NonCancellable + Dispatchers.IO) {
                val renewed =
                    previous.withTokens(
                        api.exchange(previous.renewalForm()),
                        second(),
                        rotating = true,
                    )
                withContext(agentStorageIo) { renewed.write(vault, id) }
                renewed
            }
        } catch (error: Exception) {
            if (
                error is PlanPermissionMissing ||
                    error is PlanApiFailure && error.status in setOf(400, 401, 403)
            ) {
                withContext(NonCancellable + agentStorageIo) {
                    previous.signedOut().write(vault, id)
                    profiles.plan(id, null, "授权失效，请重新登录", signedIn = false)
                }
                usage(id, false)
                changed()
            }
            throw error
        }
    }

    private val listings = Semaphore(3)

    /** 已暂停、退出或对当前助手隐藏的账号不发起目录查询。异步返回后再核对本机授权。 */
    suspend fun picker(agent: String, only: String?, local: () -> Boolean): List<Frame> =
        coroutineScope {
            require(agent in ChannelAccess.all && (only == null || validPlanId(only)))
            fun visible(row: Frame) =
                row["provider"] == PLAN_PROVIDER &&
                    (only == null || row["id"] == only) &&
                    row["enabled"] == true &&
                    row["signedIn"] == true &&
                    (row["visible"] as? List<*>)?.contains(agent) == true
            val ids =
                withContext(agentStorageIo) {
                    profiles.list().filter(::visible).map { it["id"] as String }.toSet()
                }
            if (!local() || ids.isEmpty()) return@coroutineScope emptyList()
            ids.map { id ->
                    async {
                        listings.withPermit {
                            refresh(id) { row -> local() && visible(ChannelAccess.projection(row)) }
                        }
                    }
                }
                .awaitAll()
            if (!local()) return@coroutineScope emptyList()
            withContext(agentStorageIo) {
                profiles.list().filter { it["id"] in ids && visible(it) }
            }
        }

    suspend fun refresh(id: String, permitted: (JSONObject) -> Boolean = { true }): String =
        withContext(Dispatchers.IO) {
            lock(id).withLock {
                if (!withContext(agentStorageIo) { permitted(profiles.get(id)) }) return@withLock ""
                var issue = ""
                val models =
                    try {
                        planModels(api.list(active(id).access)).also {
                            if (it.isEmpty()) issue = "账号暂未返回可选模型"
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        issue =
                            if (error is PlanApiFailure) error.messageForUser() else "获取模型失败，请重试"
                        null
                    }
                val actual =
                    withContext(agentStorageIo) {
                        val row = profiles.get(id)
                        require(row.isPlan())
                        if (!row.optBoolean("signedIn") || !permitted(row))
                            return@withContext row.optString("issue")
                        profiles.plan(id, models, issue)
                        issue
                    }
                changed()
                actual
            }
        }

    private suspend fun revoke(session: PlanRegistration): Boolean {
        if (!session.renewable) return true
        repeat(3) { attempt ->
            try {
                api.revoke(session.revokeForm())
                return true
            } catch (e: PlanApiFailure) {
                if (e.status !in 500..599) return false
            } catch (_: IOException) {
                // 保留续期凭据至本轮重试结束。
            } catch (_: Exception) {
                return false
            }
            if (attempt < 2) retry(350L shl attempt)
        }
        return false
    }

    suspend fun logout(id: String): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            lock(id).withLock {
                val previous =
                    withContext(agentStorageIo) {
                        require(profiles.get(id).isPlan())
                        val stored = registration(id)
                        profiles.plan(id, null, "已退出，请重新登录", renewed = true, signedIn = false)
                        stored
                    }
                usage(id, false)
                changed()
                try {
                    revoke(previous)
                } finally {
                    withContext(agentStorageIo) { previous.signedOut().write(vault, id) }
                }
            }
        }

    private fun requireSelection(choice: PlanSelection) {
        val row = profiles.get(choice.id)
        check(
            row.isPlan() &&
                row.optBoolean("signedIn") &&
                row.getString("revision") == choice.revision
        )
        check(ChannelAccess.allowed(row, choice.agent, choice.model))
    }

    suspend fun stream(
        choice: PlanSelection,
        data: ByteArray,
        started: () -> Unit,
        output: OutputStream,
        budget: RebuiltBudget? = null,
    ) =
        withContext(Dispatchers.IO) {
            if (validDeepSeekId(choice.id)) return@withContext deepSeek.stream(choice,data,started,output,budget)
            require(budget == null)
            val checked = planRequest(choice.model, data)
            val session =
                lock(choice.id).withLock {
                    withContext(agentStorageIo) { requireSelection(choice) }
                    active(choice.id)
                }
            val relay = PlanUsageStream(output) { usage(choice.id, it) }
            try {
                ActiveModelRequests.run(choice) {
                    // 续期后先登记在途请求，再核对最新范围，避免撤权落在检查与登记之间。
                    withContext(agentStorageIo) { requireSelection(choice) }
                    profiles.streamMeasuredHosted(choice, "responses", started, relay, output as? ProbeReply) { ready, body ->
                        api.stream(session.access, checked, ready, body)
                    }
                }
            } catch (error: PlanApiFailure) {
                if (error.limited) usage(choice.id, true)
                throw error
            }
        }

    suspend fun catalog(): List<JSONObject> =
        withContext(agentStorageIo) {
            profiles
                .list()
                .filter { it["provider"] == PLAN_PROVIDER || it["provider"] == DEEPSEEK_PROVIDER }
                .mapNotNull { entry ->
                    val row = profiles.get(entry["id"] as String)
                    if (
                        !row.isHosted() ||
                            !row.optBoolean("signedIn") ||
                            !ChannelAccess.allowed(row, ChannelAccess.DSH)
                    ) {
                        return@mapNotNull null
                    }
                    val models = JSONObject()
                    for (id in ChannelAccess.filter(row, ChannelAccess.DSH)) {
                        models.put(id, row.optJSONObject("modelNames")?.optString(id, id) ?: id)
                    }
                    JSONObject()
                        .put("id", row.getString("id"))
                        .put("revision", row.getString("revision"))
                        .put("name", row.getString("name"))
                        .put("models", models)
                }
        }
}
