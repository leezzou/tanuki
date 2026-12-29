package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal const val DEEPSEEK_PROVIDER = "deepseek-login"
internal fun validDeepSeekId(value: String) = value.matches(Regex("deepseek-[a-f0-9]{32}"))
internal fun validHostedId(value: String) = validPlanId(value) || validDeepSeekId(value)
internal fun JSONObject.isDeepSeek() =
    optBoolean("account") && optString("provider") == DEEPSEEK_PROVIDER && validDeepSeekId(optString("id"))
internal fun JSONObject.isHosted() = isPlan() || isDeepSeek()

/** 只将账号授权且可作文字对话的真实模型呈现给用户。名称用于显示，路由始终使用原始 ID。 */
internal fun deepSeekModels(response: JSONObject, specs: ModelSpecCatalog? = null): Map<String,String> {
    val rows = response.getJSONArray("data")
    val models = linkedMapOf<String,String>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        val id = row.opt("id") as? String ?: continue
        if (!ChannelAccess.valid(id) || id in models) continue
        val capabilities = row.optJSONObject("api_capabilities")
        if (capabilities != null && capabilities.optJSONObject("anthropic_messages") == null) continue
        // 有问题的条目只影响本行，不能使同一账号的其他授权模型全部消失。
        if (listOf("input_modalities","output_modalities").any { key ->
                row.has(key) && row.optJSONArray(key)?.let { items ->
                    (0 until items.length()).any { items.opt(it) == "text" }
                } != true
            }) continue
        specs?.add(id, row)
        val name = (row.opt("name") as? String).orEmpty().trim()
        models[id] = name.takeIf { it.length in 1..180 && it.none(Char::isISOControl) } ?: id
        if (models.size == 1000) break
    }
    return models
}

internal class DeepSeekAccountMismatch : Exception()
internal class DeepSeekSubjectMissing : Exception()

/** 重连只能针对用户明确选择的、可验证身份的同一条已退出记录。 */
internal class DeepSeekRenewal(val id: String, private val revision: String) {
    init { require(validDeepSeekId(id) && revision.isNotBlank()) }

    fun expected(profiles: AccountProfiles): String {
        val row = profiles.get(id)
        check(row.isDeepSeek() && !row.optBoolean("signedIn") && row.getString("revision") == revision)
        return row.optString("subjectDigest").takeIf { it.isNotEmpty() } ?: throw DeepSeekSubjectMissing()
    }
}

/** 每条账号有独立的密文。删除、暂停、换模型或限制消费方后，既有会话也须重新通过同一检查。 */
internal class DeepSeekBroker(
    private val vault: SecretVault,
    private val api: DeepSeekApi,
    private val changed: () -> Unit = {}
) {
    private val profiles = AccountProfiles(vault)
    private val writes = Mutex()

    private fun credential(id: String): String {
        require(validDeepSeekId(id))
        return checkNotNull(vault.get("auth_$id")).also { check(validDeepSeekToken(it)) }
    }

    suspend fun deviceId(): String = withContext(agentStorageIo) {
        vault.get("deepseek_device") ?: UUID.randomUUID().toString().also { vault.put("deepseek_device",it) }
    }

    // 独立的本机随机密钥只用于身份比对。摘要仅留在加密渠道记录中，不传给 Flutter、桥或助手。
    private fun digest(subject: String, create: Boolean): String {
        val key = vault.get("deepseek_subject_key") ?: run {
            if (!create) throw DeepSeekSubjectMissing()
            val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
            Base64.getEncoder().encodeToString(bytes).also { vault.put("deepseek_subject_key", it) }
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(Base64.getDecoder().decode(key), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(subject.toByteArray()))
    }

    suspend fun connect(
        token: String,
        inlineId: String? = null,
        renewal: DeepSeekRenewal? = null,
        current: () -> Boolean = { true },
    ): String {
        require(validDeepSeekToken(token))
        val id = try {
            accept(token, inlineId, renewal, current)
        } catch (error: Exception) {
            // 本次兑换已经完成，取消授权页无法撤回令牌。旧记录或并发连接持有同值令牌时保留。
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching {
                    writes.withLock {
                        val used = withContext(agentStorageIo) {
                            profiles.list().any { row ->
                                val key = row["id"] as String
                                validDeepSeekId(key) && vault.get("auth_$key") == token
                            }
                        }
                        if (!used) api.logout(token)
                    }
                }
            }
            throw error
        }
        refresh(id)
        return id
    }

    private suspend fun accept(
        token: String, inlineId: String?, renewal: DeepSeekRenewal?, current: () -> Boolean,
    ): String {
        check(current())
        val subject = inlineId ?: try {
            withContext(Dispatchers.IO) { api.profileId(token) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (e is PlanApiFailure && e.status == 401) throw e
            null
        }
        val id = renewal?.id ?: "deepseek-" + UUID.randomUUID().toString().replace("-","")
        writes.withLock {
            withContext(NonCancellable + agentStorageIo) {
                check(current())
                val expected = renewal?.expected(profiles)
                val tag = subject?.let { digest(it, create = renewal == null) }
                if (expected != null) {
                    if (tag == null) throw DeepSeekSubjectMissing()
                    if (!MessageDigest.isEqual(expected.toByteArray(), tag.toByteArray())) throw DeepSeekAccountMismatch()
                } else check(profiles.find(id) == null)
                check(current())
                vault.put("auth_$id",token)
                try {
                    profiles.deepSeek(id,null,"正在获取模型", subjectDigest = tag, renewed = renewal != null)
                } catch (error: Exception) { vault.remove("auth_$id");throw error }
            }
        }
        return id
    }

    private suspend fun invalidate(id: String, token: String, expectedRevision: String? = null) =
        withContext(NonCancellable + agentStorageIo) {
            // 推理报错可能迟于退出再登录。即使新旧令牌值相同，也只能注销实际发起请求的授权版本。
            if (expectedRevision != null && profiles.find(id)?.opt("revision") != expectedRevision) return@withContext
            if (vault.get("auth_$id") != token) return@withContext
            profiles.deepSeek(id,null,"请重新登录",signedIn=false)
            vault.remove("auth_$id")
            changed()
        }

    suspend fun refresh(id: String): String = writes.withLock {
        val (token, revision) = withContext(agentStorageIo) {
            val row = profiles.get(id)
            check(row.isDeepSeek() && row.optBoolean("signedIn"))
            credential(id) to row.getString("revision")
        }
        try {
            val specs = ModelSpecCatalog(DEEPSEEK_PROVIDER)
            val (models, complete) = withContext(Dispatchers.IO) {
                val response = api.list(token)
                val entries = deepSeekModels(response, specs)
                entries to (response.getJSONArray("data").length() <= 1000 &&
                    !response.optBoolean("has_more") && response.optString("nextPageToken").isEmpty())
            }
            val issue = if (models.isEmpty()) "账号没有返回可用模型" else ""
            val metadata = withContext(agentStorageIo) {
                val row = profiles.get(id)
                check(credential(id) == token && row.isDeepSeek() && row.optBoolean("signedIn") &&
                    row.getString("revision") == revision)
                profiles.deepSeek(id, models, issue)
                try {
                    profiles.specs.refresh(profiles.get(id), specs, complete)
                    true
                } catch (_: IllegalStateException) { false }
            }
            changed()
            if (metadata || issue.isNotEmpty()) issue else "已获取模型，但本机模型设置无法更新"
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (e is PlanApiFailure && e.status == 401) {
                invalidate(id,token)
                "账号授权已失效，请重新登录"
            } else {
                val issue = when ((e as? PlanApiFailure)?.status) {
                    403 -> "DeepSeek 拒绝访问模型目录（403），请确认账号权限"
                    429 -> "请求频繁，请稍后刷新"
                    else -> "模型获取失败，点此刷新"
                }
                withContext(agentStorageIo) {
                    val row = profiles.get(id)
                    if (row.optBoolean("signedIn") && !ChannelAccess.available(row)) profiles.deepSeek(id,null,issue)
                }
                issue
            }
        }
    }

    suspend fun logout(id: String): Boolean = writes.withLock {
        val token = withContext(agentStorageIo) {
            require(profiles.get(id).isDeepSeek())
            credential(id)
        }
        invalidate(id,token)
        try { withContext(Dispatchers.IO) { api.logout(token) }; true }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    // 只允许本机账号本人确认的一次固定短句。这里不接受外部正文，也不生成可供助手使用的授权。
    suspend fun probe(pick: ModelProbePick, owner: () -> Boolean, started: () -> Unit, output: ProbeReply) {
        require(validDeepSeekId(pick.id) && pick.agent.isEmpty())
        val checked = deepSeekRequest(pick.model, ModelProbes.prompt(pick.model, false), allowThinking = false)
        var usedToken: String? = null
        try {
            ModelProbes.asOwner(pick) {
                val (token, cap) = withContext(agentStorageIo) {
                    val row = profiles.get(pick.id)
                    check(owner() && row.isDeepSeek() && pick.matches(row))
                    credential(pick.id) to profiles.specs.outputCap(row, pick.model)
                }
                usedToken = token
                val probe = PlanSelection(pick.id, pick.revision, pick.model, "PROBE")
                profiles.streamMeasuredHosted(probe, "messages", started, output) { ready, body ->
                    api.stream(token, checked.withLimit(cap), ready, body)
                }
            }
        } catch (error: PlanApiFailure) {
            if (error.status == 401) usedToken?.let { invalidate(pick.id, it, pick.revision) }
            throw error
        }
    }

    suspend fun stream(
        choice: PlanSelection, data: ByteArray, started: () -> Unit, output: OutputStream,
        budget: RebuiltBudget? = null
    ) {
        var usedToken: String? = null
        try {
            ActiveModelRequests.run(choice) {
                val checked = deepSeekRequest(choice.model, data,
                    allowThinking = choice.agent == AgentProgram.CODEX.name,
                    allowToolAddition = choice.agent == AgentProgram.CLAUDE.name)
                val (token, cap) = withContext(agentStorageIo) {
                    val row = profiles.get(choice.id)
                    check(row.isDeepSeek() && row.optBoolean("signedIn") && row.getString("revision") == choice.revision)
                    check(ChannelAccess.allowed(row,choice.agent,choice.model))
                    credential(choice.id) to profiles.specs.outputCap(row, choice.model)
                }
                budget?.checkLimit(cap)
                usedToken = token
                profiles.streamMeasuredHosted(choice, "messages", started, output) { ready, body ->
                    api.stream(token, checked.withLimit(cap), ready, body)
                }
            }
        } catch (e: PlanApiFailure) {
            // 先退出本次在途登记。失效操作仍须取消同一旧授权的其他请求，但不能把当前 401 覆盖为取消。
            if (e.status == 401) usedToken?.let { invalidate(choice.id, it, choice.revision) }
            throw e
        }
    }
}
