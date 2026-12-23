package io.github.himanshujain112.skytaps.control

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.Display
import androidx.core.graphics.scale
import io.github.himanshujain112.skytaps.chat.UserNotice
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Optional, in-memory images. Nothing is captured until an explicitly enabled voice session connects. */
internal fun PhoneService.frames(includeScreen: Boolean): Flow<String> =
    if (includeScreen || FrameHub.running.value) merge(screenFrames(), CameraHub.frames) else CameraHub.frames

private fun PhoneService.screenFrames(): Flow<String> = flow {
    // Live video (screen-share consent given): forward on-device keyframes as they arrive, newest only.
    if (FrameHub.running.value) {
        var sent: LiveFrame? = null
        var sentAt = 0L
        val gap = 1_000_000_000L / LIVE_SEND_FPS
        while (currentCoroutineContext().isActive && FrameHub.running.value) {
            val frame = FrameHub.latest.value
            val now = System.nanoTime()
            if (frame != null && frame !== sent && now - sentAt >= gap) {
                val allowed = withContext(Dispatchers.Main.immediate) {
                    try {
                        readScreen().allowImage && !visualPlanning && !privateInteraction
                    } catch (_: UserNotice) {
                        false
                    }
                }
                FrameHub.suppressed = !allowed
                if (allowed) {
                    emit(frame.jpeg)
                    sent = frame
                    sentAt = now
                }
            }
            delay(1000L / LIVE_SEND_FPS / 2)
        }
        if (!currentCoroutineContext().isActive) return@flow
    }
    var last: String? = null
    var sentAt = 0L
    while (currentCoroutineContext().isActive) {
        val jpeg = withContext(Dispatchers.Main.immediate) {
            try {
                val before = readScreen()
                if (!before.allowImage || visualPlanning || privateInteraction) return@withContext null
                val shot = capture(before.view.window) ?: return@withContext null
                val encoded = shot.hardwareBuffer.use { withContext(Dispatchers.Default) { shot.encode() } }
                val after = readScreen()
                encoded.takeIf { !privateInteraction && after.allowImage && before.view == after.view }
            } catch (_: UserNotice) {
                null // Locked, private, inaccessible or protected.
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null // A window can disappear during capture or rotation.
            }
        }
        // Re-send an unchanged screen now and then so Gemini always has a current view of it.
        val now = System.nanoTime()
        if (jpeg != null && (jpeg != last || now - sentAt > 8_000_000_000L)) {
            emit(jpeg)
            sentAt = now
        }
        last = jpeg
        delay(1100)
    }
}

/** Images per second forwarded to a realtime model. Capture itself can run faster on device. */
internal const val LIVE_SEND_FPS = 2

internal data class VisualFrame(val jpeg: String, val viewport: Box, val lease: FrameLease? = null)

internal suspend fun PhoneService.visualFrame(screen: Screen): VisualFrame? {
    val before = readScreen()
    if (privateInteraction || !before.allowImage || before.view != screen) return null
    // Prefer a fresh live-video frame: no screenshot rate limit, and never one captured before the last input.
    FrameHub.freshFrame()?.let { live ->
        val after = readScreen()
        if (!privateInteraction && after.allowImage && after.view == screen)
            return VisualFrame(live.jpeg, Box(0, 0, live.screenWidth, live.screenHeight), live.lease)
    }
    val shot = capture(screen.window) ?: return null
    val frame = shot.hardwareBuffer.use { buffer ->
        val viewport = if (Build.VERSION.SDK_INT >= 34) {
            val rect = Rect()
            windows.firstOrNull { it.id == screen.window }?.getBoundsInScreen(rect) ?: return null
            if (rect.width() != buffer.width || rect.height() != buffer.height) return null
            Box(rect.left, rect.top, rect.right, rect.bottom)
        } else Box(0, 0, buffer.width, buffer.height)
        val data = withContext(Dispatchers.Default) { shot.encode() } ?: return null
        VisualFrame(data, viewport)
    }
    val after = readScreen()
    return frame.takeIf { !privateInteraction && after.allowImage && after.view == screen }
}

private suspend fun PhoneService.capture(window: Int): AccessibilityService.ScreenshotResult? =
    suspendCancellableCoroutine { continuation ->
        val listener = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                continuation.resume(result) { _, value, _ -> value.hardwareBuffer.close() }
            }
            override fun onFailure(errorCode: Int) = continuation.resume(null)
        }
        if (Build.VERSION.SDK_INT >= 34) takeScreenshotOfWindow(window, mainExecutor, listener)
        else takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, listener)
    }

private fun AccessibilityService.ScreenshotResult.encode(): String? {
    val hardware = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace) ?: return null
    try {
        val scale = minOf(1f, 900f / maxOf(hardware.width, hardware.height))
        val image = hardware.scale((hardware.width * scale).roundToInt().coerceAtLeast(1),
            (hardware.height * scale).roundToInt().coerceAtLeast(1), true)
        try {
            val out = ByteArrayOutputStream()
            if (!image.compress(Bitmap.CompressFormat.JPEG, 58, out) || out.size() > 440_000) return null
            return Base64.getEncoder().encodeToString(out.toByteArray())
        } finally {
            if (image !== hardware) image.recycle()
        }
    } finally {
        hardware.recycle()
    }
}
