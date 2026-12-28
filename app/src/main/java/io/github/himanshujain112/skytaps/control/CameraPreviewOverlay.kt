package io.github.himanshujain112.skytaps.control

import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.math.abs
import kotlin.math.roundToInt

/** Draggable, expandable live camera window that stays above the app being controlled. */
internal class CameraPreviewOverlay(
    context: Context,
    private val onSwitchCamera: () -> Unit,
    private val onStopCamera: () -> Unit
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private val surfaceReady = CompletableDeferred<SurfaceTexture>()
    // TextureView renders its own Surface; Android does not support background drawables/colors on it.
    private val preview = TextureView(context).apply { isOpaque = true }
    private val title = object : TextView(context) {
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }.apply {
        isClickable = true
        setOnClickListener { }
        text = "КАМЕРА · задняя"
        setTextColor(Color.WHITE)
        textSize = 12f
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), 0, dp(6), 0)
        isSingleLine = true
    }
    private val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(2), dp(2), dp(2), dp(2))
        background = GradientDrawable().apply {
            setColor(Color.argb(238, 24, 25, 34))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), Color.argb(210, 110, 100, 190))
        }
        addView(header(), LinearLayout.LayoutParams(-1, dp(42)))
        addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
    }
    private val params = WindowManager.LayoutParams(
        dp(252), dp(205),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        android.graphics.PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = dp(12)
        y = dp(145)
    }
    private var expanded = false
    private var savedX = params.x
    private var savedY = params.y

    init {
        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (!surfaceReady.isCompleted) surfaceReady.complete(surface)
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
        }
        installDragging()
    }

    private fun header(): LinearLayout = LinearLayout(rootContext()).apply {
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.argb(255, 43, 43, 58))
        addView(title, LinearLayout.LayoutParams(0, -1, 1f))
        addView(action("↔") { onSwitchCamera() })
        addView(action("□") { toggleExpanded() })
        addView(action("×") { onStopCamera() })
    }

    private fun rootContext(): Context = preview.context

    private fun action(symbol: String, click: () -> Unit) = TextView(preview.context).apply {
        text = symbol
        textSize = 19f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.argb(255, 57, 56, 76))
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(dp(38), -1).apply { marginStart = dp(2) }
    }

    private fun installDragging() {
        var rawX = 0f
        var rawY = 0f
        var originX = 0
        var originY = 0
        var moved = false
        title.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    rawX = event.rawX
                    rawY = event.rawY
                    originX = params.x
                    originY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.rawX - rawX) > dp(5) || abs(event.rawY - rawY) > dp(5)) moved = true
                    if (!expanded && moved) {
                        params.x = (originX + event.rawX - rawX).roundToInt()
                        params.y = (originY + event.rawY - rawY).roundToInt()
                        if (root.isAttachedToWindow) runCatching { wm.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> true
            }
        }
    }

    fun show() {
        if (!root.isAttachedToWindow) wm.addView(root, params)
    }

    suspend fun awaitSurfaceTexture(): SurfaceTexture =
        if (preview.isAvailable) preview.surfaceTexture
            ?: withTimeout(5_000) { surfaceReady.await() }
        else withTimeout(5_000) { surfaceReady.await() }

    fun setFacing(facing: CameraLensFacing) {
        val front = facing == CameraLensFacing.FRONT
        title.text = if (front) "КАМЕРА · передняя" else "КАМЕРА · задняя"
        preview.scaleX = if (front) -1f else 1f
    }

    private fun toggleExpanded() {
        if (!root.isAttachedToWindow) return
        expanded = !expanded
        if (expanded) {
            savedX = params.x
            savedY = params.y
            params.width = (preview.resources.displayMetrics.widthPixels - dp(16)).coerceAtLeast(dp(220))
            params.height = (preview.resources.displayMetrics.heightPixels - dp(48)).coerceAtLeast(dp(220))
            params.gravity = Gravity.CENTER
            params.x = 0
            params.y = 0
        } else {
            params.width = dp(252)
            params.height = dp(205)
            params.gravity = Gravity.TOP or Gravity.START
            params.x = savedX
            params.y = savedY
        }
        wm.updateViewLayout(root, params)
    }

    fun hide() {
        if (root.isAttachedToWindow) runCatching { wm.removeViewImmediate(root) }
    }
}
