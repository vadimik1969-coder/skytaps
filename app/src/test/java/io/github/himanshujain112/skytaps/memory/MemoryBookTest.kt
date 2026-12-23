package io.github.himanshujain112.skytaps.memory

import org.junit.Assert.*
import org.junit.Test

class MemoryBookTest {
    private var now = 1_000L
    private val book = MemoryBook { now }

    @Test fun remembersRecallsAndForgetsFacts() {
        assertEquals(MemoryBook.Saved.SAVED, book.remember("My sister's name is Sara"))
        assertEquals(MemoryBook.Saved.ALREADY_KNOWN, book.remember("my sister's name is sara"))
        book.remember("قهوه رو بدون شکر دوست دارم")
        assertEquals(2, book.size)
        assertEquals(listOf("My sister's name is Sara"), book.recall("sister name"))
        assertEquals(listOf("قهوه رو بدون شکر دوست دارم"), book.recall("قهوه"))
        assertEquals(1, book.forget("sister"))
        assertEquals(1, book.size)
        book.clear()
        assertEquals(0, book.size)
    }

    @Test fun neverStoresSecrets() {
        for (secret in listOf("my password is hunter2", "رمز بانکم 1234 هست", "card 4111 1111 1111 1111"))
            assertThrows(secret, IllegalArgumentException::class.java) { book.remember(secret) }
        assertThrows(IllegalArgumentException::class.java) { book.remember("   ") }
    }

    @Test fun survivesSerialisationAndBuildsABoundedPrompt() {
        repeat(MemoryBook.MAX_FACTS + 5) { book.remember("fact number $it"); now++ }
        book.addSession("User asked: open maps")
        val copy = MemoryBook.fromJson(book.toJson()) { now }
        assertEquals(MemoryBook.MAX_FACTS, copy.size)
        assertEquals("fact number 5", copy.facts().first().text)
        val prompt = copy.prompt(1_000)
        assertTrue(prompt.length <= 1_000)
        assertTrue(prompt.contains("fact number 204"))
        assertEquals("", MemoryBook().prompt())
    }

    @Test fun shortTermLogKeepsRecentTurns() {
        val log = ShortTermLog { now }
        log.add(user = true, text = "open")
        log.add(user = true, text = "open maps")
        now += 5_000
        log.add(user = false, text = "Opened Maps.")
        assertEquals(listOf("User: open maps", "Nimbus: Opened Maps."), log.recent())
        now += 31 * 60_000L
        assertTrue(log.recent().isEmpty())
        assertEquals("User asked: open maps", log.summary(0))
    }
}
