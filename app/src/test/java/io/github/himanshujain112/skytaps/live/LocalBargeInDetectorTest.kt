package io.github.himanshujain112.skytaps.live

import org.junit.Assert.*
import org.junit.Test

class LocalBargeInDetectorTest {
    private fun pcm(amplitude: Int, samples: Int = 480): ByteArray {
        val result = ByteArray(samples * 2)
        for (index in 0 until samples) {
            val value = amplitude.toShort().toInt()
            result[index * 2] = value.toByte()
            result[index * 2 + 1] = (value shr 8).toByte()
        }
        return result
    }

    @Test fun quietFramesDoNotTriggerBargeIn() {
        val detector = LocalBargeInDetector()
        repeat(20) { assertFalse(detector.process(pcm(120))) }
        assertFalse(detector.speechActive)
    }

    @Test fun speechOnsetTriggersOnceAndKeepsSegmentActive() {
        val detector = LocalBargeInDetector()
        assertFalse(detector.process(pcm(2_800)))
        assertTrue(detector.process(pcm(2_800)))
        assertTrue(detector.speechActive)
        assertFalse(detector.process(pcm(2_800)))
    }

    @Test fun speechSegmentEndsAfterSustainedSilence() {
        val detector = LocalBargeInDetector()
        detector.process(pcm(2_800))
        assertTrue(detector.process(pcm(2_800)))
        repeat(7) { detector.process(pcm(120)) }
        assertTrue(detector.speechActive)
        detector.process(pcm(120))
        assertFalse(detector.speechActive)
    }

    @Test fun resetClearsTheCurrentSpeechSegment() {
        val detector = LocalBargeInDetector()
        detector.process(pcm(2_800))
        detector.process(pcm(2_800))
        assertTrue(detector.speechActive)
        detector.reset()
        assertFalse(detector.speechActive)
        assertFalse(detector.process(pcm(120)))
    }
}
