package io.github.himanshujain112.skytaps.control

import io.github.himanshujain112.skytaps.live.VoiceTurns
import org.junit.Assert.*
import org.junit.Test

class LanguageAndApprovalTest {
    @Test fun persianCommandsAreActionsLikeEnglish() {
        for (command in listOf("اینستاگرام رو باز کن", "برو صفحه اصلی", "این ویجت رو پاک کن", "صدا رو کم کن",
            "به علی پیام بده سلام", "يه عکس بگیر", "پایین اسکرول کن"))
            assertTrue(command, isActionRequest(command))
        assertTrue(isActionRequest("open clock"))
        for (question in listOf("ساعت چنده؟", "چی روی صفحه هست", "سلام", "What can I do here?"))
            assertFalse(question, isActionRequest(question))
        // Another non-Latin language without known verbs still counts as a request unless it is a question.
        assertTrue(isActionRequest("откройте часы пожалуйста"))
    }

    @Test fun spokenApprovalsInEnglishAndPersian() {
        for (yes in listOf("yes", "Yes, please.", "ok", "بله", "آره", "باشه", "آره انجام بده", "sí"))
            assertTrue(yes, isAffirmative(yes))
        for (no in listOf("no", "نه", "لغو کن", "don't", "cancel"))
            assertTrue(no, isNegative(no))
        for (other in listOf("yes and then open maps", "open the bank app", "نه بله", "بله ولی اول واتساپ رو باز کن"))
            assertFalse(other, isAffirmative(other))
    }

    @Test fun naturalRussianSendApprovalWithFillersIsRecognized() {
        assertTrue(isAffirmative("Ну, пусть будет это, ладно, отправляй."))
        assertTrue(isAffirmative("Да, давай отправляй сообщение."))
        assertFalse(isAffirmative("Ну, пусть будет это, ладно, не отправляй."))
    }

    @Test fun miuiNotesCombinedCreateControlDefaultsToTextNote() {
        val label = "Нажмите, чтобы создать текстовую заметку. Нажмите и удерживайте, чтобы создать голосовую заметку."
        val screen = Screen("com.miui.notes", 1, listOf(
            Item(label, true, false, false, "0 0 100 100", "create_note", longClickable = true)
        ))
        assertEquals(Kind.TAP, preferTextNoteTap(screen, Step(Kind.LONG_PRESS, 0), "Создай новую заметку").kind)
        assertEquals(Kind.LONG_PRESS, preferTextNoteTap(screen, Step(Kind.LONG_PRESS, 0), "Создай голосовую заметку").kind)
    }

    @Test fun viberVoiceMessageButtonIsRejectedForTextMessageIntent() {
        val screen = Screen("com.viber.voip", 1, listOf(
            Item("Голосовое сообщение", true, false, false, "0 0 100 100", "voice_message")
        ))
        assertTrue(isViberVoiceMessageMismatch(screen, Step(Kind.TAP, 0), "Напиши сообщение Бабл опять тормозит"))
        assertFalse(isViberVoiceMessageMismatch(screen, Step(Kind.TAP, 0), "Отправь голосовое сообщение"))
    }

    @Test fun persianStopAndCancelWords() {
        val turns = VoiceTurns()
        assertEquals(VoiceTurns.Event.End, turns.accept("بس کن", true))
        assertEquals(VoiceTurns.Event.Cancel, turns.accept("لغو", true))
    }

    @Test fun persianSpeechCanLaunchAnAppTheModelTranslated() {
        val instagram = AppName("Instagram", "com.instagram.android")
        assertTrue(instagram.mentionedIn("اینستاگرامو باز کن"))
        assertTrue(instagram.mentionedIn("open instagram"))
        assertFalse(instagram.mentionedIn("open maps"))
        assertEquals(instagram, resolveApp("اینستاگرام", listOf(instagram), true))
    }

    @Test fun dragAndCustomActionsAreDecodedAgainstTheObservedScreen() {
        val widget = Item("Clock widget", false, false, false, "0 100 200 300", "w", actions = listOf("Remove"))
        val remove = Item("Remove", false, false, false, "300 0 500 80", "drop")
        val screen = Screen("launcher", 1, listOf(widget, remove))
        val drag = decodeStep("""{"action":"drag","target":0,"destination":1}""", screen)
        assertEquals(Kind.DRAG, drag.kind)
        assertEquals(listOf(100, 200, 400, 40), drag.points())
        val custom = decodeStep("""{"action":"custom_action","target":0,"text":"Remove"}""", screen)
        assertEquals(Step(Kind.CUSTOM_ACTION, 0, "Remove"), custom)
        assertThrows(Exception::class.java) { decodeStep("""{"action":"custom_action","target":0,"text":"Explode"}""", screen) }
        assertThrows(Exception::class.java) { decodeStep("""{"action":"drag","target":0,"destination":0}""", screen) }
        assertEquals(Kind.LONG_PRESS, decodeStep("""{"action":"long_press","target":0}""", screen).kind)
    }
}
