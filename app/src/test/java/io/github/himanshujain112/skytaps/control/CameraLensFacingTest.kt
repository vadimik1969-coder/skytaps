package io.github.himanshujain112.skytaps.control

import org.junit.Assert.*
import org.junit.Test

class CameraLensFacingTest {
    @Test fun selectsOnlyRearCamera() {
        val lenses = mapOf("0" to CameraLensFacing.BACK)
        assertEquals("0", selectCameraId(listOf("1", "0"), CameraLensFacing.BACK) { lenses[it] })
        assertNull(selectCameraId(listOf("1"), CameraLensFacing.BACK) { lenses[it] })
    }

    @Test fun onlyRearLensIsSupported() {
        assertEquals(listOf(CameraLensFacing.BACK), CameraLensFacing.values().toList())
    }
}
