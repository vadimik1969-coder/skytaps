package io.github.himanshujain112.skytaps.live

/**
 * Small local VAD used only while Gemini audio is playing.
 *
 * The microphone is already opened with VOICE_COMMUNICATION/AEC for duplex sessions.
 * This detector lets us recognize a user's interruption locally before forwarding the
 * corresponding PCM to Gemini. It does not replace Gemini's recognizer or voice engine.
 */
internal class LocalBargeInDetector(
    private val minimumRms: Int = 550,
    private val minimumPeak: Int = 1_500,
    private val onsetFrames: Int = 2,
    private val releaseFrames: Int = 8
) {
    private var noiseFloor = 180.0
    private var voicedFrames = 0
    private var silentFrames = 0

    var speechActive: Boolean = false
        private set

    /** Returns true exactly once when a new speech segment is detected. */
    fun process(pcm: ByteArray): Boolean {
        if (pcm.size < 2) return false
        var sumSquares = 0.0
        var peak = 0
        var samples = 0
        for (index in 0 until pcm.size - 1 step 2) {
            val sample = ((pcm[index + 1].toInt() shl 8) or (pcm[index].toInt() and 0xff))
                .toShort().toInt()
            val magnitude = kotlin.math.abs(sample)
            peak = maxOf(peak, magnitude)
            sumSquares += sample.toDouble() * sample.toDouble()
            samples++
        }
        if (samples == 0) return false
        val rms = kotlin.math.sqrt(sumSquares / samples).toInt()
        val threshold = maxOf(minimumRms, (noiseFloor * 2.6).toInt())
        val voiced = rms >= threshold && peak >= minimumPeak

        if (!voiced) {
            voicedFrames = 0
            silentFrames++
            if (!speechActive) {
                // Track background noise slowly, bounded so a noisy environment cannot
                // make the detector permanently insensitive.
                noiseFloor = (noiseFloor * 0.96 + rms * 0.04).coerceIn(80.0, 900.0)
            } else if (silentFrames >= releaseFrames) {
                speechActive = false
                silentFrames = 0
            }
            return false
        }

        silentFrames = 0
        voicedFrames++
        if (!speechActive && voicedFrames >= onsetFrames) {
            speechActive = true
            return true
        }
        return false
    }

    fun reset() {
        voicedFrames = 0
        silentFrames = 0
        speechActive = false
    }
}
