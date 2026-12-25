package io.github.himanshujain112.skytaps.diagnostics

/**
 * Diagnostic events deliberately have no free-form text field.
 * Do not add transcripts, prompts, model output, screen text, package names, or identifiers.
 */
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
    ACTION_VERIFIED(DiagnosticCategory.TOOL, "ACTION_VERIFIED"),
    ACTION_UNVERIFIED(DiagnosticCategory.TOOL, "ACTION_UNVERIFIED"),

    SERVICE_CONNECTED(DiagnosticCategory.ACCESSIBILITY, "SERVICE_CONNECTED"),
    SERVICE_DISCONNECTED(DiagnosticCategory.ACCESSIBILITY, "SERVICE_DISCONNECTED"),
    SCREEN_READ_FAILED(DiagnosticCategory.ACCESSIBILITY, "SCREEN_READ_FAILED"),

    PROVIDER_INTERRUPTED(DiagnosticCategory.ERROR, "PROVIDER_INTERRUPTED"),
    TOOL_TIMEOUT(DiagnosticCategory.ERROR, "TOOL_TIMEOUT"),
    REPORT_EXPORT_FAILED(DiagnosticCategory.ERROR, "REPORT_EXPORT_FAILED")
}

internal data class DiagnosticEvent(
    val timestampEpochMs: Long,
    val code: DiagnosticCode,
    val durationMs: Long? = null,
    val verified: Boolean? = null
) {
    init {
        require(timestampEpochMs > 0L)
        require(durationMs == null || durationMs in 0L..3_600_000L)
        require(code.category == DiagnosticCode.valueOf(code.name).category)
    }

    companion object {
        fun now(
            code: DiagnosticCode,
            durationMs: Long? = null,
            verified: Boolean? = null
        ): DiagnosticEvent = DiagnosticEvent(
            timestampEpochMs = System.currentTimeMillis(),
            code = code,
            durationMs = durationMs,
            verified = verified
        )
    }
}
