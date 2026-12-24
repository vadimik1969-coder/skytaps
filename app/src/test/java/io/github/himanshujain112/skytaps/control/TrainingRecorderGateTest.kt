package io.github.himanshujain112.skytaps.control

import org.junit.Assert.*
import org.junit.Test

class TrainingRecorderGateTest {
    @Test fun sessionEndClearsAnActiveTrainingRecorder() {
        val gate = TrainingRecorderGate()
        assertTrue(gate.start())
        assertTrue(gate.isActive)

        assertTrue(gate.stop())

        assertFalse(gate.isActive)
        assertFalse(gate.stop())
    }

    @Test fun duplicateStartDoesNotCreateASecondRecording() {
        val gate = TrainingRecorderGate()
        assertTrue(gate.start())
        assertFalse(gate.start())
        assertTrue(gate.stop())
    }
}
