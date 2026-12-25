package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import java.io.OutputStream
import java.util.UUID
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
internal fun deepSeekModels(response: JSONObject): Map<String,String> {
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
        val name = (row.opt("name") as? String).orEmpty().trim()
        models[id] = name.takeIf { it.length in 1..180 && it.none(Char::isISOControl) } ?: id
        if (models.size == 1000) break
    }
    return models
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

    suspend fun connect(token: String): String {
        require(validDeepSeekToken(token))
        val id = "deepseek-" + UUID.randomUUID().toString().replace("-","")
        withContext(NonCancellable + agentStorageIo) {
            vault.put("auth_$id",token)
            try { profiles.deepSeek(id,null,"正在获取模型") }
            catch (error: Exception) { vault.remove("auth_$id");throw error }
        }
        refresh(id)
        return id
    }

    private suspend fun invalidate(id: String, token: String) = withContext(NonCancellable + agentStorageIo) {
        if (vault.get("auth_$id") == token) {
            profiles.deepSeek(id,null,"请重新登录",signedIn=false)
            vault.remove("auth_$id")
            changed()
        }
    }

    suspend fun refresh(id: String): String = writes.withLock {
        val token = withContext(agentStorageIo) {
            check(profiles.get(id).let { it.isDeepSeek() && it.optBoolean("signedIn") })
            credential(id)
        }
        try {
            val models = withContext(Dispatchers.IO) { deepSeekModels(api.list(token)) }
            val issue = if (models.isEmpty()) "账号没有返回可用模型" else ""
            withContext(agentStorageIo) {
                check(credential(id) == token)
                profiles.deepSeek(id,models,issue)
            }
            changed()
            issue
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (e is PlanApiFailure && e.status == 401) {
                invalidate(id,token)
                "账号授权已失效，请重新登录"
            } else {
                val issue = if (e is PlanApiFailure && e.status == 429) "请求频繁，请稍后刷新" else "模型获取失败，点此刷新"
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

    suspend fun stream(choice: PlanSelection, data: ByteArray, started: () -> Unit, output: OutputStream) {
        val checked = deepSeekRequest(choice.model,data)
        val token = withContext(agentStorageIo) {
            val row = profiles.get(choice.id)
            check(row.isDeepSeek() && row.optBoolean("signedIn") && row.getString("revision") == choice.revision)
            check(ChannelAccess.allowed(row,choice.agent,choice.model))
            credential(choice.id)
        }
        try {
            withContext(Dispatchers.IO) { api.stream(token,checked,started,output) }
        } catch (e: PlanApiFailure) {
            if (e.status == 401) invalidate(choice.id,token)
            throw e
        }
    }
}
