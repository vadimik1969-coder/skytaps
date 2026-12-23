package io.github.himanshujain112.skytaps.assist

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import io.github.himanshujain112.skytaps.VoiceStartActivity
import io.github.himanshujain112.skytaps.live.AndroidVoice
import io.github.himanshujain112.skytaps.voiceTrace

/**
 * Lets Skytaps be chosen as the default digital assistant. Long-pressing the power or side key (or the
 * assist gesture) opens [AssistSession], which shows no window of its own: it hands off to the transparent
 * [VoiceStartActivity], which starts a hands-free voice session with the floating Nimbus over whatever app is
 * on screen and finishes immediately. There is no hotword and nothing listens before the user invokes it.
 */
class AssistService : VoiceInteractionService()

class AssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistSession(this)
}

class AssistSession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        context.voiceTrace("assistant invoked")
        try {
            startAssistantActivity(VoiceStartActivity.intent(context))
        } catch (e: RuntimeException) {
            context.voiceTrace("assistant start failed ${e.javaClass.simpleName}")
        }
        hide()
    }

    // No assist structure or screenshot is requested from the system: Skytaps reads the screen itself only
    // during a session the user started.
    override fun onHandleAssist(state: AssistState) = Unit
}

/**
 * Android expects an assistant to provide a speech recognizer, and may make it the phone's default when the
 * assistant is chosen. This one forwards every request to another installed recognizer so voice typing in other
 * apps (and Skytaps' own listening) keeps working exactly as before.
 */
class AssistRecognitionService : RecognitionService() {
    private var delegate: SpeechRecognizer? = null

    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        delegate?.destroy()
        val target = AndroidVoice.otherRecognizer(this)
        if (target == null) {
            runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
            return
        }
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this, target)
        delegate = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { runCatching { listener.readyForSpeech(params ?: Bundle()) } }
            override fun onBeginningOfSpeech() { runCatching { listener.beginningOfSpeech() } }
            override fun onRmsChanged(rmsdB: Float) { runCatching { listener.rmsChanged(rmsdB) } }
            override fun onBufferReceived(buffer: ByteArray?) { buffer?.let { runCatching { listener.bufferReceived(it) } } }
            override fun onEndOfSpeech() { runCatching { listener.endOfSpeech() } }
            override fun onError(error: Int) { runCatching { listener.error(error) } }
            override fun onResults(results: Bundle?) { runCatching { listener.results(results ?: Bundle()) } }
            override fun onPartialResults(partialResults: Bundle?) { runCatching { listener.partialResults(partialResults ?: Bundle()) } }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        recognizer.startListening(recognizerIntent)
    }

    override fun onStopListening(listener: Callback) {
        delegate?.stopListening()
    }

    override fun onCancel(listener: Callback) {
        delegate?.cancel()
    }

    override fun onDestroy() {
        delegate?.destroy()
        delegate = null
        super.onDestroy()
    }
}
