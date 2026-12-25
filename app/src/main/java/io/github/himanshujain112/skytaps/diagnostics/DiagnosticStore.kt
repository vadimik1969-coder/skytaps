package io.github.himanshujain112.skytaps.diagnostics

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Small, app-private diagnostic history. It stores only typed allowlisted events.
 * No network access is performed by this class.
 */
internal class DiagnosticStore(context: Context) {
    private val lock = Any()
    private val directory = File(context.filesDir, "diagnostics")
    private val eventsFile = File(directory, "events.jsonl")

    fun record(event: DiagnosticEvent) {
        synchronized(lock) {
            val events = readEvents().takeLast(MAX_EVENTS - 1) + event
            writeEvents(events)
        }
    }

    fun snapshot(): List<DiagnosticEvent> = synchronized(lock) {
        readEvents()
    }

    fun clear() {
        synchronized(lock) {
            if (eventsFile.exists()) eventsFile.delete()
        }
    }

    private fun readEvents(): List<DiagnosticEvent> {
        if (!eventsFile.isFile) return emptyList()
        return runCatching {
            eventsFile.readLines(Charsets.UTF_8)
                .asSequence()
                .filter { it.isNotBlank() }
                .mapNotNull(::decode)
                .takeLast(MAX_EVENTS)
                .toList()
        }.getOrDefault(emptyList())
    }

    private fun decode(line: String): DiagnosticEvent? = runCatching {
        val json = JSONObject(line)
        val codeName = json.getString("code")
        val code = DiagnosticCode.values().firstOrNull { it.wireValue == codeName }
            ?: return null
        val duration = if (json.has("duration_ms")) json.getLong("duration_ms") else null
        val verified = if (!json.has("verified") || json.isNull("verified")) null
            else json.getBoolean("verified")
        DiagnosticEvent(
            timestampEpochMs = json.getLong("timestamp_epoch_ms"),
            code = code,
            durationMs = duration,
            verified = verified
        )
    }.getOrNull()

    private fun writeEvents(events: List<DiagnosticEvent>) {
        directory.mkdirs()
        val lines = events.takeLast(MAX_EVENTS).map(::encode)
        var output = lines.joinToString(separator = "\n", postfix = if (lines.isEmpty()) "" else "\n")
        while (output.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES && lines.isNotEmpty()) {
            val reduced = lines.drop(1)
            output = reduced.joinToString(separator = "\n", postfix = if (reduced.isEmpty()) "" else "\n")
            if (reduced.isEmpty()) break
            // The next write is already bounded by the maximum event count.
            if (output.toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES) break
            return writeEvents(reduced.mapNotNull(::decode))
        }

        val temporary = File(directory, "events.jsonl.tmp")
        temporary.writeText(output, Charsets.UTF_8)
        if (eventsFile.exists() && !eventsFile.delete()) {
            temporary.delete()
            return
        }
        if (!temporary.renameTo(eventsFile)) {
            eventsFile.writeText(output, Charsets.UTF_8)
            temporary.delete()
        }
    }

    private fun encode(event: DiagnosticEvent): String {
        val json = JSONObject()
            .put("timestamp_epoch_ms", event.timestampEpochMs)
            .put("category", event.code.category.wireValue)
            .put("code", event.code.wireValue)
        event.durationMs?.let { json.put("duration_ms", it) }
        json.put("verified", event.verified ?: JSONObject.NULL)
        return json.toString()
    }

    private companion object {
        const val MAX_EVENTS = 512
        const val MAX_FILE_BYTES = 128 * 1024
    }
}
