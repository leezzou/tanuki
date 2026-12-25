package com.tanuki.chat

import com.tanuki.web.DshOAuth
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject

/** 对照 DeepSeek 官方账号协议实现的本机授权。只启动一次性回调，不启动 DSH 或任何 CLI。 */
internal class DeepSeekAuthorization(port: Int) {
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private fun nonce() = encoder.encodeToString(ByteArray(32).also(random::nextBytes))
    private val state = nonce()
    private val verifier = nonce()
    private val origin = "http://127.0.0.1:$port"
    private val redirect = "$origin/oauth/callback"
    private var authorization: String? = null
    private var received: PlanAuthorization.Callback? = null
    var remaining = 600_000L
        private set

    init { require(port in 1..65535) }

    fun initialize(locale: String): JSONObject {
        require(locale in setOf("zh_CN","en_US"))
        val hash = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        return JSONObject().put("code_challenge",encoder.encodeToString(hash))
            .put("code_challenge_method","S256").put("state",state)
            .put("redirect_uri",redirect).put("login_source","web").put("locale",locale)
    }

    fun accept(reply: JSONObject): String {
        check(authorization == null)
        val url = reply.getString("authorize_url")
        val id = reply.getString("authorize_id")
        val seconds = reply.getLong("expires_in")
        require(seconds > 0 && id.matches(Regex("[A-Za-z0-9._~-]{1,1024}")))
        require(DshOAuth.isAuthorization(url))
        val params = URI(url).rawQuery.split('&')
        val ids = params.filter { it.substringBefore('=') == "authorize_id" }
        require(ids.size == 1 && ids.single().substringAfter('=') == id)
        remaining = minOf(600L,seconds) * 1000L
        authorization = id
        return url
    }

    fun callback(target: String): PlanAuthorization.Callback? = runCatching {
        check(authorization != null && received == null)
        require(target.startsWith("/oauth/callback?") && DshOAuth.isCallback(origin + target,origin,"GET",true))
        val args = URI(target).rawQuery.split('&').associate {
            URLDecoder.decode(it.substringBefore('='),"UTF-8") to URLDecoder.decode(it.substringAfter('='),"UTF-8")
        }
        require(MessageDigest.isEqual(state.toByteArray(),args.getValue("state").toByteArray()))
        val code = args.getValue("code")
        require(code.all { it.code in 33..126 })
        PlanAuthorization.Callback("",code).also { received = it }
    }.getOrNull()

    fun exchange(answer: PlanAuthorization.Callback, device: String, model: String, os: String): JSONObject {
        check(received === answer && !answer.denied)
        return JSONObject().put("code",answer.code).put("code_verifier",verifier)
            .put("redirect_uri",redirect).put("device_id",device)
            .put("device_model",model).put("os_version",os)
    }

    fun grant(reply: JSONObject): String {
        check(received != null)
        require(DshOAuth.isAuthorizedEndpoint(reply.getString("authorized_url")))
        return reply.getString("token").also { require(validDeepSeekToken(it)) }
    }

    fun cancellation(): JSONObject? = authorization?.let {
        JSONObject().put("authorize_id",it).put("code_verifier",verifier)
    }
}

internal fun validDeepSeekToken(value:String): Boolean =
    value.length in 1..16384 && value.all { it.code in 33..126 } && !value.startsWith("dsh_mock_")
