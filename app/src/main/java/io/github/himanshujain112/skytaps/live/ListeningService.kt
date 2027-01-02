package io.github.himanshujain112.skytaps.live

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Bundle
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.himanshujain112.skytaps.Provider
import io.github.himanshujain112.skytaps.OpenAiVoice
import io.github.himanshujain112.skytaps.GeminiVoice
import io.github.himanshujain112.skytaps.control.frames
import org.json.JSONObject
import io.github.himanshujain112.skytaps.R
import io.github.himanshujain112.skytaps.Skytaps
import io.github.himanshujain112.skytaps.voiceTrace
import io.github.himanshujain112.skytaps.redactDiagnosticText
import io.github.himanshujain112.skytaps.diagnostics.DiagnosticCode
import io.github.himanshujain112.skytaps.diagnostics.DiagnosticRecorder
import io.github.himanshujain112.skytaps.voiceTraceTranscript
import io.github.himanshujain112.skytaps.voiceTraceToolCall
import io.github.himanshujain112.skytaps.chat.UserNotice
import io.github.himanshujain112.skytaps.control.PhoneService
import io.github.himanshujain112.skytaps.control.CameraPreviewOverlay
import io.github.himanshujain112.skytaps.control.CameraLensFacing
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.BufferOverflow
import java.util.concurrent.atomic.AtomicBoolean

/** A visible activity enables standby; screen state pauses/resumes only the local hotword listener. */
class ListeningService : Service() {
    companion object {
        private const val CHANNEL = "listening"
        private const val STOP = "stop_listening"
        private const val WAKE = "wake_standby"
        private const val WAKE_TRIGGERED = "wake_triggered"
        private var running: ListeningService? = null
        private val started = MutableStateFlow(false)
        val active = started.asStateFlow()
        private val waitingForWake = MutableStateFlow(false)
        val wakeActive = waitingForWake.asStateFlow()

        private const val PROJECTION = "projection"

        /** [projection] is the screen-share consent result, when live screen video was allowed. */
        fun startWake(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ListeningService::class.java).setAction(WAKE))
        }

        fun start(context: Context, projection: Intent? = null) {
            val intent = Intent(context, ListeningService::class.java)
            if (projection != null) intent.putExtra(PROJECTION, projection)
            ContextCompat.startForegroundService(context, intent)
        }

        fun visualAllowed() = running?.visualAllowed == true
        internal fun startCamera(context: Context, facing: CameraLensFacing = CameraLensFacing.BACK) {
            val service = running ?: return
            service.updateForegroundTypes(forceCamera = true)
            service.cameraJob?.cancel()
            service.cameraJob = service.scope.launch {
                val overlayContext = PhoneService.current.value
                    ?: throw UserNotice("Accessibility controls are not available for the camera preview.")
                val preview = service.cameraPreview ?: CameraPreviewOverlay(
                    overlayContext,
                    onStopCamera = ::stopCamera
                ).also { service.cameraPreview = it }
                var cameraStage = "preview_show"
                try {
                    preview.show()
                    cameraStage = "surface_wait"
                    val texture = preview.awaitSurfaceTexture()
                    cameraStage = "camera_hub_start"
                    io.github.himanshujain112.skytaps.control.CameraHub.start(
                        service, texture, CameraLensFacing.BACK
                    )
                    cameraStage = "preview_facing"
                    preview.setFacing(CameraLensFacing.BACK)
                    PhoneService.current.value?.listening("Камера включена, изображение видно в плавающем окне")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    io.github.himanshujain112.skytaps.control.CameraHub.stop()
                    preview.hide()
                    if (service.cameraPreview === preview) service.cameraPreview = null
                    service.updateForegroundTypes()
                    val frames = error.stackTrace.take(8).joinToString("|") {
                        "${it.className}.${it.methodName}:${it.lineNumber}"
                    }
                    service.voiceTrace("camera startup failed stage=$cameraStage type=${error.javaClass.simpleName} message=${error.message.orEmpty()} stack=$frames")
                    PhoneService.current.value?.listening((error as? UserNotice)?.message ?: "Не удалось включить камеру")
                }
            }
        }
        internal fun setCameraFacing(facing: CameraLensFacing) {
            val service = running ?: return
            startCamera(service, facing)
        }
        fun stopCamera() {
            io.github.himanshujain112.skytaps.control.CameraHub.stop()
            running?.cameraJob?.cancel()
            running?.cameraJob = null
            running?.cameraPreview?.hide()
            running?.cameraPreview = null
            running?.updateForegroundTypes()
            PhoneService.current.value?.listening("Камера остановлена")
        }
        fun startScreen(context: Context, projection: Intent) {
            val service = running ?: run {
                context.voiceTrace("screen share grant received without live service")
                return
            }
            service.voiceTrace("screen share consent granted")
            service.startVideo(context.applicationContext as Skytaps, projection)
            PhoneService.current.value?.listening("Трансляция экрана включена")
        }
        fun stopScreen() {
            running?.voiceTrace("screen share stopped by user")
            io.github.himanshujain112.skytaps.control.FrameHub.stop()
            running?.updateForegroundTypes()
            PhoneService.current.value?.listening("Трансляция экрана остановлена")
        }
        fun stop() { running?.finishSession() }
        fun pause() { running?.setPaused(true) }
        fun resume() { running?.setPaused(false) }
    }

    private var scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val turns = VoiceTurns()
    private val paused = MutableStateFlow(false)
    private var buffered = ""
    private var phoneSpeechActive = false
    private var submit: Job? = null
    private val sessionStart = System.currentTimeMillis()
    @Volatile private var endingRequested = false
    private var endingTimeout: Job? = null
    private var farewellJob: Job? = null
    @Volatile private var visualAllowed = false
    private var foregroundNotice: android.app.Notification? = null
    internal var cameraPreview: CameraPreviewOverlay? = null
    internal var cameraJob: Job? = null
    private var wakeJob: Job? = null
    private var screenStateReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var pendingGeminiLaunch = false
    private var greetingSentThisSession = false
    private var offlineSpeechFinished = true
    private var offlineTts: TextToSpeech? = null
    private var wakeRetryCount = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        voiceTrace("listening service start intentNull=${intent == null} alreadyRunning=${running != null}")
        if (intent == null || intent.action == STOP) {
            finishSession()
            return START_NOT_STICKY
        }
        if (intent.action == WAKE) {
            if (running == null) startWakeStandby()
            return START_NOT_STICKY
        }
        if (running != null) return START_NOT_STICKY
        if (io.github.himanshujain112.skytaps.skydive.SkydiveState.running) {
            Toast.makeText(this, "Stop Skydive before starting a new session.", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }
        endingRequested = false
        greetingSentThisSession = false
        endingTimeout?.cancel()
        farewellJob?.cancel()
        val app = application as Skytaps
        val phone = PhoneService.current.value
        val provider = app.planner.selected.value
        visualAllowed = provider == Provider.GEMINI
        voiceTrace("session starting $provider")
        DiagnosticRecorder.beginSession()
        DiagnosticRecorder.record(DiagnosticCode.SESSION_STARTED)
        val cloud = provider.streamsAudio
        val images = app.planner.images.value
        try {
            check(phone != null && getSystemService(PowerManager::class.java).isInteractive &&
                !getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Live listening", NotificationManager.IMPORTANCE_LOW)
            )
            val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notice = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_mic).setContentTitle("Skytaps live listening")
                .setContentText(when {
                    provider == Provider.COMPAT -> "Requests go to your custom provider"
                    images -> "Audio and screen images go to ${provider.title}"
                    cloud -> "Microphone audio goes to ${provider.title}"
                    else -> "Speech is recognized on this phone"
                })
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOngoing(true)
                .addAction(R.drawable.ic_stop, "Stop listening", stop).build()
            val projection = androidx.core.content.IntentCompat.getParcelableExtra(intent, PROJECTION, Intent::class.java)
            foregroundNotice = notice
            ServiceCompat.startForeground(this, 31, notice, if (projection != null)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            if (projection != null) startVideo(app, projection)
        } catch (_: RuntimeException) {
            Toast.makeText(this, "Check microphone and Accessibility access, then try again.", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        running = this
        started.value = true
        scope.launch {
            paused.collectLatest { isPaused ->
                if (isPaused) return@collectLatest
                phone.preparingLive()
                listen(app, phone, provider, images, cloud)
            }
        }
        return START_NOT_STICKY
    }

    /** Local standby. The foreground service remains alive while the screen is off; only AudioRecord pauses. */
    private fun wakeModelFolder(app: Skytaps) =
        // The Russian wake phrase is recognized locally by the Russian model.
        app.speech.russianModelFolder.takeIf { it.resolve("am/final.mdl").isFile }

    private fun startWakeStandby() {
        val app = application as Skytaps
        if (running != null && running !== this) return
        if (app.planner.selected.value != Provider.GEMINI) {
            Toast.makeText(this, "Для голосового пробуждения выберите Gemini.", Toast.LENGTH_LONG).show()
            stopSelf(); return
        }
        if (wakeModelFolder(app) == null) {
            Toast.makeText(this, "Для «Хай Бабл» загрузите русскую офлайн-модель в настройках.", Toast.LENGTH_LONG).show()
            stopSelf(); return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Разрешите доступ к микрофону.", Toast.LENGTH_LONG).show()
            stopSelf(); return
        }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Live listening", NotificationManager.IMPORTANCE_LOW)
            )
            val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notice = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Скайтапс: ожидание команды")
                .setContentText("Скажите «Hi Bubble». Локальное распознавание; экран выключен — микрофон на паузе.")
                .setOngoing(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .addAction(R.drawable.ic_stop, "Отключить помощника", stop).build()
            foregroundNotice = notice
            ServiceCompat.startForeground(this, 31, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (_: RuntimeException) { stopSelf(); return }
        running = this
        started.value = false
        waitingForWake.value = true
        visualAllowed = false
        registerWakeScreenReceiver()
        resumeWakeIfReady()
    }

    private fun registerWakeScreenReceiver() {
        if (screenStateReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        screenStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> pauseWakeForScreenOff()
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                        if (pendingGeminiLaunch) checkInternetAndLaunch() else resumeWakeIfReady()
                    }
                }
            }
        }.also { ContextCompat.registerReceiver(this, it, filter, ContextCompat.RECEIVER_NOT_EXPORTED) }
    }

    private fun pauseWakeForScreenOff() {
        if (!waitingForWake.value) return
        wakeJob?.cancel()
        wakeJob = null
        voiceTrace("wake standby paused: screen off or locked; foreground service retained")
    }

    private fun resumeWakeIfReady() {
        if (running !== this || !waitingForWake.value || wakeJob?.isActive == true) return
        if (!getSystemService(PowerManager::class.java).isInteractive ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
        val app = application as Skytaps
        val wakeModel = wakeModelFolder(app)
        if (wakeModel == null ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            finishSession("Не найдена русская офлайн-модель или нет разрешения на микрофон.")
            return
        }
        val wakeLanguage = "ru-RU"
        voiceTrace("wake standby listening resumed language=$wakeLanguage model=${wakeModel.name} ru_ru_locked=true")
        DiagnosticRecorder.record(DiagnosticCode.WAKE_STANDBY_STARTED)
        wakeJob = scope.launch {
            try {
                awaitWakePhrase(
                    modelFolder = wakeModel,
                    pcm = microphone(wakeStandby = true, onAudioLevel = { rms, peak ->
                        voiceTrace("wake mic level rms=$rms peak=$peak")
                        DiagnosticRecorder.speech(DiagnosticCode.WAKE_AUDIO_LEVEL,
                            "rms=$rms peak=$peak", "audio_level")
                    }),
                    onReady = {
                        voiceTrace("Russian Vosk wake model initialized")
                        DiagnosticRecorder.record(DiagnosticCode.WAKE_MODEL_READY, verified = true)
                    },
                    onCandidate = { text, final, matched, pendingPrefix ->
                        val safe = redactDiagnosticText(text).replace(Regex("[\\r\\n\\t]"), " ").take(100)
                        val stage = if (final) "final" else "partial"
                        voiceTrace("wake asr $stage language=$wakeLanguage candidate=\"$safe\" matched=$matched pending_prefix=$pendingPrefix")
                        DiagnosticRecorder.speech(DiagnosticCode.WAKE_ASR_CANDIDATE, safe,
                            if (matched) "final_match" else if (final) "final_candidate" else "partial")
                    },
                    onMiss = { rms, peak, pendingPrefix ->
                        voiceTrace("WAKE_WORD_MISSED reason=audio_detected_but_not_recognized text=\"audio detected but not recognized\" language=$wakeLanguage rms=$rms peak=$peak pending_prefix=$pendingPrefix")
                        DiagnosticRecorder.speech(DiagnosticCode.WAKE_ASR_MISS,
                            "rms=$rms peak=$peak pending_prefix=$pendingPrefix", "audio_miss")
                    }
                )
                DiagnosticRecorder.record(DiagnosticCode.WAKE_PHRASE_RECOGNIZED, verified = true)
                if (running !== this@ListeningService ||
                    !getSystemService(PowerManager::class.java).isInteractive ||
                    getSystemService(KeyguardManager::class.java).isKeyguardLocked) return@launch
                onWakePhraseRecognized()
            } catch (cancelled: CancellationException) {
                wakeJob = null
                throw cancelled
            } catch (error: Exception) {
                voiceTrace("wake standby failed ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                DiagnosticRecorder.record(DiagnosticCode.WAKE_LISTENING_FAILED)
                wakeJob = null
                if (running === this@ListeningService && waitingForWake.value) {
                    val delays = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)
                    val delayMs = delays[wakeRetryCount.coerceAtMost(delays.lastIndex)]
                    wakeRetryCount++
                    voiceTrace("wake standby will retry in ${delayMs}ms")
                    scope.launch {
                        delay(delayMs)
                        resumeWakeIfReady()
                    }
                }
            }
        }
    }

    private fun onWakePhraseRecognized() {
        voiceTrace("Hi Bubble recognized locally")
        wakeJob = null
        wakeRetryCount = 0
        waitingForWake.value = true
        pendingGeminiLaunch = true
        if (hasValidatedInternet()) {
            offlineSpeechFinished = true
            launchGeminiAfterWake()
        } else {
            voiceTrace("wake phrase confirmed; no validated internet connection")
            PhoneService.current.value?.showOfflineWake()
            // Keep a network callback alive while the local wake listener is re-armed.
            // Restored validated Wi-Fi can then start Gemini without another wake phrase.
            registerInternetCallback()
            // An offline wake attempt ends after its local notice. Re-arm Vosk rather
            // than waiting for network restoration with the wake listener stopped.
            speakOfflineInternetNotice()
        }
    }

    private fun hasValidatedInternet(): Boolean {
        val manager = getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun registerInternetCallback() {
        if (networkCallback != null) return
        val manager = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                DiagnosticRecorder.record(DiagnosticCode.NETWORK_AVAILABLE)
                checkInternetAndLaunch()
            }
            override fun onLost(network: Network) {
                DiagnosticRecorder.record(DiagnosticCode.NETWORK_LOST)
            }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    DiagnosticRecorder.record(DiagnosticCode.NETWORK_VALIDATED)
                    checkInternetAndLaunch()
                }
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
            checkInternetAndLaunch()
            scope.launch {
                while (pendingGeminiLaunch) {
                    delay(3_000)
                    if (hasValidatedInternet() && offlineSpeechFinished &&
                        getSystemService(PowerManager::class.java).isInteractive &&
                        !getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                        launchGeminiAfterWake()
                        break
                    }
                }
            }
        } catch (error: Exception) {
            voiceTrace("internet callback registration failed ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            scope.launch {
                while (pendingGeminiLaunch) {
                    delay(3_000)
                    if (hasValidatedInternet() && offlineSpeechFinished &&
                        getSystemService(PowerManager::class.java).isInteractive &&
                        !getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                        launchGeminiAfterWake()
                        break
                    }
                }
            }
        }
    }

    private fun checkInternetAndLaunch() {
        scope.launch {
            if (pendingGeminiLaunch && hasValidatedInternet() && offlineSpeechFinished &&
                getSystemService(PowerManager::class.java).isInteractive &&
                !getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                voiceTrace("validated internet available after local wake")
        DiagnosticRecorder.record(DiagnosticCode.NETWORK_VALIDATED, verified = true)
                launchGeminiAfterWake()
            }
        }
    }

    private fun speakOfflineInternetNotice() {
        offlineSpeechFinished = false
        val engine = TextToSpeech(this) { status ->
            val tts = offlineTts ?: return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                voiceTrace("offline TTS initialization failed")
                offlineSpeechFinished = true
                finishOfflineWakeNotice()
                return@TextToSpeech
            }
            val russianOfflineVoice = tts.voices?.firstOrNull {
                it.locale.language == "ru" && !it.isNetworkConnectionRequired
            }
            if (russianOfflineVoice == null) {
                voiceTrace("offline Russian TTS voice unavailable")
                offlineSpeechFinished = true
                finishOfflineWakeNotice()
                return@TextToSpeech
            }
            tts.voice = russianOfflineVoice
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                private fun completed() {
                    offlineSpeechFinished = true
                    finishOfflineWakeNotice()
                }
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) = completed()
                override fun onError(utteranceId: String?) = completed()
                override fun onError(utteranceId: String?, errorCode: Int) = completed()
            })
            val result = tts.speak("Нет интернета", TextToSpeech.QUEUE_FLUSH, Bundle(), "skytaps-offline-wake")
            if (result != TextToSpeech.SUCCESS) {
                voiceTrace("offline TTS could not start")
                offlineSpeechFinished = true
                finishOfflineWakeNotice()
            } else {
                voiceTrace("offline voice notice started")
            }
        }
        offlineTts = engine
        scope.launch {
            delay(7_000)
            if (!offlineSpeechFinished && pendingGeminiLaunch) {
                voiceTrace("offline TTS completion timeout")
                offlineSpeechFinished = true
                finishOfflineWakeNotice()
            }
        }
    }

    /** Finish the offline response and re-arm local wake standby while monitoring network restoration. */
    private fun finishOfflineWakeNotice() {
        if (!waitingForWake.value || running !== this) return
        // Keep pendingGeminiLaunch and the callback active. If validated internet
        // returns now, checkInternetAndLaunch() hands off directly to Gemini.
        registerInternetCallback()
        offlineTts?.stop()
        offlineTts?.shutdown()
        offlineTts = null
        offlineSpeechFinished = true
        voiceTrace("offline notice finished; rearming local wake listener")
        DiagnosticRecorder.record(DiagnosticCode.WAKE_STANDBY_REARMED)
        resumeWakeIfReady()
    }

    private fun launchGeminiAfterWake() {
        if (!pendingGeminiLaunch || running !== this || !hasValidatedInternet() || !offlineSpeechFinished ||
            !getSystemService(PowerManager::class.java).isInteractive ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
        pendingGeminiLaunch = false
        networkCallback?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback) }
        }
        networkCallback = null
        offlineTts?.stop()
        offlineTts?.shutdown()
        offlineTts = null
        wakeJob?.cancel()
        wakeJob = null
        waitingForWake.value = false
        screenStateReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenStateReceiver = null
        running = null
        voiceTrace("handing local wake to Gemini")
        ContextCompat.startForegroundService(this,
            Intent(this, ListeningService::class.java).setAction(WAKE_TRIGGERED))
    }

    private fun clearOfflineWake() {
        pendingGeminiLaunch = false
        networkCallback?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback) }
        }
        networkCallback = null
        offlineTts?.stop()
        offlineTts?.shutdown()
        offlineTts = null
        offlineSpeechFinished = true
    }

    /** Live screen video: capture continuously on device; keyframes feed the model (see FrameHub). */
    private fun startVideo(app: Skytaps, projection: Intent) {
        if (!visualAllowed) return
        try {
            updateForegroundTypes(forceScreen = true)
            val manager = getSystemService(android.media.projection.MediaProjectionManager::class.java)
            val media = manager.getMediaProjection(Activity.RESULT_OK, projection) ?: return
            io.github.himanshujain112.skytaps.control.FrameHub.start(this, media, app.planner.videoFps.value)
            updateForegroundTypes()
            voiceTrace("live screen sharing started")
        } catch (e: RuntimeException) {
            updateForegroundTypes()
            voiceTrace("live video unavailable ${e.javaClass.simpleName}")
        }
    }

    private fun updateForegroundTypes(forceCamera: Boolean = false, forceScreen: Boolean = false) {
        val notice = foregroundNotice ?: return
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (forceScreen || io.github.himanshujain112.skytaps.control.FrameHub.running.value)
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (forceCamera || io.github.himanshujain112.skytaps.control.CameraHub.active)
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        runCatching { ServiceCompat.startForeground(this, 31, notice, types) }
    }

    /** Gemini already heard the spoken stop request. Let its one voice say goodbye, then drain audio. */
    private fun requestGeminiGoodbye(service: PhoneService, playback: VoicePlayback) {
        if (endingRequested) return
        endingRequested = true
        voiceTrace("waiting for Gemini goodbye")
        service.interruptTools()
        endingTimeout?.cancel()
        endingTimeout = scope.launch {
            // Gemini may omit turnComplete after a farewell. Do not leave the mic and
            // floating controls alive indefinitely waiting for that provider event.
            delay(6_000)
            if (endingRequested && running === this@ListeningService) {
                voiceTrace("goodbye timeout; returning to Hi Bubble standby")
                playback.interrupt()
                returnToWakeStandby()
            }
        }
    }

    private fun setPaused(value: Boolean) {
        if (paused.value == value) return
        val phone = PhoneService.current.value ?: return finishSession()
        if (!value && getSystemService(KeyguardManager::class.java).isKeyguardLocked) return finishSession()
        submit?.cancel()
        buffered = ""
        phoneSpeechActive = false
        paused.value = value
        if (value) phone.pauseLive()
        voiceTrace(if (value) "session paused" else "session restarted")
    }

    private suspend fun listen(app: Skytaps, phone: PhoneService, provider: Provider, images: Boolean, cloud: Boolean) {
        val ready = { voiceTrace("local decoder ready"); phone.listening("") }
        val transcript = { text: String, final: Boolean -> hear(phone, text, final) }
        try {
            if (provider == Provider.COMPAT) {
                phoneVoice(app, phone)
                if (provider == Provider.GEMINI) {
                returnToWakeStandby(reasonCode = "engine_returned", keepNimbusVisible = true)
            } else {
                finishSession("Listening ended.", reasonCode = "engine_returned")
            }
                return
            }
            // Keep a short, memory-only lead-in while the model loads or the socket connects.
            val rate = if (provider == Provider.OPENAI) 24_000 else SAMPLE_RATE
            coroutineScope {
                val audio = microphone(rate, duplex = cloud)
                    .buffer(if (cloud) 100 else 50, BufferOverflow.DROP_OLDEST).produceIn(this)
                try {
                    if (cloud) converse(app, phone, provider, images, audio.receiveAsFlow())
                    else app.speech.run(audio.receiveAsFlow(), phone.speechHints(), app.planner.localSpeechIsRussian(), ready, transcript)
                } finally {
                    audio.cancel()
                }
            }
            if (provider == Provider.GEMINI) {
                returnToWakeStandby(reasonCode = "engine_returned", keepNimbusVisible = true)
            } else {
                finishSession("Listening ended.", reasonCode = "engine_returned")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: UserNotice) {
            val reason = sessionNoticeReason(e.message)
            voiceTrace("live session notice=$reason; returning to local wake standby")
            // A provider or AudioRecord notice must not kill the foreground assistant.
            // Release the failed Live capture and re-arm the local wake listener.
            returnToWakeStandby(reasonCode = reason, notice = e.message, keepNimbusVisible = true)
        } catch (_: LinkageError) {
            returnToWakeStandby(
                reasonCode = "offline_speech_unsupported",
                notice = "Offline speech isn't supported on this device.",
                keepNimbusVisible = true
            )
        } catch (e: Exception) {
            val reason = "live_exception"
            voiceTrace("session error ${e.javaClass.simpleName}; returning to local wake standby")
            returnToWakeStandby(
                reasonCode = reason,
                notice = "Live listening stopped. The assistant is waiting for Hi Bubble.",
                keepNimbusVisible = true
            )
        }
    }

    private suspend fun converse(app: Skytaps, service: PhoneService, provider: Provider, images: Boolean, audio: Flow<ByteArray>) =
        coroutineScope {
            val memoryOn = app.memory.enabled.value
            val engine = when (provider) {
                Provider.GEMINI -> GeminiLive(app.gemini.apiKey(), app.planner.geminiVoice.value == GeminiVoice.DUPLEX,
                    onFailureCode = { code ->
                        voiceTrace("Gemini connection closed ${code ?: "transport"}")
                        DiagnosticRecorder.providerConnectionClosed(code)
                    },
                    config = LiveConfig(
                        model = app.planner.liveModel.value.ifBlank { GeminiLive.DEFAULT_MODEL },
                        languageCode = app.planner.speechLanguage.value.resolve()
                            ?: if (app.planner.localSpeechIsRussian()) "ru-RU" else null,
                        instructions = sessionInstructions(app, memoryOn),
                        memory = memoryOn,
                        // Continue the same Gemini conversation after a pause or a short stop.
                        resumeHandle = app.freshHandle(),
                        onHandle = app::rememberHandle,
                        initialGreeting = provider == Provider.GEMINI && app.planner.geminiSpeak.value && !greetingSentThisSession,
                        onInitialGreetingSent = { greetingSentThisSession = true }
                    ))
                Provider.OPENAI -> when (app.planner.openAiVoice.value) {
                    OpenAiVoice.REALTIME -> OpenAiRealtime(app.chat.apiKey())
                    OpenAiVoice.LIVE -> GptLive(app.chat.apiKey())
                }
                else -> error("Expected a speech provider")
            }
            val playback = VoicePlayback(this)
            val localBargeIn = LocalBargeInDetector()
            val localBargeInPending = AtomicBoolean(false)
            val events = object : RealtimeEvents {
                private var answering = false
                private var lastReply = ""
                override fun ready() {
                    voiceTrace("voice connection ready")
                    service.listening("")
                }
                override fun reconnecting() {
                    interrupt()
                    voiceTrace("voice session reconnecting")
                    service.listening("Reconnecting…")
                }
                override fun resumed() {
                    voiceTrace("voice session resumed")
                    service.listening("Reconnected. Listening…")
                }
                override fun turnComplete() {
                    if (lastReply.isNotBlank()) app.memory.recent.add(user = false, text = lastReply)
                    lastReply = ""
                    if (endingRequested) {
                        if (farewellJob?.isActive != true) {
                            endingTimeout?.cancel()
                            farewellJob = scope.launch {
                                finishAfterGoodbye(
                                    drain = { playback.drain() },
                                    finish = {
                                        if (endingRequested && running === this@ListeningService)
                                            returnToWakeStandby()
                                    }
                                )
                            }
                        }
                    } else service.responseEnded()
                }
                override fun speechStarted() {
                    // Local VAD may already have flushed playback and cancelled the previous
                    // task before Gemini's server-side VAD reports the same speech segment.
                    if (localBargeInPending.compareAndSet(true, false)) {
                        voiceTrace("Gemini VAD confirmed local barge-in")
                        return
                    }
                    playback.interrupt()
                    DiagnosticRecorder.record(DiagnosticCode.USER_SPEECH_STARTED)
                    voiceTrace("user barge-in: assistant playback flushed")
                    turns.speechStarted()
                    service.speechStarted()
                }
                override fun reply(text: String) {
                    if (!answering) voiceTrace("assistant speaking")
                    answering = true
                    lastReply = text
                    DiagnosticRecorder.speech(DiagnosticCode.ASSISTANT_RESPONSE, text, "assistant_reply")
                    service.answer(text)
                }
                override fun playback(pcm: ByteArray) {
                    // Never play a success claim while a committed action still lacks a fresh verification observation.
                    if (service.suppressGeminiAudio) return
                    // Hands-free: speak replies, results and approval questions; stay quiet only while acting.
                    if (provider != Provider.GEMINI || app.planner.geminiSpeak.value && !service.speechMuted)
                        playback.submit(pcm)
                }
                override fun interrupt() {
                    voiceTrace("provider interruption")
                    DiagnosticRecorder.record(DiagnosticCode.PROVIDER_INTERRUPTED)
                    playback.interrupt()
                    if (!service.confirmingPhoto) service.interruptTools()
                }

                override fun heard(text: String, final: Boolean) {
                    if (endingRequested) return
                    if (final) localBargeInPending.set(false)
                    if (final) {
                        voiceTraceTranscript(text)
                        if (text.isNotBlank()) DiagnosticRecorder.speech(DiagnosticCode.VOICE_INPUT_RECEIVED, text, "recognized_utterance")
                    }
                    answering = false
                    when (turns.accept(text, final)) {
                        VoiceTurns.Event.End -> {
                            if (provider == Provider.GEMINI) requestGeminiGoodbye(service, playback)
                            else finishSession()
                        }
                        VoiceTurns.Event.CameraStop -> stopCamera()
                        VoiceTurns.Event.CameraUnsupported -> service.answer("Доступна только задняя камера.")
                        VoiceTurns.Event.CameraRear -> setCameraFacing(CameraLensFacing.BACK)
                        VoiceTurns.Event.Cancel -> {
                            playback.interrupt()
                            service.cancelAction(silent = !final)
                        }
                        VoiceTurns.Event.Ignore -> Unit
                        else -> {
                            // Training narration is handled locally by the explicit recorder,
                            // not sent into the phone-action planner as a command.
                            if (final && service.acceptTrainingSpeech(text)) return
                            service.spoken(text, final)
                        }
                    }
                }

                override suspend fun phone(arguments: JSONObject): String {
                    voiceTraceToolCall(arguments)
                    if (endingRequested) return JSONObject().put("stopped", true)
                        .put("error", "The session is ending. No more phone actions are allowed.").toString()
                    return service.tool(arguments)
                }
                override suspend fun memory(arguments: JSONObject) =
                    if (endingRequested) JSONObject().put("stopped", true).toString()
                    else app.memory.handle(arguments)
            }
            try {
                // Prevent Gemini from receiving its own speaker output on devices where
                // acoustic echo cancellation is ineffective. Keep the stream alive with
                // silence while TTS playback and its short acoustic tail are active.
                val cleanAudio = audio.map { pcm ->
                    if (provider != Provider.GEMINI || !playback.outputActive()) {
                        localBargeIn.reset()
                        pcm
                    } else {
                        // Do not mute the microphone blindly during assistant playback:
                        // that made genuine user interruptions inaudible to Gemini. Detect
                        // speech locally (the duplex AudioRecord path has AEC when available),
                        // flush the speaker immediately, cancel the old task, then forward the
                        // user's live PCM. Non-speech/echo frames remain muted.
                        val speechBegan = localBargeIn.process(pcm)
                        if (speechBegan) {
                            localBargeInPending.set(true)
                            playback.interrupt()
                            DiagnosticRecorder.record(DiagnosticCode.USER_SPEECH_STARTED)
                            voiceTrace("local barge-in: speech detected; playback flushed")
                            turns.speechStarted()
                            service.speechStarted()
                        }
                        if (localBargeIn.speechActive) pcm else ByteArray(pcm.size)
                    }
                }
                engine.run(cleanAudio, service.frames(includeScreen = images), events)
            } finally {
                playback.close()
            }
        }

    /** The phone tool instructions plus long-term memory and the last minutes of conversation. */
    private suspend fun sessionInstructions(app: Skytaps, memoryOn: Boolean): String {
        val core = mutableListOf(PhoneTool.instructions, """
            For phone tasks, do not say done, completed, saved or imply success until the actual
            requested outcome has been verified on the current screen. A dispatched tap or typed
            text is not proof of completion. If stuck, stop repeating taps and tell the user
            plainly in Russian what failed and what remains. Preserve the original goal and
            completed steps across tool calls; use fresh observations before the next action.
            A phone result with confirmationRequired means no input was dispatched: ask the user
            and wait for their spoken approval, then call confirm. Never describe a pending or
            REVIEW action as already sent, saved or completed. If a tool result contains error,
            stopped=true, attempted_unverified, or outcomeVerified=false, stop and explain the
            exact reason in Russian; do not guess, retry a final action, or announce success.
            In Viber, a text-message send is verified only when the exact outgoing message is
            visible in the conversation and the text composer is empty. A cleared composer alone
            is not proof of delivery. In Xiaomi Notes, ordinary note creation means a text note:
            tap the combined text/voice creation control; long-press is only for an explicitly
            requested voice note.
            In multi-step tasks such as entering an expense, check each field and the final saved
            record. Never repeat a save or submit if its outcome is uncertain.
            The user can start a local teaching session by saying "начать обучение", "режим обучения",
            "научи", or pressing "Обучение" in the Nimbus floating panel. During that session the user
            personally demonstrates actions on the phone and narrates them in Russian. These utterances
            are training annotations, not requests for you to operate the phone: remain silent and do
            not dispatch actions in response to narration. The local recorder observes accessibility
            click/focus events only while training is active. The user ends it by saying "стоп",
            "остановить обучение", "обучение закончено", or pressing "Стоп обучение" in Nimbus.
            Stopping the recorder must not stop Gemini, the assistant session, or the floating panel.
            For natural Russian quick-entry commands, infer the operation, description and amount:
            "добавь трату сахар 38" = expense / sugar / 38; "добавь приход подарок 100" =
            income / gift / 100. Also understand synonyms such as "расход", "доход", "запиши",
            "внеси", and normal inflections. Do not demand exact trigger wording. Use the learned
            workflow, map the description to the name field and the number to the amount field,
            inspect current controls, verify values before saving, then verify the saved row.
            If the operation, description or amount is missing or ambiguous, ask one concise question.
        """.trimIndent())
        if (app.planner.selected.value == Provider.GEMINI) core += Notes.SCREEN_IMAGES_NOTE
        if (memoryOn) core += MemoryTool.instructions

        // Reserve room for current conversation first; old memory must never push the latest turns out.
        val memory = if (memoryOn) app.memory.prompt(1_200).takeIf { it.isNotBlank() } else null
        val training = if (memoryOn) app.memory.trainingPrompt(3_200).takeIf { it.isNotBlank() } else null
        val recentLines = app.memory.recent.recent(max = 20)
        val recent = buildList {
            var used = 0
            for (line in recentLines.asReversed()) {
                if (used + line.length + 1 > 2_000) break
                add(0, line)
                used += line.length + 1
            }
        }.joinToString("\n").takeIf { it.isNotBlank() }

        val context = listOfNotNull(memory, training, recent?.let {
            "Recent conversation on this phone (continue it naturally):\n$it"
        }).joinToString("\n\n")
        val coreText = core.joinToString("\n\n")
        val availableForCore = (14_000 - context.length - if (context.isNotBlank()) 2 else 0).coerceAtLeast(0)
        return listOf(coreText.take(availableForCore), context).filter { it.isNotBlank() }.joinToString("\n\n")
    }

    private object Notes {
        const val SCREEN_IMAGES_NOTE = "Visual input is optional and starts OFF. At session launch neither the screen nor camera is being shared. " +
            "The user may explicitly start screen sharing or the rear camera from the translucent Nimbus panel; only then will live frames arrive. " +
            "When frames arrive, inspect them for the current request. Never imply that you can see the screen or camera before frames arrive. " +
            "Only the rear camera is available. The front camera must never be activated. The user can stop camera sharing or resize the floating preview."
    }

    /** Custom provider: the phone's speech recognizer and text-to-speech, in the user's language. */
    private suspend fun phoneVoice(app: Skytaps, phone: PhoneService) {
        val voice = AndroidVoice(this, app.planner.speechLanguage.value.resolve())
        phone.speaker = { text -> if (running === this && !paused.value) voice.speak(text) }
        try {
            voice.run(partial = { hear(phone, it, false) }, final = { hear(phone, it, true) }, ready = { voiceTrace("phone recognizer ready"); phone.listening("") })
        } finally {
            phone.speaker = null
            voice.close()
        }
    }

    private fun hear(phone: PhoneService, text: String, final: Boolean) {
        if (running !== this || paused.value) return
        // Android's local recognizer does not expose Gemini's VAD callback. Mark the
        // beginning of each utterance here, including a first partial that is itself
        // "stop"/"cancel", so one cancellation cannot suppress the next utterance.
        if (!phoneSpeechActive) turns.speechStarted()
        phoneSpeechActive = !final
        if (final && text.isNotBlank()) DiagnosticRecorder.speech(DiagnosticCode.VOICE_INPUT_RECEIVED, text, "recognized_utterance")
        when (val event = turns.accept(text, final)) {
            VoiceTurns.Event.End -> finishSession()
            VoiceTurns.Event.CameraStop -> stopCamera()
            VoiceTurns.Event.CameraUnsupported -> phone.answer("Доступна только задняя камера.")
            VoiceTurns.Event.CameraRear -> setCameraFacing(CameraLensFacing.BACK)
            VoiceTurns.Event.Cancel -> {
                submit?.cancel()
                buffered = ""
                phone.cancelAction(silent = !final)
            }
            VoiceTurns.Event.Ignore -> Unit
            is VoiceTurns.Event.Preview -> {
                phone.listening(event.text)
                if (event.text.isNotBlank() && buffered.isNotEmpty()) schedule(phone, 1200)
            }
            is VoiceTurns.Event.Command -> {
                if (phone.acceptTrainingSpeech(event.text)) {
                    submit?.cancel()
                    buffered = ""
                    return
                }
                voiceTrace("local final")
                buffered = listOf(buffered, event.text).filter { it.isNotBlank() }.joinToString(" ")
                if (buffered.length > 600) {
                    submit?.cancel()
                    buffered = ""
                    phone.listening("Try a shorter command.")
                } else {
                    phone.listening(buffered)
                    val delay = when {
                        buffered.endsWith(" and", true) || buffered.endsWith(" then", true) -> 850L
                        buffered.contains("search ", true) || buffered.endsWith("new tab", true) -> 380L
                        else -> 100L
                    }
                    schedule(phone, delay)
                }
            }
        }
    }

    private fun schedule(phone: PhoneService, wait: Long) {
        submit?.cancel()
        submit = scope.launch {
            delay(wait)
            val command = buffered
            buffered = ""
            if (command.isNotBlank() && running === this@ListeningService) phone.runCommand(command)
        }
    }

    private fun microphone(
        rate: Int = SAMPLE_RATE,
        duplex: Boolean = false,
        wakeStandby: Boolean = false,
        onAudioLevel: ((rms: Int, peak: Int) -> Unit)? = null
    ): Flow<ByteArray> = flow {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            throw UserNotice("Allow microphone access in Skytaps.")
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(rate, channel, encoding)
        if (minimum <= 0) throw UserNotice("The microphone is unavailable.")
        val audioManager = getSystemService(AudioManager::class.java)
        val unprocessedSupported = wakeStandby && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            audioManager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val source = when {
            duplex -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            unprocessedSupported -> MediaRecorder.AudioSource.UNPROCESSED
            else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val bufferBytes = maxOf(minimum * 2, if (wakeStandby) rate * 2 else rate)
        val recorder = AudioRecord(source, rate, channel, encoding, bufferBytes)
        val wakeGain = if (wakeStandby) WakeAutoGain() else null
        var echo: AcousticEchoCanceler? = null
        val echoAvailable = duplex && AcousticEchoCanceler.isAvailable()
        try {
            if (echoAvailable) {
                echo = runCatching { AcousticEchoCanceler.create(recorder.audioSessionId) }.getOrNull()
                try {
                    echo?.enabled = true
                } catch (_: RuntimeException) {
                    // Some vendor audio paths already have a fixed echo canceller.
                }
            }
            val echoEnabled = runCatching { echo?.enabled == true }.getOrDefault(false)
            recorder.startRecording()
            val sourceName = when (source) {
                MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
                MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
                else -> "VOICE_RECOGNITION"
            }
            voiceTrace("mic started at $rate source=$sourceName bufferBytes=$bufferBytes preRollMs=${if (wakeStandby) 500 else 0}" +
                " aecAvailable=$echoAvailable aecEnabled=$echoEnabled")
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING)
                throw UserNotice("Couldn't start the microphone.")
            val data = ByteArray(rate * 2 * (if (duplex) 30 else 60) / 1000)
            var lastAudioLevelAt = 0L
            while (currentCoroutineContext().isActive) {
                val n = recorder.read(data, 0, data.size)
                if (n <= 0) throw UserNotice("Microphone disconnected.")
                val now = System.nanoTime() / 1_000_000L
                if (onAudioLevel != null && now - lastAudioLevelAt >= 2_000L) {
                    var sumSquares = 0.0
                    var peak = 0
                    var samples = 0
                    for (i in 0 until n - 1 step 2) {
                        val sample = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xff)).toShort().toInt()
                        val magnitude = kotlin.math.abs(sample)
                        peak = maxOf(peak, magnitude)
                        sumSquares += sample.toDouble() * sample.toDouble()
                        samples++
                    }
                    val rms = if (samples == 0) 0 else kotlin.math.sqrt(sumSquares / samples).toInt()
                    onAudioLevel(rms, peak)
                    lastAudioLevelAt = now
                }
                // Keep the Live audio stream open for Gemini's farewell, but never forward
                // anything the user says after the disconnect request.
                // Adaptive bounded gain is applied only to the local wake recognizer,
                // never to the live Gemini microphone stream.
                val frame = wakeGain?.process(data, n) ?: data.copyOf(n)
                emit(if (endingRequested) ByteArray(n) else frame)
            }
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                echo?.release()
                recorder.release()
            }
        }
    }.flowOn(Dispatchers.IO).buffer(0)

    /** End Gemini and remove Nimbus, but keep the authorized foreground service in local hotword standby. */
    private fun returnToWakeStandby(
        reasonCode: String = "goodbye_return_to_wake",
        notice: String? = null,
        keepNimbusVisible: Boolean = false
    ) {
        if (running !== this) return
        voiceTrace("Live session ended; returning to Hi Bubble standby reason=$reasonCode")
        DiagnosticRecorder.sessionEnded(reasonCode)
        val app = application as Skytaps
        val summary = app.memory.recent.summary(sessionStart)
        if (summary.isNotBlank()) CoroutineScope(Dispatchers.IO).launch { app.memory.saveSession(summary) }
        endingRequested = false
        endingTimeout?.cancel()
        endingTimeout = null
        farewellJob = null
        submit?.cancel()
        submit = null
        buffered = ""
        phoneSpeechActive = false
        paused.value = false
        PhoneService.current.value?.liveEnded(notice, keepNimbusVisible)
        DiagnosticRecorder.endSession()
        cameraJob?.cancel()
        cameraJob = null
        io.github.himanshujain112.skytaps.control.CameraHub.stop()
        cameraPreview?.hide()
        cameraPreview = null
        io.github.himanshujain112.skytaps.control.FrameHub.stop()
        visualAllowed = false
        started.value = false
        waitingForWake.value = true

        scope.cancel()
        scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        running = this
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Скайтапс: ожидание команды")
            .setContentText("Скажите «Hi Bubble». Локальное распознавание; экран выключен — микрофон на паузе.")
            .setOngoing(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(R.drawable.ic_stop, "Отключить помощника", stop).build()
        foregroundNotice = notice
        runCatching {
            ServiceCompat.startForeground(this, 31, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        }.onFailure { voiceTrace("wake standby foreground update failed " + it.javaClass.simpleName) }
        registerWakeScreenReceiver()
        resumeWakeIfReady()
    }

    private fun finishSession(message: String? = null, reasonCode: String = "explicit_stop_or_lifecycle") {
        clearOfflineWake()
        if (running === this) {
            voiceTrace("session ended")
            DiagnosticRecorder.sessionEnded(reasonCode)
            running = null
            waitingForWake.value = false
            wakeJob?.cancel()
            wakeJob = null
            screenStateReceiver?.let { runCatching { unregisterReceiver(it) } }
            screenStateReceiver = null
            visualAllowed = false
            foregroundNotice = null
            started.value = false
            scope.cancel()
            // Keep a short note of this session in on-device memory (if memory is on).
            val app = application as Skytaps
            val summary = app.memory.recent.summary(sessionStart)
            if (summary.isNotBlank()) CoroutineScope(Dispatchers.IO).launch { app.memory.saveSession(summary) }
            PhoneService.current.value?.liveEnded(message)
            DiagnosticRecorder.endSession()
            cameraJob?.cancel()
            cameraJob = null
            io.github.himanshujain112.skytaps.control.CameraHub.stop()
            cameraPreview?.hide()
            cameraPreview = null
            io.github.himanshujain112.skytaps.control.FrameHub.stop()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running === this) finishSession(reasonCode = "service_destroyed")
        scope.cancel()
        super.onDestroy()
    }
}

/** Map known local/provider notices to safe diagnostic labels; never upload raw provider text. */
private fun sessionNoticeReason(message: String?): String {
    val value = message.orEmpty().lowercase(java.util.Locale.ROOT)
    return when {
        "microphone access" in value -> "microphone_permission"
        "microphone is unavailable" in value -> "microphone_unavailable"
        "start the microphone" in value -> "microphone_start_failed"
        "microphone disconnected" in value -> "microphone_disconnected"
        "invalid microphone audio" in value -> "microphone_audio_invalid"
        "usage limit" in value || "quota" in value -> "gemini_quota"
        "api key" in value || "access to gemini live" in value -> "gemini_auth"
        "timed out" in value -> "gemini_timeout"
        "session ended" in value -> "provider_session_ended"
        "gemini live" in value -> "gemini_connection"
        else -> "provider_notice"
    }
}

/** Saturating PCM gain for the local wake recognizer; live audio is left untouched. */
internal fun boostWakePcm(input: ByteArray, length: Int): ByteArray {
    val out = input.copyOf(length)
    for (i in 0 until length - 1 step 2) {
        val sample = ((out[i + 1].toInt() shl 8) or (out[i].toInt() and 0xff)).toShort().toInt()
        val amplified = (sample * 2).coerceIn(-32768, 32767)
        out[i] = amplified.toByte()
        out[i + 1] = (amplified shr 8).toByte()
    }
    return out
}
