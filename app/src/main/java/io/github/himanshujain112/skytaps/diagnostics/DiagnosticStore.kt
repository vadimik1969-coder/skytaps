package io.github.himanshujain112.skytaps.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** Typed diagnostic events. Optional text details are sanitized and bounded before storage and export. */
internal enum class DiagnosticCategory(val wireValue: String) {
    SESSION("session"),
    AUDIO_TIMING("audio_timing"),
    TOOL("tool"),
    ACCESSIBILITY("accessibility"),
    ERROR("error")
}

internal enum class DiagnosticCode(
    val category: DiagnosticCategory,
    val wireValue: String
) {
    SESSION_STARTED(DiagnosticCategory.SESSION, "SESSION_STARTED"),
    SESSION_PAUSED(DiagnosticCategory.SESSION, "SESSION_PAUSED"),
    SESSION_ENDED(DiagnosticCategory.SESSION, "SESSION_ENDED"),
    PLAYBACK_CHUNK_DELAY(DiagnosticCategory.AUDIO_TIMING, "PLAYBACK_CHUNK_DELAY"),
    SPEECH_FINAL_LATENCY(DiagnosticCategory.AUDIO_TIMING, "SPEECH_FINAL_LATENCY"),
    SPEECH_STARTED(DiagnosticCategory.AUDIO_TIMING, "SPEECH_STARTED"),
    ASSISTANT_TURN_COMPLETED(DiagnosticCategory.AUDIO_TIMING, "ASSISTANT_TURN_COMPLETED"),
    PROVIDER_READY(DiagnosticCategory.SESSION, "PROVIDER_READY"),
    PROVIDER_RECONNECTING(DiagnosticCategory.SESSION, "PROVIDER_RECONNECTING"),
    PROVIDER_RESUMED(DiagnosticCategory.SESSION, "PROVIDER_RESUMED"),
    ACTION_REQUESTED(DiagnosticCategory.TOOL, "ACTION_REQUESTED"),
    TOOL_REQUESTED(DiagnosticCategory.TOOL, "TOOL_REQUESTED"),
    TOOL_RETURNED(DiagnosticCategory.TOOL, "TOOL_RETURNED"),
    SCREEN_SNAPSHOT_REQUIRED(DiagnosticCategory.ACCESSIBILITY, "SCREEN_SNAPSHOT_REQUIRED"),
    SCREEN_SNAPSHOT_REFRESHED(DiagnosticCategory.ACCESSIBILITY, "SCREEN_SNAPSHOT_REFRESHED"),
    ACTION_SELECTED(DiagnosticCategory.TOOL, "ACTION_SELECTED"),
    ACTION_DISPATCH_STARTED(DiagnosticCategory.TOOL, "ACTION_DISPATCH_STARTED"),
    ACTION_DISPATCH_RETURNED(DiagnosticCategory.TOOL, "ACTION_DISPATCH_RETURNED"),
    ACTION_FIELD_VERIFIED(DiagnosticCategory.TOOL, "ACTION_FIELD_VERIFIED"),
    ACTION_FIELD_MISMATCH(DiagnosticCategory.ERROR, "ACTION_FIELD_MISMATCH"),
    ACTION_OUTCOME_UNVERIFIED(DiagnosticCategory.TOOL, "ACTION_OUTCOME_UNVERIFIED"),
    CONTROL_CHANGED(DiagnosticCategory.ERROR, "CONTROL_CHANGED"),
    SAFE_GUARD_REJECTED(DiagnosticCategory.ERROR, "SAFE_GUARD_REJECTED"),
    ACTION_FAILED(DiagnosticCategory.ERROR, "ACTION_FAILED"),
    ACTION_VERIFIED(DiagnosticCategory.TOOL, "ACTION_VERIFIED"),
    ACTION_UNVERIFIED(DiagnosticCategory.TOOL, "ACTION_UNVERIFIED"),
    NAVIGATION_BLOCKED(DiagnosticCategory.TOOL, "NAVIGATION_BLOCKED"),
    UNEXPECTED_NAVIGATION(DiagnosticCategory.ERROR, "UNEXPECTED_NAVIGATION"),
    SERVICE_CONNECTED(DiagnosticCategory.ACCESSIBILITY, "SERVICE_CONNECTED"),
    SERVICE_DISCONNECTED(DiagnosticCategory.ACCESSIBILITY, "SERVICE_DISCONNECTED"),
    PERMISSION_STATE(DiagnosticCategory.ACCESSIBILITY, "PERMISSION_STATE"),
    CAMERA_START_REQUESTED(DiagnosticCategory.SESSION, "CAMERA_START_REQUESTED"),
    CAMERA_PERMISSION_CHECKED(DiagnosticCategory.ACCESSIBILITY, "CAMERA_PERMISSION_CHECKED"),
    CAMERA_PREVIEW_CREATED(DiagnosticCategory.SESSION, "CAMERA_PREVIEW_CREATED"),
    CAMERA_SURFACE_READY(DiagnosticCategory.SESSION, "CAMERA_SURFACE_READY"),
    CAMERA_OPENED(DiagnosticCategory.SESSION, "CAMERA_OPENED"),
    CAMERA_STREAMING(DiagnosticCategory.SESSION, "CAMERA_STREAMING"),
    CAMERA_FRAME_SENT(DiagnosticCategory.SESSION, "CAMERA_FRAME_SENT"),
    CAMERA_FAILED(DiagnosticCategory.ERROR, "CAMERA_FAILED"),
    PROCESS_CRASH(DiagnosticCategory.ERROR, "PROCESS_CRASH"),
    MIC_CAPTURE(DiagnosticCategory.AUDIO_TIMING, "MIC_CAPTURE"),
    CAMERA_STOPPED(DiagnosticCategory.SESSION, "CAMERA_STOPPED"),
    SCREEN_READ_FAILED(DiagnosticCategory.ACCESSIBILITY, "SCREEN_READ_FAILED"),
    PROVIDER_INTERRUPTED(DiagnosticCategory.ERROR, "PROVIDER_INTERRUPTED"),
    TOOL_TIMEOUT(DiagnosticCategory.ERROR, "TOOL_TIMEOUT"),
    REPORT_EXPORT_FAILED(DiagnosticCategory.ERROR, "REPORT_EXPORT_FAILED"),
    GRAFANA_CONNECTION_TEST(DiagnosticCategory.SESSION, "GRAFANA_CONNECTION_TEST"),
    VOICE_INPUT(DiagnosticCategory.AUDIO_TIMING, "VOICE_INPUT"),
    ASSISTANT_REPLY(DiagnosticCategory.AUDIO_TIMING, "ASSISTANT_REPLY"),
    PHONE_TOOL_REQUEST(DiagnosticCategory.TOOL, "PHONE_TOOL_REQUEST"),
    PHONE_TOOL_RESULT(DiagnosticCategory.TOOL, "PHONE_TOOL_RESULT"),
    MEMORY_TOOL_REQUEST(DiagnosticCategory.TOOL, "MEMORY_TOOL_REQUEST"),
    MEMORY_TOOL_RESULT(DiagnosticCategory.TOOL, "MEMORY_TOOL_RESULT"),
    MEMORY_TOOL_FAILED(DiagnosticCategory.ERROR, "MEMORY_TOOL_FAILED"),
    NETWORK_AVAILABLE(DiagnosticCategory.ACCESSIBILITY, "NETWORK_AVAILABLE"),
    NETWORK_LOST(DiagnosticCategory.ACCESSIBILITY, "NETWORK_LOST"),
    NETWORK_VALIDATED(DiagnosticCategory.ACCESSIBILITY, "NETWORK_VALIDATED"),
    WAKE_STANDBY_REARMED(DiagnosticCategory.SESSION, "WAKE_STANDBY_REARMED"),
    WAKE_PHRASE_DETECTED(DiagnosticCategory.SESSION, "WAKE_PHRASE_DETECTED"),
    WAKE_PHRASE_RETRY(DiagnosticCategory.ERROR, "WAKE_PHRASE_RETRY")
}

data class DiagnosticContext(val sessionId: String?, val turnId: String?)

internal data class DiagnosticEvent(
    val code: DiagnosticCode,
    val timestamp: Instant = Instant.now(),
    val durationMs: Long? = null,
    val verified: Boolean? = null,
    val detail: String? = null,
    val sessionId: String? = null,
    val turnId: String? = null
) {
    init {
        require(durationMs == null || durationMs in 0L..3_600_000L) {
            "durationMs is outside the protocol limit"
        }
    }
}

/** Thread-safe in-memory ring buffer. Oldest entries are discarded at capacity. */
internal class DiagnosticStore(
    private val capacity: Int = MAX_EVENTS
) {
    private val events = ArrayDeque<DiagnosticEvent>(capacity)

    init {
        require(capacity in 1..MAX_EVENTS)
    }

    @Synchronized
    fun record(event: DiagnosticEvent) {
        if (events.size == capacity) events.removeFirst()
        events.addLast(event)
    }

    @Synchronized
    fun snapshot(): List<DiagnosticEvent> = events.toList()

    @Synchronized
    fun clear() {
        events.clear()
    }

    /** Remove only the exact prefix that was uploaded; keep events recorded during the request. */
    @Synchronized
    fun removeUploaded(uploaded: List<DiagnosticEvent>) {
        uploaded.forEach { event ->
            if (events.firstOrNull() == event) events.removeFirst()
            else events.remove(event)
        }
    }

    @Synchronized
    fun size(): Int = events.size

    companion object {
        const val MAX_EVENTS = 2000
    }
}

internal object DiagnosticReportBuilder {
    private val requestIdPattern = Regex("^[a-zA-Z0-9_-]{8,80}$")

    fun build(
        requestId: String,
        appVersion: String,
        events: List<DiagnosticEvent>,
        createdAt: Instant = Instant.now()
    ): String {
        require(requestIdPattern.matches(requestId)) { "Invalid request id" }
        require(appVersion.length <= 40) { "App version is too long" }
        require(events.size <= DiagnosticStore.MAX_EVENTS) { "Too many events" }

        val eventArray = JSONArray()
        events.forEach { event ->
            val item = JSONObject()
                .put("timestamp", event.timestamp.toString())
                .put("category", event.code.category.wireValue)
                .put("code", event.code.wireValue)
            event.durationMs?.let { item.put("duration_ms", it) }
            event.verified?.let { item.put("verified", it) }
            event.detail?.let { item.put("detail", it) }
            eventArray.put(item)
        }

        return JSONObject()
            .put("request_id", requestId)
            .put("status", "completed")
            .put("created_at", createdAt.toString())
            .put("app_version", appVersion)
            .put("events", eventArray)
            .put(
                "redaction_summary",
                "Allowlisted diagnostic events; text details are redacted and size-limited. No audio, images, passwords or authentication secrets."
            )
            .toString()
    }
}


/** Process-local entry point used by approved SkyTaps lifecycle call sites. */
internal object DiagnosticRecorder {
    private val store = DiagnosticStore()
    @Volatile var onEvent: (() -> Unit)? = null
    @Volatile private var activeSessionId: String? = null
    @Volatile private var activeTurnId: String? = null
    @Volatile private var speechTurnPending: Boolean = false

    @Synchronized
    private fun append(code: DiagnosticCode, durationMs: Long?, verified: Boolean?, detail: String?, context: DiagnosticContext? = null) {
        if (code == DiagnosticCode.SESSION_STARTED) {
            activeSessionId = UUID.randomUUID().toString()
            activeTurnId = null
            speechTurnPending = false
        } else if (code == DiagnosticCode.SPEECH_STARTED) {
            activeTurnId = UUID.randomUUID().toString()
            speechTurnPending = true
        } else if (code == DiagnosticCode.VOICE_INPUT) {
            if (!speechTurnPending || activeTurnId == null) activeTurnId = UUID.randomUUID().toString()
            speechTurnPending = false
        }
        store.record(
            DiagnosticEvent(
                code = code,
                durationMs = durationMs,
                verified = verified,
                detail = detail,
                sessionId = if (context != null) context.sessionId else activeSessionId,
                turnId = if (context != null) context.turnId else activeTurnId
            )
        )
        if (code == DiagnosticCode.SESSION_ENDED) {
            activeTurnId = null
            activeSessionId = null
            speechTurnPending = false
        }
        runCatching { onEvent?.invoke() }
    }

    fun record(code: DiagnosticCode, durationMs: Long? = null, verified: Boolean? = null) {
        append(code, durationMs, verified, null)
    }

    fun recordDetail(code: DiagnosticCode, detail: String, durationMs: Long? = null, verified: Boolean? = null) {
        append(code, durationMs, verified, DiagnosticSanitizer.redact(detail))
    }

    @Synchronized
    fun captureContext(): DiagnosticContext = DiagnosticContext(activeSessionId, activeTurnId)

    fun recordForContext(context: DiagnosticContext?, code: DiagnosticCode, durationMs: Long? = null, verified: Boolean? = null) {
        append(code, durationMs, verified, null, context)
    }

    fun recordDetailForContext(
        context: DiagnosticContext?,
        code: DiagnosticCode,
        detail: String,
        durationMs: Long? = null,
        verified: Boolean? = null
    ) {
        append(code, durationMs, verified, DiagnosticSanitizer.redact(detail), context)
    }

    fun markUploaded(events: List<DiagnosticEvent>) = store.removeUploaded(events)

    fun snapshot(): List<DiagnosticEvent> = store.snapshot()

    @Synchronized
    fun clear() {
        store.clear()
        activeSessionId = null
        activeTurnId = null
        speechTurnPending = false
    }

    fun size(): Int = store.size()
}


/** Redaction for text diagnostics. Never accepts binary audio, image or video payloads. */
internal object DiagnosticSanitizer {
    private val sensitiveKey = Regex("(?i).*(password|passwd|passcode|pin|otp|secret|token|authorization|auth|bearer|credential|api.?key|access.?key|refresh.?key|verification.?code|security.?code|sms.?code|card.?number|cvv|cvc|iban|cookie|session.?key|private.?key).*")
    private val email = Regex("(?i)[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}")
    private val longNumber = Regex("(?<!\\d)(?:\\d[ -]?){12,19}(?!\\d)")
    private val labeledSecret = Regex("(?i)(password|пароль|passwd|passcode|код подтверждения|код доступа|одноразовый код|код из смс|смс-код|pin|пин|otp|secret|token|authorization|api.?key|bearer)\\s*(?:is|:|=)?\\s*(?:bearer\\s+)?[^\\s,;]+")
    private const val REDACTED = "[REDACTED]"
    private const val MAX_JSON_DEPTH = 12
    private const val MAX_INPUT_CHARS = 64 * 1024

    fun redact(value: String, limit: Int = 1600): String {
        require(limit > 0)
        val trimmed = value.trimStart()
        val looksStructured = trimmed.startsWith("{") || trimmed.startsWith("[")
        // Never cut JSON before parsing: a truncated object can become invalid JSON and
        // fall through to plain-text redaction, which cannot reliably identify quoted keys.
        if (value.length > MAX_INPUT_CHARS && looksStructured) return REDACTED
        val bounded = value.take(MAX_INPUT_CHARS)
        val sanitized = redactStructuredString(bounded, 0)
        // If truncation would hide a redaction marker later in the serialized JSON
        // (JSONObject key order is not guaranteed), report the payload as redacted.
        if (sanitized.length > limit && sanitized.contains(REDACTED)) {
            return REDACTED.take(limit)
        }
        return sanitized.take(limit)
    }

    private fun redactStructuredString(value: String, depth: Int): String {
        if (depth >= MAX_JSON_DEPTH) return REDACTED
        val trimmed = value.trim()
        if (trimmed.startsWith("{")) {
            return runCatching {
                redactJsonObject(org.json.JSONObject(trimmed), depth + 1).toString()
            }.getOrElse { REDACTED }
        }
        if (trimmed.startsWith("[")) {
            return runCatching {
                redactJsonArray(org.json.JSONArray(trimmed), depth + 1).toString()
            }.getOrElse { REDACTED }
        }
        return redactFreeText(value)
    }

    private fun redactJsonObject(json: org.json.JSONObject, depth: Int): org.json.JSONObject {
        if (depth >= MAX_JSON_DEPTH) return org.json.JSONObject().put("_redacted", REDACTED)
        val keys = json.keys().asSequence().toList()
        for (key in keys) {
            if (sensitiveKey.matches(key)) {
                json.put(key, REDACTED)
                continue
            }
            when (val value = json.opt(key)) {
                is org.json.JSONObject -> json.put(key, redactJsonObject(value, depth + 1))
                is org.json.JSONArray -> json.put(key, redactJsonArray(value, depth + 1))
                is String -> json.put(key, redactStructuredString(value, depth + 1))
            }
        }
        return json
    }

    private fun redactJsonArray(array: org.json.JSONArray, depth: Int): org.json.JSONArray {
        if (depth >= MAX_JSON_DEPTH) return org.json.JSONArray().put(REDACTED)
        for (index in 0 until array.length()) {
            when (val value = array.opt(index)) {
                is org.json.JSONObject -> array.put(index, redactJsonObject(value, depth + 1))
                is org.json.JSONArray -> array.put(index, redactJsonArray(value, depth + 1))
                is String -> array.put(index, redactStructuredString(value, depth + 1))
            }
        }
        return array
    }

    private fun redactFreeText(value: String): String {
        var safe = email.replace(value, "[EMAIL]")
        safe = longNumber.replace(safe, "[NUMBER REDACTED]")
        safe = labeledSecret.replace(safe, REDACTED)
        return safe
    }
}
