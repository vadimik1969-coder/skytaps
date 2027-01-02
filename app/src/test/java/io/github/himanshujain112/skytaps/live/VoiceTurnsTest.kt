package io.github.himanshujain112.skytaps.live

import org.junit.Assert.*
import org.junit.Test

class VoiceTurnsTest {
    private val turns = VoiceTurns()

    @Test fun partialSpeechCannotStartAnAction() {
        assertTrue(turns.accept("tap Alarm", false) is VoiceTurns.Event.Preview)
        assertEquals(VoiceTurns.Event.Command("tap Alarm"), turns.accept("tap Alarm", true))
    }

    @Test fun duplicateFinalsFromOneUtteranceAreIgnoredUntilSpeechRestarts() {
        assertEquals(VoiceTurns.Event.Command("tap 7"), turns.accept("tap 7", true))
        assertSame(VoiceTurns.Event.Ignore, turns.accept("tap 7", true))
        turns.speechStarted()
        assertEquals(VoiceTurns.Event.Command("tap 7"), turns.accept("tap 7", true))
    }

    @Test fun exitAndInterruptionRemainDistinct() {
        assertSame(VoiceTurns.Event.End, turns.accept("Stop listening.", false))
        assertSame(VoiceTurns.Event.Cancel, turns.accept("STOP!", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.Cancel, turns.accept("Cancel that", true))
        turns.speechStarted()
        assertTrue(turns.accept("Stopwatch", true) is VoiceTurns.Event.Command)
    }

    @Test fun russianInterruptionPhrasesCancelTheCurrentTask() {
        listOf(
            "Остановись", "Останови это", "Прекрати", "Прекрати работу", "Не продолжай",
            "Не делай дальше", "Отмени", "Отбой", "Подожди", "Погоди"
        ).forEach { phrase ->
            turns.speechStarted()
            assertSame("Expected cancellation for: $phrase", VoiceTurns.Event.Cancel, turns.accept(phrase, false))
        }
    }

    @Test fun interruptionDoesNotEndTheVoiceSessionOrStopCameraAction() {
        assertSame(VoiceTurns.Event.Cancel, turns.accept("Остановись", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.CameraStop, turns.accept("Останови камеру", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("Отключись", true))
    }

    @Test fun negatedInterruptionMentionsDoNotCancelTheCurrentTask() {
        assertTrue(turns.accept("Не останавливайся, продолжай", true) is VoiceTurns.Event.Command)
        turns.speechStarted()
        assertTrue(turns.accept("Как остановить загрузку", true) is VoiceTurns.Event.Command)
    }

    @Test fun partialAndFinalInterruptionTranscriptCancelsOnlyOnce() {
        assertSame(VoiceTurns.Event.Cancel, turns.accept("Остановись", false))
        assertSame(VoiceTurns.Event.Ignore, turns.accept("Остановись", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.Cancel, turns.accept("Остановись", true))
    }

    @Test fun interruptionVerbFormsCancelWithoutEndingStandbySession() {
        listOf("Останови выполнение", "Останови задачу", "Прекрати выполнение", "Отмени действие", "Не выполняй дальше")
            .forEach { phrase ->
                turns.speechStarted()
                assertSame("Expected cancellation for: $phrase", VoiceTurns.Event.Cancel, turns.accept(phrase, true))
            }
    }

    @Test fun russianDisconnectCommandsEndTheSession() {
        assertSame(VoiceTurns.Event.End, turns.accept("Отключайся", false))
        assertSame(VoiceTurns.Event.End, turns.accept("SkyTaps, отключайся", true))
        assertSame(VoiceTurns.Event.End, turns.accept("Отключись", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("Заверши сеанс.", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("Останови прослушивание", false))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("Прекрати прослушивание", true))
    }

    @Test fun disconnectCanBeRecognizedBeforeTheFinalTranscript() {
        assertSame(VoiceTurns.Event.End, turns.accept("disconnect", false))
        assertSame(VoiceTurns.Event.End, turns.accept("disconnect", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("отключись", false))
    }

    @Test fun wakeWordPrefixedDisconnectCommandsEndTheSession() {
        assertSame(VoiceTurns.Event.End, turns.accept("SkyTaps, отключись", false))
        assertSame(VoiceTurns.Event.End, turns.accept("SkyTaps отключись", true))
        assertSame(VoiceTurns.Event.End, turns.accept("Скайтапс, отключись", true))
        assertSame(VoiceTurns.Event.End, turns.accept("Скай тапс отключись", true))
        assertSame(VoiceTurns.Event.End, turns.accept("SkyTaps, turn off", true))
    }

    @Test fun fullStopRemainsASeparateMenuAction() {
        assertSame(VoiceTurns.Event.End, turns.accept("Отключись", true))
        turns.speechStarted()
        assertTrue(turns.accept("Полностью отключись", true) is VoiceTurns.Event.Command)
    }

    @Test fun ordinaryRussianConversationIsNotMistakenForDisconnect() {
        assertTrue(turns.accept("Открой приложение Траты", true) is VoiceTurns.Event.Command)
    }

    @Test fun emptyOrOverlongTranscriptsDoNothing() {
        assertSame(VoiceTurns.Event.Ignore, turns.accept("  ", true))
        assertSame(VoiceTurns.Event.Ignore, turns.accept("x".repeat(601), true))
    }
    @Test fun explicitCameraCommandsStaySeparateFromFullDisconnect() {
        assertSame(VoiceTurns.Event.CameraStop, turns.accept("Останови камеру", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.CameraUnsupported, turns.accept("Переключи камеру", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.CameraUnsupported, turns.accept("Включи переднюю камеру", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.CameraRear, turns.accept("Включи заднюю камеру", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("Отключайся", true))
    }

    @Test fun duplicateCameraSwitchFinalsDoNotToggleTwice() {
        assertSame(VoiceTurns.Event.CameraUnsupported, turns.accept("Переключи камеру", true))
        assertSame(VoiceTurns.Event.Ignore, turns.accept("Переключи камеру", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.CameraUnsupported, turns.accept("Переключи камеру", true))
    }

    @Test fun naturalRussianDisconnectPhrasesEndImmediately() {
        assertSame(VoiceTurns.Event.End, turns.accept("Давай пока отключись", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("Ладно, отключись пожалуйста", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("Хорошо, отключайся", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("Ну всё, заверши сеанс", true))
    }

    @Test fun repeatedDisconnectPhrasingEndsOnTheFirstUtterance() {
        assertSame(VoiceTurns.Event.End, turns.accept("Да, отключись.", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("Отключись, ещё раз говорю.", true))
        turns.speechStarted()
        assertSame(VoiceTurns.Event.End, turns.accept("Ну, я же говорю, отключись.", true))
    }

    @Test fun negatedOrUnrelatedDisconnectMentionsDoNotEndTheSession() {
        assertTrue(turns.accept("Не отключайся, открой заметки", true) is VoiceTurns.Event.Command)
        turns.speechStarted()
        assertTrue(turns.accept("Скажи, как отключить Wi-Fi", true) is VoiceTurns.Event.Command)
    }

}
