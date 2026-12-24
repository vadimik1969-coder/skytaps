package io.github.himanshujain112.skytaps.control

import android.hardware.camera2.CameraCharacteristics

internal enum class CameraLensFacing(val androidValue: Int) {
    BACK(CameraCharacteristics.LENS_FACING_BACK),
    FRONT(CameraCharacteristics.LENS_FACING_FRONT)
}

internal fun selectCameraId(
    cameraIds: List<String>,
    requested: CameraLensFacing,
    lensFacing: (String) -> CameraLensFacing?
): String? = cameraIds.firstOrNull { lensFacing(it) == requested }
