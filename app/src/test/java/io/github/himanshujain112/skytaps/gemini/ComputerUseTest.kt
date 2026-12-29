package io.github.himanshujain112.skytaps.gemini

import io.github.himanshujain112.skytaps.GeminiVision
import io.github.himanshujain112.skytaps.chat.UserNotice
import io.github.himanshujain112.skytaps.control.*
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ComputerUseTest {
    private val viewport = Box(10, 20, 1010, 2020)
    private val button = Item("Alarm", true, false, false, "500 1010 571 1090", "button")
    private val page = Screen("clock", 17, listOf(button))
    private fun call(args: String, name: String = "click") =
        JSONObject("""{"steps":[{"type":"function_call","name":"$name","arguments":$args}]}""")

    @Test fun onlyOptedInModelsReceiveAStatelessMobileRequest() {
        for (model in listOf(GeminiVision.LITE, GeminiVision.FLASH)) {
            val request = computerRequest("test-key", model, "Tap alarm", emptyList(), "YWJj")
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val body = JSONObject(buffer.readUtf8())
            assertEquals(model.model, body.getString("model"))
            assertFalse(body.getBoolean("store"))
            assertFalse(body.toString().contains("test-key"))
            val tool = body.getJSONArray("tools").getJSONObject(0)
            assertEquals("mobile", tool.getString("environment"))
            assertTrue(tool.getBoolean("enable_prompt_injection_detection"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            computerRequest("key", GeminiVision.CONTROLS, "anything", emptyList(), "data")
        }
    }

    @Test fun normalizedCoordinatesResolveControlsAndSupportEmptyCustomViews() {
        assertEquals(Step(Kind.TAP, 0), computerStep(call("""{"x":500,"y":500}"""), page, viewport))
        for (args in listOf("""{"x":1000,"y":500}""", """{"x":500,"y":500.5}""",
            """{"x":0,"y":0}""", """{"x":500,"y":500,"safety_decision":{"decision":"blocked"}}"""))
            assertThrows(UserNotice::class.java) { computerStep(call(args), page, viewport) }
        assertThrows(UserNotice::class.java) {
            computerStep(call("""{"x":500,"y":500}"""), page.copy(items = listOf(button, button)), viewport)
        }
        val customView = page.copy(items = listOf(button.copy(clickable = false)))
        assertEquals(Step(Kind.TAP, -1, "510 1020"),
            computerStep(call("""{"x":500,"y":500}"""), customView, viewport))
        // AIMP-like Custom Views can expose no Accessibility items at all.
        val emptyCustomView = Screen("AIMP", 18, emptyList())
        assertEquals(Step(Kind.TAP, -1, "510 1020"),
            computerStep(call("""{"x":500,"y":500}"""), emptyCustomView, viewport))
        assertEquals(Step(Kind.DRAG, -1, "510 1420 510 620"),
            computerStep(call("""{"start_x":500,"start_y":700,"end_x":500,"end_y":300}"""),
                emptyCustomView, viewport, "drag_and_drop"))
        assertThrows(UserNotice::class.java) {
            computerStep(call("""{"x":500,"y":500,"safety_decision":{"decision":"require_confirmation"}}"""),
                emptyCustomView, viewport)
        }
        // Permission prompts are no longer blocked: they are asked and answered by voice.
        val permission = page.copy(items = listOf(button.copy(label = "Allow permission")))
        assertEquals(Decision.REVIEW, decide(computerStep(call("""{"x":500,"y":500}"""), permission, viewport), permission))
        assertThrows(UserNotice::class.java) {
            computerStep(call("""{"x":500,"y":500}"""), page.copy(items = listOf(button.copy(label = "Password"))), viewport)
        }
    }

    @Test fun honorsReviewAndRejectsMultiActionAndArbitrarySubmissions() {
        val reviewed = call("""{"x":500,"y":500,"safety_decision":{"decision":"require_confirmation"}}""")
        assertEquals(Decision.REVIEW, decide(computerStep(reviewed, page, viewport), page))
        val steps = reviewed.getJSONArray("steps")
        steps.put(steps.get(0))
        assertThrows(UserNotice::class.java) { computerStep(reviewed, page, viewport) }
        val input = page.copy(items = listOf(button.copy(editable = true, state = "focused", label = "Message")))
        val enter = call("""{"text":"hello","press_enter":true}""", "type")
        assertThrows(UserNotice::class.java) { computerStep(enter, input, viewport) }
        assertThrows(UserNotice::class.java) { computerStep(call("{}", "list_apps"), input, viewport) }
    }
}
