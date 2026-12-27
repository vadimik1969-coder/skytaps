package io.github.himanshujain112.skytaps.live

import org.junit.Assert.*
import org.junit.Test

class WakePhraseTest {
    @Test fun recognizesRussianAndEnglishPronunciationsOfTheChosenPhrase() {
        listOf(
            "Hi Bubble", "hi, bubble!", "high bubble", "hai bubble",
            "hey bubble", "hi babble", "high babel", "hi bobble",
            "хай бабл", "ХАЙ, БАББЛ!", "хэй бабель"
        ).forEach { assertTrue("Expected wake phrase: $it", WakePhrase.matches(it)) }
        assertFalse(WakePhrase.matches("hi"))
        assertFalse(WakePhrase.matches("bubble hi"))
        assertFalse(WakePhrase.matches("hi bubble open expenses"))
        assertFalse(WakePhrase.matches("hey, bubbles"))
        assertFalse(WakePhrase.matches("hello bubble"))
    }

    @Test fun acceptsFinalOrStablePartialOnlyWhenTheExactPhraseIsPresent() {
        assertTrue(WakePhrase.matchesResult("""{"text":"hi bubble"}"""))
        assertTrue(WakePhrase.matchesPartialResult("""{"partial":"hi bubble"}"""))
        assertFalse(WakePhrase.matchesResult("""{"text":"hi bubble open clock"}"""))
        assertFalse(WakePhrase.matchesPartialResult("""{"partial":"hi bubble open clock"}"""))
        assertFalse(WakePhrase.matchesResult("""{"partial":"hi bubble"}"""))
        assertFalse(WakePhrase.matchesPartialResult("not json"))
    }
}