package io.github.himanshujain112.skytaps.control

import org.junit.Assert.*
import org.junit.Test

class CameraLensFacingTest {
    @Test fun selectsRequestedBackOrFrontCamera() {
        val lenses = mapOf("0" to CameraLensFacing.BACK, "1" to CameraLensFacing.FRONT)
        assertEquals("0", selectCameraId(lenses.keys.toList(), CameraLensFacing.BACK) { lenses[it] })
        assertEquals("1", selectCameraId(lenses.keys.toList(), CameraLensFacing.FRONT) { lenses[it] })
    }

    @Test fun doesNotSilentlySubstituteTheWrongCamera() {
        val lenses = mapOf("0" to CameraLensFacing.BACK)
        assertNull(selectCameraId(lenses.keys.toList(), CameraLensFacing.FRONT) { lenses[it] })
    }
}
