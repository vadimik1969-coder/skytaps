package io.github.himanshujain112.skytaps.live

import org.json.JSONObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.LibVosk
import java.io.File
import java.util.ArrayDeque
import kotlin.math.sqrt

/** Local wake phrase only; never sends standby audio to a provider. */
internal object WakePhrase {
    private fun tokens(text: String) = text.lowercase(java.util.Locale.ROOT).replace('ё', 'е')
        .replace(Regex("[^a-zа-я0-9 ]"), " ")
        .trim().split(Regex("\\s+")).filter { it.isNotBlank() }

    fun matches(text: String): Boolean {
        val words = tokens(text)
        val first = words.getOrNull(0)
        val second = words.getOrNull(1)
        if (words.size != 2) return false
        val firstWord = first in setOf("hi", "high", "hey", "хай", "хей", "хэй")
        val secondWord = second in setOf("bubble", "бабл", "баббл", "бабел", "бабль", "бабло")
        return firstWord && secondWord
    }

    /** Vosk may split a short wake phrase into two finalized utterances separated by silence. */
    internal fun matchesSegments(previous: String, current: String): Boolean {
        if (matches(current)) return true
        val before = tokens(previous).lastOrNull()
        val now = tokens(current)
        return before in setOf("hi", "high", "hey", "хай", "хей", "хэй") &&
            now.singleOrNull() in setOf("bubble", "бабл", "баббл", "бабел", "бабль", "бабло")
    }

    /** Keep only a possible first word; unrelated speech cannot accumulate into a wake phrase. */
    internal fun pendingPrefix(text: String): String =
        tokens(text).lastOrNull()?.takeIf { it in setOf("hi", "high", "hey", "хай", "хей", "хэй") }.orEmpty()

    /** True only when a hypothesis contains a token that could belong to the configured wake phrase. */
    internal fun isWakeCandidate(text: String): Boolean =
        tokens(text).any { it in setOf("hi", "high", "hey", "хай", "хей", "хэй", "bubble", "бабл", "баббл", "бабел", "бабль", "бабло") }

    /** Only a finalized Vosk result can wake the assistant. */
    fun matchesResult(result: String): Boolean =
        runCatching { matches(JSONObject(result).optString("text")) }.getOrDefault(false)
}

internal data class WakeAudioLevel(val rms: Int, val peak: Int)

/** Bounded adaptive gain for standby only; never modifies audio sent to Gemini. */
internal class WakeAutoGain(
    private val targetRms: Int = 1_800,
    private val maxGain: Double = 4.0
) {
    private var gain = 1.0

    fun process(input: ByteArray, length: Int = input.size): ByteArray {
        val safeLength = length.coerceIn(0, input.size)
        val raw = wakeAudioLevel(input.copyOf(safeLength))
        val desired = if (raw.rms < 30) 1.0 else minOf(
            maxGain,
            targetRms.toDouble() / raw.rms.coerceAtLeast(1),
            if (raw.peak == 0) maxGain else 28_000.0 / raw.peak
        ).coerceIn(0.5, maxGain)
        if (desired < gain) gain = desired
        else gain += (desired - gain) * 0.45
        val output = ByteArray(safeLength)
        for (i in 0 until safeLength - 1 step 2) {
            val sample = ((input[i + 1].toInt() shl 8) or (input[i].toInt() and 0xff)).toShort().toInt()
            val amplified = (sample * gain).toInt().coerceIn(-32768, 32767)
            output[i] = amplified.toByte()
            output[i + 1] = (amplified shr 8).toByte()
        }
        return output
    }

    internal fun currentGain(): Double = gain
}

internal fun wakeAudioLevel(pcm: ByteArray): WakeAudioLevel {
    var sumSquares = 0.0
    var peak = 0
    var samples = 0
    for (i in 0 until pcm.size - 1 step 2) {
        val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toInt()
        val magnitude = kotlin.math.abs(sample)
        peak = maxOf(peak, magnitude)
        sumSquares += sample.toDouble() * sample.toDouble()
        samples++
    }
    return WakeAudioLevel(
        if (samples == 0) 0 else sqrt(sumSquares / samples).toInt(),
        peak
    )
}

/** Rolling 500 ms PCM history, replayed when speech energy first crosses the low wake threshold. */
internal class WakePreRoll(private val maxBytes: Int = SAMPLE_RATE) {
    private val frames = ArrayDeque<ByteArray>()
    private var byteCount = 0

    fun add(pcm: ByteArray) {
        if (pcm.isEmpty() || maxBytes <= 0) return
        val copy = if (pcm.size > maxBytes) pcm.copyOfRange(pcm.size - maxBytes, pcm.size) else pcm.copyOf()
        frames.addLast(copy)
        byteCount += copy.size
        while (byteCount > maxBytes && frames.isNotEmpty()) {
            val first = frames.removeFirst()
            val excess = byteCount - maxBytes
            val trim = minOf(first.size, ((excess + 1) / 2) * 2)
            if (trim < first.size) {
                frames.addFirst(first.copyOfRange(trim, first.size))
            }
            byteCount -= trim
        }
    }

    fun snapshot(): List<ByteArray> = frames.map { it.copyOf() }
    fun sizeBytes(): Int = byteCount
    fun clear() {
        frames.clear()
        byteCount = 0
    }
}

/** The caller owns microphone lifetime and must release it before starting the live provider. */
internal suspend fun awaitWakePhrase(
    modelFolder: File,
    pcm: Flow<ByteArray>,
    onReady: () -> Unit = {},
    onCandidate: (text: String, final: Boolean, matched: Boolean, pendingPrefix: String) -> Unit = { _, _, _, _ -> },
    onMiss: (rms: Int, peak: Int, pendingPrefix: String) -> Unit = { _, _, _ -> }
) {
    LibVosk.vosk_set_log_level(-2)
    Model(modelFolder.path).use { model ->
        Recognizer(model, SAMPLE_RATE.toFloat()).use { decoder ->
            onReady()
            // A slightly longer end silence keeps the two-word phrase in one utterance more often.
            decoder.setEndpointerDelays(5f, 0.65f, 18f)
            val preRoll = WakePreRoll()
            var speechActive = false
            var pendingPrefix = ""
            var lastPartialCandidate = ""
            var segmentSquares = 0.0
            var segmentSamples = 0
            var segmentPeak = 0

            fun resetSegmentStats() {
                segmentSquares = 0.0
                segmentSamples = 0
                segmentPeak = 0
            }

            fun addSegmentStats(frame: ByteArray) {
                for (i in 0 until frame.size - 1 step 2) {
                    val sample = ((frame[i + 1].toInt() shl 8) or (frame[i].toInt() and 0xff)).toShort().toInt()
                    segmentPeak = maxOf(segmentPeak, kotlin.math.abs(sample))
                    segmentSquares += sample.toDouble() * sample.toDouble()
                    segmentSamples++
                }
            }

            fun segmentRms(): Int =
                if (segmentSamples == 0) 0 else sqrt(segmentSquares / segmentSamples).toInt()

            fun acceptFrame(frame: ByteArray): Boolean {
                if (!decoder.acceptWaveForm(frame, frame.size)) {
                    val partial = runCatching { JSONObject(decoder.partialResult).optString("partial") }
                        .getOrDefault("")
                    if (WakePhrase.isWakeCandidate(partial) && partial != lastPartialCandidate) {
                        lastPartialCandidate = partial
                        onCandidate(partial, false, false, pendingPrefix)
                    } else if (!WakePhrase.isWakeCandidate(partial)) {
                        lastPartialCandidate = ""
                    }
                    return false
                }

                val text = runCatching { JSONObject(decoder.result).optString("text") }.getOrDefault("")
                val matched = WakePhrase.matches(text) || WakePhrase.matchesSegments(pendingPrefix, text)
                if (WakePhrase.isWakeCandidate(text)) onCandidate(text, true, matched, pendingPrefix)
                val nextPrefix = if (matched) "" else WakePhrase.pendingPrefix(text)
                if (!matched) onMiss(segmentRms(), segmentPeak, nextPrefix)
                pendingPrefix = nextPrefix
                lastPartialCandidate = ""
                speechActive = false
                resetSegmentStats()
                preRoll.clear()
                decoder.reset()
                return matched
            }

            pcm.first { block ->
                val level = wakeAudioLevel(block)
                preRoll.add(block)

                if (!speechActive) {
                    // Deliberately low threshold: Vosk still decides whether the audio is speech.
                    if (level.rms < WAKE_START_RMS || level.peak < WAKE_START_PEAK) {
                        false
                    } else {
                        speechActive = true
                        resetSegmentStats()
                        decoder.reset()
                        // Replay the preceding 500 ms, including the current block, so the
                        // first phoneme is not lost when energy crosses the start threshold late.
                        val history = preRoll.snapshot()
                        var matched = false
                        for (frame in history) {
                            if (!speechActive) {
                                val historyLevel = wakeAudioLevel(frame)
                                if (historyLevel.rms >= WAKE_START_RMS && historyLevel.peak >= WAKE_START_PEAK) {
                                    speechActive = true
                                    resetSegmentStats()
                                    decoder.reset()
                                }
                            }
                            if (speechActive) {
                                addSegmentStats(frame)
                                if (acceptFrame(frame)) {
                                    matched = true
                                    break
                                }
                            }
                        }
                        matched
                    }
                } else {
                    addSegmentStats(block)
                    acceptFrame(block)
                }
            }
        }
    }
}

private const val WAKE_START_RMS = 110
private const val WAKE_START_PEAK = 180
