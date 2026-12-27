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
import io.github.himanshujain112.skytaps.diagnostics.DiagnosticCode
import io.github.himanshujain112.skytaps.diagnostics.DiagnosticRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-demand rear-camera input for Gemini visual assistance.
 * Frames stay in memory only, are rate-limited, and are never written to disk.
 */
internal object CameraHub {
    private const val MAX_EDGE = 960
    private const val FRAME_INTERVAL_MS = 700L
    private val mutex = Mutex()
    private val generation = AtomicLong(0)
    private val latest = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val frames: Flow<String> = latest.filterNotNull()

    @Volatile private var camera: CameraDevice? = null
    @Volatile private var capture: CameraCaptureSession? = null
    @Volatile private var reader: ImageReader? = null
    @Volatile private var previewSurface: Surface? = null
    @Volatile private var worker: HandlerThread? = null
    @Volatile private var opened = false
    private val lastFrameAt = AtomicLong(0)

    val active: Boolean get() = opened

    suspend fun start(context: Context, texture: SurfaceTexture): String {
        val requestGeneration = generation.incrementAndGet()
        return mutex.withLock {
            if (generation.get() != requestGeneration) throw CancellationException("Camera start superseded")
            stopNow()
            var stage = "permission_check"
            try {
                val granted = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                DiagnosticRecorder.recordDetail(
                    DiagnosticCode.CAMERA_PERMISSION_CHECKED,
                    "permission=CAMERA granted=$granted"
                )
                if (!granted) throw UserNotice("Доступ к камере не разрешён. Проверьте разрешение SkyTaps.")

                stage = "camera_selection"
                val manager = context.getSystemService(CameraManager::class.java)
                val id = manager.cameraIdList.firstOrNull { candidate ->
                    manager.getCameraCharacteristics(candidate)
                        .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                } ?: throw UserNotice("Задняя камера не найдена.")

                stage = "stream_configuration"
                val characteristics = manager.getCameraCharacteristics(id)
                val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?: throw UserNotice("Камера не предоставляет поток изображения.")
                val imageSize = map.getOutputSizes(ImageFormat.JPEG)
                    ?.filter { it.width <= MAX_EDGE && it.height <= MAX_EDGE }
                    ?.maxByOrNull { it.width.toLong() * it.height }
                    ?: map.getOutputSizes(ImageFormat.JPEG)?.minByOrNull { it.width.toLong() * it.height }
                    ?: throw UserNotice("Камера не поддерживает передачу кадров JPEG.")
                val previewSize = map.getOutputSizes(SurfaceTexture::class.java)
                    ?.filter { it.width <= MAX_EDGE && it.height <= MAX_EDGE }
                    ?.maxByOrNull { it.width.toLong() * it.height }
                    ?: map.getOutputSizes(SurfaceTexture::class.java)?.minByOrNull { it.width.toLong() * it.height }
                    ?: throw UserNotice("Камера не поддерживает предпросмотр.")

                stage = "preview_surface"
                texture.setDefaultBufferSize(previewSize.width, previewSize.height)
                val surface = Surface(texture)
                val thread = HandlerThread("skytaps-camera").also { it.start() }
                val handler = Handler(thread.looper)
                val images = ImageReader.newInstance(imageSize.width, imageSize.height, ImageFormat.JPEG, 2)
                worker = thread
                reader = images
                previewSurface = surface

                stage = "camera_open"
                val device = open(manager, id, handler)
                if (generation.get() != requestGeneration) {
                    device.close()
                    throw CancellationException("Camera start cancelled")
                }
                camera = device
                DiagnosticRecorder.recordDetail(DiagnosticCode.CAMERA_OPENED, "lens=back")

                stage = "capture_session"
                val session = configure(device, images, surface, handler)
                if (generation.get() != requestGeneration) {
                    session.close()
                    throw CancellationException("Camera start cancelled")
                }
                capture = session
                lastFrameAt.set(0)
                latest.value = null
                opened = true
                val firstFrame = AtomicBoolean(false)

                images.setOnImageAvailableListener({ source ->
                    val image = runCatching { source.acquireLatestImage() }.getOrNull()
                        ?: return@setOnImageAvailableListener
                    image.use {
                        val now = SystemClock.elapsedRealtime()
                        val previous = lastFrameAt.get()
                        if (now - previous < FRAME_INTERVAL_MS || !opened) return@use
                        if (!lastFrameAt.compareAndSet(previous, now)) return@use
                        val buffer = it.planes.firstOrNull()?.buffer ?: return@use
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        if (bytes.isNotEmpty() && opened) {
                            latest.value = Base64.getEncoder().encodeToString(bytes)
                            if (firstFrame.compareAndSet(false, true)) {
                                DiagnosticRecorder.recordDetail(
                                    DiagnosticCode.CAMERA_FRAME_SENT,
                                    "frame=first transport=gemini_flow"
                                )
                            }
                        }
                    }
                }, handler)

                stage = "capture_start"
                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(images.surface)
                    addTarget(surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        ?.minByOrNull { range -> range.upper - range.lower }
                        ?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                }.build()
                session.setRepeatingRequest(request, null, handler)

                stage = "first_frame_wait"
                val first = withTimeout(5_000) { latest.filterNotNull().first() }
                if (first.isBlank()) throw UserNotice("Камера не передала изображение.")
                DiagnosticRecorder.recordDetail(DiagnosticCode.CAMERA_STREAMING, "lens=back first_frame=true")
                "Задняя камера включена. Полноэкранный предпросмотр и передача изображения активны."
            } catch (timeout: TimeoutCancellationException) {
                stopNow()
                DiagnosticRecorder.recordDetail(
                    DiagnosticCode.CAMERA_FAILED,
                    "stage=$stage exception=TimeoutCancellationException message=first_frame_timeout"
                )
                throw UserNotice("Камера открылась, но первый кадр не поступил.")
            } catch (cancelled: CancellationException) {
                stopNow()
                throw cancelled
            } catch (error: Exception) {
                stopNow()
                DiagnosticRecorder.recordDetail(
                    DiagnosticCode.CAMERA_FAILED,
                    "stage=$stage exception=${error.javaClass.simpleName} message=${error.message.orEmpty()}"
                )
                throw error
            }
        }
    }

    fun stop() {
        generation.incrementAndGet()
        stopNow()
        DiagnosticRecorder.recordDetail(DiagnosticCode.CAMERA_STOPPED, "source=nimbus_or_activity")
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
                        if (continuation.isActive) continuation.resumeWithException(
                            UserNotice("Камера отключилась.")
                        )
                    }
                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (continuation.isActive) continuation.resumeWithException(
                            UserNotice("Не удалось открыть заднюю камеру. Код ошибки: $error")
                        )
                    }
                }, handler)
            } catch (error: SecurityException) {
                continuation.resumeWithException(UserNotice("Нет доступа к камере."))
            } catch (error: RuntimeException) {
                continuation.resumeWithException(UserNotice("Камера занята или недоступна."))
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
                    if (continuation.isActive) continuation.resumeWithException(
                        UserNotice("Не удалось запустить видеопоток камеры.")
                    )
                }
            }, handler)
        } catch (error: Exception) {
            continuation.resumeWithException(error)
        }
        continuation.invokeOnCancellation { stopNow() }
    }
}
