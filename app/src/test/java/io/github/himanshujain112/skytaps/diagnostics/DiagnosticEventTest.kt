package io.github.himanshujain112.skytaps.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticEventTest {
    @Test
    fun everyDiagnosticCodeHasAnAllowedCategoryAndFixedWireCode() {
        val codes = DiagnosticCode.values()
        assertTrue(codes.isNotEmpty())
        assertEquals(codes.size, codes.map { it.wireValue }.toSet().size)
        codes.forEach { code ->
            assertTrue(code.wireValue.matches(Regex("^[A-Z0-9_.-]{1,64}$")))
            assertTrue(
                code.category in setOf(
                    DiagnosticCategory.SESSION,
                    DiagnosticCategory.AUDIO_TIMING,
                    DiagnosticCategory.TOOL,
                    DiagnosticCategory.ACCESSIBILITY,
                    DiagnosticCategory.ERROR
                )
            )
        }
        assertFalse(codes.any { it.wireValue.contains("TRANSCRIPT") })
    }

    @Test
    fun eventAcceptsOnlyBoundedTiming() {
        val event = DiagnosticEvent(
            timestampEpochMs = 1_800_000_000_000L,
            code = DiagnosticCode.ACTION_VERIFIED,
            durationMs = 125,
            verified = true
        )
        assertEquals(125L, event.durationMs)
        assertTrue(event.verified == true)
    }

    @Test(expected = IllegalArgumentException::class)
    fun eventRejectsExcessiveDuration() {
        DiagnosticEvent(
            timestampEpochMs = 1_800_000_000_000L,
            code = DiagnosticCode.PLAYBACK_CHUNK_DELAY,
            durationMs = 3_600_001
        )
    }
}
