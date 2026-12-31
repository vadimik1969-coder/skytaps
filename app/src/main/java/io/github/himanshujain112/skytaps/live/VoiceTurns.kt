package io.github.himanshujain112.skytaps.live

/** Only final utterances can start tasks. Stop and cancel remain available during a task. */
internal class VoiceTurns {
    private var commandDispatched = false

    /** A new VAD speech-start marks a genuinely new utterance, not another transcript update. */
    fun speechStarted() { commandDispatched = false }

    sealed interface Event {
        data class Preview(val text: String) : Event
        data class Command(val text: String) : Event
        data object End : Event
        data object CameraStop : Event
        data object CameraSwitch : Event
        data object CameraFront : Event
        data object CameraRear : Event
        data object Cancel : Event
        data object Ignore : Event
    }

    fun accept(raw: String, final: Boolean): Event {
        val text = raw.trim()
        val normalized = text.lowercase().trimEnd('.', '!', '?', ',', '؟', '،', '!')
            .replace('ي', 'ی').replace('ك', 'ک').trim()
        val command = normalized.replace(Regex("[,;:—]+"), " ").replace(Regex("\\s+"), " ").replace(
            Regex("^(?:skytaps|sky\\s*taps|скайтапс|скай\\s*тапс)[,\\s:;—-]+"), ""
        ).trim()
        if (isNaturalEndCommand(command) || command in setOf(
                "stop listening", "end session", "disconnect", "turn off",
                "отключись", "отключайся", "отключай", "отключи", "отключи меня", "заверши сеанс",
                "закончи сеанс", "закончи работу", "прекрати слушать",
                "останови прослушивание", "выключись",
                "گوش نده", "دیگه گوش نده", "جلسه رو تموم کن", "تمومش کن"
            )) return Event.End
        // A plain stop/cancel is a barge-in command: silence the current reply and cancel
        // the current task, but keep the live session open. Disconnect has separate wording.
        if (command in setOf("stop", "stop speaking", "stop talking", "стоп", "хватит",
                "замолчи", "перестань говорить", "прекрати говорить", "останови речь"))
            return Event.Cancel
        if (!final) return Event.Preview(text.take(120))
        if (text.isBlank() || text.length > 600) return Event.Ignore
        when (command) {
            "stop", "stop everything", "stop skytaps",
            "отключись", "выключись", "заверши сеанс", "закончи сеанс",
            "прекрати слушать", "останови прослушивание",
            "بس کن", "بسه", "توقف", "تمام", "تموم" -> return Event.End
            "cancel", "cancel task", "cancel that", "لغو", "لغو کن", "کنسل", "کنسلش کن" -> return Event.Cancel
        }
        if (commandDispatched) return Event.Ignore
        when (command) {
            "останови камеру", "остановить камеру", "выключи камеру", "выключить камеру",
            "закрой камеру", "отключи камеру", "останови трансляцию камеры",
            "прекрати трансляцию камеры" -> {
                commandDispatched = true
                return Event.CameraStop
            }
            "переключи камеру", "сменить камеру", "поменяй камеру", "переключи на другую камеру" -> {
                commandDispatched = true
                return Event.CameraSwitch
            }
            "включи переднюю камеру", "переключи на переднюю камеру", "передняя камера" -> {
                commandDispatched = true
                return Event.CameraFront
            }
            "включи заднюю камеру", "переключи на заднюю камеру", "задняя камера" -> {
                commandDispatched = true
                return Event.CameraRear
            }
        }
        if (commandDispatched) return Event.Ignore
        commandDispatched = true
        return Event.Command(text)
    }
}

/** Accept natural Russian farewell phrasing without treating negated or unrelated mentions as shutdown. */
private fun isNaturalEndCommand(command: String): Boolean {
    val words = command.split(' ').filter { it.isNotBlank() }
    val endings = setOf("отключись", "отключайся", "отключи", "выключись", "заверши", "закончи", "прекрати")
    // Users often repeat or expand a stop request when the first goodbye does not dismiss Nimbus.
    // Treat these conversational words as harmless wrappers around the explicit disconnect verb.
    val fillers = setOf("ну", "ладно", "хорошо", "давай", "пока", "пожалуйста", "теперь", "всё", "все",
        "да", "на", "сегодня", "тогда", "ок", "окей", "хватит", "работу", "сеанс", "слушать",
        "прослушивание", "еще", "ещё", "раз", "говорю", "повторяю", "я", "же", "тебе", "снова")
    if (words.any { it == "не" || it == "нельзя" }) return false
    return words.count { it in endings } == 1 && words.all { it in endings || it in fillers }
}
