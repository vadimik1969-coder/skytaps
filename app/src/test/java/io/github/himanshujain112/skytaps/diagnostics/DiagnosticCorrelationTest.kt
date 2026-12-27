package io.github.himanshujain112.skytaps.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class DiagnosticCorrelationTest {
    @Test
    fun eventsShareSessionTraceAndEachFinalUtteranceStartsANewTurn() {
        DiagnosticRecorder.clear()
        DiagnosticRecorder.record(DiagnosticCode.SESSION_STARTED)
        DiagnosticRecorder.record(DiagnosticCode.SPEECH_STARTED)
        DiagnosticRecorder.recordDetail(DiagnosticCode.VOICE_INPUT, "first command")
        val firstContext = DiagnosticRecorder.captureContext()
        DiagnosticRecorder.recordDetail(DiagnosticCode.PHONE_TOOL_REQUEST, """{"action":"observe"}""")
        DiagnosticRecorder.recordDetail(DiagnosticCode.PHONE_TOOL_RESULT, """{"completed":false}""")
        DiagnosticRecorder.record(DiagnosticCode.SPEECH_STARTED)
        DiagnosticRecorder.recordDetail(DiagnosticCode.VOICE_INPUT, "second command")
        DiagnosticRecorder.recordDetailForContext(firstContext, DiagnosticCode.PHONE_TOOL_RESULT, "late result from first command")
        val events = DiagnosticRecorder.snapshot()

        val sessionId = events.first().sessionId
        val firstTurn = events[1].turnId
        val secondTurn = events[6].turnId

        assertNotNull(sessionId)
        assertEquals(sessionId, events[1].sessionId)
        assertEquals(sessionId, events[2].sessionId)
        assertEquals(sessionId, events[3].sessionId)
        assertEquals(sessionId, events[4].sessionId)
        assertEquals(sessionId, events[5].sessionId)
        assertEquals(sessionId, events[6].sessionId)
        assertEquals(sessionId, events[7].sessionId)
        assertEquals(firstTurn, events[2].turnId)
        assertNotNull(firstTurn)
        assertNotNull(secondTurn)
        assertEquals(firstTurn, events[2].turnId)
        assertEquals(firstTurn, events[3].turnId)
        assertNotEquals(firstTurn, secondTurn)
        assertEquals(firstTurn, events[7].turnId)
        DiagnosticRecorder.clear()
    }
}
