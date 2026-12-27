package io.github.himanshujain112.skytaps.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** Typed, allowlisted diagnostics. Events never accept transcripts, prompts, UI text or arbitrary payloads. */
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
    SCREEN_READ_FAILED(DiagnosticCategory.ACCESSIBILITY, "SCREEN_READ_FAILED"),
    PROVIDER_INTERRUPTED(DiagnosticCategory.ERROR, "PROVIDER_INTERRUPTED"),
    TOOL_TIMEOUT(DiagnosticCategory.ERROR, "TOOL_TIMEOUT"),
    REPORT_EXPORT_FAILED(DiagnosticCategory.ERROR, "REPORT_EXPORT_FAILED"),
    GRAFANA_CONNECTION_TEST(DiagnosticCategory.SESSION, "GRAFANA_CONNECTION_TEST")
}

internal data class DiagnosticEvent(
    val code: DiagnosticCode,
    val timestamp: Instant = Instant.now(),
    val durationMs: Long? = null,
    val verified: Boolean? = null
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
                "Typed allowlisted events only; no speech, prompts, responses, screen or app content."
            )
            .toString()
    }
}


/** Process-local entry point used by approved SkyTaps lifecycle call sites. */
internal object DiagnosticRecorder {
    private val store = DiagnosticStore()
    @Volatile var onEvent: (() -> Unit)? = null

    fun record(code: DiagnosticCode, durationMs: Long? = null, verified: Boolean? = null) {
        store.record(DiagnosticEvent(code, durationMs = durationMs, verified = verified))
        runCatching { onEvent?.invoke() }
    }

    fun markUploaded(events: List<DiagnosticEvent>) = store.removeUploaded(events)

    fun snapshot(): List<DiagnosticEvent> = store.snapshot()

    fun clear() = store.clear()

    fun size(): Int = store.size()
}
