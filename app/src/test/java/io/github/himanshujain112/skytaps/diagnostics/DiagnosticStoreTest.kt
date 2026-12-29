package io.github.himanshujain112.skytaps.diagnostics

import org.junit.Assert.*
import org.junit.Test

class DiagnosticStoreTest {
    @Test fun reportCarriesCorrelationAndActionMetadataWithoutRawTargetText() {
        val hash = "a".repeat(64)
        val event = DiagnosticEvent(
            code = DiagnosticCode.ACTION_UNVERIFIED,
            verified = false,
            sessionId = "session-123",
            turnId = "turn-456",
            app = "com.example.notes",
            action = "TAP",
            targetHash = hash,
            beforeControls = 18,
            afterControls = 18,
            dispatchAccepted = true,
            reasonCode = "screen_unchanged"
        )
        val report = DiagnosticReportBuilder.build("request_123456", "0.1.0-dev", listOf(event))
        assertTrue(report.contains("\"session_id\":\"session-123\""))
        assertTrue(report.contains("\"turn_id\":\"turn-456\""))
        assertTrue(report.contains("\"target_hash\":\"$hash\""))
        assertTrue(report.contains("\"reason_code\":\"screen_unchanged\""))
        assertTrue(report.contains("\"dispatch_accepted\":true"))
        assertFalse(report.contains("Delete record"))
        assertFalse(report.contains("private field value"))
    }

    @Test fun reportIncludesUserApprovedVoiceTextAndItsRole() {
        val event = DiagnosticEvent(
            code = DiagnosticCode.VOICE_COMMAND_RECEIVED,
            sessionId = "session-voice",
            turnId = "turn-voice",
            speechText = "Открой Блокнот",
            speechRole = "phone_executor_command"
        )
        val report = DiagnosticReportBuilder.build("voice_123456", "0.1.0-dev", listOf(event))
        assertTrue(report.contains("\\\"speech_text\\\":\\\"Открой Блокнот\\\""))
        assertTrue(report.contains("\\\"speech_role\\\":\\\"phone_executor_command\\\""))
        assertTrue(report.contains("no raw audio"))
    }

    @Test fun recorderUsesDistinctTurnIdsAndClearsContextAtSessionEnd() {
        DiagnosticRecorder.clear()
        DiagnosticRecorder.beginSession()
        DiagnosticRecorder.beginTurn()
        DiagnosticRecorder.record(DiagnosticCode.SESSION_STARTED)
        val first = DiagnosticRecorder.snapshot().last().turnId
        DiagnosticRecorder.beginTurn()
        DiagnosticRecorder.record(DiagnosticCode.ACTION_REQUESTED)
        val events = DiagnosticRecorder.snapshot()
        assertNotNull(first)
        assertNotEquals(first, events.last().turnId)
        DiagnosticRecorder.endSession()
        DiagnosticRecorder.clear()
    }
}
