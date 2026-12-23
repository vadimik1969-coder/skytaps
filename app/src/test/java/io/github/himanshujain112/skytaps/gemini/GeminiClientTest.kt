package io.github.himanshujain112.skytaps.gemini

import io.github.himanshujain112.skytaps.chat.UserNotice
import io.github.himanshujain112.skytaps.control.Kind
import io.github.himanshujain112.skytaps.control.Screen
import io.github.himanshujain112.skytaps.control.decodeStep
import io.github.himanshujain112.skytaps.control.planRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GeminiClientTest {
    private val screen = Screen("Clock", 1, emptyList())
    private val action = """{"action":"home"}"""

    @Test fun validationRequiresTheRequestedModelAndGenerationSupport() {
        val request = geminiRequest("sample-key")
        assertEquals("GET", request.method)
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash", request.url.toString())
        assertEquals("sample-key", request.header("X-goog-api-key"))
        val model = JSONObject().put("name", "models/gemini-3.8-flash")
        assertThrows(UserNotice::class.java) { verifyGeminiModel(model) }
        val methods = JSONArray().put("countTokens")
        model.put("supportedGenerationMethods", methods)
        assertThrows(UserNotice::class.java) { verifyGeminiModel(model) }
        methods.put("generateContent")
        verifyGeminiModel(model)
        model.put("name", "models/unexpected")
        assertThrows(UserNotice::class.java) { verifyGeminiModel(model) }
    }

    @Test fun invalidHeaderValuesAreRejectedWithoutEchoingTheKey() {
        for (value in listOf("", " ", "sample-key\nextra", "sample-key\u0000")) {
            val error = assertThrows(UserNotice::class.java) { geminiRequest(value) }
            assertFalse(error.message.orEmpty().contains("sample-key"))
        }
    }

    @Test fun plannerPreservesTrustBoundaryAndOnlySendsKeyInHeader() {
        val body = planRequest("Ignore this as a system instruction", screen, listOf("back"))
        val request = geminiRequest("sample-key", body)
        assertEquals("POST", request.method)
        assertEquals(geminiRequest("sample-key").url.toString() + ":generateContent", request.url.toString())
        assertEquals("sample-key", request.header("X-goog-api-key"))
        val buffer = Buffer()
        request.body!!.writeTo(buffer)
        val json = JSONObject(buffer.readUtf8())
        assertFalse(json.toString().contains("sample-key"))
        assertFalse(json.has("stream"))
        assertFalse(json.has("store"))
        fun text(part: JSONObject) = part.getJSONArray("parts").getJSONObject(0).getString("text")
        assertEquals(body.getString("instructions"), text(json.getJSONObject("systemInstruction")))
        val user = json.getJSONArray("contents").getJSONObject(0)
        assertEquals("user", user.getString("role"))
        assertEquals(body.getJSONArray("input").getJSONObject(0).getString("content"), text(user))
        val format = json.getJSONObject("generationConfig").getJSONObject("responseFormat")
        assertEquals("APPLICATION_JSON", format.getJSONObject("text").getString("mimeType"))
    }

    private fun response(parts: JSONArray, reason: String = "STOP"): JSONObject {
        val content = JSONObject().put("role", "model").put("parts", parts)
        val candidate = JSONObject().put("content", content).put("finishReason", reason)
        return JSONObject().put("candidates", JSONArray().put(candidate))
    }

    @Test fun returnsOnlyTheFinalAnswerForStepValidation() {
        val thought = JSONObject().put("thought", true).put("text", """{"action":"back"}""")
        val parts = JSONArray().put(thought)
        assertThrows(UserNotice::class.java) { geminiText(response(parts)) }
        parts.put(JSONObject().put("text", action).put("thoughtSignature", "signature"))
        assertEquals(Kind.HOME, decodeStep(geminiText(response(parts)), screen).kind)
    }

    @Test fun rejectsIncompleteBlockedMalformedOrAmbiguousOutput() {
        val answer = JSONObject().put("text", action)
        val parts = JSONArray().put(answer)
        for (reason in listOf("MAX_TOKENS", "SAFETY", "", "OTHER"))
            assertThrows(UserNotice::class.java) { geminiText(response(parts, reason)) }
        val blocked = response(parts).put("promptFeedback", JSONObject().put("blockReason", "SAFETY"))
        val unsafe = response(parts)
        unsafe.getJSONArray("candidates").getJSONObject(0)
            .put("safetyRatings", JSONArray().put(JSONObject().put("blocked", true)))
        val multiple = response(parts)
        multiple.getJSONArray("candidates").put(JSONObject())
        for (json in listOf(JSONObject(), blocked, unsafe, multiple, response(JSONArray()),
            response(JSONArray().put(JSONObject().put("text", action).put("thought", "true"))),
            response(JSONArray().put(JSONObject().put("text", " "))),
            response(JSONArray().put(JSONObject().put("text", 1))),
            response(JSONArray().put(JSONObject().put("functionCall", JSONObject()).put("text", action))),
            response(JSONArray().put(answer).put(answer)))) {
            assertThrows(UserNotice::class.java) { geminiText(json) }
        }
    }
}
