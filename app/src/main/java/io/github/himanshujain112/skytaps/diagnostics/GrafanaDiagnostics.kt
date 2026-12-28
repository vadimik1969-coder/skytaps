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
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

    fun hasToken(context: Context): Boolean =
        !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TOKEN, null).isNullOrBlank()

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

    internal fun readEncryptedToken(context: Context): String? {
        val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TOKEN, null)
            ?: return null
        return runCatching {
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            require(packed.size > 12)
            val iv = packed.copyOfRange(0, 12)
            val encrypted = packed.copyOfRange(12, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            cipher.doFinal(encrypted).toString(Charsets.UTF_8)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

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
    private val protobufType = "application/x-protobuf".toMediaType()
    private val random = SecureRandom()

    suspend fun upload(context: Context, events: List<DiagnosticEvent>): GrafanaUploadResult =
        withContext(Dispatchers.IO) {
            require(events.isNotEmpty()) { "No diagnostic events to upload" }
            require(events.size <= DiagnosticStore.MAX_EVENTS)
            val token = readToken(context) ?: throw IOException("Grafana token is not configured")
            val version = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty().take(40)
            }.getOrDefault("unknown")
            // One stable trace per live session; each spoken command carries its own turn.id.
            // Events without an active session remain isolated rather than being falsely grouped.
            val traceIds = events.map { it.sessionId.toTraceId() }
            val spanIds = events.map { randomBytes(8) }
            val logs = logsPayload(events, version, traceIds, spanIds)
            val traces = tracesPayload(events, version, traceIds, spanIds)
            val logsStatus = post("/v1/logs", logs, token)
            val tracesStatus = post("/v1/traces", traces, token)
            if (logsStatus !in 200..299 || tracesStatus !in 200..299) {
                throw IOException("Grafana OTLP rejected upload (logs=$logsStatus, traces=$tracesStatus)")
            }
            GrafanaUploadResult(events.size, logsStatus, tracesStatus)
        }

    private fun readToken(context: Context): String? = GrafanaConfig.readEncryptedToken(context)

    private fun String?.toTraceId(): ByteArray {
        val id = this ?: return randomBytes(16)
        return runCatching {
            val uuid = java.util.UUID.fromString(id)
            ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                .putLong(uuid.mostSignificantBits)
                .putLong(uuid.leastSignificantBits)
                .array()
        }.getOrElse { randomBytes(16) }
    }

    private fun post(path: String, payload: ByteArray, token: String): Int {
        val request = Request.Builder()
            .url(GrafanaConfig.OTLP_ENDPOINT.trimEnd('/') + path)
            .header("Authorization", Credentials.basic(GrafanaConfig.INSTANCE_ID, token))
            .header("User-Agent", "SkyTaps-Diagnostics/1")
            .post(payload.toRequestBody(protobufType))
            .build()
        client.newCall(request).execute().use { response ->
            // Do not include response bodies: they may contain provider or account details.
            return response.code
        }
    }

    // Grafana Cloud OTLP gateway accepts OTLP/HTTP protobuf.
    private fun logsPayload(
        events: List<DiagnosticEvent>, version: String, traceIds: List<ByteArray>, spanIds: List<ByteArray>
    ): ByteArray {
        val logRecords = events.mapIndexed { index, event ->
            message(
                fixed64Field(1, event.timestamp.toEpochNanos()),
                varintField(2, 9),
                stringField(3, "INFO"),
                bytesField(5, anyString(event.code.wireValue)),
                bytesField(6, keyValue("event.category", event.code.category.wireValue)),
                bytesField(6, keyValue("event.code", event.code.wireValue)),
                *event.durationMs?.let { arrayOf(bytesField(6, keyValueInt("duration_ms", it))) }.orEmpty(),
                *event.verified?.let { arrayOf(bytesField(6, keyValueBool("verified", it))) }.orEmpty(),
                *event.detail?.let { arrayOf(bytesField(6, keyValue("diagnostic.detail", it))) }.orEmpty(),
                *event.sessionId?.let { arrayOf(bytesField(6, keyValue("session.id", it))) }.orEmpty(),
                *event.turnId?.let { arrayOf(bytesField(6, keyValue("turn.id", it))) }.orEmpty(),
                bytesField(9, traceIds[index]),
                bytesField(10, spanIds[index])
            )
        }
        val scopeLogs = message(
            bytesField(1, scope("skytaps.diagnostics")),
            *logRecords.map { bytesField(2, it) }.toTypedArray()
        )
        val resourceLogs = message(
            bytesField(1, resource(version)),
            bytesField(2, scopeLogs)
        )
        return message(bytesField(1, resourceLogs))
    }

    private fun tracesPayload(
        events: List<DiagnosticEvent>, version: String, traceIds: List<ByteArray>, spanIds: List<ByteArray>
    ): ByteArray {
        val spans = events.mapIndexed { index, event ->
            val start = event.timestamp.toEpochNanos()
            val duration = (event.durationMs ?: 1L).coerceAtLeast(1L) * 1_000_000L
            message(
                bytesField(1, traceIds[index]),
                bytesField(2, spanIds[index]),
                stringField(5, event.code.wireValue),
                varintField(6, 1),
                fixed64Field(7, start),
                fixed64Field(8, start + duration),
                bytesField(9, keyValue("event.category", event.code.category.wireValue)),
                bytesField(9, keyValue("event.code", event.code.wireValue)),
                *event.durationMs?.let { arrayOf(bytesField(9, keyValueInt("duration_ms", it))) }.orEmpty(),
                *event.verified?.let { arrayOf(bytesField(9, keyValueBool("verified", it))) }.orEmpty(),
                *event.detail?.let { arrayOf(bytesField(9, keyValue("diagnostic.detail", it))) }.orEmpty(),
                *event.sessionId?.let { arrayOf(bytesField(9, keyValue("session.id", it))) }.orEmpty(),
                *event.turnId?.let { arrayOf(bytesField(9, keyValue("turn.id", it))) }.orEmpty()
            )
        }
        val scopeSpans = message(
            bytesField(1, scope("skytaps.diagnostics")),
            *spans.map { bytesField(2, it) }.toTypedArray()
        )
        val resourceSpans = message(
            bytesField(1, resource(version)),
            bytesField(2, scopeSpans)
        )
        return message(bytesField(1, resourceSpans))
    }

    private fun resource(version: String): ByteArray = message(
        bytesField(1, keyValue("service.name", "skytaps")),
        bytesField(1, keyValue("service.version", version)),
        bytesField(1, keyValue("telemetry.sdk.name", "skytaps-android"))
    )

    private fun scope(name: String): ByteArray = message(stringField(1, name))

    private fun keyValue(key: String, value: String): ByteArray =
        message(stringField(1, key), bytesField(2, anyString(value)))

    private fun keyValueInt(key: String, value: Long): ByteArray =
        message(stringField(1, key), bytesField(2, message(varintField(3, value))))

    private fun keyValueBool(key: String, value: Boolean): ByteArray =
        message(stringField(1, key), bytesField(2, message(varintField(2, if (value) 1 else 0))))

    private fun anyString(value: String): ByteArray = message(stringField(1, value))

    private fun message(vararg fields: ByteArray): ByteArray =
        ByteArrayOutputStream().apply { fields.forEach { write(it) } }.toByteArray()

    private fun stringField(number: Int, value: String): ByteArray =
        bytesField(number, value.toByteArray(Charsets.UTF_8))

    private fun bytesField(number: Int, value: ByteArray): ByteArray =
        concat(varint((number shl 3 or 2).toLong()), varint(value.size.toLong()), value)

    private fun varintField(number: Int, value: Long): ByteArray =
        concat(varint((number shl 3).toLong()), varint(value))

    private fun fixed64Field(number: Int, value: Long): ByteArray {
        val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
        return concat(varint((number shl 3 or 1).toLong()), bytes)
    }

    private fun varint(input: Long): ByteArray {
        var value = input
        val output = ByteArrayOutputStream()
        while (value and -128L != 0L) {
            output.write(((value and 0x7fL) or 0x80L).toInt())
            value = value ushr 7
        }
        output.write(value.toInt())
        return output.toByteArray()
    }

    private fun concat(vararg values: ByteArray): ByteArray =
        ByteArrayOutputStream().apply { values.forEach { write(it) } }.toByteArray()

    private fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)
    private fun Instant.toEpochNanos(): Long = epochSecond * 1_000_000_000L + nano
    private fun Instant.toEpochNanosString(): String = toEpochNanos().toString()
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
            // Do not cancel an upload when another event arrives. Only debounce
            // the waiting period; the mutex serializes uploads already in flight.
            val current = coroutineContext[Job]
            synchronized(this@GrafanaDiagnosticSync) {
                if (pending === current) pending = null
            }
            retryPendingUpload()
        }
    }

    /**
     * Retry transient network/server failures while the process remains alive.
     * The queue stays bounded and in memory; no second journal or local file is created.
     */
    private suspend fun retryPendingUpload() {
        val retryDelaysMs = longArrayOf(5_000L, 15_000L, 45_000L, 120_000L)
        var attempt = 0
        while (true) {
            try {
                uploadPending()
                return
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!GrafanaConfig.enabled(appContext) ||
                    !GrafanaConfig.hasToken(appContext) ||
                    attempt >= retryDelaysMs.size
                ) return
                delay(retryDelaysMs[attempt])
                attempt += 1
            }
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
