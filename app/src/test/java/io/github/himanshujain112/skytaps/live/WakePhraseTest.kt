package io.github.himanshujain112.skytaps.live

import org.junit.Assert.*
import org.junit.Test

class WakePhraseTest {
    @Test fun recognizesTheChosenPhraseInEnglishAndRussianTranscription() {
        assertTrue(WakePhrase.matches("Hi Bubble"))
        assertTrue(WakePhrase.matches("hi, bubble!"))
        assertTrue(WakePhrase.matches("high bubble"))
        assertTrue(WakePhrase.matches("Хай Бабл"))
        assertTrue(WakePhrase.matches("хай, бабл!"))
        assertFalse(WakePhrase.matches("hi"))
        assertFalse(WakePhrase.matches("bubble hi"))
        assertFalse(WakePhrase.matches("hi bubble open expenses"))
        assertFalse(WakePhrase.matches("hey, bubbles"))
    }

    @Test fun acceptsOnlyFinalVoskResultWithExactPhrase() {
        assertTrue(WakePhrase.matchesResult("""{"text":"hi bubble"}"""))
        assertFalse(WakePhrase.matchesResult("""{"text":"hi bubble open clock"}"""))
        assertFalse(WakePhrase.matchesResult("""{"partial":"hi bubble"}"""))
        assertFalse(WakePhrase.matchesResult("not json"))
    }
}
