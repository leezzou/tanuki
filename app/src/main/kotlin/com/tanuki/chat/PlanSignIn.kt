package com.tanuki.chat

import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

internal const val PLAN_ISSUER = "https://auth.openai.com"
internal const val PLAN_API = "https://api.openai.com/v1"
internal const val PLAN_AUTHORIZE = "$PLAN_ISSUER/api/accounts/authorize"
internal const val PLAN_TOKEN = "$PLAN_ISSUER/api/accounts/oauth/token"
internal const val PLAN_REVOKE = "$PLAN_ISSUER/api/accounts/oauth/revoke"
internal const val PLAN_KEYS = "$PLAN_ISSUER/.well-known/jwks.json"
internal const val PLAN_USE = "chatgpt.tokens.use.direct"
internal const val PLAN_PATH = "/auth/callback"
private const val REGISTER = "dynamic_agent_client"
private val random = SecureRandom()
private val base64Url = Base64.getUrlEncoder().withoutPadding()

private fun nonceValue() = base64Url.encodeToString(ByteArray(32).also(random::nextBytes))

private fun encodeForm(value: String) = URLEncoder.encode(value, "UTF-8")

internal fun planForm(args: Map<String, String>) =
    args.entries.joinToString("&") { encodeForm(it.key) + "=" + encodeForm(it.value) }

internal fun validClientId(value: String) =
    value != REGISTER && value.matches(Regex("[A-Za-z0-9_.:-]{1,256}"))

/** 一次浏览器授权只允许自己的回调。它不持有或导出其他登录的账号文件。 */
internal class PlanAuthorization(hostId: String, port: Int, private val existing: String? = null) {
    private val state = nonceValue()
    private val verifier = nonceValue()
    val nonce = nonceValue()
    private val redirect = "http://127.0.0.1:$port$PLAN_PATH"
    val url: String

    init {
        require(port in 1..65535 && hostId.matches(Regex("urn:uuid:[a-f0-9-]{36}")))
        require(existing == null || validClientId(existing))
        val params =
            linkedMapOf(
                "response_type" to "code",
                "client_id" to (existing ?: REGISTER),
                "redirect_uri" to redirect,
                "ext_agent_host_id" to hostId,
                "resource" to PLAN_API,
                "scope" to "openid profile email offline_access resource.invoke $PLAN_USE",
                "state" to state,
                "nonce" to nonce,
                "code_challenge_method" to "S256",
                "code_challenge" to
                    base64Url.encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
                    ),
            )
        if (existing == null) params["agent_name_hint"] = "豆芽"
        url = PLAN_AUTHORIZE + "?" + planForm(params)
    }

    class Callback(val clientId: String, val code: String, val denied: Boolean = false)

    fun callback(target: String): Callback? =
        runCatching {
                require(target.length <= 8192 && target.startsWith("$PLAN_PATH?"))
                val uri = URI(target)
                require(
                    !uri.isAbsolute &&
                        uri.rawAuthority == null &&
                        uri.rawFragment == null &&
                        uri.rawPath == PLAN_PATH
                )
                fun decode(value: String) = URLDecoder.decode(value, "UTF-8")
                val fields = mutableMapOf<String, String>()
                for (pair in uri.rawQuery.split('&')) {
                    require('=' in pair)
                    val name = decode(pair.substringBefore('='))
                    require(fields.put(name, decode(pair.substringAfter('='))) == null)
                }
                require(
                    MessageDigest.isEqual(
                        fields.getValue("state").toByteArray(),
                        state.toByteArray(),
                    )
                )
                require(fields["iss"] == null || fields["iss"] == PLAN_ISSUER)
                if ("error" in fields) {
                    require("code" !in fields)
                    return@runCatching Callback("", "", denied = true)
                }
                val client = fields["client_id"] ?: requireNotNull(existing)
                require(validClientId(client) && (existing == null || existing == client))
                val code = fields.getValue("code")
                require(code.length in 1..6144 && code.all { it.code in 33..126 })
                Callback(client, code)
            }
            .getOrNull()

    fun exchange(result: Callback): Map<String, String> {
        require(!result.denied)
        return mapOf(
            "grant_type" to "authorization_code",
            "client_id" to result.clientId,
            "code" to result.code,
            "code_verifier" to verifier,
            "redirect_uri" to redirect,
            "resource" to PLAN_API,
        )
    }
}

/** 使用系统签名验证器及官方公开密钥，签名与声明全部验证成功才接收身份。 */
internal object PlanIdentity {
    private val decoder = Base64.getUrlDecoder()

    private fun part(segment: String) = JSONObject(decoder.decode(segment).toString(Charsets.UTF_8))

    fun verify(token: String, keys: JSONObject, client: String, nonce: String, now: Long): String {
        require(token.length <= 65536 && validClientId(client) && nonce.isNotEmpty())
        val pieces = token.split('.')
        require(pieces.size == 3 && pieces.all { it.matches(Regex("[A-Za-z0-9_-]+")) })
        val header = part(pieces[0])
        require(header.getString("alg") == "RS256" && !header.has("crit"))
        val keyId = header.getString("kid")
        require(keyId.isNotEmpty())
        val entry = keys.getJSONArray("keys").objects().single { it.optString("kid") == keyId }
        require(
            entry.getString("kty") == "RSA" &&
                entry.optString("use", "sig") == "sig" &&
                entry.optString("alg", "RS256") == "RS256"
        )
        fun unsigned(field: String) = BigInteger(1, decoder.decode(entry.getString(field)))
        val key =
            KeyFactory.getInstance("RSA")
                .generatePublic(RSAPublicKeySpec(unsigned("n"), unsigned("e")))
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(key)
        verifier.update((pieces[0] + "." + pieces[1]).toByteArray(Charsets.US_ASCII))
        require(verifier.verify(decoder.decode(pieces[2])))
        val claims = part(pieces[1])
        require(claims.getString("iss") == PLAN_ISSUER && claims.getString("nonce") == nonce)
        val audiences =
            when (val aud = claims.get("aud")) {
                is String -> listOf(aud)
                is JSONArray -> aud.strings()
                else -> error("受众格式无效")
            }
        require(client in audiences)
        if (audiences.size > 1 || claims.has("azp")) require(claims.getString("azp") == client)
        require(claims.getLong("exp") > now && claims.getLong("iat") <= now + 60)
        if (claims.has("nbf")) require(claims.getLong("nbf") <= now + 60)
        // Android 的 getString 会把数字和 JSON 空值也转成字符串，主体只能按原始字符串比较。
        val subject = requireNotNull(claims.opt("sub") as? String)
        require(subject.isNotBlank() && subject.length <= 1024)
        return subject
    }
}
