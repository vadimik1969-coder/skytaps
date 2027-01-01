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
        // Vosk on the Redmi Note 9 repeatedly transcribed the user's phrase as "хай бабло".
        assertTrue(WakePhrase.matches("хай бабло"))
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
        assertTrue(WakePhrase.matchesSegments("хай", "бабло"))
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
        assertTrue(WakePhrase.isWakeCandidate("бабло"))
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

    @Test fun adaptiveWakeGainRaisesQuietSpeechAndBoundsLoudInput() {
        fun pcm(sample: Int, count: Int = 160): ByteArray {
            val out = ByteArray(count * 2)
            repeat(count) { i ->
                out[i * 2] = sample.toByte()
                out[i * 2 + 1] = (sample shr 8).toByte()
            }
            return out
        }
        val gain = WakeAutoGain()
        var quiet = pcm(50)
        repeat(8) { quiet = gain.process(pcm(50)) }
        val quietLevel = wakeAudioLevel(quiet)
        assertTrue("quiet phrase should cross the wake RMS threshold", quietLevel.rms >= 110)
        assertTrue("quiet phrase should cross the wake peak threshold", quietLevel.peak >= 180)
        val loud = gain.process(pcm(20_000))
        assertTrue(wakeAudioLevel(loud).peak <= 32_767)
        assertTrue(gain.currentGain() <= 4.0)
        val silence = WakeAutoGain().process(pcm(0))
        assertEquals(0, wakeAudioLevel(silence).rms)
    }

    @Test fun acceptsOnlyFinalVoskResultWithExactPhrase() {
        assertTrue(WakePhrase.matchesResult("""{"text":"hi bubble"}"""))
        assertFalse(WakePhrase.matchesResult("""{"text":"hi bubble open clock"}"""))
        assertFalse(WakePhrase.matchesResult("""{"partial":"hi bubble"}"""))
        assertFalse(WakePhrase.matchesResult("not json"))
    }
}
