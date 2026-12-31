package io.github.himanshujain112.skytaps.memory

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ActionJournalTest {
    private var now = 100L
    private val journal = ActionJournal { now++ }

    @Test fun repeatedFinalActionIsBlockedEvenAfterSerialization() {
        val id = journal.reserve("Добавь трату сахар 85", "com.example.ledger", "1.2",
            "TAP", "saveButton", "form:saveButton:button")!!
        assertEquals("DISPATCHED", journal.latest()?.state)
        val restored = ActionJournal.fromJson(JSONObject(journal.toJson().toString())) { now }
        assertNull(restored.reserve("Добавь трату сахар 85", "com.example.ledger", "1.2",
            "TAP", "saveButton", "form:saveButton:button"))
        assertTrue(restored.markUncertain(id))
        assertNull(restored.reserve("Добавь трату сахар 85", "com.example.ledger", "1.2",
            "TAP", "saveButton", "form:saveButton:button"))
    }

    @Test fun punctuationAndYoNormalizationDoNotCreateANewIntent() {
        journal.reserve("Добавь запись ёлка!", "com.example.app", "1", "TAP", "save", "form")
        assertNull(journal.reserve("добавь   запись елка", "com.example.app", "1", "TAP", "save", "form"))
    }

    @Test fun aDifferentIndependentIntentCanProceed() {
        journal.reserve("Добавь расход сахар 85", "com.example.ledger", "1", "TAP", "save", "form")
        assertNotNull(journal.reserve("Удали дубликат", "com.example.ledger", "1", "TAP", "delete", "list"))
    }

    @Test fun onlyPositiveVerificationReleasesTheIntentGuard() {
        val verified = journal.reserve("Сохрани заметку", "com.example.notes", "1", "TAP", "save", "form")!!
        assertTrue(journal.resolve(verified, true))
        assertNotNull(journal.reserve("Сохрани заметку", "com.example.notes", "1", "TAP", "save", "form"))

        val uncertain = journal.reserve("Отправь письмо", "com.example.mail", "1", "TAP", "send", "compose")!!
        assertFalse(journal.resolve(uncertain, false))
        assertNull(journal.reserve("Отправь письмо", "com.example.mail", "1", "TAP", "send", "compose"))
    }

    @Test fun persistedDataContainsNoRawSpeechOrControlLabels() {
        journal.reserve("Добавь трату сахар 85", "com.example.ledger", "1", "TAP",
            "saveButton сахар 85", "form with сахар")
        val json = journal.toJson().toString()
        assertFalse(json.contains("Добавь"))
        assertFalse(json.contains("сахар"))
        assertFalse(json.contains("saveButton"))
        assertTrue(json.contains("intentHash"))
    }

    @Test fun explicitUserConfirmationResolvesOnlyTheRecentActionForThatApp() {
        journal.reserve("Добавь приход подарок 100", "com.example.ledger", "1", "TAP", "save", "form")
        assertFalse(journal.confirmLatest("com.example.notes"))
        assertTrue(journal.confirmLatest("com.example.ledger"))
        assertNotNull(journal.reserve("Добавь приход подарок 100", "com.example.ledger", "1", "TAP", "save", "form"))
    }

    @Test fun staleActionCannotBeConfirmedByLaterUnrelatedFeedback() {
        journal.reserve("Отправь письмо", "com.example.mail", "1", "TAP", "send", "compose")
        now += 11 * 60 * 1000L
        assertFalse(journal.confirmLatest("com.example.mail"))
        assertNull(journal.reserve("Отправь письмо", "com.example.mail", "1", "TAP", "send", "compose"))
    }

    @Test fun invalidRecordsAreDiscardedOnLoad() {
        val json = JSONObject().put("entries", org.json.JSONArray().put(
            JSONObject().put("id", "bad").put("intentHash", "bad").put("app", "bad")
                .put("action", "PAY").put("targetHash", "bad").put("screenHash", "bad")
                .put("state", "DISPATCHED").put("time", 1)
        ))
        assertNull(ActionJournal.fromJson(json).latest())
    }
    @Test fun deleteMenuReservationMovesToPendingConfirmationBeforeFinalTap() {
        val first = journal.reserve("удали заметку", "com.miui.notes", "1", "TAP", "delete", "list")!!
        assertTrue(journal.markUncertain(first))
        assertTrue(journal.markPendingConfirmation(first))
        val restored = ActionJournal.fromJson(JSONObject(journal.toJson().toString())) { now }
        val second = restored.reserve("удали заметку", "com.miui.notes", "1", "TAP", "button1", "dialog")
        assertNotNull(second)
        val entries = restored.toJson().getJSONArray("entries")
        assertEquals("PENDING_CONFIRMATION", entries.getJSONObject(0).getString("state"))
        assertEquals("DISPATCHED", entries.getJSONObject(1).getString("state"))
    }

}
