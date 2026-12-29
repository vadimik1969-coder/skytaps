package io.github.himanshujain112.skytaps.live

import org.json.JSONObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.LibVosk
import java.io.File

/** Local wake phrase only; never sends standby audio to a provider. */
internal object WakePhrase {
    private fun tokens(text: String) = text.lowercase(java.util.Locale.ROOT).replace('ё', 'е')
        .replace(Regex("[^a-zа-я0-9 ]"), " ")
        .trim().split(Regex("\\s+")).filter { it.isNotBlank() }

    fun matches(text: String): Boolean {
        val words = tokens(text)
        return words == listOf("hi", "bubble") ||
            words == listOf("high", "bubble") ||
            words == listOf("хай", "бабл")
    }

    /** Vosk may split a short wake phrase into two finalized utterances separated by silence. */
    internal fun matchesSegments(previous: String, current: String): Boolean {
        if (matches(current)) return true
        val before = tokens(previous).lastOrNull()
        val now = tokens(current)
        return before in setOf("hi", "high", "хай") && now == listOf("bubble") ||
            before == "хай" && now == listOf("бабл")
    }

    /** Keep only a possible first word; unrelated speech cannot accumulate into a wake phrase. */
    internal fun pendingPrefix(text: String): String =
        tokens(text).lastOrNull()?.takeIf { it in setOf("hi", "high", "хай") }.orEmpty()

    /** True only when a hypothesis contains a token that could belong to the configured wake phrase. */
    internal fun isWakeCandidate(text: String): Boolean =
        tokens(text).any { it in setOf("hi", "high", "хай", "bubble", "бабл") }

    /** Only a finalized Vosk result can wake the assistant. */
    fun matchesResult(result: String): Boolean =
        runCatching { matches(JSONObject(result).optString("text")) }.getOrDefault(false)
}

/** The caller owns microphone lifetime and must release it before starting the live provider. */
internal suspend fun awaitWakePhrase(
    modelFolder: File,
    pcm: Flow<ByteArray>,
    onCandidate: (text: String, final: Boolean, matched: Boolean, pendingPrefix: String) -> Unit = { _, _, _, _ -> }
) {
    LibVosk.vosk_set_log_level(-2)
    Model(modelFolder.path).use { model ->
        Recognizer(model, SAMPLE_RATE.toFloat()).use { decoder ->
            decoder.setEndpointerDelays(5f, 0.36f, 18f)
            var pendingPrefix = ""
            var lastPartialCandidate = ""
            pcm.first { block ->
                if (!decoder.acceptWaveForm(block, block.size)) {
                    val partial = runCatching { JSONObject(decoder.partialResult).optString("partial") }
                        .getOrDefault("")
                    if (WakePhrase.isWakeCandidate(partial) && partial != lastPartialCandidate) {
                        lastPartialCandidate = partial
                        onCandidate(partial, false, false, pendingPrefix)
                    } else if (!WakePhrase.isWakeCandidate(partial)) {
                        lastPartialCandidate = ""
                    }
                    false
                } else {
                    val text = runCatching { JSONObject(decoder.result).optString("text") }.getOrDefault("")
                    val matched = WakePhrase.matches(text) || WakePhrase.matchesSegments(pendingPrefix, text)
                    if (WakePhrase.isWakeCandidate(text)) onCandidate(text, true, matched, pendingPrefix)
                    pendingPrefix = if (matched) "" else WakePhrase.pendingPrefix(text)
                    lastPartialCandidate = ""
                    matched
                }
            }
        }
    }
}
