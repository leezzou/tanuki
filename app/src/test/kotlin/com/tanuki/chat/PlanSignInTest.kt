package com.tanuki.chat

import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanSignInTest {
    private val host = "urn:uuid:8273c575-599c-4477-a938-a59280ced1af"
    private val client = "oaiapp_test"
    private val attempt = PlanAuthorization(host, 15473)
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    private fun encode(bytes: ByteArray) = encoder.encodeToString(bytes)

    private fun query(value: String) =
        URI(value).rawQuery.split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

    @Test
    fun everyLocalBrowserAttemptHasNewStatePkceAndNonce() {
        val first = query(attempt.url)
        assertEquals("dynamic_agent_client", first["client_id"])
        assertEquals("豆芽", first["agent_name_hint"])
        assertEquals(host, first["ext_agent_host_id"])
        assertEquals("http://127.0.0.1:15473/auth/callback", first["redirect_uri"])
        assertEquals("S256", first["code_challenge_method"])
        assertTrue(first.getValue("scope").contains("chatgpt.tokens.use.direct"))
        assertEquals("https://api.openai.com/v1", first["resource"])
        val callback =
            attempt.callback(
                "/auth/callback?state=${first["state"]}&client_id=$client&code=test-code"
            )
        val exchange = attempt.exchange(callback!!)
        assertEquals(
            encode(
                MessageDigest.getInstance("SHA-256")
                    .digest(exchange.getValue("code_verifier").toByteArray())
            ),
            first["code_challenge"],
        )
        assertEquals("test-code", exchange["code"])
        assertEquals(client, exchange["client_id"])
        assertEquals(first["redirect_uri"], exchange["redirect_uri"])
        val other = query(PlanAuthorization(host, 15634, client).url)
        assertEquals(client, other["client_id"])
        assertFalse(other.containsKey("agent_name_hint"))
        assertFalse(other.containsKey("client_secret"))
        for (name in listOf("nonce", "state", "code_challenge")) assertNotEquals(
            first[name],
            other[name],
        )
    }

    @Test
    fun callbackMustMatchRegistrationAndCannotSupplyAnotherAccount() {
        val state = query(attempt.url).getValue("state")
        val good = "/auth/callback?state=$state&code=example&client_id=$client"
        for (bad in
            listOf(
                good.replace(state, "other"),
                good.replace("/auth/", "/other/"),
                good.replace(client, "dynamic_agent_client"),
                good.substringBefore("&client_id"),
                "https://auth.openai.com$good",
                "$good&code=duplicate",
                "$good&state=$state",
                "$good&iss=https%3A%2F%2Flocalhost",
                "$good&error=access_denied",
                "$good#extra",
            )) assertNull(attempt.callback(bad))
        assertTrue(attempt.callback("/auth/callback?state=$state&error=access_denied")!!.denied)
        val reauth = PlanAuthorization(host, 15473, client)
        val params = "/auth/callback?state=${query(reauth.url)["state"]}&code=example"
        assertEquals(client, reauth.callback(params)?.clientId)
        assertNull(reauth.callback("$params&client_id=another"))
    }

    @Test
    fun validatedIdentityRequiresMatchingSignatureClaimsAndNonce() {
        val issuer = SyntheticPlanIssuer()
        val claims =
            JSONObject()
                .put("iss", "https://auth.openai.com")
                .put("sub", "sample")
                .put("aud", client)
                .put("nonce", attempt.nonce)
                .put("exp", 1300L)
                .put("iat", 980L)
        fun verify(jwt: String) = PlanIdentity.verify(jwt, issuer.jwks, client, attempt.nonce, 1000L)
        val token = issuer.signed(claims)
        assertEquals("sample", verify(token))
        for ((key, value) in
            listOf(
                "iss" to "https://example.invalid",
                "aud" to "another",
                "nonce" to "other",
                "exp" to 999L,
                "sub" to "",
                "sub" to 42,
                "sub" to JSONObject.NULL,
                "iat" to 5000L,
                "azp" to "another",
            )) {
            assertTrue(
                runCatching { verify(issuer.signed(JSONObject(claims.toString()).put(key, value))) }
                    .isFailure
            )
        }
        val old = token.substringAfterLast('.')
        val damaged = (if (old[0] == 'A') "B" else "A") + old.drop(1)
        assertTrue(runCatching { verify(token.substringBeforeLast('.') + "." + damaged) }.isFailure)
    }
}

/** 只在内存中生成模拟签发方，不请求真实的令牌或公钥服务。 */
internal class SyntheticPlanIssuer {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private fun encode(bytes: ByteArray) = encoder.encodeToString(bytes)

    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pub = keys.public as RSAPublicKey
    private fun number(n: BigInteger) =
        encode(
            n.toByteArray().let { if (it[0].toInt() == 0) it.copyOfRange(1, it.size) else it }
        )
    private val entry =
        JSONObject()
            .put("kid", "test")
            .put("use", "sig")
            .put("alg", "RS256")
            .put("kty", "RSA")
            .put("n", number(pub.modulus))
            .put("e", number(pub.publicExponent))
    val jwks = JSONObject().put("keys", JSONArray().put(entry))

    fun signed(source: JSONObject): String {
        val head = encode("""{"kid":"test","alg":"RS256"}""".toByteArray())
        val data = head + "." + encode(source.toString().toByteArray())
        val signature =
            Signature.getInstance("SHA256withRSA")
                .apply {
                    initSign(keys.private)
                    update(data.toByteArray())
                }
                .sign()
        return data + "." + encode(signature)
    }
}
