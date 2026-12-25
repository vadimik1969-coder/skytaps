package io.github.himanshujain112.skytaps.diagnostics

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Builds the protocol result locally. The caller must preview the returned JSON
 * and obtain the user's approval before any future upload implementation.
 */
internal class DiagnosticReportBuilder(
    private val context: Context,
    private val store: DiagnosticStore
) {
    fun build(requestId: String): JSONObject {
        require(REQUEST_ID.matches(requestId)) { "Invalid diagnostic request ID" }

        val events = JSONArray()
        store.snapshot().forEach { event ->
            val item = JSONObject()
                .put("timestamp", Instant.ofEpochMilli(event.timestampEpochMs).toString())
                .put("category", event.code.category.wireValue)
                .put("code", event.code.wireValue)
            event.durationMs?.let { item.put("duration_ms", it) }
            item.put("verified", event.verified ?: JSONObject.NULL)
            events.put(item)
        }

        return JSONObject()
            .put("request_id", requestId)
            .put("status", "completed")
            .put("created_at", Instant.now().toString())
            .put("app_version", appVersion())
            .put("events", events)
            .put(
                "redaction_summary",
                "Allowlisted event codes and timing only; no speech, screen content, or identifiers."
            )
    }

    @Suppress("DEPRECATION")
    private fun appVersion(): String {
        val info: PackageInfo = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        return info.versionName?.take(40) ?: "unknown"
    }

    private companion object {
        val REQUEST_ID = Regex("^[a-zA-Z0-9_-]{8,80}$")
    }
}
