package io.github.himanshujain112.skytaps.chat

import org.json.JSONObject

internal fun selectModel(catalog: JSONObject): String {
    val models = catalog.optJSONArray("models") ?: throw UserNotice("No ChatGPT models available.")
    for (index in 0 until models.length()) {
        val model = models.getJSONObject(index)
        if (model.optString("visibility") == "list" && model.optString("slug").isNotBlank())
            return model.getString("slug")
    }
    throw UserNotice("No models available for this ChatGPT plan.")
}

/** A partial stream must never authorize a phone action. */
internal class ResponseEvents {
    private val text = StringBuilder()

    fun accept(line: String): String? {
        if (!line.startsWith("data:")) return null
        val data = line.substring(5).trim()
        if (data == "[DONE]") throw UserNotice("ChatGPT ended the stream without confirming the response.")
        val event = JSONObject(data)
        when (event.getString("type")) {
            "response.output_text.delta" -> {
                text.append(event.getString("delta"))
                if (text.length > 4096) throw UserNotice("ChatGPT returned too much text to act on safely.")
            }
            "response.completed" -> {
                val response = event.optJSONObject("response")
                if (response?.optString("status", "completed") == "completed" && text.isNotBlank())
                    return text.toString()
                throw UserNotice("No usable response from ChatGPT.")
            }
            "response.failed", "response.incomplete", "response.refusal.delta", "error" ->
                throw UserNotice("ChatGPT could not finish. Check plan usage or try a simpler request.")
        }
        return null
    }
}
