package io.github.himanshujain112.skytaps

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File

/** Fixed event names, enums and timings only. Never store transcripts, model payloads or screen data. */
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