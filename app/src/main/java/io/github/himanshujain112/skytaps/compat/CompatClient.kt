package io.github.himanshujain112.skytaps.compat

import android.content.Context
import androidx.core.content.edit
import io.github.himanshujain112.skytaps.chat.AccountFile
import io.github.himanshujain112.skytaps.chat.UserNotice
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A generic "Custom (OpenAI-compatible)" provider. The user enters the base URL, API key and model ID in
 * Settings; nothing is preselected. The key is sealed with an Android Keystore AES-GCM key and excluded from
 * backups (see [AccountFile]). The base URL and model ID are not secret and live in preferences.
 */
class CompatClient(context: Context) {
    private val file = AccountFile(context, "compat.bin", "skytaps.compat.v1")
    private val prefs = context.getSharedPreferences("compat", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(90, TimeUnit.SECONDS).readTimeout(80, TimeUnit.SECONDS).build()
    private val lock = Mutex()

    private val hasKey = MutableStateFlow(false)
    private val baseUrl = MutableStateFlow(prefs.getString("base", "").orEmpty())
    val base: StateFlow<String> = baseUrl.asStateFlow()
    private val modelId = MutableStateFlow(prefs.getString("model", "").orEmpty())
    val model: StateFlow<String> = modelId.asStateFlow()
    private val noThinking = MutableStateFlow(prefs.getBoolean("disable-thinking", false))
    /** Optional: send chat_template_kwargs.enable_thinking=false for faster replies from reasoning models. */
    val disableThinking: StateFlow<Boolean> = noThinking.asStateFlow()
    private val ready = MutableStateFlow(false)
    /** Base URL, key and model are all set. */
    val configured: StateFlow<Boolean> = ready.asStateFlow()

    /** Learned during a session: the endpoint refused images or tools, so they are left out. */
    @Volatile internal var imagesRefused = false
    @Volatile internal var toolsRefused = false

    init {
        CoroutineScope(Dispatchers.IO).launch {
            lock.withLock { hasKey.value = runCatching { readKey() }.getOrNull() != null }
            refresh()
        }
    }

    private fun refresh() {
        ready.value = hasKey.value && baseUrl.value.isNotBlank() && modelId.value.isNotBlank()
    }

    private fun readKey() = (file.read().opt("key") as? String)?.takeIf { it.isNotBlank() }

    private suspend fun <T> withStorage(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: UserNotice) {
                throw e
            } catch (_: Exception) {
                throw UserNotice("Couldn’t access the API key on this phone. Try again.")
            }
        }
    }

    /** Saves base URL, model and (when not blank) a new key. A blank key keeps the saved one. */
    suspend fun save(base: String, key: String, model: String) = withStorage {
        val url = CompatProtocol.normalizeBase(base)
        val id = model.trim().take(160)
        if (id.any { it.isWhitespace() || it.isISOControl() }) throw UserNotice("Enter a model ID without spaces.")
        val value = key.trim()
        if (value.any { it !in '!'..'~' }) throw UserNotice("Enter a valid API key.")
        if (value.isNotEmpty()) {
            file.write(JSONObject().put("key", value))
            if (readKey() != value) throw UserNotice("Couldn’t save the API key. Try again.")
            hasKey.value = true
        }
        prefs.edit { putString("base", url); putString("model", id) }
        baseUrl.value = url
        modelId.value = id
        imagesRefused = false
        toolsRefused = false
        refresh()
    }

    fun setDisableThinking(value: Boolean) {
        prefs.edit { putBoolean("disable-thinking", value) }
        noThinking.value = value
    }

    suspend fun forget() = withStorage {
        file.clear()
        hasKey.value = false
        refresh()
    }

    val keySaved get() = hasKey.value

    private suspend fun storedKey(): String = withStorage {
        readKey() ?: throw UserNotice("Add an API key for the custom provider in Settings first.")
    }

    /** Lists model IDs from GET {base}/models. Uses the given (unsaved) values when provided. */
    suspend fun models(base: String = baseUrl.value, key: String = ""): List<String> {
        val url = CompatProtocol.normalizeBase(base)
        val secret = key.trim().ifEmpty { storedKey() }
        val json = call(Request.Builder().url("$url/models").header("Authorization", "Bearer $secret").get().build())
        return CompatProtocol.parseModels(json)
    }

    // Groq rejects chat_template_kwargs; this flag is only for compatible template servers.
    private fun supportsThinkingFlag(base: String): Boolean =
        runCatching { java.net.URI(base).host?.equals("api.groq.com", ignoreCase = true) != true }.getOrDefault(true)

    /** Checks the endpoint, key and model with the smallest possible request. Returns a short status. */
    suspend fun test(base: String, key: String, model: String): String {
        val url = CompatProtocol.normalizeBase(base)
        val secret = key.trim().ifEmpty { storedKey() }
        if (model.isBlank()) throw UserNotice("Enter a model ID.")
        val body = CompatProtocol.body(model.trim(), "Reply with OK.", emptyList(), "ping", tools = false,
            memory = false, disableThinking = noThinking.value && supportsThinkingFlag(url), maxTokens = 8)
        val reply = CompatProtocol.parseReply(chat(url, secret, body))
        return if (reply.text.isNotBlank() || reply.tool != null) "Connected." else "Connected (empty reply)."
    }

    /**
     * One chat completion. Retries on rate limits with the server's Retry-After, and learns once if the
     * endpoint refuses images, tools or the thinking flag, then repeats the request without them.
     */
    internal suspend fun complete(build: (images: Boolean, tools: Boolean, thinkingFlag: Boolean) -> JSONObject): CompatProtocol.Reply {
        val url = baseUrl.value.ifBlank { throw UserNotice("Set up the custom provider in Settings first.") }
        val secret = storedKey()
        var thinkingFlag = noThinking.value && supportsThinkingFlag(url)
        repeat(5) {
            try {
                return CompatProtocol.parseReply(chat(url, secret, build(!imagesRefused, !toolsRefused, thinkingFlag)))
            } catch (e: HttpFailure) {
                when {
                    e.code == 429 || e.code == 503 -> delay(e.retryAfterMillis ?: 4_000L)
                    thinkingFlag && CompatProtocol.rejectsThinkingFlag(e.code, e.body) -> thinkingFlag = false
                    !imagesRefused && CompatProtocol.rejectsImages(e.code, e.body) -> imagesRefused = true
                    !toolsRefused && CompatProtocol.rejectsTools(e.code, e.body) -> toolsRefused = true
                    else -> throw UserNotice(e.userMessage())
                }
            }
        }
        throw UserNotice("The provider is busy. Try again in a minute.")
    }

    private suspend fun chat(url: String, key: String, body: JSONObject): JSONObject = call(
        Request.Builder().url("$url/chat/completions").header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
    )

    internal class HttpFailure(val code: Int, val body: String, val retryAfterMillis: Long?) : Exception() {
        fun userMessage() = when (code) {
            401, 403 -> "The provider denied access. Check the API key."
            404 -> "The endpoint or model was not found. Check the base URL and model ID."
            else -> runCatching { JSONObject(body).optJSONObject("error")?.let(CompatProtocol::errorMessage) }
                .getOrNull() ?: "The provider couldn’t complete the request ($code)."
        }
    }

    private suspend fun call(req: Request): JSONObject = suspendCancellableCoroutine { result ->
        val call = http.newCall(req)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.resumeWithException(UserNotice("Couldn’t reach the provider. Check your connection and base URL."))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val json = response.use {
                        val source = it.body?.source() ?: throw UserNotice("Empty response from the provider.")
                        if (source.request(4L * 1024 * 1024)) throw UserNotice("The provider's response was too large.")
                        val text = source.readUtf8()
                        if (!it.isSuccessful) throw HttpFailure(it.code, text.take(2_000),
                            it.header("Retry-After")?.toDoubleOrNull()?.let { s -> (s * 1000).toLong().coerceIn(500, 30_000) })
                        JSONTokener(text).nextValue() as? JSONObject ?: throw UserNotice("Unreadable response from the provider.")
                    }
                    result.resume(json)
                } catch (e: HttpFailure) {
                    result.resumeWithException(e)
                } catch (e: UserNotice) {
                    result.resumeWithException(e)
                } catch (_: Exception) {
                    result.resumeWithException(UserNotice("Couldn’t read the provider's response."))
                }
            }
        })
    }
}
