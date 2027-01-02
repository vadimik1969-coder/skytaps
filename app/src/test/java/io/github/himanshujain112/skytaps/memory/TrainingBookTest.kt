package io.github.himanshujain112.skytaps.memory

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrainingBookTest {
    private val book = TrainingBook { 42L }

    @Test fun recordsAnnotatedControlsButNeverTypedValues() {
        assertTrue(book.begin("Добавить приход", "com.example.traty"))
        assertEquals("tap", book.annotate("Нажимаю кнопку Приход"))
        assertTrue(book.recordControl("com.example.traty", "click", "com.example:id/income", "Приход", "button"))
        assertEquals("variable:name", book.annotate("Ввожу название — хлеб"))
        assertTrue(book.recordControl("com.example.traty", "focus", "com.example:id/name", "Название", "text field"))
        book.annotate("Ввожу сумму 25")
        assertTrue(book.recordControl("com.example.traty", "focus", "com.example:id/amount", "Сумма", "text field"))
        book.annotate("Добавляю в таблицу")
        assertTrue(book.recordControl("com.example.traty", "click", "com.example:id/add", "Добавить", "button"))
        val saved = book.finish()!!
        assertEquals(listOf("tap", "type", "type", "submit"), saved.steps.map { it.action })
        val json = book.toJson().toString()
        assertFalse(json.contains("хлеб"))
        assertFalse(json.contains("25"))
        assertEquals(listOf("", "name", "amount", ""), saved.steps.map { it.variable })
    }

    @Test fun ignoresEventsOutsideRecordingAndOtherApps() {
        assertFalse(book.recordControl("com.example.app", "click", "id", "Save", "button"))
        book.begin("Save item", "com.example.app")
        book.annotate("tap save")
        assertFalse(book.recordControl("com.other.app", "click", "id", "Save", "button"))
    }

    @Test fun persistenceRestoresWorkflowAndMatchesRequest() {
        book.begin("Добавить приход", "com.example.traty")
        book.annotate("Нажимаю Приход")
        book.recordControl("com.example.traty", "click", "income", "Приход", "button")
        book.finish()
        val restored = TrainingBook.fromJson(JSONObject(book.toJson().toString()))
        assertEquals("Добавить приход", restored.find("com.example.traty", "добавь приход")?.trigger)
        assertEquals(1, restored.all().single().steps.size)
    }

    @Test fun annotationCanArriveAfterFieldFocusAndWorkflowCanSpanApps() {
        book.begin("Добавить запись", "")
        book.annotate("Открываю приложение")
        book.recordControl("com.example.traty", "click", "income", "Приход", "Button")
        book.recordControl("com.example.traty", "focus", "amount", "Сумма", "EditText")
        book.annotate("Ввожу сумму")
        book.annotate("Открываю следующий экран")
        book.recordControl("com.example.other", "click", "continue", "Продолжить", "Button")
        val saved = book.finish()!!
        assertEquals("com.example.traty", saved.app)
        assertEquals(listOf("", "amount", ""), saved.steps.map { it.variable })
        assertEquals(listOf("com.example.traty", "com.example.traty", "com.example.other"), saved.steps.map { it.app })
    }

    @Test fun promptIsBoundedAndKeepsRecentCompleteWorkflow() {
        repeat(24) { index ->
            book.begin("workflow number $index", "com.example.app")
            book.annotate("Tap button")
            book.recordControl("com.example.app", "click", "button_$index", "Button $index", "button")
            book.finish()
        }
        val prompt = book.prompt(2_000)
        assertTrue(prompt.length <= 2_000)
        assertTrue(prompt.contains("workflow number 23"))
        assertFalse(prompt.contains("workflow number 0"))
    }

    @Test fun cancelDiscardsIncompleteTraining() {
        book.begin("Добавить приход", "com.example.traty")
        book.annotate("Нажимаю Приход")
        book.recordControl("com.example.traty", "click", "income", "Приход", "button")
        book.cancel()
        assertTrue(book.all().isEmpty())
        assertNull(book.finish())
    }
}
