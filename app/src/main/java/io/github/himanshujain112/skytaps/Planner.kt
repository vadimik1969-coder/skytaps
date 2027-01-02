package io.github.himanshujain112.skytaps

import android.content.Context
import androidx.core.content.edit
import io.github.himanshujain112.skytaps.chat.UserNotice
import io.github.himanshujain112.skytaps.live.ListeningService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class Provider(val title: String) {
    LOCAL("Local"), OPENAI("OpenAI"), GEMINI("Gemini"),
    /** Any OpenAI-compatible Chat Completions endpoint the user configures (base URL, key, model). */
    COMPAT("Custom");

    val usesApiKey get() = this == OPENAI || this == GEMINI || this == COMPAT
    val streamsAudio get() = this == OPENAI || this == GEMINI
}

enum class GeminiVoice(val title: String) {
    LIVE("Gemini Live"), DUPLEX("Gemini Live Duplex")
}

enum class GeminiVision(val title: String, val model: String?) {
    CONTROLS("Live tools only", null),
    FLASH("Computer Use · Flash", "gemini-3.8-flash"),
    LITE("Computer Use · Flash-Lite", "gemini-3.5-flash-lite")
}

/** Speech language sent to Gemini Live. AUTO omits it so Gemini follows the language the user speaks. */
enum class SpeechLanguage(val title: String, val code: String?) {
    AUTO("Автоматически (по моей речи)", null),
    RUSSIAN("Русский", "ru-RU"),
    PERSIAN("فارси · Персидский", "fa-IR"),
    ENGLISH_US("Английский (США)", "en-US"),
    ENGLISH_IN("Английский (Индия)", "en-IN"),
    DEVICE("Язык телефона", null);

    fun resolve(): String? = if (this == DEVICE) java.util.Locale.getDefault().toLanguageTag() else code
}

/** Live screen video (MediaProjection) capture rate. */
internal object VideoRate {
    const val DEFAULT_FPS = 10
    val choices = listOf(1, 2, 5, 10, 15, 30)
}

enum class OpenAiVoice(val title: String, val model: String) {
    REALTIME("GPT Realtime", "gpt-realtime-2.1"), LIVE("GPT-Live 1.2", "gpt-live-1.2")
}

/** The user's explicit choice is the only provider a task is allowed to contact. */
class Planner(private val app: Skytaps) {
    private val preferences = app.getSharedPreferences("provider", Context.MODE_PRIVATE)
    private val voice = MutableStateFlow(
        OpenAiVoice.entries.firstOrNull { it.name == preferences.getString("voice", null) } ?: OpenAiVoice.REALTIME
    )
    val openAiVoice = voice.asStateFlow()
    // Build #290 used the native Gemini Live transport, not the experimental Duplex path.
    private val savedGeminiVoice = preferences.getString("gemini-voice", null)
    private val gemini = MutableStateFlow(
        if (savedGeminiVoice == GeminiVoice.DUPLEX.name) GeminiVoice.LIVE
        else GeminiVoice.entries.firstOrNull { it.name == savedGeminiVoice } ?: GeminiVoice.LIVE
    )
    val geminiVoice = gemini.asStateFlow()
    private fun initialMode(): Mode {
        val provider = preferences.getString("provider", null)
        val saved = if (provider != null || preferences.contains("skydive")) {
            Mode.restore(provider, voice.value, preferences.getString("gemini-voice", null),
                preferences.getBoolean("skydive", false))
        } else null
        val setupComplete = app.getSharedPreferences("setup", Context.MODE_PRIVATE).getBoolean("complete", false)
        return Mode.initial(saved, setupComplete)
    }

    private val currentMode = MutableStateFlow(initialMode())
    val mode = currentMode.asStateFlow()
    private val selection = MutableStateFlow(currentMode.value.provider)
    val selected = selection.asStateFlow()
    // Hands-free by default: replies are spoken.
    private val speech = MutableStateFlow(preferences.getBoolean("gemini-speak", true))
    val geminiSpeak = speech.asStateFlow()
    private val vision = MutableStateFlow(GeminiVision.entries.firstOrNull {
        it.name == preferences.getString("gemini-vision", null)
    } ?: GeminiVision.FLASH)
    val geminiVision = vision.asStateFlow()

    private val language = MutableStateFlow(SpeechLanguage.entries.firstOrNull {
        it.name == preferences.getString("speech-language", null)
    } ?: SpeechLanguage.RUSSIAN)
    val speechLanguage = language.asStateFlow()
    fun localSpeechIsRussian(): Boolean = when (language.value) {
        SpeechLanguage.RUSSIAN -> true
        SpeechLanguage.AUTO, SpeechLanguage.DEVICE ->
            java.util.Locale.getDefault().language.equals("ru", ignoreCase = true)
        else -> false
    }
    fun chooseLanguage(value: SpeechLanguage) {
        if (value != language.value) ListeningService.stop()
        preferences.edit { putString("speech-language", value.name) }
        language.value = value
    }

    // Captions (transcripts and text replies on the floating bubble). On by default so the look is unchanged.
    private val subtitles = MutableStateFlow(preferences.getBoolean("captions", true))
    val captions = subtitles.asStateFlow()
    fun showCaptions(value: Boolean) {
        preferences.edit { putBoolean("captions", value) }
        subtitles.value = value
    }

    /** Optional model overrides. Blank uses the build #290 Gemini Live baseline. */
    private val savedLiveModel = preferences.getString("live-model", "").orEmpty()
    private val migrateExperimentalLiveModel =
        savedLiveModel.removePrefix("models/") in setOf("gemini-3.8-live", "gemini-4-live")
    private val liveModelName = MutableStateFlow(if (migrateExperimentalLiveModel) "" else savedLiveModel)
    val liveModel = liveModelName.asStateFlow()

    // Do not let a persisted experimental choice silently change the voice while the UI says Gemini Live.
    init {
        if (savedGeminiVoice == GeminiVoice.DUPLEX.name || migrateExperimentalLiveModel) {
            preferences.edit {
                if (savedGeminiVoice == GeminiVoice.DUPLEX.name)
                    putString("gemini-voice", GeminiVoice.LIVE.name)
                if (migrateExperimentalLiveModel) putString("live-model", "")
            }
        }
    }
    private val visionModelName = MutableStateFlow(preferences.getString("vision-model", "").orEmpty())
    val visionModel = visionModelName.asStateFlow()
    fun setModels(live: String, vision: String) {
        val cleanLive = live.trim().take(120).filter { it.isLetterOrDigit() || it in "-._/" }
        val cleanVision = vision.trim().take(120).filter { it.isLetterOrDigit() || it in "-._/" }
        if (cleanLive != liveModelName.value || cleanVision != visionModelName.value) ListeningService.stop()
        preferences.edit { putString("live-model", cleanLive); putString("vision-model", cleanVision) }
        liveModelName.value = cleanLive
        visionModelName.value = cleanVision
    }

    /** Live screen video through Android's screen-share consent, captured on device at up to 30 fps. */
    private val video = MutableStateFlow(preferences.getBoolean("live-video", true))
    val liveVideo = video.asStateFlow()
    fun setLiveVideo(value: Boolean) {
        preferences.edit { putBoolean("live-video", value) }
        video.value = value
    }
    private val fps = MutableStateFlow(preferences.getInt("video-fps", VideoRate.DEFAULT_FPS).coerceIn(1, 30))
    val videoFps = fps.asStateFlow()
    fun setVideoFps(value: Int) {
        val clean = value.coerceIn(1, 30)
        preferences.edit { putInt("video-fps", clean) }
        fps.value = clean
        io.github.himanshujain112.skytaps.control.FrameHub.setFps(clean)
    }
    /** True when the next session should ask for screen-share consent and stream live video frames. */
    fun wantsVideo() = video.value && images.value && currentMode.value != Mode.SKYDIVE &&
        selection.value != Provider.LOCAL

    fun speak(value: Boolean) {
        preferences.edit { putBoolean("gemini-speak", value) }
        speech.value = value
    }

    fun chooseVision(value: GeminiVision) {
        if (value != vision.value) ListeningService.stop()
        preferences.edit { putString("gemini-vision", value.name) }
        vision.value = value
    }

    fun visualModel(): GeminiVision = if (selection.value == Provider.GEMINI && images.value &&
        explained()) vision.value else GeminiVision.CONTROLS
    private val visuals = MutableStateFlow(allowedImages())
    val images = visuals.asStateFlow()

    private fun profileId() = when (selection.value) {
        Provider.OPENAI -> voice.value.model
        Provider.GEMINI -> when (gemini.value) {
            GeminiVoice.DUPLEX -> "gemini-duplex"
            GeminiVoice.LIVE -> Provider.GEMINI.name
        }
        else -> selection.value.name
    }
    // Screen images are on by default for Gemini so it can see what accessibility labels miss.
    private fun allowedImages() = preferences.getBoolean("images-${profileId()}",
        selection.value == Provider.GEMINI || selection.value == Provider.COMPAT) &&
        (selection.value == Provider.GEMINI || selection.value == Provider.COMPAT ||
            selection.value == Provider.OPENAI && voice.value == OpenAiVoice.REALTIME)

    fun shareImages(value: Boolean) {
        if (value != images.value) ListeningService.stop()
        preferences.edit { putBoolean("images-${profileId()}", value) }
        visuals.value = allowedImages()
    }

    // A new provider or an expansion of the shared data needs a separate introduction.
    private fun consentKey(): String {
        val base = "voice-consent-v2-${profileId()}-${visuals.value}"
        return if (selection.value == Provider.GEMINI)
            "$base-resume-${if (visuals.value) vision.value.name else "audio"}" else base
    }
    fun explained() = preferences.getBoolean(consentKey(), false)
    fun rememberExplanation() = preferences.edit { putBoolean(consentKey(), true) }

    fun rememberMode() {
        val value = currentMode.value
        preferences.edit {
            putString("provider", value.provider.name)
            putBoolean("skydive", value == Mode.SKYDIVE)
            value.openAi?.let { putString("voice", it.name) }
            value.gemini?.let { putString("gemini-voice", it.name) }
        }
    }

    fun select(value: Mode) {
        if (currentMode.value == value) return
        if (value !in Mode.available) return
        ListeningService.stop()
        value.openAi?.let { voice.value = it }
        value.gemini?.let { gemini.value = it }
        selection.value = value.provider
        visuals.value = allowedImages()
        currentMode.value = value
        rememberMode()
    }

    suspend fun plan(provider: Provider, body: JSONObject): String {
        if (provider != selection.value) throw UserNotice("Provider changed. Try the command again.")
        return when (provider) {
            Provider.LOCAL -> throw UserNotice("Try “Open Clock”, “Scroll down” or “Tap” followed by a label. Connect a provider for other tasks.")
            Provider.OPENAI -> app.chat.planWithKey(body)
            Provider.GEMINI -> app.gemini.plan(body)
            Provider.COMPAT -> throw UserNotice("Try the command again.")
        }
    }
}
