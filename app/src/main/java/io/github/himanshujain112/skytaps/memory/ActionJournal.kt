package io.github.himanshujain112.skytaps.memory

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Persistent at-most-once journal for final UI actions.
 * Only hashes of intent, target selector and screen structure are stored.
 * No transcript, field value, visible label, screenshot or coordinate is persisted.
 */
internal class ActionJournal(private val clock: () -> Long = System::currentTimeMillis) {
    data class Entry(
        val id: String, val intentHash: String, val app: String, val appVersion: String,
        val action: String, val targetHash: String, val screenHash: String,
        val state: String, val time: Long
    )

    private val entries = mutableListOf<Entry>()

    /** Persist DISPATCHED before the caller sends the accessibility event. */
    fun reserve(
        spokenIntent: String, app: String, appVersion: String, action: String,
        targetSelector: String, screenStructure: String
    ): String? {
        val intentHash = digest(normalize(spokenIntent))
        if (intentHash == digest("")) return null
        val safeApp = app.takeIf { it.matches(Regex("[A-Za-z0-9_.]{3,180}")) } ?: return null
        val safeAction = action.uppercase().takeIf { it in ACTIONS } ?: return null
        if (entries.lastOrNull { it.intentHash == intentHash && it.state in UNRESOLVED } != null) return null

        val time = clock()
        val targetHash = digest(targetSelector)
        val screenHash = digest(screenStructure)
        val id = digest(intentHash + "|" + safeApp + "|" + safeAction + "|" + targetHash + "|" + time + "|" + entries.size)
        entries.add(Entry(id, intentHash, safeApp,
            appVersion.take(80).filterNot { it.isISOControl() }, safeAction,
            targetHash, screenHash, "DISPATCHED", time))
        while (entries.size > MAX_ENTRIES) entries.removeAt(0)
        return id
    }

    /** A delete menu click only opened a confirmation dialog; it is not the final deletion. */
    fun markPendingConfirmation(id: String): Boolean {
        val index = entries.indexOfLast { it.id == id }
        if (index < 0 || entries[index].state !in setOf("DISPATCHED", "UNCERTAIN")) return false
        entries[index] = entries[index].copy(state = "PENDING_CONFIRMATION", time = clock())
        return true
    }

    /** Called only after the UI call returned and a fresh screen was captured. */
    fun markUncertain(id: String): Boolean {
        val index = entries.indexOfLast { it.id == id }
        if (index < 0 || entries[index].state != "DISPATCHED") return false
        entries[index] = entries[index].copy(state = "UNCERTAIN", time = clock())
        return true
    }

    /** Only positive, controller-checked evidence releases the duplicate guard. */
    fun resolve(id: String, verified: Boolean): Boolean {
        if (!verified) return false
        val index = entries.indexOfLast { it.id == id }
        if (index < 0 || entries[index].state !in UNRESOLVED) return false
        entries[index] = entries[index].copy(state = "VERIFIED", time = clock())
        return true
    }

    /** A clear user confirmation can verify the most recent unresolved action in that app. */
    fun confirmLatest(app: String, maxAgeMillis: Long = 10 * 60 * 1000L): Boolean {
        val index = entries.indexOfLast { it.app == app && it.state in UNRESOLVED }
        if (index < 0 || clock() - entries[index].time > maxAgeMillis) return false
        entries[index] = entries[index].copy(state = "VERIFIED", time = clock())
        return true
    }

    /** Release only when the caller knows dispatch never occurred. */
    fun markFailedBeforeDispatch(id: String): Boolean {
        val index = entries.indexOfLast { it.id == id }
        if (index < 0 || entries[index].state != "DISPATCHED") return false
        entries[index] = entries[index].copy(state = "FAILED", time = clock())
        return true
    }

    fun latest(): Entry? = entries.lastOrNull()

    fun toJson(): JSONObject = JSONObject().put("version", 1).put("entries", JSONArray(entries.map {
        JSONObject().put("id", it.id).put("intentHash", it.intentHash).put("app", it.app)
            .put("appVersion", it.appVersion).put("action", it.action).put("targetHash", it.targetHash)
            .put("screenHash", it.screenHash).put("state", it.state).put("time", it.time)
    }))

    companion object {
        const val MAX_ENTRIES = 80
        private val ACTIONS = setOf("TAP", "CUSTOM_ACTION")
        private val UNRESOLVED = setOf("DISPATCHED", "UNCERTAIN")

        private fun normalize(value: String): String = value.lowercase().replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim().replace(Regex("\\s+"), " ")

        private fun digest(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun fromJson(json: JSONObject, clock: () -> Long = System::currentTimeMillis): ActionJournal {
            val journal = ActionJournal(clock)
            val rows = json.optJSONArray("entries") ?: return journal
            for (i in 0 until minOf(rows.length(), MAX_ENTRIES)) {
                val row = rows.optJSONObject(i) ?: continue
                val id = row.optString("id")
                val intentHash = row.optString("intentHash")
                val app = row.optString("app")
                val appVersion = row.optString("appVersion").take(80)
                val action = row.optString("action")
                val targetHash = row.optString("targetHash")
                val screenHash = row.optString("screenHash")
                val state = row.optString("state")
                if (!isHash(id) || !isHash(intentHash) || !isHash(targetHash) || !isHash(screenHash) ||
                    !app.matches(Regex("[A-Za-z0-9_.]{3,180}")) || action !in ACTIONS ||
                    state !in setOf("DISPATCHED", "UNCERTAIN", "PENDING_CONFIRMATION", "VERIFIED", "FAILED")) continue
                journal.entries.add(Entry(id, intentHash, app, appVersion, action, targetHash,
                    screenHash, state, row.optLong("time")))
            }
            return journal
        }

        private fun isHash(value: String) = value.matches(Regex("[a-f0-9]{64}"))
    }
}
