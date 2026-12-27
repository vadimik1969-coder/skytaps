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
    private val firstWord = setOf("hi", "high", "hai", "hey", "хай", "хэй")
    private val secondWord = setOf(
        "bubble", "babble", "babel", "bobble", "buble",
        "бабл", "баббл", "бабель"
    )

    /** Accept common English-model spellings of the Russian-accented phrase «Хай Бабл». */
    fun matches(text: String): Boolean {
        val words = text.lowercase(java.util.Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .trim().split(Regex("\\s+"))
        return words.size == 2 && words[0] in firstWord && words[1] in secondWord
    }

    /** Final and stable partial Vosk results can wake the assistant. */
    fun matchesResult(result: String): Boolean =
        runCatching { matches(JSONObject(result).optString("text")) }.getOrDefault(false)

    /** Partial results are accepted only after the exact two-word phrase stays stable across chunks. */
    fun matchesPartialResult(result: String): Boolean =
        runCatching { matches(JSONObject(result).optString("partial")) }.getOrDefault(false)
}

/** The caller owns microphone lifetime and must release it before starting the live provider. */
internal suspend fun awaitWakePhrase(modelFolder: File, pcm: Flow<ByteArray>) {
    LibVosk.vosk_set_log_level(-2)
    Model(modelFolder.path).use { model ->
        Recognizer(model, SAMPLE_RATE.toFloat()).use { decoder ->
            decoder.setEndpointerDelays(5f, 0.36f, 18f)
            var partialWasExact = false
            pcm.first { block ->
                if (decoder.acceptWaveForm(block, block.size)) {
                    partialWasExact = false
                    WakePhrase.matchesResult(decoder.result)
                } else {
                    val exactPartial = WakePhrase.matchesPartialResult(decoder.partialResult)
                    val confirmed = exactPartial && partialWasExact
                    partialWasExact = exactPartial
                    confirmed
                }
            }
        }
    }
}
