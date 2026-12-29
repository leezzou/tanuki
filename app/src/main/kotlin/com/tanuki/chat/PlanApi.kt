package com.tanuki.chat

import com.tanuki.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** 只暴露固定用途的方法。调用方不能指定认证域名、请求路径或额外 HTTP 头。 */
internal interface PlanApi {
    fun exchange(form: Map<String, String>): JSONObject

    fun keys(): JSONObject

    fun list(token: String): JSONObject

    fun revoke(form: Map<String, String>)

    suspend fun stream(token: String, payload: ByteArray, started: () -> Unit, output: OutputStream)
}

internal class PlanApiFailure(val status: Int, val limited: Boolean = status == 429) :
    Exception("账号服务请求未完成") {
    fun messageForUser() =
        when (status) {
            400,
            401,
            403 -> "授权已失效或没有方案使用权限，请重新登录"
            429 -> "请求频繁或可用额度不足，请稍后再试"
            else -> "暂时无法连接 ChatGPT，请重试"
        }
}

internal object OpenAiPlanApi : PlanApi {
    private fun <T> request(
        address: String,
        token: String? = null,
        payload: ByteArray? = null,
        owner: CoroutineScope? = null,
        consume: (InputStream) -> T,
    ): T {
        require(
            address in
                setOf(PLAN_TOKEN, PLAN_REVOKE, PLAN_KEYS, "$PLAN_API/models", "$PLAN_API/responses")
        )
        require((token != null) == address.startsWith("$PLAN_API/"))
        val stream = owner != null
        val usage = owner?.coroutineContext?.get(UsageDispatch)
        val connection = URL(address).openConnection() as HttpsURLConnection
        val transport = owner?.streamTransport(connection::disconnect)
        try {
            owner?.ensureActive()
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.allowUserInteraction = false
            connection.connectTimeout = 12000
            connection.readTimeout = if (stream) 180000 else 24000
            connection.setRequestProperty(
                "Accept",
                if (stream) "text/event-stream" else "application/json",
            )
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty(
                "User-Agent",
                "Douya/${BuildConfig.VERSION_NAME} (+https://github.com/leezzou/tanuki)",
            )
            if (token != null) {
                require(token.isNotEmpty() && token.all { it.code in 33..126 })
                connection.setRequestProperty("Authorization", "Bearer $token")
            }
            if (payload != null) {
                connection.requestMethod = "POST"
                connection.setRequestProperty(
                    "Content-Type",
                    if (stream) "application/json" else "application/x-www-form-urlencoded",
                )
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(payload.size)
                owner?.ensureActive()
                connection.outputStream.use {
                    owner?.ensureActive()
                    usage?.sent = true
                    it.write(payload)
                }
            }
            val status = connection.responseCode
            usage?.status = status
            if (status != 200) {
                val limited =
                    runCatching {
                            connection.errorStream?.use { data ->
                                stream && planUsageError(read(data, 64 * 1024).toString())
                            }
                        }
                        .getOrNull() == true
                throw PlanApiFailure(status, limited || status == 429)
            }
            if (
                stream &&
                    !connection.contentType
                        .orEmpty()
                        .substringBefore(';')
                        .trim()
                        .equals("text/event-stream", true)
            ) {
                throw PlanApiFailure(502)
            }
            owner?.ensureActive()
            return connection.inputStream.use(consume)
        } finally {
            if (transport != null) transport.close() else connection.disconnect()
        }
    }

    private fun read(data: InputStream, limit: Int = 4 * 1024 * 1024): JSONObject {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = data.read(buffer)
            if (count < 0) break
            check(out.size() + count <= limit)
            out.write(buffer, 0, count)
        }
        val text = out.toString("UTF-8")
        ModelChannel.checkDepth(text)
        return JSONObject(text)
    }

    override fun exchange(form: Map<String, String>) =
        request(PLAN_TOKEN, payload = planForm(form).toByteArray(), consume = { read(it) })

    override fun keys() = request(PLAN_KEYS, consume = { read(it) })

    override fun list(token: String) = request("$PLAN_API/models", token, consume = { read(it) })

    override fun revoke(form: Map<String, String>) =
        request(PLAN_REVOKE, payload = planForm(form).toByteArray()) { Unit }

    override suspend fun stream(
        token: String,
        payload: ByteArray,
        started: () -> Unit,
        output: OutputStream,
    ) = coroutineScope {
        request("$PLAN_API/responses", token, payload, owner = this) { data ->
            started()
            val buffer = ByteArray(16384)
            var remaining = 32 * 1024 * 1024
            while (true) {
                val count = data.read(buffer)
                if (count < 0) break
                remaining -= count
                check(remaining >= 0)
                ensureActive()
                output.write(buffer, 0, count)
                output.flush()
            }
        }
    }
}
