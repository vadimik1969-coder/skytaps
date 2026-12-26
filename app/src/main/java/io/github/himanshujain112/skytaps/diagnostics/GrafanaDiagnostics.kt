package io.github.himanshujain112.skytaps.diagnostics

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import java.time.Instant
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object GrafanaConfig {
    const val INSTANCE_ID = "1978601"
    const val OTLP_ENDPOINT = "https://otlp-gateway-prod-eu-north-0.grafana.net/otlp"
    private const val PREFS = "grafana_diagnostics"
    private const val TOKEN = "encrypted_token"
    private const val ENABLED = "enabled"
    private const val KEY_ALIAS = "skytaps_grafana_otlp_v1"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)

    fun hasToken(context: Context): Boolean = token(context) != null

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
    }

    fun saveToken(context: Context, value: String) {
        require(value.isNotBlank() && value.length <= 512 && value.none { it.isISOControl() })
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + encrypted
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(TOKEN, Base64.encodeToString(packed, Base64.NO_WRAP))
            .putBoolean(ENABLED, true)
            .apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(TOKEN).putBoolean(ENABLED, false).apply()
    }

    private fun token(context: Context): String? = runCatching {
        val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TOKEN, null)
            ?: return null
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        require(packed.size > 12)
        val iv = packed.copyOfRange(0, 12)
        val encrypted = packed.copyOfRange(12, packed.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        cipher.doFinal(encrypted).toString(Charsets.UTF_8)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }
}

internal data class GrafanaUploadResult(val events: Int, val logsStatus: Int, val tracesStatus: Int)

internal object GrafanaOtlpExporter {
    private val client = OkHttpClient.Builder()
        .callTimeout(java.time.Duration.ofSeconds(20))
        .build()
    private val jsonType = "application/json".toMediaType()
    private val random = SecureRandom()

    suspend fun upload(context: Context, events: List<DiagnosticEvent>): GrafanaUploadResult =
        withContext(Dispatchers.IO) {
            require(events.isNotEmpty()) { "No diagnostic events to upload" }
            require(events.size <= DiagnosticStore.MAX_EVENTS)
            val token = readToken(context) ?: throw IOException("Grafana token is not configured")
            val version = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty().take(40)
            }.getOrDefault("unknown")
            val traceId = randomHex(16)
            val spanIds = events.map { randomHex(8) }
            val logs = logsPayload(events, version, traceId, spanIds)
            val traces = tracesPayload(events, version, traceId, spanIds)
            val logsStatus = post("/v1/logs", logs, token)
            val tracesStatus = post("/v1/traces", traces, token)
            if (logsStatus !in 200..299 || tracesStatus !in 200..299) {
                throw IOException("Grafana OTLP rejected upload (logs=$logsStatus, traces=$tracesStatus)")
            }
            GrafanaUploadResult(events.size, logsStatus, tracesStatus)
        }

    private fun readToken(context: Context): String? = GrafanaConfigTokenAccess.read(context)

    private fun post(path: String, payload: JSONObject, token: String): Int {
        val request = Request.Builder()
            .url(GrafanaConfig.OTLP_ENDPOINT.trimEnd('/') + path)
            .header("Authorization", Credentials.basic(GrafanaConfig.INSTANCE_ID, token))
            .header("User-Agent", "SkyTaps-Diagnostics/1")
            .post(payload.toString().toRequestBody(jsonType))
            .build()
        client.newCall(request).execute().use { response ->
            // Do not include response bodies: they may contain provider or account details.
            return response.code
        }
    }

    private fun logsPayload(
        events: List<DiagnosticEvent>, version: String, traceId: String, spanIds: List<String>
    ): JSONObject {
        val records = JSONArray()
        events.forEachIndexed { index, event ->
            val attributes = attributes(event)
            records.put(JSONObject()
                .put("timeUnixNano", event.timestamp.toEpochNanosString())
                .put("severityNumber", 9)
                .put("severityText", "INFO")
                .put("body", JSONObject().put("stringValue", event.code.wireValue))
                .put("attributes", attributes)
                .put("traceId", traceId)
                .put("spanId", spanIds[index]))
        }
        return JSONObject().put("resourceLogs", JSONArray().put(
            JSONObject()
                .put("resource", resource(version))
                .put("scopeLogs", JSONArray().put(
                    JSONObject().put("scope", JSONObject().put("name", "skytaps.diagnostics"))
                        .put("logRecords", records)
                ))
        ))
    }

    private fun tracesPayload(
        events: List<DiagnosticEvent>, version: String, traceId: String, spanIds: List<String>
    ): JSONObject {
        val spans = JSONArray()
        events.forEachIndexed { index, event ->
            val start = event.timestamp.toEpochNanos()
            val duration = (event.durationMs ?: 1L).coerceAtLeast(1L) * 1_000_000L
            spans.put(JSONObject()
                .put("traceId", traceId)
                .put("spanId", spanIds[index])
                .put("name", event.code.wireValue)
                .put("kind", 1)
                .put("startTimeUnixNano", start.toString())
                .put("endTimeUnixNano", (start + duration).toString())
                .put("attributes", attributes(event)))
        }
        return JSONObject().put("resourceSpans", JSONArray().put(
            JSONObject()
                .put("resource", resource(version))
                .put("scopeSpans", JSONArray().put(
                    JSONObject().put("scope", JSONObject().put("name", "skytaps.diagnostics"))
                        .put("spans", spans)
                ))
        ))
    }

    private fun resource(version: String) = JSONObject().put("attributes", JSONArray()
        .put(attribute("service.name", "skytaps"))
        .put(attribute("service.version", version))
        .put(attribute("telemetry.sdk.name", "skytaps-android")))

    private fun attributes(event: DiagnosticEvent): JSONArray {
        val values = JSONArray()
            .put(attribute("event.category", event.code.category.wireValue))
            .put(attribute("event.code", event.code.wireValue))
        event.durationMs?.let { values.put(JSONObject().put("key", "duration_ms")
            .put("value", JSONObject().put("intValue", it.toString()))) }
        event.verified?.let { values.put(JSONObject().put("key", "verified")
            .put("value", JSONObject().put("boolValue", it))) }
        return values
    }

    private fun attribute(key: String, value: String) =
        JSONObject().put("key", key).put("value", JSONObject().put("stringValue", value))

    private fun randomHex(bytes: Int): String = ByteArray(bytes).also(random::nextBytes)
        .joinToString("") { "%02x".format(it) }
    private fun Instant.toEpochNanos(): Long = epochSecond * 1_000_000_000L + nano
    private fun Instant.toEpochNanosString(): String = toEpochNanos().toString()
}

/** Keeps the Grafana token access inside the encrypted preference boundary. */
private object GrafanaConfigTokenAccess {
    fun read(context: Context): String? = GrafanaTokenReader.read(context)
}

/** Internal bridge: callers never receive or log the token outside the exporter. */
internal object GrafanaTokenReader {
    fun read(context: Context): String? = GrafanaTokenStore.read(context)
}

private object GrafanaTokenStore {
    fun read(context: Context): String? = GrafanaConfig.readEncryptedToken(context)
}

internal class GrafanaDiagnosticSync(
    context: Context,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private var pending: Job? = null

    @Synchronized
    fun onEvent() {
        if (!GrafanaConfig.enabled(appContext) || !GrafanaConfig.hasToken(appContext)) return
        pending?.cancel()
        pending = scope.launch {
            delay(4_000)
            runCatching { uploadPending() }
        }
    }

    suspend fun uploadPending(): GrafanaUploadResult? = mutex.withLock {
        if (!GrafanaConfig.enabled(appContext)) return@withLock null
        val events = DiagnosticRecorder.snapshot()
        if (events.isEmpty()) return@withLock null
        val result = GrafanaOtlpExporter.upload(appContext, events)
        DiagnosticRecorder.markUploaded(events)
        result
    }

    suspend fun testConnection(): GrafanaUploadResult {
        val event = DiagnosticEvent(DiagnosticCode.GRAFANA_CONNECTION_TEST)
        return GrafanaOtlpExporter.upload(appContext, listOf(event))
    }
}
