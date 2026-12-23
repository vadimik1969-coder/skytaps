package io.github.himanshujain112.skytaps.compat

import io.github.himanshujain112.skytaps.chat.UserNotice
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CompatProtocolTest {
    @Test fun buildsAChatCompletionWithImageToolsAndOptionalThinkingFlag() {
        val body = CompatProtocol.body("my-model", "system", listOf("user" to "hi", "assistant" to "hello"),
            CompatProtocol.userContent("Request: open maps", "QUJD"), tools = true, memory = true, disableThinking = true)
        assertEquals("my-model", body.getString("model"))
        val messages = body.getJSONArray("messages")
        assertEquals(4, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        val parts = messages.getJSONObject(3).getJSONArray("content")
        assertEquals("text", parts.getJSONObject(0).getString("type"))
        assertEquals("data:image/jpeg;base64,QUJD", parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
        val tools = body.getJSONArray("tools")
        assertEquals(listOf("phone", "memory"), (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function").getString("name") })
        assertFalse(body.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"))
        val plain = CompatProtocol.body("m", "s", emptyList(), CompatProtocol.userContent("x", null), false, false, false)
        assertEquals("x", plain.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertFalse(plain.has("tools") || plain.has("chat_template_kwargs"))
        assertThrows(IllegalArgumentException::class.java) { CompatProtocol.body(" ", "s", emptyList(), "x", false, false, false) }
    }

    @Test fun parsesToolCallsAndFallsBackToJsonInText() {
        val call = JSONObject("""{"choices":[{"message":{"content":null,"tool_calls":[{"id":"1","type":"function",
            "function":{"name":"phone","arguments":"{\"action\":\"tap\",\"target\":3}"}}]}}]}""")
        val reply = CompatProtocol.parseReply(call)
        assertEquals("phone", reply.tool)
        assertEquals(3, reply.arguments!!.getInt("target"))
        val fenced = JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message",
            JSONObject().put("content", "<think>let me see</think>Sure.\n```json\n{\"action\":\"launch\",\"text\":\"YouTube\"}\n```"))))
        val fallback = CompatProtocol.parseReply(fenced)
        assertEquals("phone", fallback.tool)
        assertEquals("YouTube", fallback.arguments!!.getString("text"))
        val memory = CompatProtocol.parseReply(JSONObject("""{"choices":[{"message":{"content":"{\"action\":\"remember\",\"text\":\"dog is Chiko\"}"}}]}"""))
        assertEquals("memory", memory.tool)
        val text = CompatProtocol.parseReply(JSONObject("""{"choices":[{"message":{"content":"<think>x</think> سلام! "}}]}"""))
        assertNull(text.tool)
        assertEquals("سلام!", text.text)
        assertThrows(UserNotice::class.java) { CompatProtocol.parseReply(JSONObject("""{"error":{"message":"bad key"}}""")) }
        assertThrows(UserNotice::class.java) { CompatProtocol.parseReply(JSONObject("""{"choices":[{"message":{"content":""},"error":{"code":502,"message":"","metadata":{"provider_name":"ExampleProvider","error_type":"provider_unavailable","raw":"upstream disconnected"}}}] }""")) }
        assertThrows(UserNotice::class.java) { CompatProtocol.parseReply(JSONObject("""{"choices":[{"finish_reason":"error","message":{"content":""}}]}""")) }
        assertThrows(UserNotice::class.java) { CompatProtocol.parseReply(JSONObject("""{"choices":[]}""")) }
        val diagnostic = CompatProtocol.errorMessage(JSONObject("""{"code":502,"message":"","metadata":{"provider_name":"ExampleProvider","error_type":"provider_unavailable","raw":"upstream disconnected"}}"""))
        assertTrue(diagnostic.contains("provider=ExampleProvider"))
        assertTrue(diagnostic.contains("type=provider_unavailable"))
        assertTrue(diagnostic.contains("upstream disconnected"))
    }

    @Test fun normalisesBaseUrlsAndListsModels() {
        assertEquals("https://api.example.com/v1", CompatProtocol.normalizeBase(" https://api.example.com/v1/chat/completions/ "))
        assertEquals("https://h.example/v1", CompatProtocol.normalizeBase("https://h.example/v1/models"))
        for (bad in listOf("http://h.example/v1", "ftp://x", "https://user:pw@h.example/v1", "", "https://h/v1?x=1"))
            assertThrows(bad, UserNotice::class.java) { CompatProtocol.normalizeBase(bad) }
        val models = CompatProtocol.parseModels(JSONObject("""{"data":[{"id":"b-model"},{"id":"a-model"},{"id":"a-model"}]}"""))
        assertEquals(listOf("a-model", "b-model"), models)
        assertTrue(CompatProtocol.parseModels(JSONObject("{}")).isEmpty())
    }

    @Test fun recognisesCapabilityErrors() {
        assertTrue(CompatProtocol.rejectsImages(400, """{"error":{"message":"image_url is not supported by this model"}}"""))
        assertFalse(CompatProtocol.rejectsImages(401, "image"))
        assertTrue(CompatProtocol.rejectsTools(400, "tools are not supported"))
        assertTrue(CompatProtocol.rejectsThinkingFlag(400, "Unrecognized request argument: chat_template_kwargs"))
        assertEquals("a b", CompatProtocol.stripThinking("a b<think>unfinished"))
    }
}
