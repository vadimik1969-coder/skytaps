package io.github.himanshujain112.skytaps.live

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.himanshujain112.skytaps.chat.UserNotice
import io.github.himanshujain112.skytaps.voiceTrace
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.util.Locale
import kotlin.coroutines.resume

private val arabicScript = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\uFB50-\\uFDFF\\uFE70-\\uFEFF]")
private val cyrillic = Regex("[\\u0400-\\u04FF]")
private val latin = Regex("[A-Za-z\\u00C0-\\u024F]")

/** The voice to read [text] with: follows the script of the reply, falling back to the user's language. */
internal fun speechLocale(text: String, preferred: Locale): Locale {
    val arabic = arabicScript.findAll(text).count()
    val cyr = cyrillic.findAll(text).count()
    val lat = latin.findAll(text).count()
    return when {
        arabic > lat && arabic >= cyr -> if (preferred.language in setOf("fa", "ar", "ur", "ps")) preferred else Locale("fa")
        cyr > lat -> if (preferred.language in setOf("ru", "uk", "bg", "sr", "kk")) preferred else Locale("ru")
        lat > 0 && preferred.language in setOf("fa", "ar", "ur", "ps", "ru", "uk", "bg", "hi", "zh", "ja", "ko") -> Locale.ENGLISH
        else -> preferred
    }
}

/**
 * Hands-free voice for providers without a realtime audio API: Android's speech recognizer (any language it
 * supports, Persian included) and Android text-to-speech. It only listens while a session the user started
 * is running; there is no wake word. Listening pauses while a reply is spoken so Nimbus never hears itself.
 */
internal class AndroidVoice(private val context: Context, private val languageTag: String?) {
    private val speaking = MutableStateFlow(false)
    private var tts: TextToSpeech? = null
    private val ttsReady = CompletableDeferred<Boolean>()
    private var recognizer: SpeechRecognizer? = null
    private var pending: CancellableContinuation<String?>? = null
    private val preferred: Locale get() = languageTag?.let(Locale::forLanguageTag) ?: Locale.getDefault()

    init {
        tts = TextToSpeech(context) { status -> ttsReady.complete(status == TextToSpeech.SUCCESS) }.apply {
            setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) { speaking.value = true }
                override fun onDone(utteranceId: String?) { speaking.value = false }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { speaking.value = false }
                override fun onError(utteranceId: String?, errorCode: Int) { speaking.value = false }
            })
        }
    }

    /** Speaks [text] now, interrupting any earlier reply. Listening resumes when it finishes. */
    fun speak(text: String) {
        val clean = text.trim().take(600)
        if (clean.isEmpty()) return
        speaking.value = true
        stopListening()
        CoroutineScope(Dispatchers.Main.immediate).launch {
            val engine = tts
            if (engine == null || !withTimeoutOrNull(3_000) { ttsReady.await() }.let { it == true }) {
                speaking.value = false
                return@launch
            }
            val locale = speechLocale(clean, preferred)
            if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) engine.language = locale
            if (engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "nimbus-${System.nanoTime()}") != TextToSpeech.SUCCESS)
                speaking.value = false
        }
    }

    /** Speaks [question], then listens once. Returns what was heard, or null on silence or timeout. */
    suspend fun askOnce(question: String, timeoutMillis: Long = 8_000): String? = withContext(Dispatchers.Main.immediate) {
        speak(question)
        withTimeoutOrNull(12_000) {
            delay(200)
            speaking.first { !it }
        }
        val engine = runCatching { createRecognizer() }.getOrNull() ?: return@withContext null
        recognizer = engine
        try {
            withTimeoutOrNull(timeoutMillis) { listenOnce(engine) {} }?.takeIf { it.isNotBlank() }
        } catch (_: UserNotice) {
            null
        } finally {
            engine.destroy()
            recognizer = null
        }
    }

    fun silence() {
        tts?.stop()
        speaking.value = false
    }

    /** Recognizes speech until cancelled, calling [final] for each finished utterance. Runs on the main thread. */
    suspend fun run(partial: (String) -> Unit, final: (String) -> Unit, ready: () -> Unit) = withContext(Dispatchers.Main.immediate) {
        val engine = createRecognizer()
        recognizer = engine
        try {
            ready()
            var failures = 0
            while (isActive) {
                if (speaking.value) speaking.first { !it }
                val heard = listenOnce(engine, partial)
                if (heard == null) {
                    if (++failures > 30) throw UserNotice("Speech recognition keeps failing. Check the phone's voice input.")
                    delay(if (failures > 3) 600 else 150)
                    continue
                }
                failures = 0
                if (heard.isNotBlank()) final(heard)
            }
        } finally {
            pending?.takeIf { it.isActive }?.resume(null)
            engine.destroy()
            recognizer = null
        }
    }

    private fun stopListening() {
        recognizer?.cancel()
        pending?.takeIf { it.isActive }?.resume(null)
        pending = null
    }

    private suspend fun listenOnce(engine: SpeechRecognizer, partial: (String) -> Unit): String? =
        suspendCancellableCoroutine { done ->
            pending = done
            done.invokeOnCancellation { engine.cancel() }
            engine.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onPartialResults(partialResults: Bundle?) {
                    first(partialResults)?.let(partial)
                }
                override fun onResults(results: Bundle?) {
                    if (done.isActive) done.resume(first(results).orEmpty())
                }
                override fun onError(error: Int) {
                    if (!done.isActive) return
                    when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            done.resumeWith(Result.failure(UserNotice("Allow microphone access in Skytaps.")))
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                            done.resumeWith(Result.failure(UserNotice("The phone's speech recognizer doesn't support this language. Pick another in Settings › Voice.")))
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> done.resume("")
                        else -> {
                            context.voiceTrace("recognizer error $error")
                            done.resume(null)
                        }
                    }
                }
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // SkyTaps currently uses Russian speech recognition consistently.
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ru-RU")
            try {
                engine.startListening(intent)
            } catch (e: RuntimeException) {
                if (done.isActive) done.resume(null)
            }
        }

    private fun first(bundle: Bundle?): String? =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    /** Never binds to Skytaps' own assistant recognizer, which only forwards to this same choice. */
    private fun createRecognizer(): SpeechRecognizer {
        val component = otherRecognizer(context)
        if (component != null) return SpeechRecognizer.createSpeechRecognizer(context, component)
        if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        throw UserNotice("No speech recognizer is installed. Install or enable a voice input app.")
    }

    fun close() {
        stopListening()
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    companion object {
        fun otherRecognizer(context: Context): ComponentName? {
            val own = context.packageName
            Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
                ?.let(ComponentName::unflattenFromString)?.takeIf { it.packageName != own }?.let { return it }
            val services = context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
                .filter { it.packageName != own }
            return services.firstOrNull { it.packageName.startsWith("com.google") } ?: services.firstOrNull()
        }
    }
}
