package io.github.himanshujain112.skytaps.live

import io.github.himanshujain112.skytaps.chat.UserNotice
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GptLiveTest {
    private val engine = GptLive("test-key")
    private val socket = FakeSocket()
    private val caller = Thread.currentThread()
    private val callbacks = Channel<String>(32)
    private var review: suspend () -> String = { "observed" }
    private val events = object : RealtimeEvents {
        private fun record(value: String) {
            assertSame(caller, Thread.currentThread())
            callbacks.trySend(value).getOrThrow()
        }
        override fun ready() = record("ready")
        override fun interrupt() = record("interrupt")
        override fun heard(text: String, final: Boolean) = record("heard $final $text")
        override fun reply(text: String) = record("reply $text")
        override fun playback(pcm: ByteArray) = record("pcm ${pcm.joinToString()}")
        override suspend fun phone(arguments: JSONObject): String {
            record("phone ${arguments.getString("action")}")
            return review()
        }
    }

    private fun session(audio: Flow<ByteArray> = emptyFlow(), check: suspend (JSONObject) -> Unit) = runBlocking {
        withTimeout(5_000) {
            val job = launch { engine.stream(socket, audio, events) }
            try {
                val start = socket.sent.receive()
                assertEquals("session.start", start.getString("type"))
                assertTrue(callbacks.tryReceive().isFailure)
                assertTrue(socket.sent.tryReceive().isFailure)
                socket.receive("""{"type":"session.started","session":{"id":"session1"}}""")
                assertEquals("ready", callbacks.receive())
                check(start.getJSONObject("session"))
            } finally {
                job.cancelAndJoin()
            }
            assertEquals("session.close", socket.sent.receive().getString("type"))
            assertTrue(socket.closed)
        }
    }

    @Test fun negotiatesLiveAndSequentialResponsesBeforeAudio() = session(flowOf(byteArrayOf(1, 2))) { config ->
        assertEquals("https://api.openai.com/v1/live/sessions", socket.request().url.toString())
        assertEquals("Bearer test-key", socket.request().header("Authorization"))
        assertEquals("gpt-live-1.2", config.getString("model"))
        val format = config.getJSONObject("audio").getJSONObject("format")
        assertEquals("audio/pcm", format.getString("type"))
        assertEquals(24000, format.getInt("rate"))
        val delegation = config.getJSONObject("delegation")
        assertEquals("responses", delegation.getString("type"))
        val backend = delegation.getJSONObject("responses")
        assertEquals("gpt-6-luna", backend.getString("model"))
        assertEquals(PhoneTool.instructions, backend.getString("instructions"))
        assertFalse(backend.getBoolean("parallel_tool_calls"))
        val tool = backend.getJSONArray("tools").getJSONObject(0)
        assertEquals("phone", tool.getString("name"))
        assertEquals(PhoneTool.schema().toString(), tool.getJSONObject("parameters").toString())
        val audio = socket.sent.receive()
        assertEquals("session.input_audio.append", audio.getString("type"))
        assertEquals("AQI=", audio.getString("audio"))
    }

    @Test fun accumulatesTranscriptFragmentsAndDecodesPlayback() = session {
        socket.receive("""{"type":"session.input_transcript.delta","start_ms":0,"end_ms":200,"delta":"go"}""")
        socket.receive("""{"type":"session.input_transcript.delta","start_ms":200,"end_ms":400,"delta":" go"}""")
        assertEquals("interrupt", callbacks.receive())
        assertEquals("heard false go", callbacks.receive())
        assertEquals("heard false go go", callbacks.receive())
        socket.receive("""{"type":"session.output_transcript.delta","start_ms":500,"end_ms":600,"delta":"All"}""")
        socket.receive("""{"type":"session.output_transcript.delta","start_ms":600,"end_ms":700,"delta":" done"}""")
        socket.receive("""{"type":"session.output_audio.delta","delta":"AQI="}""")
        assertEquals("reply All", callbacks.receive())
        assertEquals("reply All done", callbacks.receive())
        assertEquals("pcm 1, 2", callbacks.receive())
        socket.receive("""{"type":"session.input_transcript.delta","start_ms":800,"end_ms":900,"delta":"wait"}""")
        assertEquals("heard true go go", callbacks.receive())
        assertEquals("interrupt", callbacks.receive())
        assertEquals("heard false wait", callbacks.receive())
    }

    @Test fun onlyNestedCompletedItemsExecuteOnceAndResumeBackend() = session {
        socket.backend("""{"type":"response.function_call_arguments.done","arguments":"{}"}""")
        socket.backend(call("partial", "incomplete"))
        socket.receive(call("outside"))
        socket.backend(call("one"))
        socket.backend(call("one"))
        socket.backend("""{"type":"response.completed","response":{"output":[]}}""")
        assertEquals("phone observe", callbacks.receive())
        assertEquals("observed", output("one"))
        socket.backend(call("two"))
        assertEquals("phone observe", callbacks.receive())
        assertEquals("observed", output("two"))
        assertTrue(callbacks.tryReceive().isFailure)
    }

    @Test fun bargeInCancelsReviewAndRejectsLateCallsFromOldDelegation() = session {
        val cancelled = CompletableDeferred<Unit>()
        review = { try { awaitCancellation() } finally { cancelled.complete(Unit) } }
        socket.backend(call("one"))
        assertEquals("phone observe", callbacks.receive())
        socket.receive("""{"type":"session.output_audio.delta","delta":"AQI="}""")
        assertEquals("pcm 1, 2", callbacks.receive())
        socket.receive("""{"type":"session.input_transcript.delta","start_ms":0,"end_ms":100,"delta":"stop"}""")
        assertEquals("interrupt", callbacks.receive())
        assertEquals("heard false stop", callbacks.receive())
        cancelled.await()
        assertTrue(output("one").contains("Interrupted"))
        socket.backend(call("late"))
        assertTrue(output("late").contains("Interrupted"))
        review = { "ok" }
        socket.backend(call("fresh"), "next")
        assertEquals("phone observe", callbacks.receive())
        assertEquals("ok", output("fresh"))
    }

    @Test fun cancelledBackendStopsReviewWithoutSendingAContinuation() = session {
        val cancelled = CompletableDeferred<Unit>()
        review = { try { awaitCancellation() } finally { cancelled.complete(Unit) } }
        socket.backend(call("one"))
        assertEquals("phone observe", callbacks.receive())
        socket.backend("""{"type":"response.cancelled"}""")
        assertEquals("interrupt", callbacks.receive())
        cancelled.await()
        assertTrue(socket.sent.tryReceive().isFailure)
    }

    @Test fun rejectsBadAudioAndRedactsServerErrors() {
        for (frame in listOf(
            """{"type":"session.output_audio.delta","delta":"AQ=="}""",
            """{"type":"error","error":{"code":"responses_validation_failed","message":"test-key"}}"""
        )) {
            val error = assertThrows(UserNotice::class.java) {
                runBlocking {
                    val fake = FakeSocket()
                    launch {
                        fake.sent.receive()
                        fake.receive("""{"type":"session.started"}""")
                        fake.receive(frame)
                    }
                    withTimeout(5_000) { engine.stream(fake, emptyFlow(), events) }
                }
            }
            assertFalse(error.stackTraceToString().contains("test-key"))
        }
    }

    private fun call(id: String, status: String = "completed") = """
        {"type":"response.output_item.done","item":{"type":"function_call","status":"$status",
        "call_id":"$id","name":"phone","arguments":"{\"action\":\"observe\"}"}}
    """.trimIndent()

    private suspend fun output(id: String): String {
        val create = socket.sent.receive()
        assertEquals("response.item.create", create.getString("type"))
        val item = create.getJSONObject("item")
        assertEquals("function_call_output", item.getString("type"))
        assertEquals(id, item.getString("call_id"))
        assertEquals("response.create", socket.sent.receive().getString("type"))
        return item.getString("output")
    }

    private class FakeSocket : WebSocket, WebSocket.Factory {
        private lateinit var listener: WebSocketListener
        private lateinit var handshake: Request
        val sent = Channel<JSONObject>(16)
        var closed = false

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            handshake = request
            this.listener = listener
            listener.onOpen(this, Response.Builder().request(request).code(101)
                .protocol(Protocol.HTTP_1_1).message("Switching Protocols").build())
            return this
        }

        fun receive(text: String) = listener.onMessage(this, text)
        fun backend(event: String, delegation: String = "first") =
            receive("""{"type":"response.event","delegation_id":"$delegation","event":$event}""")
        override fun request() = handshake
        override fun queueSize() = 0L
        override fun send(text: String): Boolean {
            val message = JSONObject(text)
            if (message.getString("type") == "session.close") receive("""{"type":"session.closed"}""")
            return sent.trySend(message).isSuccess
        }
        override fun send(bytes: ByteString) = error("Unexpected binary frame")
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }
        override fun cancel() { closed = true }
    }
}
