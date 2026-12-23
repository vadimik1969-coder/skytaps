package io.github.himanshujain112.skytaps.chat

import android.content.Context
import io.github.himanshujain112.skytaps.OpenAiVoice
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class UserNotice(message: String) : Exception(message)

class ChatClient(private val context: Context) {
    private val file = AccountFile(context)
    private val apiFile = AccountFile(context, "openai.bin", "skytaps.openai.v1")
    private val keyLock = Mutex()
    private val hasKey = MutableStateFlow(false)
    val configured = hasKey.asStateFlow()
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(45, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS).build()
    private val lock = Mutex()
    private val profile = MutableStateFlow<String?>(null)
    val identity = profile.asStateFlow()
    private var model: String? = null
    private val initial = CoroutineScope(Dispatchers.IO).async {
        val record = runCatching { file.read() }.getOrElse { file.clear(); JSONObject() }
        if (record.has("access_token")) profile.value = record.optString("email", "ChatGPT account")
        record
    }

    init {
        CoroutineScope(Dispatchers.IO).launch {
            keyLock.withLock {
                hasKey.value = runCatching { apiFile.read().optString("key").isNotBlank() }.getOrDefault(false)
            }
        }
    }

    suspend fun configureKey(value: String, voice: OpenAiVoice) = withContext(Dispatchers.IO) {
        keyLock.withLock {
            if (value.isEmpty()) {
                apiFile.clear()
                hasKey.value = false
                return@withLock
            }
            val key = value.trim()
            if (key.isBlank() || key.any { it !in '!'..'~' }) throw UserNotice("Enter a valid OpenAI API key.")
            val req = Request.Builder().url("$API/models/${voice.model}")
                .header("Authorization", "Bearer $key").build()
            if (json(req).optString("id") != voice.model) throw UserNotice("Check access to ${voice.title}.")
            currentCoroutineContext().ensureActive()
            apiFile.write(JSONObject().put("key", key))
            hasKey.value = true
        }
    }

    suspend fun apiKey(): String = withContext(Dispatchers.IO) {
        keyLock.withLock {
            apiFile.read().optString("key").ifBlank { throw UserNotice("Add an OpenAI API key in Settings.") }
        }
    }

    private suspend fun <T> locked(block: suspend (JSONObject) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { block(initial.await()) }
    }

    suspend fun signIn() = locked { record ->
        val host = record.optString("host").ifBlank {
            "urn:uuid:${UUID.randomUUID()}".also { file.write(record.put("host", it)) }
        }
        val login = BrowserLogin(host, record.optString("client").ifBlank { null })
        val grant = login.authorize(context)
        val tokens = tokenRequest(grant.client, FormBody.Builder()
            .add("grant_type", "authorization_code").add("code", grant.code)
            .add("code_verifier", login.verifier).add("redirect_uri", grant.redirect))
        val keys = json(Request.Builder().url("$ISSUER/.well-known/jwks.json").build())
        val claims = verifyIdentity(tokens.getString("id_token"), keys, grant.client, login.nonce)
        if (record.has("sub") && record.getString("sub") != claims.getString("sub"))
            throw UserNotice("Use the same ChatGPT account you connected before.")
        val account = JSONObject().put("host", host).put("client", grant.client)
            .put("sub", claims.getString("sub")).put("email", claims.optString("email", "ChatGPT account"))
        currentCoroutineContext().ensureActive()
        saveTokens(record, account, tokens)
    }

    private fun saveTokens(record: JSONObject, account: JSONObject, tokens: JSONObject) {
        val scopes = tokens.optString("scope", account.optString("scope"))
        if (PLAN_SCOPE !in scopes.split(' ')) throw UserNotice("Enable ChatGPT plan usage during sign-in.")
        require(tokens.getString("token_type").equals("Bearer", ignoreCase = true))
        account.put("scope", scopes).put("access_token", tokens.getString("access_token"))
            .put("expires", System.currentTimeMillis() + tokens.getLong("expires_in") * 1000)
        for (key in listOf("refresh_token", "id_token")) {
            if (tokens.has(key)) account.put(key, tokens.getString(key))
            require(account.getString(key).isNotBlank())
        }
        file.write(account)
        account.keys().forEach { record.put(it, account.get(it)) }
        profile.value = account.getString("email")
        model = null
    }

    private suspend fun tokenRequest(client: String, form: FormBody.Builder): JSONObject =
        json(Request.Builder().url("$ISSUER/api/accounts/oauth/token")
            .post(form.add("client_id", client).add("resource", API).build()).build())

    suspend fun signOut() = locked { record ->
        var revoked = false
        try {
            val request = Request.Builder().url("$ISSUER/api/accounts/oauth/revoke")
                .post(FormBody.Builder().add("client_id", record.getString("client"))
                    .add("token", record.getString("refresh_token")).add("token_type_hint", "refresh_token")
                    .build()).build()
            for (attempt in 0..1) {
                if (attempt > 0) delay(800)
                try {
                    revoked = request(request) { it.code == 200 }
                    break
                } catch (_: IOException) { /* Retry transient network errors once. */ }
                catch (_: UserNotice) { break }
            }
        } finally {
            listOf("access_token", "refresh_token", "id_token", "expires", "scope", "email").forEach(record::remove)
            profile.value = null
            model = null
            try { file.write(record) } catch (_: Exception) { file.clear() }
        }
        if (!revoked) throw UserNotice("Signed out on this phone. Remote revocation was not confirmed. Check ChatGPT settings.")
    }

    suspend fun plan(body: JSONObject): String = locked { record ->
        if (!record.has("access_token")) throw UserNotice("Sign in to ChatGPT first.")
        if (System.currentTimeMillis() + 90_000 > record.getLong("expires")) {
            val tokens = tokenRequest(record.getString("client"), FormBody.Builder()
                .add("grant_type", "refresh_token").add("refresh_token", record.getString("refresh_token")))
            saveTokens(record, JSONObject(record.toString()), tokens)
        }
        fun authorized(endpoint: String) = Request.Builder().url("$API/$endpoint")
            .header("Authorization", "Bearer " + record.getString("access_token"))
        val slug = model ?: selectModel(json(authorized("models").build())).also { model = it }
        complete(authorized("responses"), slug, body)
    }

    suspend fun planWithKey(body: JSONObject): String {
        val req = Request.Builder().url("$API/responses").header("Authorization", "Bearer ${apiKey()}")
        return complete(req, "gpt-6-luna", body)
    }

    private suspend fun complete(builder: Request.Builder, slug: String, body: JSONObject): String {
        val request = builder.header("Accept", "text/event-stream")
            .post(body.put("model", slug).toString().toRequestBody("application/json".toMediaType())).build()
        return request(request) { response ->
            val source = response.body?.source() ?: throw IOException()
            val events = ResponseEvents()
            while (!source.exhausted()) {
                val line = source.readUtf8LineStrict(1024 * 1024)
                events.accept(line)?.let { return@request it }
            }
            throw UserNotice("Connection ended before ChatGPT finished. No action taken.")
        }
    }

    private suspend fun json(req: Request) = request(req) { JSONObject(it.body?.string() ?: throw IOException()) }

    // Cancel the actual HTTP call when Stop cancels the task, including mid-stream.
    private suspend fun <T> request(req: Request, read: (Response) -> T): T = suspendCancellableCoroutine { result ->
        val call = http.newCall(req)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { result.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val value = response.use {
                        if (it.code >= 500) throw IOException()
                        if (!it.isSuccessful) throw UserNotice(when (it.code) {
                            401, 403 -> "OpenAI access denied. Check the selected account or API key."
                            429 -> "OpenAI usage limit reached. Try again later."
                            else -> "OpenAI declined this request (${it.code}). Check model access in Settings."
                        })
                        read(it)
                    }
                    result.resume(value)
                } catch (error: Exception) {
                    result.resumeWithException(error)
                }
            }
        })
    }
}
