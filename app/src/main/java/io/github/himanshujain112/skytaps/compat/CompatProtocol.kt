package io.github.himanshujain112.skytaps.compat

import io.github.himanshujain112.skytaps.chat.UserNotice
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Request and response shapes for any OpenAI-compatible Chat Completions endpoint (`POST {base}/chat/completions`,
 * `GET {base}/models`). Pure functions so they can be unit tested without a network.
 */
internal object CompatProtocol {
    /** The phone actions a model may call. Mirrors the Gemini Live phone tool, plus point/swipe for vision. */
    val actions = listOf(
        "tap", "long_press", "type", "search", "down", "up", "drag", "custom_action",
        "tap_point", "long_press_point", "swipe", "launch", "back", "home", "recents", "notifications",
        "quick_settings", "close_shade", "scroll_until", "wait", "watch", "confirm", "ask", "done"
    )

    fun phoneTool(): JSONObject {
        fun field(type: String, description: String) = JSONObject().put("type", type).put("description", description)
        val properties = JSONObject()
            .put("action", field("string", "Exactly one action.").put("enum", JSONArray(actions)))
            .put("target", field("integer", "Control id from the screen list for tap, long_press, type, search, up, down, drag or custom_action."))
            .put("destination", field("integer", "Control id to drop onto, for drag."))
            .put("x", field("integer", "Horizontal position on the screenshot, 0 (left) to 1000 (right), for *_point and swipe start."))
            .put("y", field("integer", "Vertical position on the screenshot, 0 (top) to 1000 (bottom), for *_point and swipe start."))
            .put("x2", field("integer", "Swipe end, 0 to 1000."))
            .put("y2", field("integer", "Swipe end, 0 to 1000."))
            .put("text", field("string", "Text to type, search query, app name for launch, action name for custom_action, " +
                "label/top/bottom for scroll_until, the moment to wait for with watch, the question for ask, or the " +
                "final short reply for done (in the user's language)."))
            .put("then", field("string", "For watch: what to do when the moment appears (pause, mute, screenshot or a short instruction)."))
            .put("sensitive", field("boolean", "True only for payments, messages to other people, account or security changes or a factory reset."))
        val parameters = JSONObject().put("type", "object").put("properties", properties)
            .put("required", JSONArray().put("action"))
        return JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", "phone").put("description", "Perform one action on the Android phone, or finish with done/ask.")
            .put("parameters", parameters))
    }

    fun memoryTool(): JSONObject {
        val properties = JSONObject()
            .put("action", JSONObject().put("type", "string").put("enum", JSONArray(listOf("remember", "recall", "forget", "forget_all"))))
            .put("text", JSONObject().put("type", "string").put("description", "The fact to keep, or words to recall or forget."))
        return JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", "memory").put("description", "Save, look up or delete facts about the user, stored encrypted on this phone.")
            .put("parameters", JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray().put("action"))))
    }

    /** A user turn with optional screenshot, as Chat Completions content parts. */
    fun userContent(text: String, jpegBase64: String?): Any =
        if (jpegBase64 == null) text else JSONArray()
            .put(JSONObject().put("type", "text").put("text", text))
            .put(JSONObject().put("type", "image_url").put("image_url",
                JSONObject().put("url", "data:image/jpeg;base64,$jpegBase64")))

    fun body(
        model: String, system: String, dialogue: List<Pair<String, String>>, user: Any,
        tools: Boolean, memory: Boolean, disableThinking: Boolean, maxTokens: Int = 700
    ): JSONObject {
        require(model.isNotBlank())
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        for ((role, text) in dialogue) messages.put(JSONObject().put("role", role).put("content", text))
        messages.put(JSONObject().put("role", "user").put("content", user))
        val body = JSONObject().put("model", model).put("messages", messages)
            .put("max_tokens", maxTokens).put("temperature", 0.2).put("stream", false)
        if (tools) {
            val list = JSONArray().put(phoneTool())
            if (memory) list.put(memoryTool())
            body.put("tools", list).put("tool_choice", "auto")
        }
        // Optional, for reasoning models served through chat templates that accept it.
        if (disableThinking) body.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        return body
    }

    /** What the model asked for: a tool call (name + JSON arguments) or plain text. */
    data class Reply(val tool: String?, val arguments: JSONObject?, val text: String)

    fun parseReply(response: JSONObject): Reply {
        response.optJSONObject("error")?.let { throw UserNotice(errorMessage(it)) }
        val choice = response.optJSONArray("choices")?.optJSONObject(0)
            ?: throw UserNotice("The model returned no answer.")
        choice.optJSONObject("error")?.let { throw UserNotice(errorMessage(it)) }
        if (choice.optString("finish_reason") == "error")
            throw UserNotice("The provider returned an error (finish_reason=error).")
        val message = choice.optJSONObject("message")
            ?: throw UserNotice("The model returned no answer.")
        val text = stripThinking(message.optString("content").takeUnless { message.isNull("content") }.orEmpty())
        val call = message.optJSONArray("tool_calls")?.optJSONObject(0)?.optJSONObject("function")
        if (call != null) {
            val name = call.optString("name")
            val raw = call.opt("arguments")
            val args = when (raw) {
                is JSONObject -> raw
                is String -> runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrNull()
                else -> null
            } ?: throw UserNotice("The model sent an unreadable action.")
            return Reply(name, args, text)
        }
        // Fallback for models without tool calling: a JSON action in the text.
        extractJson(text)?.let { json ->
            if (json.has("action")) {
                val name = if (json.optString("tool") == "memory" ||
                    json.optString("action") in setOf("remember", "recall", "forget", "forget_all")) "memory" else "phone"
                return Reply(name, json, text)
            }
        }
        return Reply(null, null, text.trim())
    }

    private val thinking = Regex("(?is)<think>.*?</think>|<thinking>.*?</thinking>")
    fun stripThinking(text: String) = text.replace(thinking, "").let {
        // An unterminated think block (cut off by max_tokens) carries no answer.
        val open = it.indexOf("<think>", ignoreCase = true)
        if (open >= 0) it.substring(0, open) else it
    }.trim()

    /** First balanced JSON object in free text, including inside a ```json fence. */
    fun extractJson(text: String): JSONObject? {
        var start = text.indexOf('{')
        while (start >= 0) {
            val parsed = runCatching { JSONTokener(text.substring(start)).nextValue() as? JSONObject }.getOrNull()
            if (parsed != null) return parsed
            start = text.indexOf('{', start + 1)
        }
        return null
    }

    /** Preserve OpenRouter's structured provider diagnostics instead of hiding them behind a generic message. */
    fun errorMessage(error: JSONObject): String {
        val message = error.optString("message").take(180)
        val metadata = error.optJSONObject("metadata")
        val details = mutableListOf<String>()
        val code = error.opt("code")?.toString()?.takeUnless { it == "null" || it == "0" }
        if (!code.isNullOrBlank()) details += "code=$code"
        metadata?.optString("provider_name")?.takeIf { it.isNotBlank() }?.let { details += "provider=$it" }
        metadata?.optString("error_type")?.takeIf { it.isNotBlank() }?.let { details += "type=$it" }
        metadata?.optString("provider_code")?.takeIf { it.isNotBlank() }?.let { details += "provider_code=$it" }
        metadata?.opt("raw")?.let { raw ->
            if (raw != JSONObject.NULL) {
                val rawText = when (raw) {
                    is JSONObject, is JSONArray -> raw.toString()
                    else -> raw.toString()
                }.take(220)
                if (rawText.isNotBlank()) details += "details=$rawText"
            }
        }
        val headline = if (message.isBlank()) "The provider returned an error." else "Provider error: $message"
        return (headline + if (details.isEmpty()) "" else " [" + details.joinToString("; ") + "]").take(480)
    }

    fun parseModels(response: JSONObject): List<String> {
        val data = response.optJSONArray("data") ?: response.optJSONArray("models") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            (data.opt(i) as? JSONObject)?.optString("id")?.takeIf { it.isNotBlank() } ?: (data.opt(i) as? String)
        }.distinct().sorted()
    }

    /** Normalises a user-entered base URL: https only, no trailing slash or endpoint path. */
    fun normalizeBase(raw: String): String {
        var url = raw.trim().trimEnd('/')
        for (suffix in listOf("/chat/completions", "/completions", "/models")) url = url.removeSuffix(suffix)
        val parsed = runCatching { java.net.URI(url) }.getOrNull()
        if (parsed == null || parsed.scheme?.lowercase() != "https" || parsed.host.isNullOrBlank() ||
            parsed.userInfo != null || parsed.query != null || parsed.fragment != null)
            throw UserNotice("Enter an https base URL, for example https://host/v1.")
        return url
    }

    /** Errors that mean the model or endpoint does not accept images. */
    fun rejectsImages(status: Int, body: String): Boolean = (status == 400 || status == 415 || status == 422) &&
        Regex("(?i)image|vision|multimodal|image_url|content.*(type|part)").containsMatchIn(body)

    /** Errors that mean the endpoint does not accept tools. */
    fun rejectsTools(status: Int, body: String): Boolean = (status == 400 || status == 415 || status == 422) &&
        Regex("(?i)tool|function").containsMatchIn(body)

    fun rejectsThinkingFlag(status: Int, body: String): Boolean = (status == 400 || status == 415 || status == 422) &&
        Regex("(?i)chat_template_kwargs|enable_thinking|unrecognized|unknown (field|parameter)|extra").containsMatchIn(body)
}
