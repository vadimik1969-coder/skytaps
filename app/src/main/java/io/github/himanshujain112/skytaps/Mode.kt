package io.github.himanshujain112.skytaps

/** Skydive owns its session. Standalone commands stay local while it is selected. */
enum class Mode(
    val title: String,
    val provider: Provider,
    val openAi: OpenAiVoice? = null,
    val gemini: GeminiVoice? = null
) {
    SKYDIVE("ChatGPT Skydive", Provider.LOCAL),
    GEMINI_LIVE(GeminiVoice.LIVE.title, Provider.GEMINI, gemini = GeminiVoice.LIVE),
    REALTIME(OpenAiVoice.REALTIME.title, Provider.OPENAI, openAi = OpenAiVoice.REALTIME),
    LOCAL("Локальное управление", Provider.LOCAL),
    GPT_LIVE(OpenAiVoice.LIVE.title, Provider.OPENAI, openAi = OpenAiVoice.LIVE),
    DUPLEX(GeminiVoice.DUPLEX.title, Provider.GEMINI, gemini = GeminiVoice.DUPLEX),
    COMPAT("Свой сервис (совместимый с OpenAI)", Provider.COMPAT);

    val isBeta get() = this != SKYDIVE
    // The Custom provider hears through the phone's speech recognizer, so it needs no offline model.
    val streamsAudio get() = this == SKYDIVE || provider.streamsAudio || provider == Provider.COMPAT

    companion object {
        // Keep the experimental transports restorable without offering them to new users.
        val available = listOf(SKYDIVE, GEMINI_LIVE, REALTIME, LOCAL, COMPAT)

        // Older installs could finish setup without saving a provider.
        fun initial(saved: Mode?, setupComplete: Boolean) = saved ?: if (setupComplete) LOCAL else SKYDIVE

        // Retired text-only choices must never implicitly start streaming a microphone.
        fun restore(provider: String?, voice: OpenAiVoice, gemini: String?, skydive: Boolean): Mode =
            if (skydive) SKYDIVE else when (provider) {
                Provider.OPENAI.name -> entries.first { it.openAi == voice }
                Provider.COMPAT.name -> COMPAT
                Provider.GEMINI.name -> when (gemini) {
                    null, GeminiVoice.LIVE.name -> GEMINI_LIVE
                    GeminiVoice.DUPLEX.name -> GEMINI_LIVE
                    else -> LOCAL
                }
                else -> LOCAL
            }
    }
}
