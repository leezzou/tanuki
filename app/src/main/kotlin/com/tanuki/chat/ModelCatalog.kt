package com.tanuki.chat

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

// 只展示本机生成的文案，不读取或转发可能含密钥、地址或内部诊断的错误正文。
internal class ModelCatalogHttpError(status: Int) : IOException(when (status) {
    401 -> "渠道未通过认证（401），请核对 API Key 和协议。"
    403 -> "模型目录访问被拒绝（403），请确认渠道权限。"
    404, 405 -> "服务未提供此模型目录（$status），请核对 API 地址或手动填写模型 ID。"
    429 -> "模型目录请求受限（429），请稍后重试。"
    in 300..399 -> "模型目录要求重定向（$status），请填写最终 API 地址。"
    in 500..599 -> "模型目录服务暂时不可用（$status），请稍后重试。"
    else -> "获取模型失败（$status），请核对 API 地址和协议。"
})

/** 每次查询独占游标和预算。只有编辑页主动查询才分配可以取消的编号。 */
internal class ModelCatalog(
    private val timeoutMs: Long = 25_000,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) {
    private companion object {
        const val OPENROUTER_PAGE = 100
        const val MAX_MODELS = 1000
    }

    data class Result(val models: List<String>, val complete: Boolean, val specs: ModelSpecCatalog) {
        // 不向界面返回网页、凭据、分页令牌或供应商错误原文。
        fun wire(): Any = if (complete) models else mapOf("models" to models, "complete" to false)
    }

    private val edits = ConcurrentHashMap<String, Job>()

    fun cancel(id: String) { edits[id]?.cancel() }

    suspend fun preview(
        id: String, onReady: (JSONObject, Result) -> Unit = { _, _ -> }, profile: suspend () -> JSONObject
    ): Any = supervisorScope {
        require(id.length in 1..32)
        val task = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val row = profile()
            val result = read(row)
            currentCoroutineContext().ensureActive()
            onReady(row, result)
            result.wire()
        }
        if (edits.putIfAbsent(id, task) != null) {
            task.cancel()
            error("重复查询")
        }
        try {
            task.await()
        } catch (cancelled: CancellationException) {
            // 单独取消查询也须完成原方法回执。宿主生命周期结束时继续传播取消。
            currentCoroutineContext().ensureActive()
            mapOf("cancelled" to true)
        } finally {
            edits.remove(id, task)
        }
    }

    suspend fun read(profile: JSONObject, verify: suspend () -> Unit = {}): Result {
        val provider = profile.getString("provider")
        val endpoint = ModelChannel.catalogUrl(profile)
        val key = profile.optString("apiKey")
        val models = linkedSetOf<String>()
        val specs = ModelSpecCatalog(provider)
        val seen = mutableSetOf<String>()
        var bytesLeft = 6 * 1024 * 1024
        var rowsLeft = 4000
        var suffix = if (provider == "openrouter") offset(0) else ""
        val complete = withTimeoutOrNull(timeoutMs) {
            repeat(20) { index ->
                // 授权变化须整次拒绝，不能当成网络中断返回之前读到的目录。
                if (index > 0) verify()
                currentCoroutineContext().ensureActive()
                try {
                    val (root, size) = page(URL(endpoint + suffix), provider, key, bytesLeft)
                    bytesLeft -= size
                    val rows = root.optJSONArray("data") ?: root.getJSONArray("models")
                    for (i in 0 until rows.length()) {
                        if (rowsLeft-- == 0) return@withTimeoutOrNull false
                        val row = rows.optJSONObject(i) ?: continue
                        val id = (row.opt("id") as? String).orEmpty().ifEmpty {
                            (row.opt("name") as? String).orEmpty().removePrefix("models/")
                        }
                        if (!ChannelAccess.valid(id) || echoesKey(id, key)) continue
                        if (models.size == MAX_MODELS && id !in models) return@withTimeoutOrNull false
                        models.add(id)
                        specs.add(id, row)
                    }
                    // OpenRouter 从原始行数计算偏移量，不能用去重或过滤后的模型个数。
                    suffix = if (provider == "openrouter" && rows.length() == OPENROUTER_PAGE) {
                        offset((index + 1) * OPENROUTER_PAGE)
                    } else {
                        if (provider == "openrouter" && rows.length() > OPENROUTER_PAGE) return@withTimeoutOrNull false
                        next(provider, root, key) ?: return@withTimeoutOrNull true
                    }
                    if (!seen.add(suffix) || models.size >= MAX_MODELS || rowsLeft <= 0 || bytesLeft <= 0)
                        return@withTimeoutOrNull false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (models.isEmpty()) throw failure
                    return@withTimeoutOrNull false
                }
            }
            false
        }
        currentCoroutineContext().ensureActive()
        if (complete == null && models.isEmpty()) throw IOException("获取模型超时")
        verify()
        return Result(models.toList(), complete == true, specs)
    }

    private fun echoesKey(text: String, key: String): Boolean =
        text == key || key.length >= 8 && key in text

    private fun offset(rows: Int) = "?limit=$OPENROUTER_PAGE&offset=$rows"

    // 只把已知协议的游标编码成固定参数，绝不解析服务端给出的下一页地址。
    private fun next(provider: String, root: JSONObject, key: String): String? {
        val more = root.opt("has_more")
        val token = root.opt("nextPageToken")
        val (name, cursor) = when {
            provider == "google" && token is String && token.isNotEmpty() -> "pageToken" to token
            provider in setOf("anthropic", "openai") && more == true -> {
                val last = root.opt("last_id") as? String ?: error("缺少模型游标")
                require(ChannelAccess.valid(last))
                (if (provider == "anthropic") "after_id" else "after") to last
            }
            else -> {
                fun pending(value: Any?) = value != null && value != JSONObject.NULL && value != "" && value != false
                require(!pending(more) && !pending(token) && !pending(root.optJSONObject("links")?.opt("next")) &&
                    listOf("next", "next_url", "next_page_token", "hasMore").none { pending(root.opt(it)) })
                return null
            }
        }
        require(cursor.length in 1..2048 && cursor.none { it.isISOControl() || it.isWhitespace() })
        require(!echoesKey(cursor, key))
        return "?$name=" + URLEncoder.encode(cursor, "UTF-8")
    }

    private suspend fun page(url: URL, provider: String, key: String, remaining: Int) = withContext(Dispatchers.IO) {
        val connection = open(url)
        streamTransport(connection::disconnect).use {
            currentCoroutineContext().ensureActive()
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8000
            connection.readTimeout = 12000
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            if (provider == "anthropic") connection.setRequestProperty("anthropic-version", "2023-06-01")
            if (key.isNotBlank()) when (provider) {
                "google" -> connection.setRequestProperty("x-goog-api-key", key)
                "anthropic" -> connection.setRequestProperty("x-api-key", key)
                else -> connection.setRequestProperty("Authorization", "Bearer $key")
            }
            val status = connection.responseCode
            if (status != 200) throw ModelCatalogHttpError(status)
            val limit = minOf(remaining, 2 * 1024 * 1024)
            val buffer = ByteArrayOutputStream()
            connection.inputStream.use { stream ->
                val block = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val size = stream.read(block)
                    if (size == -1) break
                    require(buffer.size() + size <= limit)
                    buffer.write(block, 0, size)
                }
            }
            val text = buffer.toString("UTF-8")
            ModelChannel.checkDepth(text)
            JSONObject(text) to buffer.size()
        }
    }
}
