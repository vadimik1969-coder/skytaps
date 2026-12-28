package io.github.himanshujain112.skytaps.control

import org.junit.Assert.*
import org.junit.Test

class AppNamesTest {
    @Test fun russianNotesAliasResolvesOnlyTheNotesApplication() {
        val notes = AppName("Заметки", "com.miui.notes")
        val messages = AppName("Сообщения", "com.google.android.apps.messaging")
        assertEquals(notes, resolveApp("Notes", listOf(notes, messages), true))
        assertTrue(notes.mentionedIn("Открой заметки"))
        assertFalse(messages.mentionedIn("Открой заметки"))
    }

    @Test fun russianAppNameMustBeExplicitlyMentioned() {
        val messages = AppName("Сообщения", "com.google.android.apps.messaging")
        val playStore = AppName("Play Store", "com.android.vending")
        assertFalse(messages.mentionedIn("Открой заметки"))
        assertFalse(playStore.mentionedIn("Открой заметки"))
    }
}
