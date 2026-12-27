package io.github.himanshujain112.skytaps

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.TextureView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.himanshujain112.skytaps.diagnostics.DiagnosticCode
import io.github.himanshujain112.skytaps.diagnostics.DiagnosticRecorder
import io.github.himanshujain112.skytaps.live.ListeningService

/**
 * Camera: opaque full-screen rear-camera preview. Nimbus remains above this Activity as an
 * Accessibility overlay. Screen sharing keeps its independent MediaProjection consent flow.
 */
class VisualSourceActivity : ComponentActivity() {
    companion object {
        private const val EXTRA_SOURCE = "visual_source"
        private const val CAMERA = "camera"
        private const val SCREEN = "screen"

        @Volatile private var cameraActivity: VisualSourceActivity? = null

        fun intent(context: android.content.Context, source: String) =
            Intent(context, VisualSourceActivity::class.java).putExtra(EXTRA_SOURCE, source)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** Called by Nimbus Stop camera; finish only the camera host, not screen-share consent. */
        fun finishCameraPreview() {
            val activity = cameraActivity ?: return
            activity.runOnUiThread {
                activity.closingFromService = true
                if (!activity.isFinishing) activity.finish()
            }
        }
    }

    private var source: String? = null
    private var cameraPermissionGranted = false
    private var cameraStarted = false
    private var cameraStage = "activity_create"
    @Volatile internal var closingFromService = false
    private lateinit var preview: TextureView

    private val cameraPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            cameraPermissionGranted = granted
            DiagnosticRecorder.recordDetail(
                DiagnosticCode.CAMERA_PERMISSION_CHECKED,
                "permission=CAMERA granted=$granted result=runtime_request"
            )
            if (granted) {
                if (preview.isAvailable) preview.surfaceTexture?.let(::startCameraPreview)
            } else {
                Toast.makeText(this, "Доступ к камере не разрешён.", Toast.LENGTH_SHORT).show()
                finish()
            }
        }

    private val screenPermissionRequest =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                ListeningService.startScreen(this, result.data!!)
            }
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = intent.getStringExtra(EXTRA_SOURCE)
        when (source) {
            CAMERA -> try {
                cameraStage = "show_full_screen_camera"
                showFullScreenCamera()
            } catch (error: Exception) {
                val frames = error.stackTrace.take(10).joinToString("|") {
                    "${it.className}.${it.methodName}:${it.lineNumber}"
                }
                DiagnosticRecorder.recordDetail(
                    DiagnosticCode.CAMERA_FAILED,
                    "stage=$cameraStage exception=${error.javaClass.simpleName} message=${error.message.orEmpty()} stack=$frames"
                )
                Toast.makeText(this, "Не удалось открыть камеру: ${error.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                finish()
            }
            SCREEN -> requestScreenShare()
            else -> finish()
        }
    }

    private fun showFullScreenCamera() {
        cameraActivity = this
        cameraStage = "window_setup"
        DiagnosticRecorder.record(DiagnosticCode.CAMERA_START_REQUESTED)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        cameraStage = "texture_view_create"
        preview = TextureView(this).apply {
            setBackgroundColor(Color.BLACK)
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    if (cameraPermissionGranted) startCameraPreview(surface)
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    if (cameraStarted && !closingFromService) {
                        cameraStarted = false
                        ListeningService.cameraPreviewClosed()
                    }
                    return true
                }
            }
        }
        cameraStage = "set_content_view"
        setContentView(preview)

        cameraStage = "camera_permission_check"
        cameraPermissionGranted =
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        DiagnosticRecorder.recordDetail(
            DiagnosticCode.CAMERA_PERMISSION_CHECKED,
            "permission=CAMERA granted=$cameraPermissionGranted source=activity"
        )
        if (cameraPermissionGranted) {
            cameraStage = "camera_surface_wait"
            if (preview.isAvailable) preview.surfaceTexture?.let(::startCameraPreview)
        } else {
            cameraStage = "camera_permission_request"
            cameraPermissionRequest.launch(Manifest.permission.CAMERA)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                ListeningService.stopCamera()
            }
        })
    }

    private fun startCameraPreview(surface: SurfaceTexture) {
        if (cameraStarted || isFinishing) return
        cameraStarted = true
        cameraStage = "camera_service_start"
        DiagnosticRecorder.recordDetail(DiagnosticCode.CAMERA_PREVIEW_CREATED, "stage=$cameraStage")
        DiagnosticRecorder.recordDetail(DiagnosticCode.CAMERA_SURFACE_READY, "surface=TextureView fullscreen=true")
        ListeningService.startCamera(this, surface)
    }

    private fun requestScreenShare() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        screenPermissionRequest.launch(manager.createScreenCaptureIntent())
    }

    /** If the camera Activity leaves the foreground, stop capture rather than recording unseen video. */
    override fun onStop() {
        super.onStop()
        if (source == CAMERA && cameraStarted && !isChangingConfigurations && !isFinishing) {
            DiagnosticRecorder.recordDetail(
                DiagnosticCode.CAMERA_STOPPED,
                "source=activity_on_stop stage=$cameraStage finishing=$isFinishing"
            )
            ListeningService.stopCamera()
        }
    }

    override fun onDestroy() {
        if (source == CAMERA) {
            if (cameraActivity === this) cameraActivity = null
            if (!closingFromService && cameraStarted) {
                ListeningService.cameraPreviewClosed()
            }
        }
        super.onDestroy()
    }
}
