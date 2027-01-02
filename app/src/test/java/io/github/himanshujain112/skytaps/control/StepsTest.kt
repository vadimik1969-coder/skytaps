package io.github.himanshujain112.skytaps.control

import io.github.himanshujain112.skytaps.chat.UserNotice
import org.junit.Assert.*
import org.junit.Test

class StepsTest {
    private val tap = Item("Alarm", true, false, false, "0 20 90 90", "internal-view-id")
    private val screen = Screen("desk.clock", 1, listOf(tap,
        Item("Search", false, true, false, "100 20 200 90", "edit"),
        Item("History", false, false, true, "100 20 300 500", "list")))

    @Test fun localNavigationIsExact() {
        assertEquals(Kind.HOME, localCommand(" Go Home! ")?.kind)
        assertEquals("Clock", localCommand("open Clock")?.text)
        assertEquals("Alarm", localCommand("tap  on Alarm.")?.text)
        assertEquals(Kind.HOME, localCommand("go to the home screen")?.kind)
        assertEquals(Kind.DOWN, localCommand("swipe up")?.kind)
        assertNull(localCommand("go home then look for a recipe"))
        assertNull(localCommand("tap"))
    }

    @Test fun russianCompoundCommandsSplitOnlyAtExplicitActionBoundaries() {
        assertEquals(listOf(Step(Kind.OPEN, text = "Калькулятор"), Step(Kind.TAP, text = "7")),
            localSequence("Открой Калькулятор, затем нажми 7"))
        assertEquals(listOf(Step(Kind.OPEN, text = "Часы"), Step(Kind.TAP, text = "Будильник")),
            localSequence("Запусти Часы и нажми Будильник"))
        assertEquals(listOf(Step(Kind.TAP, text = "Семь"), Step(Kind.TAP, text = "Плюс")),
            localSequence("Нажми Семь, потом нажми Плюс"))
    }

    @Test fun onlyUniqueVisibleControlsAreSelected() {
        val request = localCommand("Tap alarm")!!
        assertEquals(0, localTarget(request, screen)?.target)
        assertNull(localTarget(localCommand("Tap Secret")!!, screen))
        assertThrows(UserNotice::class.java) { localTarget(request, screen.copy(items = listOf(tap, tap))) }
        assertEquals(2, localTarget(localCommand("Scroll down")!!, screen)?.target)
    }

    @Test fun screenIdentityIncludesWindowAppAndGeometry() {
        assertNotEquals(screen, screen.copy(window = 8))
        assertNotEquals(screen, screen.copy(app = "system"))
        assertNotEquals(screen, screen.copy(items = screen.items.toMutableList().also { it[0] = tap.copy(bounds = "5 6 90 90") }))
    }

    @Test fun ordinaryActionsRunAndTheModelCanEscalate() {
        assertEquals(Decision.RUN, decide(decodeStep("""{"action":"launch","text":"Clock"}""", screen), screen))
        assertEquals(Decision.RUN, decide(decodeStep("""{"action":"tap","target":0}""", screen), screen))
        val step = decodeStep("""{"action":"type","target":1,"text":"hello","sensitive":true}""", screen)
        assertEquals(Decision.REVIEW, decide(step, screen, step.sensitive))
        assertEquals(Kind.UP, decodeStep("""{"action":"up","target":2}""", screen).kind)
    }

    @Test fun visualCoordinatesAreAcceptedOnlyWhenCompleteAndNonNegative() {
        val customView = Screen("com.aimp.player", 1, emptyList())
        customView.validate(Step(Kind.TAP, -1, "540 920"))
        customView.validate(Step(Kind.DRAG, -1, "540 1700 540 760"))
        assertThrows(UserNotice::class.java) {
            customView.validate(Step(Kind.TAP, -1, "540"))
        }
        assertThrows(UserNotice::class.java) {
            customView.validate(Step(Kind.TAP, -1, "-1 920"))
        }
        assertThrows(UserNotice::class.java) {
            customView.validate(Step(Kind.DRAG, -1, "540 1700 540"))
        }
    }

    @Test fun rejectsUnsupportedOrMalformedActions() {
        listOf(
            """{"action":"back"}{"action":"home"}""",
            """{"action":"shell"}""", """{"action":"tap","target":20}""",
            """{"action":"tap","target":0.2}""", """{"action":"tap","target":"0"}""",
            """{"action":"type","target":0,"text":"hello"}""", """{"action":"type","target":1,"text":""}""",
            """{"action":"up","target":0}""", """{"action":"open","text":"arbitrary.package"}"""
        ).forEach { input -> assertThrows(UserNotice::class.java) { decodeStep(input, screen) } }
    }

    @Test fun observationsExposeCollectionRowForRelatedRecordControls() {
        val rowScreen = screen.copy(items = listOf(
            tap.copy(row = 3),
            Item("Сахар 85", false, false, false, "0 20 90 90", "description", row = 3),
            Item("Удалить", true, false, false, "90 20 120 90", "delete", row = 3)
        ))
        val controls = rowScreen.observation().getJSONArray("controls")
        assertEquals(3, controls.getJSONObject(0).getInt("row"))
        assertEquals(3, controls.getJSONObject(1).getInt("row"))
        assertEquals(3, controls.getJSONObject(2).getInt("row"))
    }

    @Test fun recordDeleteRequiresTheRequestedDescriptionAndAmountInItsOwnRow() {
        val rows = screen.copy(items = listOf(
            Item("Удалить запись", true, false, false, "0 0 20 20", "delete", row = 1),
            Item("Сахар", false, false, false, "20 0 80 20", "note", row = 1),
            Item("85", false, false, false, "80 0 100 20", "amount", row = 1),
            Item("Удалить запись", true, false, false, "0 30 20 50", "delete2", row = 2),
            Item("Хлеб", false, false, false, "20 30 80 50", "note2", row = 2),
            Item("25", false, false, false, "80 30 100 50", "amount2", row = 2)
        ))
        assertTrue(rows.matchesRequestedRecord(0, "удали трату сахар 85"))
        assertTrue(rows.matchesRequestedRecord(0, "удали расход на сахар за 85 рублей"))
        assertFalse(rows.matchesRequestedRecord(3, "удали трату сахар 85"))
        assertFalse(rows.matchesRequestedRecord(0, "удали эту запись"))
        val selfDescribing = screen.copy(items = listOf(
            Item("Удалить запись: сахар, дата 24, расход 85", true, false, false, "0 0 20 20", "delete")
        ))
        assertTrue(selfDescribing.matchesRequestedRecord(0, "удали сахар 85"))
    }

    @Test fun inferredWebViewRowsExposeDeleteTargetsAndMatchSpokenDates() {
        val webRows = Screen("com.webapp.budget", 1, listOf(
            Item("24 декабря Сахар 38", false, false, false, "10 100 220 140", "row1"),
            Item("", true, false, false, "280 105 320 135", ""),
            Item("24 декабря Сахар 52", false, false, false, "10 190 220 230", "row2"),
            Item("", true, false, false, "280 195 320 225", "")
        ))
        val controls = webRows.observation().getJSONArray("controls")
        assertTrue(controls.getJSONObject(1).getBoolean("deleteControl"))
        assertTrue(controls.getJSONObject(3).getBoolean("deleteControl"))
        assertTrue(controls.getJSONObject(1).getString("rowSummary").contains("Сахар 38"))
        assertTrue(controls.getJSONObject(3).getString("rowSummary").contains("Сахар 52"))
        assertNotEquals(controls.getJSONObject(1).getInt("row"), controls.getJSONObject(3).getInt("row"))

        assertTrue(webRows.matchesRequestedRecord(1, "удали записи сахар за двадцать четвёртое число обе"))
        assertTrue(webRows.matchesRequestedRecord(3, "удали записи сахар за двадцать четвёртое число обе"))
        assertFalse(webRows.matchesRequestedRecord(1, "попробуй вторую удалить"))
        assertTrue(webRows.matchesRequestedRecord(3, "попробуй вторую удалить"))
    }

    @Test fun requestUsesPlanContractAndOmitsLocalIdentifiers() {
        val edit = screen.items[1].copy(fieldValue = "private draft")
        val changed = screen.copy(items = listOf(tap, edit, screen.items[2]))
        assertNotEquals(screen, changed)
        val body = planRequest("Show alarms", changed, listOf("home"))
        assertFalse("private draft" in body.toString())
        assertFalse(body.getBoolean("store"))
        assertTrue(body.getBoolean("stream"))
        assertTrue(body.getJSONArray("input").length() == 1)
        assertFalse(body.has("tools"))
        assertTrue("Alarm" in body.toString())
        assertFalse("internal-view-id" in body.toString())
        assertFalse("0 20 90 90" in body.toString())
    }
}
