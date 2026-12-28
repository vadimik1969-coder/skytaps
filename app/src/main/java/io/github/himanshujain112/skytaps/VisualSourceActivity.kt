package io.github.himanshujain112.skytaps

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import io.github.himanshujain112.skytaps.diagnostics.DiagnosticCode
import io.github.himanshujain112.skytaps.diagnostics.DiagnosticRecorder
import io.github.himanshujain112.skytaps.live.ListeningService

/** Foreground consent host opened only after the user taps a visual-source button in Nimbus. */
class VisualSourceActivity : ComponentActivity() {
    companion object {
        private const val EXTRA_SOURCE = "visual_source"
        private const val CAMERA = "camera"
        private const val SCREEN = "screen"

        fun intent(context: android.content.Context, source: String) =
            Intent(context, VisualSourceActivity::class.java).putExtra(EXTRA_SOURCE, source)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val source = intent.getStringExtra(EXTRA_SOURCE)
        if (source == CAMERA) DiagnosticRecorder.record(DiagnosticCode.CAMERA_START_REQUESTED)
        setContent {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { }
            val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                DiagnosticRecorder.recordDetail(DiagnosticCode.CAMERA_PERMISSION_CHECKED,
                    "permission=CAMERA granted=$granted result=runtime_request")
                if (granted) runCatching { ListeningService.startCamera(this) }.onFailure { error ->
                    val frames = error.stackTrace.take(10).joinToString("|") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                    DiagnosticRecorder.recordDetail(DiagnosticCode.CAMERA_FAILED,
                        "stage=camera_service_start exception=${error.javaClass.simpleName} message=${error.message.orEmpty()} stack=$frames")
                }
                else Toast.makeText(this, "Доступ к камере не разрешён.", Toast.LENGTH_SHORT).show()
                finish()
            }
            val screen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                if (result.resultCode == Activity.RESULT_OK && result.data != null)
                    ListeningService.startScreen(this, result.data!!)
                finish()
            }
            LaunchedEffect(source) {
                when (source) {
                    CAMERA -> {
                        val granted = checkSelfPermission(Manifest.permission.CAMERA) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                        DiagnosticRecorder.recordDetail(DiagnosticCode.CAMERA_PERMISSION_CHECKED,
                            "permission=CAMERA granted=$granted source=activity")
                        if (granted) {
                            runCatching { ListeningService.startCamera(this@VisualSourceActivity) }.onFailure { error ->
                                val frames = error.stackTrace.take(10).joinToString("|") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                                DiagnosticRecorder.recordDetail(DiagnosticCode.CAMERA_FAILED,
                                    "stage=camera_service_start exception=${error.javaClass.simpleName} message=${error.message.orEmpty()} stack=$frames")
                            }
                            finish()
                        } else camera.launch(Manifest.permission.CAMERA)
                    }
                    SCREEN -> {
                        val manager = getSystemService(MediaProjectionManager::class.java)
                        screen.launch(manager.createScreenCaptureIntent())
                    }
                    else -> finish()
                }
            }
        }
    }
}
