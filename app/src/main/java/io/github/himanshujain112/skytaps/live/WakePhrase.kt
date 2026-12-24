package io.github.himanshujain112.skytaps.live

import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.LibVosk
import java.io.File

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

/** The caller owns microphone lifetime and must release it before starting the live provider. */
internal suspend fun awaitWakePhrase(modelFolder: File, pcm: Flow<ByteArray>) {
    LibVosk.vosk_set_log_level(-2)
    Model(modelFolder.path).use { model ->
        Recognizer(model, SAMPLE_RATE.toFloat(), WakePhrase.grammar).use { decoder ->
            decoder.setEndpointerDelays(5f, 0.36f, 18f)
            pcm.first { block ->
                decoder.acceptWaveForm(block, block.size) && WakePhrase.matchesResult(decoder.result)
            }
        }
    }
}
