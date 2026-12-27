package io.github.himanshujain112.skytaps.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticSanitizerTest {
    @Test
    fun redactsSensitiveKeysAtEveryObjectDepth() {
        val input = JSONObject()
            .put("safe", "ordinary")
            .put("payload", JSONObject()
                .put("headers", JSONObject().put("Authorization", "Bearer top-secret"))
                .put("nested", JSONArray().put(JSONObject().put("api_key", "private-value"))))
        val result = JSONObject(DiagnosticSanitizer.redact(input.toString()))

        assertEquals("ordinary", result.getString("safe"))
        assertEquals("[REDACTED]", result.getJSONObject("payload")
            .getJSONObject("headers").getString("Authorization"))
        assertEquals("[REDACTED]", result.getJSONObject("payload")
            .getJSONArray("nested").getJSONObject(0).getString("api_key"))
        assertFalse(result.toString().contains("top-secret"))
        assertFalse(result.toString().contains("private-value"))
    }

    @Test
    fun redactsSensitiveValuesInsideArraysAndNestedStrings() {
        val input = JSONArray()
            .put(JSONObject().put("items", JSONArray()
                .put(JSONObject().put("session_token", "abc123"))
                .put("contact user@example.com")))
        val result = JSONArray(DiagnosticSanitizer.redact(input.toString()))

        val text = result.toString()
        assertFalse(text.contains("abc123"))
        assertFalse(text.contains("user@example.com"))
        assertTrue(text.contains("[REDACTED]"))
        assertTrue(text.contains("[EMAIL]"))
    }

    @Test
    fun redactsJsonEncodedInsideNestedStringValues() {
        val inner = """{"config":{"refresh_token":"nested-secret","label":"safe"}}"""
        val input = JSONObject().put("tool_payload", inner)
        val result = JSONObject(DiagnosticSanitizer.redact(input.toString()))
        val nested = JSONObject(result.getString("tool_payload"))
        assertEquals("[REDACTED]", nested.getJSONObject("config").getString("refresh_token"))
        assertEquals("safe", nested.getJSONObject("config").getString("label"))
        assertFalse(result.toString().contains("nested-secret"))
    }

    @Test
    fun redactsSecretsInPlainTextAndLimitsOutput() {
        val safe = DiagnosticSanitizer.redact(
            "пароль: qwerty token=abc123 Authorization: Bearer bearer-secret user@example.com",
            limit = 80
        )
        assertFalse(safe.contains("qwerty"))
        assertFalse(safe.contains("abc123"))
        assertFalse(safe.contains("user@example.com"))
        assertFalse(safe.contains("bearer-secret"))
        assertTrue(safe.length <= 80)
    }
}
