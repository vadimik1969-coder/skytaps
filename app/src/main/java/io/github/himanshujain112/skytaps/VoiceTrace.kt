package io.github.himanshujain112.skytaps

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import org.json.JSONObject

/** Debug-only diagnostics. Transcript capture is explicitly enabled for test builds; secrets are masked. */
internal fun Context.voiceTrace(event: String) {
    if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
    val line = System.currentTimeMillis().toString() + " " + event + "\n"
    Log.d("SkytapsVoice", event)
    runCatching {
        val dir = File(cacheDir, "capture").apply { mkdirs() }
        val file = File(dir, "voice-trace.txt")
        synchronized(VoiceTraceLock) {
            if (file.length() > 256 * 1024) {
                val old = file.readLines().takeLast(1200)
                file.writeText(old.joinToString("\n", postfix = "\n"))
            }
            file.appendText(line)
        }
    }
}


internal fun redactDiagnosticText(value: String): String {
    var safe = value.take(320)
    safe = safe.replace(
        Regex("(?i)\\b(password|пароль|passcode|код подтверждения|код доступа|pin|пин)\\b\\s*(?:is|:|=)?\\s*[\\p{L}\\p{N}._-]+"),
        "$1 [REDACTED]"
    )
    safe = safe.replace(Regex("(?i)[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}"), "[EMAIL]")
    return safe
}

/** Final user speech only; interim hypotheses are deliberately excluded. */
internal fun Context.voiceTraceTranscript(text: String) {
    if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
    voiceTrace("user transcript final: \"" + redactDiagnosticText(text) + "\"")
}

/** Target control and policy outcome; text is bounded and sensitive tokens are redacted. */
internal fun Context.voiceTraceActionPolicy(targetText: String, policyResult: String) {
    if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
    val safeTarget = redactDiagnosticText(targetText).replace(Regex("[\\r\\n\\t]"), " ").take(120)
    val safeDecision = policyResult.takeIf { it in setOf("RUN", "REVIEW", "BLOCK") } ?: "UNKNOWN"
    voiceTrace("action_policy target_text=\\"$safeTarget\\" policy_result=$safeDecision")
}

/** Log the structured phone-tool request with sensitive fields masked. */
internal fun Context.voiceTraceToolCall(arguments: JSONObject) {
    if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
    val safe = runCatching {
        val copy = JSONObject(arguments.toString())
        val names = copy.keys().asSequence().toList()
        names.forEach { key ->
            if (Regex("(?i).*(password|passcode|pin|otp|secret|token|authorization|api.?key|verification.?code).*").matches(key)) {
                copy.put(key, "[REDACTED]")
            } else if (copy.opt(key) is String) {
                copy.put(key, redactDiagnosticText(copy.optString(key)))
            }
        }
        copy.toString().take(700)
    }.getOrDefault("{\"unavailable\":true}")
    voiceTrace("gemini phone tool request args=$safe")
}

private val VoiceTraceLock = Any()

internal fun Context.shareVoiceTrace() {
    val file = File(cacheDir, "capture/voice-trace.txt")
    if (!file.exists() || file.length() == 0L) {
        voiceTrace("diagnostic export requested; log is empty")
        file.parentFile?.mkdirs()
        file.writeText(System.currentTimeMillis().toString() + " diagnostic log created\n")
    }
    val uri = FileProvider.getUriForFile(this, packageName + ".capture", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "SkyTaps diagnostic log")
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    startActivity(Intent.createChooser(send, "Отправить журнал диагностики").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}