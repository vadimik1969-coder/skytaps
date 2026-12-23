package io.github.himanshujain112.skytaps

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import io.github.himanshujain112.skytaps.control.PhoneService
import io.github.himanshujain112.skytaps.live.ListeningService
import io.github.himanshujain112.skytaps.skydive.SkydiveStartActivity

/**
 * Assistant entry point (default digital assistant session, ACTION_ASSIST, long-press of the power or side
 * key). It has no visible UI: it starts a hands-free voice session in the selected mode with the floating
 * Nimbus over the app that is on screen, then finishes so that app stays in front. It never opens the Skytaps
 * main screen. Screen and camera input are always opt-in from Nimbus controls; starting voice never requests screen sharing.
 * No wake word: nothing listens until the user invokes the assistant.
 */
class VoiceStartActivity : Activity() {
    companion object {
        private const val MICROPHONE = 8
        fun intent(context: Context) = Intent(context, VoiceStartActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }

    private var waiting = false
    private var ready = false
    private var resumed = false
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        waiting = savedInstanceState?.getBoolean("waiting") == true
        if (!waiting) prepare()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!waiting) prepare()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("waiting", waiting)
    }

    private fun prepare() {
        val app = application as Skytaps
        val mode = app.planner.mode.value
        // Skydive keeps its own flow and consent, unchanged.
        if (mode == Mode.SKYDIVE) {
            startActivity(Intent(this, SkydiveStartActivity::class.java))
            return done()
        }
        if (ListeningService.active.value) {
            PhoneService.current.value?.listening("")
            return done()
        }
        val phone = PhoneService.current.value
        if (phone == null) {
            Toast.makeText(this, "Turn on Skytaps in Accessibility settings.", Toast.LENGTH_LONG).show()
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return done()
        }
        missing(app, mode)?.let {
            phone.announce(it)
            return done()
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            waiting = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
            return
        }
        ready = true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != MICROPHONE) return
        waiting = false
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            ready = true
            startWhenReady()
        } else done()
    }

    // Start from onResume: Android lets a visible activity start a microphone (and screen-capture) session.
    override fun onResume() {
        super.onResume()
        resumed = true
        startWhenReady()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    private fun startWhenReady() {
        if (!ready || !resumed || started || isFinishing) return
        ready = false
        started = true
        try {
            ListeningService.start(this, null)
        } catch (_: RuntimeException) {
            Toast.makeText(this, "Couldn't start the microphone. Check permissions.", Toast.LENGTH_LONG).show()
        }
        done()
    }

    private fun missing(app: Skytaps, mode: Mode): String? {
        val configured = when (mode.provider) {
            Provider.LOCAL -> if (app.planner.localSpeechIsRussian()) app.speech.russianAvailable.value else app.speech.englishAvailable.value
            Provider.GEMINI -> app.gemini.configured.value
            Provider.OPENAI -> app.chat.configured.value
            Provider.COMPAT -> app.compat.configured.value
        }
        return when {
            !configured || !getSharedPreferences("setup", MODE_PRIVATE).getBoolean("complete", false) ->
                "Finish setting up Skytaps first."
            !app.planner.explained() -> "Open Skytaps once to review live listening, then try again."
            else -> null
        }
    }

    private fun done() {
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
