package io.github.himanshujain112.skytaps.control

import io.github.himanshujain112.skytaps.chat.UserNotice
import io.github.himanshujain112.skytaps.live.speechLocale
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class AgentAndFramesTest {
    private fun grid(value: Int) = ByteArray(Keyframes.GRID_W * Keyframes.GRID_H) { value.toByte() }

    @Test fun keyframesKeepChangesAndAHeartbeatButDropDuplicates() {
        val keys = Keyframes(minChange = 0.02, heartbeatNanos = 4_000_000_000L)
        assertTrue(keys.accept(grid(10), 0))
        assertFalse(keys.accept(grid(12), 100_000_000)) // below the per-cell threshold
        val moved = grid(10).also { for (i in 0 until it.size / 10) it[i] = 200.toByte() }
        assertTrue(keys.accept(moved, 200_000_000))
        assertTrue(keys.lastChange >= 0.09)
        assertFalse(keys.accept(moved, 300_000_000))
        assertTrue(keys.accept(moved, 4_300_000_000L)) // heartbeat for a still screen
        keys.reset()
        assertTrue(keys.accept(moved, 4_400_000_000L))
    }

    @Test fun signatureSamplesRgbaWithStrides() {
        val width = 48
        val height = 96
        val stride = width * 4 + 16 // padded rows
        val pixels = ByteArray(stride * height) { i -> if ((i % stride) / 4 < width / 2) 0 else 255.toByte() }
        val sig = Keyframes.signature({ pixels[it].toInt() }, width, height, stride, 4)
        assertEquals(Keyframes.GRID_W * Keyframes.GRID_H, sig.size)
        assertEquals(0, sig[0].toInt() and 0xFF)
        assertEquals(255, sig[Keyframes.GRID_W - 1].toInt() and 0xFF)
    }

    @Test fun fpsIsBoundedAndStaleFramesAreRejected() {
        assertEquals(1_000_000_000L / 30, captureIntervalNanos(120))
        assertEquals(1_000_000_000L, captureIntervalNanos(0))
        val lease = FrameLease(epoch = 3, capturedNanos = 2_000_000_000L)
        assertTrue(isFresh(lease, 3, lastInputNanos = 1_000_000_000L, nowNanos = 2_500_000_000L))
        assertFalse(isFresh(lease, 4, 1_000_000_000L, 2_500_000_000L)) // an input happened after capture
        assertFalse(isFresh(lease, 3, 1_900_000_000L, 2_500_000_000L)) // captured before the screen settled
        assertFalse(isFresh(lease, 3, 1_000_000_000L, 9_000_000_000L)) // too old
    }

    @Test fun pointsAreValidatedAndMappedToTheScreen() {
        val viewport = Box(0, 0, 1080, 2400)
        assertEquals(540 to 1200, pointOnScreen(JSONObject("""{"x":500,"y":500}"""), "x", "y", viewport))
        assertEquals(1078 to 2397, pointOnScreen(JSONObject("""{"x":1000,"y":1000}"""), "x", "y", viewport))
        for (bad in listOf("""{"x":-1,"y":5}""", """{"x":5,"y":1001}""", """{"x":"5","y":5}""", """{"y":5}"""))
            assertThrows(bad, UserNotice::class.java) { pointOnScreen(JSONObject(bad), "x", "y", viewport) }
        val outer = Item("Card", true, false, false, "0 0 1080 1000", "card")
        val inner = Item("Like", true, false, false, "100 100 200 200", "like")
        val screen = Screen("app", 1, listOf(outer, inner))
        assertEquals(1, screen.itemAt(150, 150))
        assertEquals(0, screen.itemAt(500, 500))
        assertNull(screen.itemAt(500, 1500))
        assertNull(Screen("app", 1, listOf(inner, inner)).itemAt(150, 150))
    }

    @Test fun repliesAreReadInTheirOwnScript() {
        assertEquals("fa", speechLocale("باشه، انجام شد.", Locale.ENGLISH).language)
        assertEquals("fa", speechLocale("Done باشه انجام شد", Locale.forLanguageTag("fa-IR")).language)
        assertEquals("en", speechLocale("Done.", Locale.forLanguageTag("fa-IR")).language)
        assertEquals("de", speechLocale("Fertig.", Locale.GERMAN).language)
        assertEquals("ru", speechLocale("Готово", Locale.ENGLISH).language)
    }
}
