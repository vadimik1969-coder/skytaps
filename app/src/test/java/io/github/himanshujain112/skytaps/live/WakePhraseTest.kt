package io.github.himanshujain112.skytaps.live

import org.junit.Assert.*
import org.junit.Test

class WakePhraseTest {
    @Test fun recognizesOnlyTheChosenRussianPhrase() {
        assertTrue(WakePhrase.matches("Привет Бабл"))
        assertTrue(WakePhrase.matches("привет, бабл!"))
        assertFalse(WakePhrase.matches("привет"))
        assertFalse(WakePhrase.matches("бабл привет"))
        assertFalse(WakePhrase.matches("привет бабл открой траты"))
        assertFalse(WakePhrase.matches("привет, бабушка"))
    }

    @Test fun acceptsOnlyFinalVoskResultWithExactPhrase() {
        assertTrue(WakePhrase.matchesResult("""{"text":"привет бабл"}"""))
        assertFalse(WakePhrase.matchesResult("""{"text":"привет бабл открой часы"}"""))
        assertFalse(WakePhrase.matchesResult("""{"partial":"привет бабл"}"""))
        assertFalse(WakePhrase.matchesResult("not json"))
    }
}
