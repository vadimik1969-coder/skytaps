package io.github.himanshujain112.skytaps.control

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import androidx.core.content.ContextCompat
import io.github.himanshujain112.skytaps.chat.UserNotice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-demand camera input for Gemini visual assistance.
 * Frames are kept in memory only, rate-limited, never written to disk, and stop() closes
 * the camera device, capture session, ImageReader and worker thread.
 */
internal object CameraHub {
    private const val MAX_EDGE = 960
    private const val FRAME_INTERVAL_MS = 700L
    private val mutex = Mutex()
    private val latest = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val frames: Flow<String> = latest.filterNotNull()
    @Volatile private var camera: CameraDevice? = null
    @Volatile private var capture: CameraCaptureSession? = null
    @Volatile private var reader: ImageReader? = null
    @Volatile private var previewSurface: Surface? = null
    @Volatile var currentFacing: CameraLensFacing = CameraLensFacing.BACK
        private set
    @Volatile private var worker: HandlerThread? = null
    @Volatile private var opened = false
    private val lastFrameAt = AtomicLong(0)

    val active: Boolean get() = opened

    suspend fun start(context: Context, texture: SurfaceTexture, facing: CameraLensFacing): String = mutex.withLock {
        stopNow()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            throw UserNotice("Camera permission is not granted. Open Skytaps settings to allow camera access.")
        val manager = context.getSystemService(CameraManager::class.java)
        val id = selectCameraId(manager.cameraIdList.toList(), facing) { candidate ->
            when (manager.getCameraCharacteristics(candidate).get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> CameraLensFacing.BACK
                CameraCharacteristics.LENS_FACING_FRONT -> CameraLensFacing.FRONT
                else -> null
            }
        } ?: throw UserNotice(if (facing == CameraLensFacing.FRONT) "The front camera is unavailable." else "The rear camera is unavailable.")
        val characteristics = manager.getCameraCharacteristics(id)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw UserNotice("The camera does not provide image frames.")
        val size = map.getOutputSizes(ImageFormat.JPEG)
            ?.filter { it.width <= MAX_EDGE && it.height <= MAX_EDGE }
            ?.maxByOrNull { it.width.toLong() * it.height }
            ?: map.getOutputSizes(ImageFormat.JPEG)?.minByOrNull { it.width.toLong() * it.height }
            ?: throw UserNotice("The camera does not support JPEG frames.")
        val previewSize = map.getOutputSizes(SurfaceTexture::class.java)
            ?.filter { it.width <= MAX_EDGE && it.height <= MAX_EDGE }
            ?.maxByOrNull { it.width.toLong() * it.height }
            ?: map.getOutputSizes(SurfaceTexture::class.java)?.minByOrNull { it.width.toLong() * it.height }
            ?: throw UserNotice("The camera cannot display a live preview.")
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val preview = Surface(texture)
        val thread = HandlerThread("skytaps-camera").also { it.start() }
        val handler = Handler(thread.looper)
        val images = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        try {
            worker = thread
            reader = images
            previewSurface = preview
            val device = open(manager, id, handler)
            camera = device
            val session = configure(device, images, preview, handler)
            capture = session
            lastFrameAt.set(0)
            latest.value = null
            opened = true
            currentFacing = facing
            images.setOnImageAvailableListener({ source ->
                val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                image.use {
                    val now = SystemClock.elapsedRealtime()
                    val previous = lastFrameAt.get()
                    if (now - previous < FRAME_INTERVAL_MS || !opened) return@use
                    if (!lastFrameAt.compareAndSet(previous, now)) return@use
                    val buffer = it.planes.firstOrNull()?.buffer ?: return@use
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    if (bytes.isNotEmpty() && opened) latest.value = Base64.getEncoder().encodeToString(bytes)
                }
            }, handler)
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(images.surface)
                addTarget(preview)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.minByOrNull { range -> range.upper - range.lower }
                    ?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            }.build()
            session.setRepeatingRequest(request, null, handler)
            val first = withTimeout(4_000) { latest.filterNotNull().first() }
            if (first.isBlank()) throw UserNotice("The camera did not provide an image.")
            if (facing == CameraLensFacing.FRONT)
                "Front camera is active. Live preview and frames are available for visual assistance."
            else "Rear camera is active. Live preview and frames are available for visual assistance."
        } catch (error: Exception) {
            stopNow()
            if (error is TimeoutCancellationException) throw UserNotice("The camera opened but no image arrived.")
            throw error
        }
    }

    fun stop() {
        stopNow()
    }

    private fun stopNow() {
        opened = false
        latest.value = null
        runCatching { capture?.stopRepeating() }
        runCatching { capture?.abortCaptures() }
        runCatching { capture?.close() }
        capture = null
        runCatching { camera?.close() }
        camera = null
        runCatching { reader?.setOnImageAvailableListener(null, null); reader?.close() }
        reader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        worker?.quitSafely()
        worker = null
        lastFrameAt.set(0)
    }

    private suspend fun open(manager: CameraManager, id: String, handler: Handler): CameraDevice =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            try {
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (continuation.isActive) continuation.resume(device) else device.close()
                    }
                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (continuation.isActive) continuation.resumeWithException(UserNotice("The camera disconnected."))
                    }
                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (continuation.isActive) continuation.resumeWithException(UserNotice("The camera could not be opened."))
                    }
                }, handler)
            } catch (error: SecurityException) {
                continuation.resumeWithException(UserNotice("Camera permission is not available."))
            } catch (error: RuntimeException) {
                continuation.resumeWithException(UserNotice("The camera is busy or unavailable."))
            }
            continuation.invokeOnCancellation { stopNow() }
        }

    private suspend fun configure(
        device: CameraDevice,
        images: ImageReader,
        preview: Surface,
        handler: Handler
    ): CameraCaptureSession = kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
        try {
            device.createCaptureSession(listOf(images.surface, preview), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (continuation.isActive) continuation.resume(session) else session.close()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    if (continuation.isActive) continuation.resumeWithException(UserNotice("The camera could not start streaming."))
                }
            }, handler)
        } catch (error: Exception) {
            continuation.resumeWithException(UserNotice("The camera could not start streaming."))
        }
        continuation.invokeOnCancellation { stopNow() }
    }
}
