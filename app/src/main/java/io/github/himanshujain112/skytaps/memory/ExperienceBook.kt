package io.github.himanshujain112.skytaps.memory

import org.json.JSONArray
import org.json.JSONObject

/**
 * Privacy-safe execution lessons. Only package identity, a coarse task category,
 * action kinds and verification state are persisted; never user-entered text or screen trees.
 */
internal class ExperienceBook(private val clock: () -> Long = System::currentTimeMillis) {
    data class Lesson(
        val app: String,
        val intent: String,
        val actions: List<String>,
        val outcome: String,
        val evidence: String,
        val time: Long
    )

    private val lessons = mutableListOf<Lesson>()

    fun record(app: String, goal: String, actions: List<String>, outcome: String, evidence: String) {
        val safeApp = app.takeIf { it.matches(Regex("[A-Za-z0-9_.]{3,180}")) } ?: "unknown"
        val intent = intentOf(goal)
        val safeActions = actions.map { it.uppercase() }.filter { it in ACTIONS }.takeLast(8)
        val safeOutcome = outcome.takeIf { it in OUTCOMES } ?: "attempted_unverified"
        val safeEvidence = evidence.takeIf { it in EVIDENCE } ?: "none"
        lessons.removeAll { it.app == safeApp && it.intent == intent && it.actions == safeActions }
        lessons.add(Lesson(safeApp, intent, safeActions, safeOutcome, safeEvidence, clock()))
        while (lessons.size > MAX_LESSONS) lessons.removeAt(0)
    }

    fun forget(app: String, goal: String): Int {
        val intent = intentOf(goal)
        val before = lessons.size
        lessons.removeAll { it.app == app && (it.intent == intent || intent == "general") }
        return before - lessons.size
    }

    fun clear() = lessons.clear()

    /** User correction invalidates the newest matching lesson; it is never treated as success. */
    fun rejectLatest(app: String, goal: String): Boolean {
        val intent = intentOf(goal)
        val index = lessons.indexOfLast { it.app == app && (it.intent == intent || intent == "general") }
        if (index < 0) return false
        lessons[index] = lessons[index].copy(outcome = "rejected", evidence = "none", time = clock())
        return true
    }

    fun recall(app: String, goal: String, limit: Int = 4): List<String> {
        val intent = intentOf(goal)
        return lessons.asReversed().filter { it.app == app && it.intent == intent }.take(limit).map {
            "Prior execution lesson for ${it.app} / ${it.intent}: outcome=${it.outcome}; actions=${it.actions.joinToString(" -> ")}; evidence=${it.evidence}. " +
                if (it.outcome == "verified") "Re-observe and revalidate every control before reuse." else
                    "This was not a verified success; do not repeat blindly. Re-observe and choose a different evidence-based approach."
        }
    }

    fun toJson() = JSONObject().put("version", 1).put("lessons", JSONArray(lessons.map {
        JSONObject().put("app", it.app).put("intent", it.intent).put("actions", JSONArray(it.actions))
            .put("outcome", it.outcome).put("evidence", it.evidence).put("time", it.time)
    }))

    companion object {
        const val MAX_LESSONS = 120
        private val ACTIONS = setOf("OPEN", "TAP", "LONG_PRESS", "TYPE", "SEARCH", "UP", "DOWN",
            "SCROLL_TO", "BACK", "HOME", "RECENTS", "CUSTOM_ACTION", "WAIT")
        private val OUTCOMES = setOf("verified", "attempted_unverified", "failed", "rejected", "corrected")
        private val EVIDENCE = setOf("result_verified", "field_verified", "screen_changed_only",
            "action_not_verified", "model_claim_only", "none")

        fun intentOf(goal: String): String {
            val text = goal.lowercase()
            return when {
                // Classify by the requested operation before nouns such as "запись",
                // which can appear in both a search query and a data-entry request.
                listOf("поиск", "найди", "найти", "ищи", "search", "find", "look for").any(text::contains) -> "search"
                listOf("сохран", "добав", "созда", "запис", "save", "add", "create").any(text::contains) -> "data_entry"
                listOf("открой", "запуст", "open", "launch").any(text::contains) -> "launch"
                listOf("прокрут", "листай", "scroll").any(text::contains) -> "scroll"
                listOf("включ", "выключ", "пауза", "play", "pause", "stop").any(text::contains) -> "media"
                else -> "general"
            }
        }

        fun fromJson(json: JSONObject, clock: () -> Long = System::currentTimeMillis): ExperienceBook {
            val book = ExperienceBook(clock)
            val rows = json.optJSONArray("lessons") ?: return book
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val app = row.optString("app")
                val intent = row.optString("intent")
                val outcome = row.optString("outcome")
                val evidence = row.optString("evidence")
                if (!app.matches(Regex("[A-Za-z0-9_.]{3,180}")) ||
                    intent !in setOf("data_entry", "search", "launch", "scroll", "media", "general") ||
                    outcome !in OUTCOMES || evidence !in EVIDENCE) continue
                val actions = row.optJSONArray("actions") ?: JSONArray()
                val safeActions = (0 until actions.length()).mapNotNull { actions.optString(it).takeIf(ACTIONS::contains) }
                book.lessons.add(Lesson(app, intent, safeActions, outcome, evidence, row.optLong("time")))
            }
            while (book.lessons.size > MAX_LESSONS) book.lessons.removeAt(0)
            return book
        }
    }
}
