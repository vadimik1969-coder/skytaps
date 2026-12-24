package io.github.himanshujain112.skytaps.control

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.WindowManager
import io.github.himanshujain112.skytaps.voiceTrace
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/** One encoded keyframe. [width]/[height] are the JPEG size; [screenWidth]/[screenHeight] the display. */
internal class LiveFrame(
    val jpeg: String, val width: Int, val height: Int, val screenWidth: Int, val screenHeight: Int,
    val capturedNanos: Long, val epoch: Long, val change: Double
) {
    val lease get() = FrameLease(epoch, capturedNanos)
}

/**
 * Continuous screen capture for live sessions, up to 30 fps, through Android's screen-share consent
 * (MediaProjection). Frames are reduced on device: only keyframes (visible change, or a periodic heartbeat)
 * are JPEG-encoded, encoding is capped at [MAX_ENCODES_PER_SECOND], and only the newest few keyframes are
 * kept (older ones are dropped). Nothing is written to disk. Capture runs on its own background thread.
 */
internal object FrameHub {
    const val MAX_ENCODES_PER_SECOND = 6
    private const val KEEP = 6
    private const val MAX_EDGE = 960

    private val epochCounter = AtomicLong(0)
    @Volatile private var lastInput = 0L
    private val latestFrame = MutableStateFlow<LiveFrame?>(null)
    val latest: StateFlow<LiveFrame?> = latestFrame.asStateFlow()
    private val recent = ArrayDeque<LiveFrame>()
    private val runningState = MutableStateFlow(false)
    val running: StateFlow<Boolean> = runningState.asStateFlow()

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private val selector = Keyframes()
    private var lastCapture = 0L
    private var lastEncode = 0L
    @Volatile private var interval = captureIntervalNanos(10)
    /** Set while a password field or a private Skytaps step is on screen: frames are discarded. */
    @Volatile var suppressed = false

    val epoch get() = epochCounter.get()

    /** Any input (an action Skytaps performs or a user touch) invalidates earlier frames. */
    fun markInput() {
        epochCounter.incrementAndGet()
        lastInput = SystemClock.elapsedRealtimeNanos()
        selector.reset()
    }

    fun fresh(frame: LiveFrame?): Boolean = frame != null && valid(frame.lease)

    /** True while no input happened since the leased frame was captured (and it is recent). */
    fun valid(lease: FrameLease): Boolean = isFresh(lease, epoch, lastInput, SystemClock.elapsedRealtimeNanos(),
        maxAgeNanos = 120_000_000_000L)

    /** The newest frame that was captured after the last input, waiting briefly for one. */
    suspend fun freshFrame(timeoutMillis: Long = 1_500): LiveFrame? {
        if (!runningState.value) return null
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            latestFrame.value?.takeIf { isFresh(it.lease, epoch, lastInput, SystemClock.elapsedRealtimeNanos()) }?.let { return it }
            // Ask the selector for a keyframe even without visible change, so a still screen yields one.
            selector.reset()
            delay(60)
        }
        return null
    }

    /** The newest keyframes, oldest first, captured after [sinceNanos]. */
    @Synchronized fun burst(sinceNanos: Long = 0, max: Int = 3): List<LiveFrame> =
        recent.filter { it.capturedNanos > sinceNanos }.takeLast(max)

    fun setFps(fps: Int) {
        interval = captureIntervalNanos(fps)
    }

    @Synchronized fun start(context: Context, media: MediaProjection, fps: Int) {
        stop()
        setFps(fps)
        val metrics = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val screenW = metrics.width()
        val screenH = metrics.height()
        val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(screenW, screenH))
        val w = (screenW * scale).roundToInt().coerceAtLeast(2)
        val h = (screenH * scale).roundToInt().coerceAtLeast(2)
        val worker = HandlerThread("skytaps-frames", android.os.Process.THREAD_PRIORITY_BACKGROUND).also { it.start() }
        val handler = Handler(worker.looper)
        val images = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        media.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                context.voiceTrace("screen projection stopped by Android")
                stop()
            }
        }, handler)
        images.setOnImageAvailableListener({ source ->
            val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            image.use {
                val now = SystemClock.elapsedRealtimeNanos()
                if (now - lastCapture < interval || suppressed) return@use
                lastCapture = now
                val plane = it.planes[0]
                val buffer = plane.buffer
                val sig = Keyframes.signature({ o -> buffer.get(o).toInt() }, it.width, it.height,
                    plane.rowStride, plane.pixelStride)
                val epochAtCapture = epochCounter.get()
                if (!selector.accept(sig, now)) return@use
                if (now - lastEncode < 1_000_000_000L / MAX_ENCODES_PER_SECOND) return@use
                lastEncode = now
                val padded = plane.rowStride / plane.pixelStride
                val bitmap = Bitmap.createBitmap(padded, it.height, Bitmap.Config.ARGB_8888)
                try {
                    buffer.rewind()
                    bitmap.copyPixelsFromBuffer(buffer)
                    val cropped = if (padded != it.width) Bitmap.createBitmap(bitmap, 0, 0, it.width, it.height) else bitmap
                    val out = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 60, out)
                    if (cropped !== bitmap) cropped.recycle()
                    if (out.size() > 440_000) return@use
                    val frame = LiveFrame(Base64.getEncoder().encodeToString(out.toByteArray()), it.width, it.height,
                        screenW, screenH, now, epochAtCapture, selector.lastChange)
                    if (suppressed || epochAtCapture != epochCounter.get()) return@use
                    synchronized(this) {
                        recent.addLast(frame)
                        while (recent.size > KEEP) recent.removeFirst()
                    }
                    latestFrame.value = frame
                } finally {
                    bitmap.recycle()
                }
            }
        }, handler)
        val virtual = media.createVirtualDisplay("skytaps-live", w, h, context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, images.surface, null, handler)
        projection = media
        display = virtual
        reader = images
        thread = worker
        runningState.value = true
    }

    @Synchronized fun stop() {
        runningState.value = false
        display?.release()
        display = null
        reader?.close()
        reader = null
        runCatching { projection?.stop() }
        projection = null
        thread?.quitSafely()
        thread = null
        latestFrame.value = null
        recent.clear()
        selector.reset()
    }
}
