package com.tanuki.relay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.CookieHandler
import java.net.URL
import java.nio.ByteBuffer
import javax.net.ssl.HttpsURLConnection

internal fun interface PairServer {
    suspend fun call(origin: String, path: String, body: String?, proof: String?): JSONObject
}

/** 独立 HTTPS 请求，无浏览器、重定向、旧账号或 Web Cookie。 */
internal object PairHttps : PairServer {
    private val operations = Regex("/api/v1/device-pairing/sessions/[0-9a-fA-F-]{36}/(claim|mobile/status|mobile/cancel)")

    override suspend fun call(origin: String, path: String, body: String?, proof: String?): JSONObject =
        withContext(Dispatchers.IO) {
            val request = body?.toByteArray()
            pairRequire(when (path) {
                "/api/v1/auth/oauth/providers" -> request == null && proof == null
                "/api/v1/auth/refresh", "/api/v1/device-pairing/resolve" -> request != null && proof == null
                else -> operations.matches(path) && proof != null && request != null
            })
            val maxRequest = if (path == "/api/v1/auth/refresh") 32768 else 8192
            pairRequire(request == null || request.size <= maxRequest)
            request(origin, path, request, proof, null)
        }

    suspend fun peer(credentials: RelayCredentials): JSONObject = withContext(Dispatchers.IO) {
        pairRequire(credentials.hostId.matches(Regex("[a-zA-Z0-9-]{1,64}")))
        pairRequire(credentials.accessToken.length in 1..16384 &&
            credentials.accessToken.all { it.code in 33..126 })
        request(credentials.origin, "/api/v1/devices/${credentials.hostId}", null, null, credentials.accessToken)
    }

    private fun request(
        origin: String, path: String, request: ByteArray?, proof: String?, bearer: String?
    ): JSONObject {
            pairRequire(CookieHandler.getDefault() == null, "当前网络环境无法隔离账号 Cookie")
            val connection = URL(pairOrigin(origin) + path).openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.allowUserInteraction = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 12_000
                connection.setRequestProperty("Cache-Control", "no-store")
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (bearer != null) connection.setRequestProperty("Authorization", "Bearer $bearer")
                if (request != null) {
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(request.size)
                    connection.setRequestProperty("Content-Type", "application/json")
                    if (proof != null) connection.setRequestProperty("X-DSH-Pairing-Proof", proof)
                    connection.outputStream.use { it.write(request) }
                }
                val status = connection.responseCode
                pairRequire(status !in 300..399, "服务器要求跳转，已拒绝")
                if (bearer != null) {
                    if (status == 401) throw PairProblem("授权已过期", code = "RELAY_UNAUTHORIZED")
                    pairRequire(status != 403 && status != 404, "这台电脑已移除或没有授予连接权限")
                }
                val stream = if (status == 200) connection.inputStream else connection.errorStream
                val text = stream?.use { input ->
                    val bytes = ByteArrayOutputStream()
                    val chunk = ByteArray(4096)
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        pairRequire(bytes.size() + n <= 65536, "服务器响应过大")
                        bytes.write(chunk, 0, n)
                    }
                    Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                }
                return reply(status, text)
            } catch (error: CancellationException) {
                throw error
            } catch (error: PairProblem) {
                throw error
            } catch (_: Exception) {
                throw PairProblem("暂时无法连接服务器", retry = true)
            } finally {
                connection.disconnect()
            }
        }

    internal fun reply(status: Int, text: String?): JSONObject {
        val value = text?.let { runCatching { PairJson.parse(it) }.getOrNull() }
        if (status == 200) return value ?: throw PairProblem("服务器响应格式无效", retry = true)
        val error = value?.optJSONObject("error")
        val valid = error != null && error.opt("message") is String && error.opt("requestId") is String &&
            error.opt("retryable") is Boolean
        val code = if (valid) error.opt("code") as? String else null
        // 仅明确、结构完整的鉴权错误可以废弃旧凭据。禁止显示服务端提供的自由文本。
        throw when {
            status == 429 -> PairProblem("服务器繁忙，稍后重试", retry = true, waitMs = 8_000)
            status == 503 && code == "AUTHORIZATION_SYNC_PENDING" ->
                PairProblem("正在同步授权", retry = true, code = code)
            status >= 500 -> PairProblem("服务器暂时不可用", retry = true)
            status == 404 -> PairProblem("配对码已过期或服务器不支持扫码")
            status == 409 && code == "PAIRING_CLOSED" -> PairProblem("配对已关闭", code = code)
            status == 403 && code == "PAIRING_REQUIRED" -> PairProblem("请先在电脑上登记此服务器账号")
            code == "PAIRING_ACCOUNT_CONFLICT" -> PairProblem("手机和电脑属于不同账号，无法配对")
            status in listOf(401, 403) && code in listOf("AUTH_INVALID", "DEVICE_REVOKED", "DEVICE_NOT_FOUND") ->
                PairProblem("设备授权已失效，请重新配对", code = code.orEmpty())
            status in listOf(401, 403) && code == null -> PairProblem("无法验证服务器响应，请稍后重试", retry = true)
            else -> PairProblem("配对未获授权，请刷新电脑上的二维码")
        }
    }
}
