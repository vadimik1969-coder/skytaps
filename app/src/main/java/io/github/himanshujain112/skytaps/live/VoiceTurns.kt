package io.github.himanshujain112.skytaps.live

/** Only final utterances can start tasks. Stop and cancel remain available during a task. */
internal class VoiceTurns {
    private var commandDispatched = false
    private var cancellationDispatched = false

    /** A new VAD speech-start marks a genuinely new utterance, not another transcript update. */
    fun speechStarted() { commandDispatched = false; cancellationDispatched = false }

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
                "останови прослушивание", "прекрати прослушивание", "выключись",
                "گوش نده", "دیگه گوش نده", "جلسه رو تموم کن", "تمومش کن"
            )) return Event.End
        // Interruption is an intent, not a single magic word. Recognize common
        // Russian/English variants in both partial and final transcripts so the current
        // task is cancelled as soon as the recognizer has enough evidence. Camera-only
        // commands remain separate actions; disconnect is handled above as Event.End.
        if (isInterruptionCommand(command)) {
            if (cancellationDispatched) return Event.Ignore
            cancellationDispatched = true
            return Event.Cancel
        }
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

/** Detect a request to stop the current response/task without ending the voice session. */
private fun isInterruptionCommand(command: String): Boolean {
    if (command.isBlank()) return false
    val cameraCommands = setOf(
        "останови камеру", "остановить камеру", "выключи камеру", "выключить камеру",
        "закрой камеру", "отключи камеру", "останови трансляцию камеры",
        "прекрати трансляцию камеры"
    )
    if (command in cameraCommands) return false
    // Do not interpret negated phrases such as "не останавливайся" as cancellation.
    if (command.startsWith("не ") && !command.startsWith("не делай ") &&
        !command.startsWith("не продолжай ") && !command.startsWith("не выполняй "))
        return false
    val normalized = command.replace(Regex("\\s+"), " ").trim()
    val exact = setOf(
        "stop", "stop speaking", "stop talking", "stop it", "hold on", "wait",
        "cancel", "cancel that", "cancel task",
        "стоп", "хватит", "достаточно", "замолчи", "перестань",
        "перестань говорить", "прекрати", "прекрати говорить", "прекрати это",
        "останови", "остановись", "останови это", "остановись пожалуйста",
        "останови действие", "останови выполнение", "останови задачу",
        "не продолжай", "не делай", "не делай это", "не делай дальше",
        "не выполняй", "не выполняй это", "отмени", "отмени это", "отменяю",
        "отбой", "подожди", "погоди", "погоди секунду", "подожди секунду"
    )
    if (normalized in exact) return true
    return normalized.matches(Regex(
        "^(?:останови(?:сь)?|прекрати|отмени|cancel|stop)(?:\\s+.+)?$"
    )) || normalized.matches(Regex(
        "^не\\s+(?:продолжай|делай|выполняй)(?:\\s+.+)?$"
    ))
}

/** Accept natural Russian farewell phrasing without treating negated or unrelated mentions as shutdown. */
private fun isNaturalEndCommand(command: String): Boolean {
    val words = command.split(' ').filter { it.isNotBlank() }
    val endings = setOf("отключись", "отключайся", "отключи", "выключись", "заверши", "закончи")
    // Users often repeat or expand a stop request when the first goodbye does not dismiss Nimbus.
    // Treat these conversational words as harmless wrappers around the explicit disconnect verb.
    val fillers = setOf("ну", "ладно", "хорошо", "давай", "пока", "пожалуйста", "теперь", "всё", "все",
        "да", "на", "сегодня", "тогда", "ок", "окей", "хватит", "работу", "сеанс", "слушать",
        "прослушивание", "еще", "ещё", "раз", "говорю", "повторяю", "я", "же", "тебе", "снова")
    if (words.any { it == "не" || it == "нельзя" }) return false
    return words.count { it in endings } == 1 && words.all { it in endings || it in fillers }
}
