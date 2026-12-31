package io.github.himanshujain112.skytaps.live

import org.junit.Assert.*
import org.junit.Test

class WakePhraseTest {
    @Test fun recognizesTheChosenPhraseInEnglishAndRussianTranscription() {
        assertTrue(WakePhrase.matches("Hi Bubble"))
        assertTrue(WakePhrase.matches("hi, bubble!"))
        assertTrue(WakePhrase.matches("high bubble"))
        assertTrue(WakePhrase.matches("hey bubble"))
        assertTrue(WakePhrase.matches("Хай Бабл"))
        assertTrue(WakePhrase.matches("хай, бабл!"))
        assertTrue(WakePhrase.matches("хей бабл"))
        assertTrue(WakePhrase.matches("хэй баббл"))
        assertTrue(WakePhrase.matches("хей бабел"))
        assertFalse(WakePhrase.matches("hi"))
        assertFalse(WakePhrase.matches("bubble hi"))
        assertFalse(WakePhrase.matches("hi bubble open expenses"))
        assertFalse(WakePhrase.matches("hey, bubbles"))
    }

    @Test fun recognizesPhraseWhenVoskSplitsItAtASilenceBoundary() {
        assertTrue(WakePhrase.matchesSegments("hi", "bubble"))
        assertTrue(WakePhrase.matchesSegments("high", "bubble"))
        assertTrue(WakePhrase.matchesSegments("hey", "bubble"))
        assertTrue(WakePhrase.matchesSegments("хай", "бабл"))
        assertTrue(WakePhrase.matchesSegments("хей", "бабл"))
        assertTrue(WakePhrase.matchesSegments("хэй", "баббл"))
        assertFalse(WakePhrase.matchesSegments("open", "bubble"))
        assertFalse(WakePhrase.matchesSegments("hi", "open bubble"))
        assertEquals("хай", WakePhrase.pendingPrefix("noise, хай"))
        assertEquals("хей", WakePhrase.pendingPrefix("noise, хей"))
        assertEquals("", WakePhrase.pendingPrefix("open clock"))
    }

    @Test fun recordsOnlyHypothesesThatCouldBelongToTheWakePhrase() {
        assertTrue(WakePhrase.isWakeCandidate("hi"))
        assertTrue(WakePhrase.isWakeCandidate("high"))
        assertTrue(WakePhrase.isWakeCandidate("хай"))
        assertTrue(WakePhrase.isWakeCandidate("хей"))
        assertTrue(WakePhrase.isWakeCandidate("хэй"))
        assertTrue(WakePhrase.isWakeCandidate("баббл"))
        assertTrue(WakePhrase.isWakeCandidate("bubble"))
        assertTrue(WakePhrase.isWakeCandidate("бабл"))
        assertFalse(WakePhrase.isWakeCandidate("open notes"))
        assertFalse(WakePhrase.isWakeCandidate("volta"))
    }

    @Test fun keepsExactlyTheNewest500MillisecondsOfPcm() {
        val preRoll = WakePreRoll(maxBytes = 8)
        preRoll.add(byteArrayOf(1, 2, 3, 4))
        preRoll.add(byteArrayOf(5, 6, 7, 8))
        preRoll.add(byteArrayOf(9, 10, 11, 12))
        assertEquals(8, preRoll.sizeBytes())
        assertArrayEquals(byteArrayOf(5, 6, 7, 8, 9, 10, 11, 12),
            preRoll.snapshot().fold(ByteArray(0)) { acc, frame -> acc + frame })
        preRoll.clear()
        assertEquals(0, preRoll.sizeBytes())
    }

    @Test fun calculatesRawPcmRmsAndPeak() {
        val level = wakeAudioLevel(byteArrayOf(0, 0, 0xE8.toByte(), 0x03))
        assertEquals(707, level.rms)
        assertEquals(1000, level.peak)
        assertEquals(0, wakeAudioLevel(byteArrayOf()).rms)
    }

    @Test fun acceptsOnlyFinalVoskResultWithExactPhrase() {
        assertTrue(WakePhrase.matchesResult("""{"text":"hi bubble"}"""))
        assertFalse(WakePhrase.matchesResult("""{"text":"hi bubble open clock"}"""))
        assertFalse(WakePhrase.matchesResult("""{"partial":"hi bubble"}"""))
        assertFalse(WakePhrase.matchesResult("not json"))
    }
}
