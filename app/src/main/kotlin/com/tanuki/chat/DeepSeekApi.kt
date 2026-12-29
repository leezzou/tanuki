package com.tanuki.chat

import com.tanuki.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal interface DeepSeekApi {
    fun initialize(data: JSONObject): JSONObject
    fun exchange(data: JSONObject): JSONObject
    fun cancel(data: JSONObject)
    fun profileId(token: String): String? = null
    fun list(token: String): JSONObject
    fun logout(token: String)
    suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: OutputStream)
}

// 只接受官方当前用户接口与授权响应内的稳定 ID，不使用名称、联系方式或设备标识猜测身份。
internal fun deepSeekSubject(user: JSONObject?): String? = (user?.opt("id") as? String)?.takeIf {
    it.length in 1..1024 && it.none { char -> char.isWhitespace() || char.isISOControl() || char.isSurrogate() }
}

/** 只连接各自的固定端点，不重定向。仅在主动登录且授权响应缺少 ID 时查询一次当前用户。 */
internal object OfficialDeepSeekApi : DeepSeekApi {
    private const val PLATFORM = "https://platform.deepseek.com/auth-api/v0"
    private const val INFERENCE = "https://api.deepseek.com"
    private enum class Endpoint(val address: String, val needsGrant: Boolean = false) {
        INIT("$PLATFORM/dsh/auth_init"),
        EXCHANGE("$PLATFORM/dsh/auth_exchange"),
        CANCEL("$PLATFORM/dsh/auth_cancel"),
        PROFILE("$PLATFORM/users/current", true),
        LOGOUT("$PLATFORM/users/logout", true),
        MODELS("$INFERENCE/models", true),
        MESSAGES("$INFERENCE/anthropic/v1/messages", true)
    }

    fun locale() = if (Locale.getDefault().language == "zh") "zh_CN" else "en_US"

    // 与官方账号客户端的 Messages 请求一致。只追加本机常量，绝不透传助手提交的头。
    internal fun messageHeaders(messages: DeepSeekMessages, add: (String,String) -> Unit) {
        add("anthropic-version","2023-06-01")
        if (messages.hasToolAddition) add("anthropic-beta","mid-conversation-tool-changes-2026-07-01")
    }

    private fun <T> request(
        endpoint: Endpoint, token: String? = null, platformBody: ByteArray? = null,
        messages: DeepSeekMessages? = null, owner: CoroutineScope? = null, consume: (InputStream) -> T
    ): T {
        require(endpoint.needsGrant == (token != null))
        val stream = endpoint == Endpoint.MESSAGES
        val usage = if (stream) owner?.coroutineContext?.get(UsageDispatch) else null
        require(stream == (messages != null) && (!stream || platformBody == null))
        val data = messages?.body ?: platformBody
        val connection = URL(endpoint.address).openConnection() as HttpsURLConnection
        val transport = owner?.streamTransport(connection::disconnect)
        try {
            owner?.ensureActive()
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.allowUserInteraction = false
            connection.connectTimeout = if (endpoint == Endpoint.CANCEL || endpoint == Endpoint.PROFILE) 3000 else 10_000
            connection.readTimeout = when (endpoint) {
                Endpoint.MESSAGES -> 180_000
                Endpoint.CANCEL, Endpoint.PROFILE -> 3000
                else -> 20_000
            }
            connection.requestMethod = if (endpoint == Endpoint.MODELS || endpoint == Endpoint.PROFILE) "GET" else "POST"
            connection.setRequestProperty("User-Agent","Douya/${BuildConfig.VERSION_NAME}")
            connection.setRequestProperty("Accept",if (stream) "text/event-stream" else "application/json")
            connection.setRequestProperty("x-client-platform","web")
            connection.setRequestProperty("x-client-version",BuildConfig.VERSION_NAME)
            if (endpoint != Endpoint.MODELS && !stream) {
                connection.setRequestProperty("x-client-bundle-id","")
                connection.setRequestProperty("x-client-locale",locale())
                connection.setRequestProperty("x-client-timezone-offset",
                    (TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000).toString())
            }
            if (token != null) {
                require(validDeepSeekToken(token))
                connection.setRequestProperty("x-dsh-auth-token",token)
            }
            if (messages != null) messageHeaders(messages,connection::addRequestProperty)
            if (data != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type","application/json")
                connection.setFixedLengthStreamingMode(data.size)
                owner?.ensureActive()
                connection.outputStream.use {
                    owner?.ensureActive()
                    usage?.sent = true
                    it.write(data)
                }
            }
            val code = connection.responseCode
            usage?.status = code
            if (code != 200) throw PlanApiFailure(code)
            if (stream && !connection.contentType.orEmpty().substringBefore(';').trim()
                    .equals("text/event-stream",true)) throw PlanApiFailure(502)
            owner?.ensureActive()
            return connection.inputStream.use(consume)
        } finally {
            if (transport != null) transport.close() else connection.disconnect()
        }
    }

    private fun read(input: InputStream): JSONObject {
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            require(bytes.size() + n <= 2 * 1024 * 1024)
            bytes.write(chunk,0,n)
        }
        val text = bytes.toString("UTF-8")
        ModelChannel.checkDepth(text)
        return JSONObject(text)
    }

    private fun platform(endpoint: Endpoint, data: JSONObject? = null, token: String? = null): JSONObject {
        val reply = request(endpoint,token,data?.toString()?.toByteArray(),consume = ::read)
        if (reply.optInt("code") == 40003) throw PlanApiFailure(401)
        check(reply.getInt("code") == 0)
        val result = reply.getJSONObject("data")
        check(result.getInt("biz_code") == 0)
        return if (endpoint == Endpoint.INIT || endpoint == Endpoint.EXCHANGE || endpoint == Endpoint.PROFILE) result.getJSONObject("biz_data")
            else JSONObject()
    }

    override fun initialize(data: JSONObject) = platform(Endpoint.INIT,data)
    override fun exchange(data: JSONObject) = platform(Endpoint.EXCHANGE,data)
    override fun cancel(data: JSONObject) { platform(Endpoint.CANCEL,data) }
    override fun profileId(token: String) = deepSeekSubject(platform(Endpoint.PROFILE, token = token))
    override fun list(token: String) = request(Endpoint.MODELS,token,consume = ::read)
    override fun logout(token: String) { platform(Endpoint.LOGOUT,token = token) }
    override suspend fun stream(token: String, data: DeepSeekMessages, started: () -> Unit, output: OutputStream) = coroutineScope {
        // 账号协议已经过授权校验，只做同协议的工具结构修正，不推断该账号拥有其他 API。
        val wire = MagpieCodec.prepare("deepseek-login", data.model, "messages", true, data.body, data.outputCap)
        check(wire.protocol == "messages" && wire.stream)
        val messages = DeepSeekMessages(data.model, wire.bytes, data.hasToolAddition)
        request(Endpoint.MESSAGES,token,messages = messages,owner = this) { input ->
            started()
            val bytes = ByteArray(8192)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                ensureActive()
                output.write(bytes,0,n)
                output.flush()
            }
        }
    }
}
