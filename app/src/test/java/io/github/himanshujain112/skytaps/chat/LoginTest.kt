package io.github.himanshujain112.skytaps.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class LoginTest {
    private val origin = "http://127.0.0.1:5678"
    private val callback = "/auth/callback"
    private val login = BrowserLogin("urn:uuid:test", null)
    private val url = login.url(origin + callback)
    private val state = url.queryParameter("state")
    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    @Test fun registrationUsesOurOwnNameAndFreshPkce() {
        assertEquals("auth.openai.com", url.host)
        assertEquals("dynamic_agent_client", url.queryParameter("client_id"))
        assertEquals("Skytaps", url.queryParameter("agent_name_hint"))
        assertEquals(origin + callback, url.queryParameter("redirect_uri"))
        assertEquals(encode(MessageDigest.getInstance("SHA-256").digest(login.verifier.toByteArray())),
            url.queryParameter("code_challenge"))
        assertTrue(PLAN_SCOPE in url.queryParameter("scope").orEmpty().split(" "))
        assertNotEquals(state, BrowserLogin("host", null).url(origin + callback).queryParameter("state"))
    }

    @Test fun callbacksMustMatchRequest() {
        val valid = "$callback?state=$state&code=ok&client_id=issued"
        assertNull(login.parse(valid.replace("$state", "wrong"), origin))
        assertNull(login.parse("$valid&state=extra", origin))
        assertNull(login.parse(valid.replace(callback, "/other"), origin))
        assertEquals("issued", login.parse(valid, origin)!!.client)
        assertThrows(UserNotice::class.java) { login.parse("$callback?state=$state&code=ok", origin) }
        assertThrows(UserNotice::class.java) { login.parse("$callback?state=$state&error=access_denied", origin) }
    }

    @Test fun listenerOnlyAcceptsBoundedLocalBrowserRequests() {
        fun request(host: String, method: String = "GET") =
            "$method $callback?code=x HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".byteInputStream()
        val host = "127.0.0.1:5678"
        assertEquals("$callback?code=x", callbackPath(request(host), host))
        assertNull(callbackPath(request("external.example"), host))
        assertNull(callbackPath(request(host, "POST"), host))
        assertNull(callbackPath("A".repeat(18_000).byteInputStream(), host))
    }

    @Test fun returningLoginCannotSwapRegistrations() {
        val returning = BrowserLogin("host", "saved")
        val link = returning.url(origin + callback)
        assertNull(link.queryParameter("agent_name_hint"))
        val path = "$callback?state=${link.queryParameter("state")}&code=ok"
        assertEquals("saved", returning.parse(path, origin)!!.client)
        assertThrows(UserNotice::class.java) { returning.parse("$path&client_id=different", origin) }
    }

    @Test fun validatesSignatureNonceAudienceIssuerAndExpiry() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val rsa = pair.public as RSAPublicKey
        val keys = JSONObject().put("keys", JSONArray().put(JSONObject()
            .put("kty", "RSA").put("kid", "unit-test").put("e", encode(rsa.publicExponent.toByteArray()))
            .put("n", encode(rsa.modulus.toByteArray()))))
        val claims = JSONObject().put("iss", ISSUER).put("sub", "someone").put("aud", "client")
            .put("nonce", login.nonce).put("exp", System.currentTimeMillis() / 1000 + 120)
        fun sign(payload: JSONObject): String {
            val header = encode("""{"alg":"RS256","kid":"unit-test"}""".toByteArray())
            val input = "$header.${encode(payload.toString().toByteArray())}"
            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(pair.private)
            signer.update(input.toByteArray())
            return "$input.${encode(signer.sign())}"
        }
        val token = sign(claims)
        assertEquals("someone", verifyIdentity(token, keys, "client", login.nonce).getString("sub"))
        for ((key, value) in listOf("iss" to "wrong", "nonce" to "wrong", "exp" to 1, "aud" to "other")) {
            val wrong = sign(JSONObject(claims.toString()).put(key, value))
            assertThrows(IllegalArgumentException::class.java) { verifyIdentity(wrong, keys, "client", login.nonce) }
        }
        val tampered = sign(claims.put("sub", "other")).substringBeforeLast('.') + "." + token.substringAfterLast('.')
        assertThrows(IllegalArgumentException::class.java) { verifyIdentity(tampered, keys, "client", login.nonce) }
    }
}
