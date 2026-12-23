package io.github.himanshujain112.skytaps.control

import kotlin.math.abs

/**
 * On-device keyframe selection for the live screen stream. Pure logic so it can be unit tested.
 *
 * Every captured frame is reduced to a tiny grayscale grid (its [signature]). A frame becomes a keyframe
 * when enough of the grid changed since the last keyframe, or when [heartbeatNanos] passed so the model
 * always has a recent view of a still screen. Only keyframes are JPEG-encoded and sent, which keeps the
 * device responsive at up to 30 captured frames per second.
 */
internal class Keyframes(
    /** Fraction of grid cells that must change, 0..1. */
    private val minChange: Double = 0.015,
    /** How much one cell's brightness must move (0..255) to count as changed. */
    private val cellThreshold: Int = 12,
    private val heartbeatNanos: Long = 4_000_000_000L
) {
    private var last: ByteArray? = null
    private var lastTime = Long.MIN_VALUE
    var lastChange = 0.0
        private set

    /** Fraction of cells that differ between two signatures of the same size. */
    fun change(a: ByteArray, b: ByteArray): Double {
        require(a.size == b.size && a.isNotEmpty())
        var changed = 0
        for (i in a.indices) if (abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)) > cellThreshold) changed++
        return changed.toDouble() / a.size
    }

    /** True when this frame should be kept and sent. */
    fun accept(signature: ByteArray, timeNanos: Long): Boolean {
        val previous = last
        val delta = if (previous == null || previous.size != signature.size) 1.0 else change(previous, signature)
        val due = lastTime == Long.MIN_VALUE || timeNanos - lastTime >= heartbeatNanos
        if (delta < minChange && !due) return false
        last = signature.copyOf()
        lastTime = timeNanos
        lastChange = delta
        return true
    }

    fun reset() {
        last = null
        lastTime = Long.MIN_VALUE
    }

    companion object {
        const val GRID_W = 24
        const val GRID_H = 48

        /**
         * Builds the grid from RGBA_8888 pixels without allocating a bitmap. [rowStride] and [pixelStride]
         * are in bytes, as reported by an ImageReader plane.
         */
        fun signature(pixels: (Int) -> Int, width: Int, height: Int, rowStride: Int, pixelStride: Int): ByteArray {
            val out = ByteArray(GRID_W * GRID_H)
            for (gy in 0 until GRID_H) {
                val y = ((gy + 0.5) * height / GRID_H).toInt().coerceIn(0, height - 1)
                for (gx in 0 until GRID_W) {
                    val x = ((gx + 0.5) * width / GRID_W).toInt().coerceIn(0, width - 1)
                    val o = y * rowStride + x * pixelStride
                    val r = pixels(o) and 0xFF
                    val g = pixels(o + 1) and 0xFF
                    val b = pixels(o + 2) and 0xFF
                    out[gy * GRID_W + gx] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
                }
            }
            return out
        }
    }
}

/** Frame rate bound for capture: 1..30 fps. */
internal fun captureIntervalNanos(fps: Int): Long = 1_000_000_000L / fps.coerceIn(1, 30)

/**
 * Stale-frame protection adapted from Joyride's input epoch and picture leases: a frame is only valid for
 * planning when no input (ours or the user's) happened after it was captured, and the screen had a moment
 * to settle after the last input.
 */
internal data class FrameLease(val epoch: Long, val capturedNanos: Long)

internal fun isFresh(lease: FrameLease, currentEpoch: Long, lastInputNanos: Long, nowNanos: Long,
                     settleNanos: Long = 250_000_000L, maxAgeNanos: Long = 3_000_000_000L): Boolean =
    lease.epoch == currentEpoch && lease.capturedNanos >= lastInputNanos + settleNanos &&
        nowNanos - lease.capturedNanos <= maxAgeNanos
