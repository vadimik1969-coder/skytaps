package io.github.himanshujain112.skytaps.memory

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ExperienceBookTest {
    private var now = 10L
    private val book = ExperienceBook { now++ }

    @Test fun lessonsStoreOnlyCoarseIntentAndActionKindsNotDictatedContent() {
        val privateText = "карта 4111111111111111 пароль secret123"
        book.record("com.example.app", "Добавь запись $privateText",
            listOf("TYPE", "TAP", "secret123"), "attempted_unverified", "screen_changed_only")
        val json = book.toJson().toString()
        assertFalse(json.contains(privateText))
        assertFalse(json.contains("secret123"))
        assertFalse(json.contains("4111111111111111"))
        assertTrue(json.contains("data_entry"))
        assertTrue(json.contains("TYPE"))
    }

    @Test fun failedOrUnverifiedLessonIsNeverPresentedAsSuccessful() {
        book.record("com.example.app", "Сохрани запись", listOf("TYPE", "TAP"),
            "attempted_unverified", "screen_changed_only")
        val lesson = book.recall("com.example.app", "Добавь новую запись").single()
        assertTrue(lesson.contains("not a verified success"))
        assertTrue(lesson.contains("do not repeat blindly"))
    }

    @Test fun searchVerbTakesPrecedenceOverTheNounRecord() {
        assertEquals("search", ExperienceBook.intentOf("Найди запись"))
        assertEquals("search", ExperienceBook.intentOf("Поиск записи"))
        assertEquals("data_entry", ExperienceBook.intentOf("Добавь запись"))
    }

    @Test fun lessonsAreScopedByAppAndIntent() {
        book.record("com.example.app", "Сохрани запись", listOf("TYPE"), "failed", "none")
        assertTrue(book.recall("com.other.app", "Сохрани запись").isEmpty())
        assertTrue(book.recall("com.example.app", "Найди запись").isEmpty())
    }

    @Test fun serializationKeepsSafeLessonsAcrossSessions() {
        book.record("com.example.app", "Найди запись", listOf("SEARCH", "TAP"),
            "verified", "result_verified")
        val restored = ExperienceBook.fromJson(JSONObject(book.toJson().toString())) { now }
        val lesson = restored.recall("com.example.app", "Поиск записи").single()
        assertTrue(lesson.contains("outcome=verified"))
        assertTrue(lesson.contains("SEARCH -> TAP"))
        assertTrue(lesson.contains("revalidate every control"))
    }

    @Test fun userCorrectionRejectsRatherThanRewritesSuccess() {
        book.record("com.example.app", "Сохрани запись", listOf("TYPE", "TAP"),
            "verified", "result_verified")
        assertTrue(book.rejectLatest("com.example.app", "Ты не сохранил"))
        val lesson = book.recall("com.example.app", "Добавь запись").single()
        assertTrue(lesson.contains("outcome=rejected"))
        assertTrue(lesson.contains("not a verified success"))
    }

    @Test fun forgettingAndClearRemoveExecutionLessons() {
        book.record("com.example.app", "Найди запись", listOf("SEARCH"), "verified", "result_verified")
        assertEquals(1, book.forget("com.example.app", "Найди запись"))
        book.record("com.example.app", "Открой приложение", listOf("OPEN"), "verified", "result_verified")
        book.clear()
        assertTrue(book.recall("com.example.app", "Открой приложение").isEmpty())
    }

    @Test fun unknownActionsAndOutcomesAreFiltered() {
        book.record("com.example.app", "Открой приложение", listOf("TAP", "raw user text"),
            "unknown", "untrusted")
        val lesson = book.recall("com.example.app", "Открой приложение").single()
        assertTrue(lesson.contains("attempted_unverified"))
        assertFalse(lesson.contains("raw user text"))
    }
}
