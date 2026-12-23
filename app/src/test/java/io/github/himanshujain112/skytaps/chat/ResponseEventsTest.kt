package io.github.himanshujain112.skytaps.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ResponseEventsTest {
    @Test fun waitsForTerminalSuccess() {
        val stream = ResponseEvents()
        assertNull(stream.accept("event: response.output_text.delta"))
        assertNull(stream.accept("""data: {"type":"response.output_text.delta","delta":"go"}"""))
        assertNull(stream.accept("""data: {"type":"response.output_text.delta","delta":" home"}"""))
        assertEquals("go home", stream.accept("""data: {"type":"response.completed","response":{"status":"completed"}}"""))
    }

    @Test fun interruptedOrFailedStreamNeverReturnsAnAction() {
        for (name in listOf("response.failed", "response.incomplete", "error", "response.refusal.delta")) {
            val stream = ResponseEvents()
            assertNull(stream.accept("""data: {"type":"response.output_text.delta","delta":"tap"}"""))
            assertThrows(UserNotice::class.java) { stream.accept("""data: {"type":"$name"}""") }
        }
        assertThrows(UserNotice::class.java) { ResponseEvents().accept("data: [DONE]") }
    }

    @Test fun usesOnlyListedAccountModels() {
        val catalog = JSONObject("""{"models":[{"visibility":"hide","slug":"private"},{"visibility":"list","slug":"shown"}]}""")
        assertEquals("shown", selectModel(catalog))
        assertThrows(UserNotice::class.java) { selectModel(JSONObject("""{"models":[]}""")) }
    }
}
