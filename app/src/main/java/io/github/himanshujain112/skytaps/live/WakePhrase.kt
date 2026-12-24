package io.github.himanshujain112.skytaps.live

import org.json.JSONArray
import org.json.JSONObject

/** Local wake phrase only; never sends standby audio to a provider. */
internal object WakePhrase {
    val grammar: String = JSONArray(listOf("привет бабл", "[unk]")).toString()

    fun matches(text: String): Boolean {
        val words = text.lowercase(java.util.Locale.ROOT)
            .replace(Regex("[^а-яёa-z0-9 ]"), " ")
            .trim().split(Regex("\\s+"))
        return words == listOf("привет", "бабл")
    }

    /** Only a finalized Vosk result can wake the assistant. */
    fun matchesResult(result: String): Boolean =
        runCatching { matches(JSONObject(result).optString("text")) }.getOrDefault(false)
}
