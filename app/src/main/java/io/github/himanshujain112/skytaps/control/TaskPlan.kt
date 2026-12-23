package io.github.himanshujain112.skytaps.control

import io.github.himanshujain112.skytaps.chat.UserNotice

/**
 * Goal-level state for one long spoken request. It keeps the whole task, its ordered parts, the steps taken
 * and their outcomes across app switches, so a multi-app request is not reset when the foreground app changes.
 * Parsing is generic: it only splits at explicit sequencing words and recognises three shapes of part —
 * opening an app, watching the screen until a described moment, and anything else (left to visual planning).
 */
internal class TaskPlan(val goal: String, val parts: List<Part>, private val maxSteps: Int = PhoneService.STEP_BUDGET) {
    enum class Kind { LAUNCH, VISUAL, WATCH, REPORT }

    /** For WATCH, [target] is the described moment and [action] what to do then (for example "pause"). */
    data class Part(val kind: Kind, val text: String, val target: String = "", val action: String = "")

    private val outcomes = mutableListOf<String>()
    /** Every verified step of the whole task, shared by every part and app. */
    val history = mutableListOf<String>()
    var index = 0
        private set
    var steps = 0
        private set
    val current: Part? get() = parts.getOrNull(index)
    val finished get() = index >= parts.size
    val remainingSteps get() = (maxSteps - steps).coerceAtLeast(0)

    /** Count one phone action against the task's budget. */
    fun spend(description: String) {
        if (steps >= maxSteps) throw UserNotice("I stopped after $maxSteps steps.")
        steps++
        history.add(description.take(120))
        while (history.size > 40) history.removeAt(0)
    }

    fun complete(outcome: String) {
        if (finished) return
        outcome.trim().takeIf { it.isNotEmpty() }?.let { outcomes.add(it.take(100)) }
        index++
    }

    /** Context for the visual planner: the whole request and where we are in it. */
    fun context(): String = buildString {
        append("Whole request: ").append(goal.take(600))
        if (parts.size > 1) {
            append("\nPart ${index + 1} of ${parts.size}. Done so far: ")
            append(if (outcomes.isEmpty()) "nothing yet" else outcomes.joinToString("; "))
        }
    }

    /** One short sentence for the spoken report. */
    fun summary(): String {
        val done = outcomes.filter { it.isNotBlank() }
        if (done.isEmpty()) return "Done."
        return ("Done: " + done.joinToString("; ")).take(240).trimEnd(';', ' ') + "."
    }

    companion object {
        // Explicit sequencing only. A comma alone is not split, so dictated text and descriptions stay intact.
        private val sequence = Regex(
            "(?i)(?:[,;.]?\\s+(?:and\\s+)?then\\s+|[.;]\\s+|[،,]?\\s*(?<!\\p{L})(?:و\\s+)?(?:بعدش|بعد\\s+از\\s+اون|بعد|سپس)\\s+)"
        )
        private val launch = Regex(
            "(?i)^(?:(?:please|now)\\s+)?(?:open|launch|start|go\\s+to|switch\\s+to)\\s+(?:the\\s+)?([^,.;]{1,40}?)(?:\\s+app)?\\s*(?:[,،]\\s*(?:and\\s+)?(.*))?$"
        )
        private val persianLaunch = Regex("^(?:برو\\s+(?:تو|به)\\s+)?([^،,]{1,40}?)\\s*(?:رو|را|و)?\\s*باز\\s*کن\\s*(?:[،,]\\s*(.*))?$")
        // "... pause (it) at the scene where X", "stop when X appears", "take a screenshot once you see X".
        private val watch = Regex(
            "(?i)^(.*?)[,،]?\\s*(?:and\\s+)?(pause|stop|mute|take\\s+a\\s+screenshot|tap|click)\\s+(?:it\\s+|the\\s+video\\s+|playback\\s+)?" +
                "(?:at|when|once|as\\s+soon\\s+as|right\\s+when)\\s+(?:the\\s+(?:scene|moment|part|point)\\s+(?:where|when)\\s+|you\\s+see\\s+)?(.+)$"
        )
        private val persianWatch = Regex(
            "^(.*?)[،,]?\\s*(?:وقتی|هر\\s+وقت|همین\\s+که|جایی\\s+که)\\s+(.+?)\\s*(?:،|,)?\\s*" +
                "(نگهش\\s+دار|نگه\\s+دار|متوقفش\\s+کن|متوقف\\s+کن|استپ\\s+کن|استاپ\\s+کن|پاز\\s+کن|اسکرین\\s*شات\\s+بگیر)$"
        )
        private val report = Regex("(?i)^(?:and\\s+)?(?:tell|let)\\s+me(?:\\s+know)?(?:\\s+.*)?$|^(?:به\\s*من|بهم)\\s+(?:بگو|خبر\\s+بده).*$")

        fun parse(goal: String): TaskPlan {
            val clean = goal.trim().replace(Regex("\\s+"), " ")
            val parts = mutableListOf<Part>()
            for (raw in clean.split(sequence)) {
                val segment = raw.trim().trim(',', '،', '.', ';', ' ')
                if (segment.isNotEmpty()) parts += parseSegment(segment)
            }
            return TaskPlan(clean, parts.ifEmpty { listOf(Part(Kind.VISUAL, clean)) })
        }

        private fun parseSegment(segment: String): List<Part> {
            if (report.matches(segment)) return listOf(Part(Kind.REPORT, segment))
            val opened = launch.matchEntire(segment) ?: persianLaunch.matchEntire(segment)
            if (opened != null) {
                val app = opened.groupValues[1].trim()
                val rest = opened.groupValues.getOrNull(2).orEmpty().trim()
                // "open the last video …" names content, not an app: leave it to visual planning.
                if (app.isNotEmpty() && app.split(' ').size <= 3 && !app.startsWith("the ", true) &&
                    canonical(app).split(' ').none { it in contentWords })
                    return listOf(Part(Kind.LAUNCH, segment, app)) + if (rest.isEmpty()) emptyList() else parseSegment(rest)
            }
            val watched = watch.matchEntire(segment)
            if (watched != null) {
                val before = watched.groupValues[1].trim().trim(',', '،', ' ')
                val action = watched.groupValues[2].lowercase().replace(Regex("\\s+"), " ")
                val moment = watched.groupValues[3].trim().trimEnd('.', '!')
                return (if (before.isEmpty()) emptyList() else listOf(Part(Kind.VISUAL, before))) +
                    Part(Kind.WATCH, segment, moment, action)
            }
            val persian = persianWatch.matchEntire(segment)
            if (persian != null) {
                val before = persian.groupValues[1].trim().trim(',', '،', ' ')
                val verb = persian.groupValues[3]
                val action = if ("اسکرین" in verb) "take a screenshot" else "pause"
                return (if (before.isEmpty()) emptyList() else listOf(Part(Kind.VISUAL, before))) +
                    Part(Kind.WATCH, segment, persian.groupValues[2].trim(), action)
            }
            return listOf(Part(Kind.VISUAL, segment))
        }

        private val contentWords = setOf("video", "photo", "picture", "chat", "message", "song", "story", "post",
            "link", "result", "file", "last", "first", "latest", "recent", "my")
    }
}
