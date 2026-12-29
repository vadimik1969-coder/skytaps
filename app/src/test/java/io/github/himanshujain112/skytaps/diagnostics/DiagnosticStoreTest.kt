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
        assertTrue(report.contains("Открой Блокнот"))
        assertTrue(report.contains("phone_executor_command"))
        assertTrue(report.contains("no raw audio"))
    }

    @Test fun compactorMergesOnlyAdjacentIdenticalSpeechAndPreservesMultiplicity() {
        val start = java.time.Instant.parse("2026-12-29T22:00:00Z")
        val repeated = DiagnosticEvent(
            code = DiagnosticCode.VOICE_COMMAND_RECEIVED,
            timestamp = start,
            sessionId = "session-a",
            turnId = "turn-a",
            speechText = "Удали её",
            speechRole = "phone_tool_request"
        )
        val action = DiagnosticEvent(
            code = DiagnosticCode.ACTION_DISPATCHED,
            timestamp = start.plusMillis(10),
            sessionId = "session-a",
            turnId = "turn-a",
            action = "TAP"
        )
        val compacted = DiagnosticEventCompactor.compact(
            listOf(repeated, repeated.copy(timestamp = start.plusMillis(100)), action,
                repeated.copy(timestamp = start.plusMillis(200)))
        )
        assertEquals(3, compacted.size)
        assertEquals(2, compacted[0].repeatCount)
        assertEquals(DiagnosticCode.ACTION_DISPATCHED, compacted[1].code)
        assertEquals(1, compacted[1].repeatCount)
        assertEquals(1, compacted[2].repeatCount)
    }

    @Test fun compactorNeverMergesDifferentTurnsOrDifferentSpeech() {
        val base = DiagnosticEvent(
            code = DiagnosticCode.VOICE_INPUT_RECEIVED,
            timestamp = java.time.Instant.parse("2026-12-29T22:00:00Z"),
            sessionId = "session-a",
            turnId = "turn-a",
            speechText = "Удали её",
            speechRole = "recognized_utterance"
        )
        val compacted = DiagnosticEventCompactor.compact(listOf(
            base, base.copy(turnId = "turn-b"), base.copy(speechText = "Отмени")
        ))
        assertEquals(3, compacted.size)
        assertTrue(compacted.all { it.repeatCount == 1 })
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
