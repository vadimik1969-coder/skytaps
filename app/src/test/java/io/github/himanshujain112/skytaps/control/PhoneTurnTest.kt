package io.github.himanshujain112.skytaps.control

import io.github.himanshujain112.skytaps.Mode

import io.github.himanshujain112.skytaps.chat.UserNotice
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PhoneTurnTest {
    private var now = 1_000L
    private val turn = PhoneTurn { now }
    private val screen = Screen("test.app", 1, listOf(Item("Alarm", true, false, false, "4 5 7 9", "clock_id")))
    private fun revision() = JSONObject(turn.observe(screen, turn.epoch)).getInt("revision")

    @Test fun partialSequenceReturnsRemainingInstructionsAndFreshControlsWithoutReplayingTheLaunch() {
        turn.begin()
        val next = JSONObject(turn.continueFrom(screen, turn.epoch, 2, listOf("open_result"), listOf("SEARCH")))
        assertFalse(next.getBoolean("completed"))
        assertEquals("open_result", next.getJSONArray("remaining").getString(0))
        assertEquals(2, next.getInt("stepsCompleted"))
        assertTrue(turn.hasActed)
        assertEquals(Kind.TAP, turn.consume(action(next.getInt("revision")), screen).kind)
        assertThrows(UserNotice::class.java) { turn.consume(action(next.getInt("revision")), screen) }
    }
    private fun action(id: Int) = JSONObject().put("revision", id).put("action", "tap").put("target", 0)

    @Test fun missingObservationIsRecoveredByReturningFreshControlsBeforeAnyAction() {
        turn.begin()
        val first = revision()
        turn.consume(action(first), screen)
        val next = action(first)
        assertTrue(turn.requiresObservation(next, screen))
        assertEquals("missing_snapshot", turn.refreshReason(next, screen))
        val refreshed = JSONObject(turn.refresh(screen, turn.epoch))
        assertTrue(refreshed.getInt("revision") > first)
        assertEquals(Kind.TAP, turn.consume(action(refreshed.getInt("revision")), screen).kind)
    }

    @Test fun observationsExposeControlRoleAndEnabledState() {
        val described = Screen("test.app", 1, listOf(
            Item("Save", false, false, false, "0 0 10 10", "save", role = "button"),
            Item("Unavailable", false, false, false, "0 10 10 20", "disabled", enabled = false)
        )).observation().getJSONArray("controls")
        assertEquals("button", described.getJSONObject(0).getString("role"))
        assertTrue(described.getJSONObject(0).getBoolean("enabled"))
        assertFalse(described.getJSONObject(1).getBoolean("enabled"))
    }

    @Test fun aModelCannotStartItsOwnTask() {
        assertThrows(UserNotice::class.java) { revision() }
        turn.begin()
        assertThrows(UserNotice::class.java) { turn.consume(action(0), screen) }
    }

    @Test fun controlsExpireOnUseAndOnScreenChanges() {
        turn.begin()
        val first = revision()
        assertEquals(Kind.TAP, turn.consume(action(first), screen).kind)
        assertThrows(UserNotice::class.java) { turn.consume(action(first), screen) }
        val second = revision()
        assertThrows(UserNotice::class.java) { turn.consume(action(second), screen.copy(window = 2)) }
        assertThrows(UserNotice::class.java) { turn.consume(action(second), screen) }
    }

    @Test fun screenshotCoordinatesRequireAndConsumeTheLatestObservation() {
        turn.begin()
        val first = revision()
        val point = JSONObject().put("action", "tap_point").put("revision", first).put("x", 500).put("y", 500)
        turn.consumePoint(point, screen, turn.epoch)
        assertThrows(UserNotice::class.java) { turn.consumePoint(point, screen, turn.epoch) }

        val second = revision()
        val nextPoint = JSONObject(point.toString()).put("revision", second)
        assertThrows(UserNotice::class.java) {
            turn.consumePoint(nextPoint, screen.copy(window = 2), turn.epoch)
        }
        assertThrows(UserNotice::class.java) { turn.consumePoint(nextPoint, screen, turn.epoch) }
    }

    @Test fun screenshotCoordinateActionsCountTowardTheSameStepBudget() {
        turn.begin()
        repeat(PhoneService.STEP_BUDGET) {
            val id = revision()
            turn.consumePoint(JSONObject().put("revision", id), screen, turn.epoch)
        }
        val last = revision()
        assertThrows(UserNotice::class.java) {
            turn.consumePoint(JSONObject().put("revision", last), screen, turn.epoch)
        }
    }

    @Test fun interruptionInvalidatesEvenAnIdenticalScreen() {
        turn.begin()
        val firstTurn = turn.epoch
        val id = revision()
        turn.end()
        turn.begin()
        revision()
        assertThrows(UserNotice::class.java) { turn.check(firstTurn) }
        assertThrows(UserNotice::class.java) { turn.consume(action(id), screen) }
    }

    @Test fun limitsApplyToTimeAndActionCount() {
        turn.begin()
        repeat(PhoneService.STEP_BUDGET) { turn.consume(action(revision()), screen) }
        assertThrows(UserNotice::class.java) { turn.consume(action(revision()), screen) }
        turn.begin()
        val last = revision()
        now += PhoneService.TASK_MILLIS + 1
        assertThrows(UserNotice::class.java) { turn.consume(action(last), screen) }
    }

    @Test fun changedSuggestionsRequestANewDecisionWithoutEndingTheTurn() {
        turn.begin()
        val id = revision()
        val updated = screen.copy(items = listOf(screen.items.first().copy(label = "New suggestion")))
        assertTrue(turn.requiresObservation(action(id), updated))
        val next = JSONObject(turn.refresh(updated, turn.epoch)).getInt("revision")
        assertNotEquals(id, next)
        assertTrue(turn.requiresObservation(action(id), updated))
        assertFalse(turn.requiresObservation(action(next), updated))
        val numeric = action(next).put("revision", next.toDouble()).put("target", 0.0)
        assertEquals(Kind.TAP, turn.consume(numeric, updated).kind)
    }

    @Test fun geminiLiveIsTheOnlyPhoneActionExecutorInGeminiModes() {
        assertFalse(shouldRunTranscriptExecutor(Mode.GEMINI_LIVE))
        assertFalse(shouldRunTranscriptExecutor(Mode.DUPLEX))
        assertTrue(shouldRunTranscriptExecutor(Mode.LOCAL))
        assertTrue(shouldRunTranscriptExecutor(Mode.SKYDIVE))
        assertTrue(shouldRunTranscriptExecutor(Mode.COMPAT))
    }

    @Test fun directResultAnswersDuplicatesOnlyForTheSameRecentUtterance() {
        turn.begin()
        val result = """{"completed":true}"""
        turn.finish(result, turn.epoch)
        assertFalse(turn.active)
        assertEquals(result, turn.finishedResult())
        assertThrows(UserNotice::class.java) { turn.consume(action(1), screen) }
        now += 12_001
        assertNull(turn.finishedResult())
        turn.begin()
        turn.finish(result, turn.epoch)
        turn.begin()
        assertNull(turn.finishedResult())
    }

    @Test fun aLateToolCannotReuseAnotherOperationOrANewUtterance() {
        turn.begin()
        turn.finish("verified", turn.epoch, Kind.NOTIFICATIONS)
        assertNull(turn.finishedResult("observe"))
        assertNull(turn.finishedResult("launch"))
        assertEquals("verified", turn.finishedResult("notifications"))
        turn.newSpeech()
        assertNull(turn.finishedResult("notifications"))
    }

    @Test fun imeDetectionOnlyMatchesInputMethodWindow() {
        assertTrue(hasInputMethodWindow(listOf(
            android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION,
            android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
        )))
        assertFalse(hasInputMethodWindow(listOf(
            android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
        )))
        assertFalse(hasInputMethodWindow(emptyList()))
    }

    @Test fun unchangedScrollIsARecognizedBoundaryNotAnActionFailure() {
        val feed = screen.copy(items = screen.items + Item("Feed", false, false, true, "0 10 100 400", "feed"))
        assertTrue(isUnchangedScroll(Step(Kind.DOWN, 1), feed, feed))
        assertTrue(isUnchangedScroll(Step(Kind.UP, 1), feed, feed))
        assertFalse(isUnchangedScroll(Step(Kind.TAP, 0), feed, feed))
        val moved = feed.copy(items = feed.items.map { it.copy(bounds = "0 0 100 300") })
        assertFalse(isUnchangedScroll(Step(Kind.DOWN, 1), feed, moved))
    }

    @Test fun initialScrollUsesLocalGeometryInsteadOfStaleModelIds() {
        val feed = screen.copy(items = screen.items + Item("Feed", false, false, true, "0 10 100 400", "feed"))
        val down = JSONObject().put("action", "down").put("target", 0).put("revision", 100)
        turn.begin(feed.app, feed.window)
        assertNull(turn.initialNavigation(down, feed.copy(window = 7), turn.epoch))
        assertNull(turn.initialNavigation(action(1), feed, turn.epoch))
        assertEquals(Step(Kind.DOWN, 1), turn.initialNavigation(down, feed, turn.epoch))
        assertNull(turn.initialNavigation(down, feed, turn.epoch))
        turn.begin(feed.app, feed.window)
        assertEquals(Step(Kind.SCROLL_TO, text = "footer"), turn.initialNavigation(
            JSONObject().put("action", "scroll_until").put("text", "Footer"), feed, turn.epoch))
        turn.begin(feed.app, feed.window)
        turn.observe(feed, turn.epoch)
        assertNull(turn.initialNavigation(down, feed, turn.epoch))
    }

    @Test fun aWindowBoundFirstNavigationNeverAuthorizesScreenTargetsOrDuplicates() {
        for (kind in listOf(Kind.HOME, Kind.BACK, Kind.RECENTS)) {
            turn.begin(screen.app, screen.window)
            val args = JSONObject().put("action", kind.name.lowercase())
            assertNull(turn.initialNavigation(args, screen.copy(app = "another"), turn.epoch))
            assertNull(turn.initialNavigation(JSONObject(args.toString()).put("sensitive", true), screen, turn.epoch))
            assertNull(turn.initialNavigation(JSONObject().put("action", "type").put("target", 0), screen, turn.epoch))
            assertEquals(Step(kind), turn.initialNavigation(args, screen, turn.epoch))
            assertNull(turn.initialNavigation(args, screen, turn.epoch))
        }
    }

    @Test fun directLaunchInvalidatesThePreviousScreenAndConsumesOneAction() {
        turn.begin()
        val id = revision()
        turn.launched(turn.epoch)
        assertTrue(turn.hasActed)
        assertTrue(turn.requiresObservation(action(id), screen.copy(app = "new.app")))
        assertThrows(IllegalStateException::class.java) { turn.launched(turn.epoch) }
        repeat(PhoneService.STEP_BUDGET - 1) { turn.consume(action(revision()), screen) }
        assertThrows(UserNotice::class.java) { turn.consume(action(revision()), screen) }
    }

    @Test fun recoveringAnObservationAcrossAppsReobservesButCannotLoopForever() {
        turn.begin()
        val id = revision()
        // A multi-app task re-observes the new app instead of failing the whole request.
        assertTrue(turn.requiresObservation(action(id), screen.copy(app = "other")))
        repeat(3) { turn.refresh(screen, turn.epoch) }
        assertThrows(UserNotice::class.java) { turn.refresh(screen, turn.epoch) }
    }
    @Test fun finalActionsAreAtMostOnceAcrossAppsAndProviderInterruptions() {
        val firstApp = Screen("example.notes", 92, listOf(
            Item("Save note", true, false, false, "80 100 300 150", "saveButton", role = "button")
        ))
        val secondApp = Screen("example.mail", 93, listOf(
            Item("Send", true, false, false, "80 100 300 150", "sendButton", role = "button")
        ))
        turn.begin()
        assertTrue(turn.isCommitAction(firstApp, Step(Kind.TAP, 0)))
        assertTrue(turn.allowAction(firstApp, Step(Kind.TAP, 0)))
        assertFalse(turn.allowAction(firstApp, Step(Kind.TYPE, 0, "another note")))
        assertTrue(turn.allowAction(firstApp, Step(Kind.DOWN, 0)))
        turn.end()
        turn.begin()
        assertFalse(turn.allowAction(secondApp, Step(Kind.TAP, 0)))
        turn.newSpeech()
        assertFalse(turn.allowAction(secondApp, Step(Kind.TAP, 0)))
        turn.resetActionGuard()
        assertTrue(turn.allowAction(secondApp, Step(Kind.TAP, 0)))
    }

    @Test fun explicitDeleteMayConfirmOneFreshAppDialogWithoutAskingTheUserAgain() {
        val menu = Screen("example.notes", 1, listOf(
            Item("Удалить", true, false, false, "0 0 100 40", "delete_menu")
        ))
        val dialog = Screen("example.notes", 1, listOf(
            Item("Удалить заметку?", false, false, false, "0 0 200 30", "dialog_title"),
            Item("Отмена", true, false, false, "0 40 90 80", "cancel"),
            Item("Удалить", true, false, false, "100 40 200 80", "delete_confirm")
        ))
        turn.begin()
        assertTrue(turn.allowAction(menu, Step(Kind.TAP, 0)))
        assertTrue(turn.armDeleteConfirmation(menu, Step(Kind.TAP, 0), dialog))
        assertTrue(turn.deleteConfirmationPending(dialog))
        assertTrue(turn.allowAction(dialog, Step(Kind.TAP, 2)))
        assertFalse(turn.deleteConfirmationPending(dialog))
        assertFalse(turn.allowAction(dialog, Step(Kind.TAP, 2)))
        assertFalse(turn.allowAction(dialog, Step(Kind.TYPE, 0, "another note")))
    }

    @Test fun stableTargetRebindsWhenTheSameControlMovesInTheTree() {
        val before = Screen("example.mail", 1, listOf(
            Item("Send", true, false, false, "0 0 80 40", "send_button", role = "button")
        ))
        val after = Screen("example.mail", 1, listOf(
            Item("Toolbar", true, false, false, "0 0 100 40", "toolbar", role = "button"),
            Item("Send", true, false, false, "20 50 100 90", "send_button", role = "button")
        ))
        assertEquals(1, before.rebindStableTarget(after, Step(Kind.TAP, 0)))
    }

    @Test fun consumeRebindsOnlyAUniqueStableTargetAfterUnrelatedNodesMove() {
        val before = Screen("example.mail", 1, listOf(
            Item("Send", true, false, false, "0 0 80 40", "send_button", role = "button")
        ))
        val after = Screen("example.mail", 1, listOf(
            Item("Toolbar", true, false, false, "0 0 100 40", "toolbar", role = "button"),
            Item("Send", true, false, false, "20 50 100 90", "send_button", role = "button")
        ))
        turn.begin()
        val revision = JSONObject(turn.observe(before, turn.epoch)).getInt("revision")
        val args = JSONObject().put("action", "tap").put("target", 0).put("revision", revision)
        assertFalse(turn.requiresObservation(args, after))
        assertEquals(1, turn.consume(args, after).target)
    }

    @Test fun consumeStillRejectsAChangedOrAmbiguousTarget() {
        val before = Screen("example.mail", 1, listOf(
            Item("Send", true, false, false, "0 0 80 40", "send_button", role = "button")
        ))
        val after = Screen("example.mail", 1, listOf(
            Item("Delete", true, false, false, "0 0 80 40", "delete_button", role = "button")
        ))
        turn.begin()
        val revision = JSONObject(turn.observe(before, turn.epoch)).getInt("revision")
        val args = JSONObject().put("action", "tap").put("target", 0).put("revision", revision)
        assertTrue(turn.requiresObservation(args, after))
        assertThrows(UserNotice::class.java) { turn.consume(args, after) }
    }

    @Test fun aNormalListDoesNotArmASecondDeleteTap() {
        val before = Screen("example.notes", 1, listOf(
            Item("Удалить", true, false, false, "0 0 100 40", "delete_menu")
        ))
        val listAfter = Screen("example.notes", 1, listOf(
            Item("Удалить", true, false, false, "0 0 100 40", "delete_row"),
            Item("Заметка 2", false, false, false, "0 50 200 90", "note")
        ))
        turn.begin()
        assertTrue(turn.allowAction(before, Step(Kind.TAP, 0)))
        assertFalse(turn.armDeleteConfirmation(before, Step(Kind.TAP, 0), listAfter))
        assertFalse(turn.allowAction(listAfter, Step(Kind.TAP, 0)))
    }

    @Test fun ordinaryNavigationAndFormTypingAreNotFinalActions() {
        val form = Screen("example.form", 1, listOf(
            Item("Title", true, true, false, "0 0 200 40", "title"),
            Item("Next", true, false, false, "0 50 200 90", "nextButton")
        ))
        turn.begin()
        assertFalse(turn.isCommitAction(form, Step(Kind.TYPE, 0, "My title")))
        assertTrue(turn.allowAction(form, Step(Kind.TYPE, 0, "My title")))
        assertFalse(turn.isCommitAction(form, Step(Kind.TAP, 1)))
        assertTrue(turn.allowAction(form, Step(Kind.TAP, 1)))
    }

    @Test fun addNavigationDoesNotLockBeforeTheCreationFormIsReady() {
        val list = Screen("example.contacts", 1, listOf(
            Item("Add contact", true, false, false, "0 0 200 40", "addContact")
        ))
        val form = Screen("example.contacts", 2, listOf(
            Item("Name", true, true, false, "0 0 200 40", "name"),
            Item("Add", true, false, false, "0 50 200 90", "addButton")
        ))
        turn.begin()
        assertFalse(turn.isCommitAction(list, Step(Kind.TAP, 0)))
        assertTrue(turn.allowAction(list, Step(Kind.TAP, 0)))
        turn.resetActionGuard()
        assertTrue(turn.isCommitAction(form, Step(Kind.TAP, 1)))
    }

    @Test fun ordinaryRussianPhoneCommandsStartANewIndependentRequest() {
        listOf("Да, отправляй.", "Отправляй сообщение", "Закрой страницу", "Закрыть окно", "Нажми кнопку", "Тапни по значку", "Вернись назад")
            .forEach { assertTrue(it, isIndependentPhoneRequest(it)) }
        listOf("Не получилось", "Проверь результат", "Нужно нажать на кнопку")
            .forEach { assertFalse(it, isIndependentPhoneRequest(it)) }
    }

    @Test fun aFreshCloseOrTapCommandCanStartAfterThePriorTurnCommitted() {
        val save = Screen("example.notes", 1, listOf(Item("Save", true, false, false, "0 0 100 40", "save")))
        val send = Screen("example.mail", 2, listOf(Item("Send", true, false, false, "0 0 100 40", "send")))
        turn.begin()
        assertTrue(turn.allowAction(save, Step(Kind.TAP, 0)))
        assertFalse(turn.allowAction(send, Step(Kind.TAP, 0)))
        if (isIndependentPhoneRequest("Закрой страницу")) turn.resetActionGuard()
        assertTrue(turn.allowAction(send, Step(Kind.TAP, 0)))
    }

    @Test fun rowDeleteControlsCanBeIdentifiedWithoutStableCoordinates() {
        val rows = Screen("example.records", 1, listOf(
            Item("27 декабря сахар 38", false, false, false, "10 100 220 140", "row1", row = 0),
            Item("", true, false, false, "280 105 320 135", "", row = 0),
            Item("27 декабря хлеб 20", false, false, false, "10 190 220 230", "row2", row = 1),
            Item("", true, false, false, "280 195 320 225", "", row = 1)
        ))
        assertTrue(rows.isRowDeleteControl(1))
        assertTrue(rows.matchesRequestedRecord(1, "удали сахар 38 за 27 декабря"))
        assertTrue(rows.matchesRequestedRecord(1, "удали все записи за 27-е"))
        assertTrue(rows.isRowDeleteControl(3))
        assertFalse(rows.matchesRequestedRecord(3, "удали сахар 38 за 27 декабря"))
    }

}
