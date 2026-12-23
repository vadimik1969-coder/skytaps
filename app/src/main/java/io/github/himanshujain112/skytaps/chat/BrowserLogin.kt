package io.github.himanshujain112.skytaps.chat

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit

internal const val ISSUER = "https://auth.openai.com"
internal const val API = "https://api.openai.com/v1"
internal const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
private const val REGISTER = "dynamic_agent_client"
private const val CALLBACK = "/auth/callback"
private val random = SecureRandom()
private fun encode(data: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(data)
private fun secret() = encode(ByteArray(32).also(random::nextBytes))

// Read the complete header block before replying. Bound both input size and socket lifetime.
internal fun callbackPath(input: InputStream, expectedHost: String): String? {
    val headers = StringBuilder()
    while (headers.length < 16_384) {
        val byte = input.read()
        if (byte == -1) return null
        headers.append(byte.toChar())
        if (byte == 10 && headers.endsWith("\r\n\r\n")) {
            val lines = headers.lines()
            val request = lines.first().split(' ')
            if (request.size != 3 || request[0] != "GET" || !request[2].startsWith("HTTP/1.")) return null
            val host = lines.singleOrNull { it.startsWith("Host:", ignoreCase = true) }
            return request[1].takeIf { host?.substringAfter(':')?.trim() == expectedHost }
        }
    }
    return null
}

internal class BrowserLogin(private val hostId: String, private val existing: String?) {
    val nonce = secret()
    val verifier = secret()
    private val state = secret()

    fun url(redirect: String) = "$ISSUER/api/accounts/authorize".toHttpUrl().newBuilder()
        .addQueryParameter("client_id", existing ?: REGISTER)
        .apply { if (existing == null) addQueryParameter("agent_name_hint", "Skytaps") }
        .addQueryParameter("ext_agent_host_id", hostId)
        .addQueryParameter("response_type", "code")
        .addQueryParameter("redirect_uri", redirect)
        .addQueryParameter("scope", "openid profile email offline_access resource.invoke $PLAN_SCOPE")
        .addQueryParameter("resource", API)
        .addQueryParameter("state", state)
        .addQueryParameter("nonce", nonce)
        .addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("code_challenge", encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
        .build()

    class Grant(val code: String, val client: String, val redirect: String)

    fun parse(path: String, origin: String): Grant? {
        if (!path.startsWith("$CALLBACK?")) return null
        val callback = (origin + path).toHttpUrlOrNull() ?: return null
        if (callback.queryParameterValues("state").singleOrNull() != state) return null
        if ("error" in callback.queryParameterNames) throw UserNotice("Sign-in was declined. You can still use local controls.")
        val code = callback.queryParameterValues("code").singleOrNull()
        val client = callback.queryParameter("client_id") ?: existing
        if (client.isNullOrBlank() || client == REGISTER || code.isNullOrBlank() ||
            (existing != null && client != existing) || callback.queryParameterValues("client_id").size > 1)
            throw UserNotice("ChatGPT did not return a valid registration. Try signing in again.")
        return Grant(code, client, origin + CALLBACK)
    }

    // The browser returns to a short-lived phone-local listener on an ephemeral port.
    suspend fun authorize(context: Context): Grant = withContext(Dispatchers.IO) {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        server.use {
            val origin = "http://127.0.0.1:${server.localPort}"
            server.soTimeout = 400
            val browser = Intent(Intent.ACTION_VIEW, url(origin + CALLBACK).toString().toUri())
                .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            withContext(Dispatchers.Main) { context.startActivity(browser) }
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(4)
            while (System.nanoTime() < deadline) {
                currentCoroutineContext().ensureActive()
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 1200
                        val path = callbackPath(socket.getInputStream().buffered(), origin.removePrefix("http://"))
                        val parsed = runCatching { parse(path.orEmpty(), origin) }
                        val response = when {
                            parsed.getOrNull() != null -> "200 OK" to "Return to Skytaps to finish connecting your account. You can close this tab."
                            parsed.isFailure -> "400 Bad Request" to "Sign-in did not finish. Return to Skytaps to try again."
                            else -> "400 Bad Request" to "Invalid callback."
                        }
                        val html = "<meta name=viewport content='width=device-width'><h2>Skytaps</h2><p>${response.second}</p>"
                        val headers = "HTTP/1.1 ${response.first}\r\nContent-Type: text/html; charset=UTF-8\r\n" +
                            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
                        try {
                            socket.getOutputStream().write((headers + html).toByteArray())
                        } catch (_: IOException) {
                            // A closed browser tab doesn't invalidate an already received code.
                        }
                        parsed.getOrThrow()?.let { return@withContext it }
                    }
                } catch (_: SocketTimeoutException) {
                    // Poll for cancellation while the browser is open.
                } catch (_: IOException) {
                    // A browser may connect speculatively and disconnect without sending a request.
                }
            }
            throw UserNotice("Sign-in timed out. Try again.")
        }
    }
}

internal fun verifyIdentity(jwt: String, keys: JSONObject, client: String, nonce: String): JSONObject {
    val parts = jwt.split('.')
    require(parts.size == 3)
    val decoder = Base64.getUrlDecoder()
    fun json(part: String) = JSONObject(String(decoder.decode(part), Charsets.UTF_8))
    val header = json(parts[0])
    require(header.getString("alg") == "RS256")
    val jwks = keys.getJSONArray("keys")
    val key = (0 until jwks.length()).map { jwks.getJSONObject(it) }.single {
        it.getString("kid") == header.getString("kid") && it.getString("kty") == "RSA" &&
            it.optString("use", "sig") == "sig" && it.optString("alg", "RS256") == "RS256"
    }
    fun number(name: String) = BigInteger(1, decoder.decode(key.getString(name)))
    val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(number("n"), number("e")))
    val signature = Signature.getInstance("SHA256withRSA")
    signature.initVerify(publicKey)
    signature.update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
    require(signature.verify(decoder.decode(parts[2])))
    val claims = json(parts[1])
    require(claims.getString("iss") == ISSUER && claims.getString("nonce") == nonce)
    val audiences = claims.optJSONArray("aud")
    if (audiences != null) {
        require((0 until audiences.length()).any { audiences.getString(it) == client })
        if (audiences.length() > 1) require(claims.getString("azp") == client)
    } else require(claims.getString("aud") == client)
    require(claims.optString("azp", client) == client)
    val now = System.currentTimeMillis() / 1000
    require(claims.getLong("exp") > now && claims.optLong("nbf") <= now)
    require(claims.getString("sub").isNotBlank())
    return claims
}
