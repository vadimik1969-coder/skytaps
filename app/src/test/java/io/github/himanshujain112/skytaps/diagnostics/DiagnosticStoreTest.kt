package io.github.himanshujain112.skytaps.diagnostics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class DiagnosticStoreTest {
    @Test
    fun ringBufferDropsOldestEventAtCapacity() {
        val store = DiagnosticStore(capacity = 2)
        store.record(DiagnosticEvent(DiagnosticCode.SESSION_STARTED))
        store.record(DiagnosticEvent(DiagnosticCode.ACTION_REQUESTED))
        store.record(DiagnosticEvent(DiagnosticCode.ACTION_VERIFIED, verified = true))

        val snapshot = store.snapshot()
        assertEquals(2, snapshot.size)
        assertEquals(DiagnosticCode.ACTION_REQUESTED, snapshot[0].code)
        assertEquals(DiagnosticCode.ACTION_VERIFIED, snapshot[1].code)
    }

    @Test
    fun removingUploadedPrefixKeepsEventsRecordedDuringUpload() {
        val store = DiagnosticStore()
        val first = DiagnosticEvent(DiagnosticCode.SESSION_STARTED)
        val second = DiagnosticEvent(DiagnosticCode.ACTION_REQUESTED)
        val duringUpload = DiagnosticEvent(DiagnosticCode.ACTION_VERIFIED, verified = true)
        store.record(first)
        store.record(second)
        val snapshot = store.snapshot()
        store.record(duringUpload)
        store.removeUploaded(snapshot)
        assertEquals(listOf(duringUpload), store.snapshot())
    }

    @Test
    fun clearRemovesAllEvents() {
        val store = DiagnosticStore()
        store.record(DiagnosticEvent(DiagnosticCode.SESSION_STARTED))
        store.clear()
        assertTrue(store.snapshot().isEmpty())
        assertEquals(0, store.size())
    }

    @Test
    fun rejectsInvalidCapacityAndDuration() {
        assertThrows(IllegalArgumentException::class.java) { DiagnosticStore(0) }
        assertThrows(IllegalArgumentException::class.java) {
            DiagnosticEvent(DiagnosticCode.TOOL_TIMEOUT, durationMs = 3_600_001)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DiagnosticEvent(DiagnosticCode.TOOL_TIMEOUT, durationMs = -1)
        }
    }

    @Test
    fun reportContainsOnlyProtocolAllowlistedFields() {
        val event = DiagnosticEvent(
            code = DiagnosticCode.SPEECH_FINAL_LATENCY,
            timestamp = Instant.parse("2026-12-26T10:00:00Z"),
            durationMs = 1250
        )
        val report = JSONObject(
            DiagnosticReportBuilder.build(
                requestId = "test_run_0001",
                appVersion = "0.1.0",
                events = listOf(event),
                createdAt = Instant.parse("2026-12-26T10:00:01Z")
            )
        )

        assertEquals("completed", report.getString("status"))
        assertEquals("test_run_0001", report.getString("request_id"))
        assertEquals(1, report.getJSONArray("events").length())
        val item = report.getJSONArray("events").getJSONObject(0)
        assertEquals("audio_timing", item.getString("category"))
        assertEquals("SPEECH_FINAL_LATENCY", item.getString("code"))
        assertEquals(1250, item.getLong("duration_ms"))
        assertFalse(item.has("transcript"))
        assertFalse(item.has("prompt"))
        assertFalse(item.has("screen_text"))
        assertNotNull(report.getString("redaction_summary"))
    }

    @Test
    fun recorderCapturesTypedLifecycleAndActionOutcomes() {
        DiagnosticRecorder.clear()
        try {
            DiagnosticRecorder.record(DiagnosticCode.SESSION_STARTED)
            DiagnosticRecorder.record(DiagnosticCode.ACTION_REQUESTED)
            DiagnosticRecorder.record(DiagnosticCode.ACTION_UNVERIFIED, verified = false)

            val events = DiagnosticRecorder.snapshot()
            assertEquals(3, events.size)
            assertEquals(DiagnosticCode.SESSION_STARTED, events[0].code)
            assertEquals(DiagnosticCode.ACTION_REQUESTED, events[1].code)
            assertEquals(DiagnosticCode.ACTION_UNVERIFIED, events[2].code)
            assertEquals(false, events[2].verified)
        } finally {
            DiagnosticRecorder.clear()
        }
        assertEquals(0, DiagnosticRecorder.size())
    }

    @Test
    fun reportRejectsInvalidRequestIdAndOversizedEventList() {
        assertThrows(IllegalArgumentException::class.java) {
            DiagnosticReportBuilder.build("bad id", "0.1.0", emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            DiagnosticReportBuilder.build(
                "valid_id_123",
                "0.1.0",
                List(DiagnosticStore.MAX_EVENTS + 1) {
                    DiagnosticEvent(DiagnosticCode.SESSION_STARTED)
                }
            )
        }
    }
}
