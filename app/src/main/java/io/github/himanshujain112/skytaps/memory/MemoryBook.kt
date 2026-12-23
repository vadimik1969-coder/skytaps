package io.github.himanshujain112.skytaps.memory

import io.github.himanshujain112.skytaps.control.persian
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Long-term memory content. Pure logic so it can be unit tested; [MemoryStore] encrypts it on the phone.
 * Facts are short sentences the user asked to keep. Session summaries are short notes of past sessions.
 */
internal class MemoryBook(private val clock: () -> Long = System::currentTimeMillis) {
    data class Note(val text: String, val time: Long)

    private val facts = mutableListOf<Note>()
    private val sessions = mutableListOf<Note>()
    val size get() = facts.size
    fun facts(): List<Note> = facts.toList()
    fun sessions(): List<Note> = sessions.toList()

    enum class Saved { SAVED, ALREADY_KNOWN }

    /** Throws IllegalArgumentException for blank text or something that looks like a secret. */
    fun remember(text: String): Saved {
        val clean = text.trim().replace(Regex("\\s+"), " ").take(MAX_FACT)
        require(clean.isNotBlank()) { "Nothing to remember." }
        require(!looksSecret(clean)) { "Secrets such as passwords, codes or card numbers are never stored." }
        val key = normalize(clean)
        val existing = facts.indexOfFirst { normalize(it.text) == key }
        if (existing >= 0) {
            facts[existing] = Note(facts[existing].text, clock())
            return Saved.ALREADY_KNOWN
        }
        facts.add(Note(clean, clock()))
        while (facts.size > MAX_FACTS) facts.removeAt(0)
        return Saved.SAVED
    }

    /** Removes every fact that contains the query or all of its words. Returns how many were removed. */
    fun forget(query: String): Int {
        val key = normalize(query)
        if (key.isBlank()) return 0
        val words = tokens(key)
        val before = facts.size
        facts.removeAll { note ->
            val fact = normalize(note.text)
            key in fact || words.isNotEmpty() && tokens(fact).containsAll(words)
        }
        return before - facts.size
    }

    fun clear() {
        facts.clear()
        sessions.clear()
    }

    /** Facts ranked by shared words, newest first on ties. A blank query returns the newest facts. */
    fun recall(query: String, limit: Int = 8): List<String> {
        val words = tokens(normalize(query))
        val ranked = facts.withIndex().map { (index, note) ->
            Triple(note, tokens(normalize(note.text)).count { it in words }, index)
        }
        val chosen = if (words.isEmpty()) ranked else ranked.filter { it.second > 0 }
        return chosen.sortedWith(compareByDescending<Triple<Note, Int, Int>> { it.second }.thenByDescending { it.third })
            .take(limit).map { it.first.text }
    }

    fun addSession(summary: String) {
        val clean = summary.trim().replace(Regex("\\s+"), " ").take(MAX_SESSION)
        if (clean.isBlank() || looksSecret(clean)) return
        sessions.add(Note(clean, clock()))
        while (sessions.size > MAX_SESSIONS) sessions.removeAt(0)
    }

    /** Text appended to the live session's instructions. Newest facts first, bounded in size. */
    fun prompt(maxChars: Int = 4_000): String {
        if (facts.isEmpty() && sessions.isEmpty()) return ""
        val out = StringBuilder()
        if (facts.isNotEmpty()) {
            out.append("Memory (facts saved on this phone, newest first):\n")
            for (note in facts.asReversed()) {
                val line = "- ${note.text}\n"
                if (out.length + line.length > maxChars * 3 / 4) break
                out.append(line)
            }
        }
        if (sessions.isNotEmpty()) {
            out.append("Earlier sessions (newest first):\n")
            val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            for (note in sessions.asReversed()) {
                val line = "- ${format.format(Date(note.time))}: ${note.text}\n"
                if (out.length + line.length > maxChars) break
                out.append(line)
            }
        }
        return out.toString().trimEnd()
    }

    fun toJson(): JSONObject = JSONObject()
        .put("version", 1)
        .put("facts", JSONArray(facts.map { JSONObject().put("text", it.text).put("time", it.time) }))
        .put("sessions", JSONArray(sessions.map { JSONObject().put("text", it.text).put("time", it.time) }))

    companion object {
        const val MAX_FACTS = 200
        const val MAX_FACT = 300
        const val MAX_SESSIONS = 12
        const val MAX_SESSION = 400

        private val secret = Regex(
            "(?i)(?<!\\p{L})(?:pass ?(?:word|code|phrase)|pin|otp|cvv|cvc|seed phrase|api key|secret key|" +
                "رمز|پسورد|کد تایید|کد تأیید|کد امنیتی)(?!\\p{L})"
        )
        private val cardNumber = Regex("(?<!\\d)(?:\\d[ -]?){13,19}(?!\\d)")

        fun looksSecret(text: String): Boolean {
            val words = normalize(text)
            return secret.containsMatchIn(text) || secret.containsMatchIn(words) && text.any(Char::isDigit) ||
                cardNumber.containsMatchIn(text)
        }

        fun normalize(text: String) = persian(text)
        private fun tokens(text: String) = text.split(' ').filter { it.length >= 2 }.toSet()

        fun fromJson(json: JSONObject, clock: () -> Long = System::currentTimeMillis): MemoryBook {
            val book = MemoryBook(clock)
            fun read(key: String, into: MutableList<Note>) {
                val list = json.optJSONArray(key) ?: return
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: continue
                    val text = item.optString("text").takeIf { it.isNotBlank() } ?: continue
                    into.add(Note(text, item.optLong("time")))
                }
            }
            read("facts", book.facts)
            read("sessions", book.sessions)
            return book
        }
    }
}

/** Short-term, in-memory conversation log for the current app process. Never written to disk. */
internal class ShortTermLog(private val clock: () -> Long = System::currentTimeMillis) {
    private data class Line(val user: Boolean, val text: String, val time: Long)
    private val lines = ArrayDeque<Line>()

    @Synchronized fun add(user: Boolean, text: String) {
        val clean = text.trim().take(400)
        if (clean.isBlank()) return
        val last = lines.lastOrNull()
        // Live transcripts grow; replace the same speaker's unfinished line instead of repeating it.
        if (last != null && last.user == user && clock() - last.time < 1_500 && clean.startsWith(last.text)) lines.removeLast()
        lines.addLast(Line(user, clean, clock()))
        while (lines.size > 40) lines.removeFirst()
    }

    @Synchronized fun recent(maxAgeMillis: Long = 30 * 60_000L, max: Int = 20): List<String> {
        val since = clock() - maxAgeMillis
        return lines.filter { it.time >= since }.takeLast(max).map { (if (it.user) "User: " else "Nimbus: ") + it.text }
    }

    /** Recent turns as (user?, text), oldest first, for providers that take a message list. */
    @Synchronized fun turns(maxAgeMillis: Long = 30 * 60_000L, max: Int = 20): List<Pair<Boolean, String>> {
        val since = clock() - maxAgeMillis
        return lines.filter { it.time >= since }.takeLast(max).map { it.user to it.text }
    }

    /** A short summary of what the user asked for, for the long-term session list. */
    @Synchronized fun summary(since: Long, max: Int = 6): String {
        val asked = lines.filter { it.user && it.time >= since }.takeLast(max).joinToString("; ") { it.text.take(80) }
        return if (asked.isBlank()) "" else "User asked: $asked"
    }

    @Synchronized fun clear() = lines.clear()
}
