package io.github.himanshujain112.skytaps.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** Typed diagnostics. Final recognized speech is included as text by user request; raw audio and screen contents are never stored. */
internal enum class DiagnosticCategory(val wireValue: String) {
    SESSION("session"), AUDIO_TIMING("audio_timing"), VOICE("voice"), TOOL("tool"),
    ACCESSIBILITY("accessibility"), ERROR("error")
}

internal enum class DiagnosticCode(val category: DiagnosticCategory, val wireValue: String) {
    SESSION_STARTED(DiagnosticCategory.SESSION, "SESSION_STARTED"),
    SESSION_PAUSED(DiagnosticCategory.SESSION, "SESSION_PAUSED"),
    SESSION_ENDED(DiagnosticCategory.SESSION, "SESSION_ENDED"),
    PLAYBACK_CHUNK_DELAY(DiagnosticCategory.AUDIO_TIMING, "PLAYBACK_CHUNK_DELAY"),
    SPEECH_FINAL_LATENCY(DiagnosticCategory.AUDIO_TIMING, "SPEECH_FINAL_LATENCY"),
    VOICE_INPUT_RECEIVED(DiagnosticCategory.VOICE, "VOICE_INPUT_RECEIVED"),
    VOICE_COMMAND_RECEIVED(DiagnosticCategory.VOICE, "VOICE_COMMAND_RECEIVED"),
    ASSISTANT_RESPONSE(DiagnosticCategory.VOICE, "ASSISTANT_RESPONSE"),
    ACTION_REQUESTED(DiagnosticCategory.TOOL, "ACTION_REQUESTED"),
    ACTION_POLICY_EVALUATED(DiagnosticCategory.TOOL, "ACTION_POLICY_EVALUATED"),
    ACTION_DISPATCHED(DiagnosticCategory.TOOL, "ACTION_DISPATCHED"),
    ACTION_VERIFIED(DiagnosticCategory.TOOL, "ACTION_VERIFIED"),
    ACTION_UNVERIFIED(DiagnosticCategory.TOOL, "ACTION_UNVERIFIED"),
    ACTION_OBSERVATION_REFRESHED(DiagnosticCategory.ACCESSIBILITY, "ACTION_OBSERVATION_REFRESHED"),
    NIMBUS_HIDE_REQUESTED(DiagnosticCategory.SESSION, "NIMBUS_HIDE_REQUESTED"),
    NIMBUS_HIDDEN(DiagnosticCategory.SESSION, "NIMBUS_HIDDEN"),
    NAVIGATION_BLOCKED(DiagnosticCategory.TOOL, "NAVIGATION_BLOCKED"),
    UNEXPECTED_NAVIGATION(DiagnosticCategory.ERROR, "UNEXPECTED_NAVIGATION"),
    SERVICE_CONNECTED(DiagnosticCategory.ACCESSIBILITY, "SERVICE_CONNECTED"),
    SERVICE_DISCONNECTED(DiagnosticCategory.ACCESSIBILITY, "SERVICE_DISCONNECTED"),
    SCREEN_READ_FAILED(DiagnosticCategory.ACCESSIBILITY, "SCREEN_READ_FAILED"),
    PROVIDER_INTERRUPTED(DiagnosticCategory.ERROR, "PROVIDER_INTERRUPTED"),
    PROVIDER_CONNECTION_CLOSED(DiagnosticCategory.ERROR, "PROVIDER_CONNECTION_CLOSED"),
    TOOL_TIMEOUT(DiagnosticCategory.ERROR, "TOOL_TIMEOUT"),
    REPORT_EXPORT_FAILED(DiagnosticCategory.ERROR, "REPORT_EXPORT_FAILED"),
    GRAFANA_CONNECTION_TEST(DiagnosticCategory.SESSION, "GRAFANA_CONNECTION_TEST"),
    NETWORK_AVAILABLE(DiagnosticCategory.ACCESSIBILITY, "NETWORK_AVAILABLE"),
    NETWORK_LOST(DiagnosticCategory.ACCESSIBILITY, "NETWORK_LOST"),
    NETWORK_VALIDATED(DiagnosticCategory.ACCESSIBILITY, "NETWORK_VALIDATED"),
    WAKE_STANDBY_REARMED(DiagnosticCategory.SESSION, "WAKE_STANDBY_REARMED"),
    WAKE_STANDBY_STARTED(DiagnosticCategory.SESSION, "WAKE_STANDBY_STARTED"),
    WAKE_MODEL_READY(DiagnosticCategory.AUDIO_TIMING, "WAKE_MODEL_READY"),
    WAKE_ASR_CANDIDATE(DiagnosticCategory.AUDIO_TIMING, "WAKE_ASR_CANDIDATE"),
    WAKE_ASR_MISS(DiagnosticCategory.AUDIO_TIMING, "WAKE_ASR_MISS"),
    WAKE_AUDIO_LEVEL(DiagnosticCategory.AUDIO_TIMING, "WAKE_AUDIO_LEVEL"),
    WAKE_PHRASE_RECOGNIZED(DiagnosticCategory.SESSION, "WAKE_PHRASE_RECOGNIZED"),
    WAKE_LISTENING_FAILED(DiagnosticCategory.ERROR, "WAKE_LISTENING_FAILED"),
    USER_SPEECH_STARTED(DiagnosticCategory.VOICE, "USER_SPEECH_STARTED"),
    APP_LAUNCH_REQUESTED(DiagnosticCategory.TOOL, "APP_LAUNCH_REQUESTED"),
    APP_LAUNCH_VERIFIED(DiagnosticCategory.TOOL, "APP_LAUNCH_VERIFIED"),
    APP_LAUNCH_UNVERIFIED(DiagnosticCategory.ERROR, "APP_LAUNCH_UNVERIFIED")
}

internal data class DiagnosticEvent(
    val code: DiagnosticCode,
    val timestamp: Instant = Instant.now(),
    val durationMs: Long? = null,
    val verified: Boolean? = null,
    val sessionId: String? = null,
    val turnId: String? = null,
    val app: String? = null,
    val action: String? = null,
    val targetHash: String? = null,
    val beforeControls: Int? = null,
    val afterControls: Int? = null,
    val dispatchAccepted: Boolean? = null,
    val reasonCode: String? = null,
    val speechText: String? = null,
    val speechRole: String? = null,
    val targetText: String? = null,
    val policyResult: String? = null,
    val repeatCount: Int = 1
) {
    init {
        require(repeatCount in 1..DiagnosticStore.MAX_EVENTS)
        require(durationMs == null || durationMs in 0L..3_600_000L)
        require(beforeControls == null || beforeControls in 0..1200)
        require(afterControls == null || afterControls in 0..1200)
    }
}

internal class DiagnosticStore(private val capacity: Int = MAX_EVENTS) {
    private val events = ArrayDeque<DiagnosticEvent>(capacity)
    init { require(capacity in 1..MAX_EVENTS) }
    @Synchronized fun record(event: DiagnosticEvent) {
        if (events.size == capacity) events.removeFirst()
        events.addLast(event)
    }
    @Synchronized fun snapshot(): List<DiagnosticEvent> = events.toList()
    @Synchronized fun clear() = events.clear()
    @Synchronized fun removeUploaded(uploaded: List<DiagnosticEvent>) {
        uploaded.forEach { event ->
            if (events.firstOrNull() == event) events.removeFirst() else events.remove(event)
        }
    }
    @Synchronized fun size(): Int = events.size
    companion object { const val MAX_EVENTS = 2000 }
}

/**
 * Collapses only immediately repeated, byte-for-byte identical speech callbacks.
 * Action, policy, dispatch, verification, error and session events are never compacted.
 * repeatCount preserves the number of original callbacks in Loki/Tempo and JSON exports.
 */
internal object DiagnosticEventCompactor {
    private val speechCodes = setOf(
        DiagnosticCode.VOICE_INPUT_RECEIVED,
        DiagnosticCode.VOICE_COMMAND_RECEIVED,
        DiagnosticCode.ASSISTANT_RESPONSE
    )

    fun compact(events: List<DiagnosticEvent>): List<DiagnosticEvent> {
        if (events.size < 2) return events
        val result = ArrayList<DiagnosticEvent>(events.size)
        events.forEach { event ->
            val previous = result.lastOrNull()
            val elapsedMs = if (previous == null) Long.MAX_VALUE
                else event.timestamp.toEpochMilli() - previous.timestamp.toEpochMilli()
            val duplicateSpeech = previous != null &&
                event.code in speechCodes &&
                previous.code == event.code &&
                previous.sessionId == event.sessionId &&
                previous.turnId == event.turnId &&
                previous.speechText == event.speechText &&
                previous.speechRole == event.speechRole &&
                elapsedMs in 0L..1_500L
            if (duplicateSpeech) {
                result[result.lastIndex] = previous!!.copy(
                    repeatCount = (previous.repeatCount + event.repeatCount)
                        .coerceAtMost(DiagnosticStore.MAX_EVENTS)
                )
            } else {
                result += event
            }
        }
        return result
    }
}

internal object DiagnosticReportBuilder {
    private val requestIdPattern = Regex("^[a-zA-Z0-9_-]{8,80}$")
    fun build(requestId: String, appVersion: String, events: List<DiagnosticEvent>,
              createdAt: Instant = Instant.now()): String {
        require(requestIdPattern.matches(requestId))
        require(appVersion.length <= 40)
        require(events.size <= DiagnosticStore.MAX_EVENTS)
        val eventArray = JSONArray()
        events.forEach { event ->
            val item = JSONObject()
                .put("timestamp", event.timestamp.toString())
                .put("category", event.code.category.wireValue)
                .put("code", event.code.wireValue)
            event.durationMs?.let { item.put("duration_ms", it) }
            event.verified?.let { item.put("verified", it) }
            event.sessionId?.let { item.put("session_id", it) }
            event.turnId?.let { item.put("turn_id", it) }
            event.app?.let { item.put("app", it) }
            event.action?.let { item.put("action", it) }
            event.targetHash?.let { item.put("target_hash", it) }
            event.beforeControls?.let { item.put("before_controls", it) }
            event.afterControls?.let { item.put("after_controls", it) }
            event.dispatchAccepted?.let { item.put("dispatch_accepted", it) }
            event.reasonCode?.let { item.put("reason_code", it) }
            event.speechText?.let { item.put("speech_text", it) }
            event.speechRole?.let { item.put("speech_role", it) }
            event.targetText?.let { item.put("target_text", it) }
            event.policyResult?.let {
                item.put("policy_result", it)
                item.put("policy_decision", it)
            }
            if (event.repeatCount > 1) item.put("repeat_count", event.repeatCount)
            eventArray.put(item)
        }
        return JSONObject().put("request_id", requestId).put("status", "completed")
            .put("created_at", createdAt.toString()).put("app_version", appVersion)
            .put("events", eventArray)
            .put("redaction_summary", "Final recognized utterances, assistant replies and the selected control label are included as text by user request; no raw audio, typed field values, full screen trees or images.")
            .toString()
    }
}

/** Process-local entry point. Context is correlation metadata, never user content. */
internal object DiagnosticRecorder {
    private val store = DiagnosticStore()
    @Volatile var onEvent: (() -> Unit)? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var turnId: String? = null
    @Volatile private var app: String? = null
    @Volatile private var action: String? = null
    @Volatile private var targetHash: String? = null
    @Volatile private var beforeControls: Int? = null
    @Volatile private var afterControls: Int? = null
    @Volatile private var dispatchAccepted: Boolean? = null
    @Volatile private var reasonCode: String? = null
    @Volatile private var targetText: String? = null
    @Volatile private var policyResult: String? = null

    @Synchronized fun beginSession() {
        sessionId = UUID.randomUUID().toString()
        turnId = null
        clearActionContext()
    }
    @Synchronized fun endSession() {
        sessionId = null
        turnId = null
        clearActionContext()
    }
    @Synchronized fun beginTurn() {
        turnId = UUID.randomUUID().toString()
        clearActionContext()
    }
    @Synchronized private fun clearActionContext() {
        app = null; action = null; targetHash = null
        beforeControls = null; afterControls = null
        dispatchAccepted = null; reasonCode = null; targetText = null; policyResult = null
    }
    @Synchronized fun actionRequested(
        appPackage: String, actionKind: String, targetDescriptor: String, controls: Int,
        targetText: String? = null
    ) {
        app = appPackage.take(180)
        action = actionKind.take(32)
        targetHash = sha256(targetDescriptor)
        this.targetText = targetText?.take(120)
        policyResult = null
        beforeControls = controls.coerceIn(0, 1200)
        afterControls = null
        dispatchAccepted = null
        reasonCode = null
        record(DiagnosticCode.ACTION_REQUESTED)
    }
    @Synchronized fun policyDecision(
        appPackage: String, actionKind: String, targetLabel: String, decision: String, controls: Int
    ) {
        app = appPackage.take(180)
        action = actionKind.take(32)
        targetText = targetLabel.take(120)
        policyResult = decision.takeIf { it in setOf("RUN", "REVIEW", "BLOCK") }
        beforeControls = controls.coerceIn(0, 1200)
        record(DiagnosticCode.ACTION_POLICY_EVALUATED)
    }
    @Synchronized fun actionResult(code: DiagnosticCode, after: Int? = null,
                                   accepted: Boolean? = null, reason: String? = null,
                                   verified: Boolean? = null) {
        afterControls = after?.coerceIn(0, 1200) ?: afterControls
        dispatchAccepted = accepted ?: dispatchAccepted
        reasonCode = reason?.takeIf { it.matches(Regex("[a-z0-9_]{1,48}")) }
        record(code, verified = verified)
    }
    @Synchronized fun speech(code: DiagnosticCode, text: String, role: String) {
        require(code in setOf(
            DiagnosticCode.VOICE_INPUT_RECEIVED, DiagnosticCode.VOICE_COMMAND_RECEIVED,
            DiagnosticCode.ASSISTANT_RESPONSE, DiagnosticCode.WAKE_ASR_CANDIDATE,
            DiagnosticCode.WAKE_ASR_MISS, DiagnosticCode.WAKE_AUDIO_LEVEL
        ))
        require(role.matches(Regex("[a-z0-9_]{1,32}")))
        record(code, speechText = text.take(600), speechRole = role)
    }
    @Synchronized fun sessionEnded(reason: String) {
        reasonCode = reason.takeIf { it.matches(Regex("[a-z0-9_]{1,48}")) } ?: "unknown"
        record(DiagnosticCode.SESSION_ENDED, verified = true)
        reasonCode = null
    }

    @Synchronized fun providerConnectionClosed(status: Int?) {
        reasonCode = status?.let { "status_${it}" } ?: "transport_unknown"
        record(DiagnosticCode.PROVIDER_CONNECTION_CLOSED)
        reasonCode = null
    }
    @Synchronized fun record(code: DiagnosticCode, durationMs: Long? = null, verified: Boolean? = null,
                             speechText: String? = null, speechRole: String? = null) {
        store.record(DiagnosticEvent(code, durationMs = durationMs, verified = verified,
            sessionId = sessionId, turnId = turnId, app = app, action = action,
            targetHash = targetHash, beforeControls = beforeControls, afterControls = afterControls,
            dispatchAccepted = dispatchAccepted, reasonCode = reasonCode,
            speechText = speechText, speechRole = speechRole,
            targetText = targetText, policyResult = policyResult))
        runCatching { onEvent?.invoke() }
    }
    @Synchronized fun appLaunch(code: DiagnosticCode, appPackage: String, verified: Boolean, reason: String) {
        require(code in setOf(DiagnosticCode.APP_LAUNCH_REQUESTED, DiagnosticCode.APP_LAUNCH_VERIFIED,
            DiagnosticCode.APP_LAUNCH_UNVERIFIED))
        app = appPackage.take(180)
        reasonCode = reason.takeIf { it.matches(Regex("[a-z0-9_]{1,48}")) }
        record(code, verified = verified)
    }
    fun markUploaded(events: List<DiagnosticEvent>) = store.removeUploaded(events)
    fun snapshot(): List<DiagnosticEvent> = store.snapshot()
    fun clear() = store.clear()
    fun size(): Int = store.size()

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
