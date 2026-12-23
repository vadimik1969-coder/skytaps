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
import java.io.IOException
import java.util.Base64

class OpenAiRealtimeTest {
    private val socket = FakeSocket()
    private val engine = OpenAiRealtime("test-key")
    private val callbacks = Channel<String>(32)
    private val actions = mutableListOf<String>()
    private var decision: suspend () -> String = { "done" }
    private val caller = Thread.currentThread()
    private val events = object : RealtimeEvents {
        fun record(value: String) {
            assertSame(caller, Thread.currentThread())
            callbacks.trySend(value).getOrThrow()
        }

        override fun ready() = record("ready")
        override fun heard(text: String, final: Boolean) = record("heard $final $text")
        override fun reply(text: String) = record("reply $text")
        override fun playback(pcm: ByteArray) = record("pcm ${pcm.size} ${pcm.first()}")
        override fun interrupt() = record("interrupt")
        override suspend fun phone(arguments: JSONObject): String {
            actions.add(arguments.getString("action"))
            record("phone")
            return decision()
        }
    }

    private fun session(
        audio: Flow<ByteArray> = emptyFlow(),
        frames: Flow<String> = emptyFlow(),
        test: suspend (JSONObject) -> Unit
    ) = runBlocking {
        withTimeout(5_000) {
            val job = launch { engine.stream(socket, audio, frames, events) }
            try {
                val setup = socket.sent.receive()
                assertEquals("session.update", setup.getString("type"))
                socket.receive("""{"type":"session.created"}""")
                yield()
                assertTrue(callbacks.tryReceive().isFailure)
                assertTrue(socket.sent.tryReceive().isFailure)
                socket.receive("""{"type":"session.updated"}""")
                assertEquals("ready", callbacks.receive())
                test(setup.getJSONObject("session"))
            } finally {
                job.cancelAndJoin()
            }
            assertTrue(socket.cancelled)
        }
    }

    @Test fun configuresVoiceBeforeStreamingMicAndJpeg() = session(
        audio = flowOf(byteArrayOf(1, 2)), frames = flowOf("/9j/")
    ) { setup ->
        assertEquals("Bearer test-key", socket.request().header("Authorization"))
        assertEquals("gpt-realtime-2.1", socket.request().url.queryParameter("model"))
        assertFalse(socket.request().url.toString().contains("test-key"))
        assertEquals(PhoneTool.instructions, setup.getString("instructions"))
        val tool = setup.getJSONArray("tools").getJSONObject(0)
        assertEquals("phone", tool.getString("name"))
        assertEquals(PhoneTool.schema().toString(), tool.getJSONObject("parameters").toString())
        assertEquals("audio", setup.getJSONArray("output_modalities").getString(0))
        val audio = setup.getJSONObject("audio")
        val input = audio.getJSONObject("input")
        assertEquals(24000, input.getJSONObject("format").getInt("rate"))
        assertEquals("audio/pcm", audio.getJSONObject("output").getJSONObject("format").getString("type"))
        assertEquals("server_vad", input.getJSONObject("turn_detection").getString("type"))
        assertTrue(input.getJSONObject("turn_detection").getBoolean("interrupt_response"))
        assertTrue(input.getJSONObject("transcription").has("model"))
        val sent = List(2) { socket.sent.receive() }.associateBy { it.getString("type") }
        assertEquals("AQI=", sent.getValue("input_audio_buffer.append").getString("audio"))
        val item = sent.getValue("conversation.item.create").getJSONObject("item")
        assertEquals("user", item.getString("role"))
        val part = item.getJSONArray("content").getJSONObject(0)
        assertEquals("input_image", part.getString("type"))
        assertEquals("data:image/jpeg;base64,/9j/", part.getString("image_url"))
    }

    @Test fun assemblesTranscriptsAndTruncatesInterruptedPlayback() = session {
        socket.receive("""{"type":"input_audio_buffer.speech_started","item_id":"u"}""")
        socket.receive("""{"type":"input_audio_buffer.speech_stopped","item_id":"u"}""")
        socket.receive("""{"type":"conversation.item.input_audio_transcription.delta","item_id":"u","delta":"Hi"}""")
        socket.receive("""{"type":"conversation.item.input_audio_transcription.delta","item_id":"u","delta":"!"}""")
        socket.receive("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u","transcript":"Hi."}""")
        socket.created()
        socket.receive("""{"type":"response.output_audio_transcript.delta","response_id":"r","delta":"He"}""")
        socket.receive("""{"type":"response.output_audio_transcript.delta","response_id":"r","delta":"llo"}""")
        socket.receive("""{"type":"response.output_audio_transcript.done","response_id":"r","transcript":"Hello!"}""")
        val data = Base64.getEncoder().encodeToString(ByteArray(96_000) { -8 })
        socket.receive("""{"type":"response.output_audio.delta","response_id":"r","item_id":"a","content_index":0,"delta":"$data"}""")
        socket.receive("""{"type":"input_audio_buffer.speech_started","item_id":"next"}""")
        socket.receive("""{"type":"response.output_audio_transcript.delta","response_id":"r","delta":"stale"}""")
        socket.receive("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u","transcript":"stale"}""")
        socket.receive("""{"type":"conversation.item.input_audio_transcription.delta","item_id":"next","delta":"Stop"}""")
        assertEquals(listOf("interrupt", "heard false Hi", "heard false Hi!", "heard true Hi.",
            "reply He", "reply Hello", "reply Hello!", "pcm 96000 -8", "interrupt", "heard false Stop"),
            List(10) { callbacks.receive() })
        val truncate = socket.sent.receive()
        assertEquals("conversation.item.truncate", truncate.getString("type"))
        assertEquals("a", truncate.getString("item_id"))
        assertTrue(truncate.getInt("audio_end_ms") in 0 until 2000)
    }

    @Test fun runsOnlyCompletedCallsInOrderAndContinuesOnce() = session {
        socket.created()
        socket.receive("""{"type":"response.function_call_arguments.done","response_id":"r","call_id":"c"}""")
        socket.receive("""{"type":"response.output_item.done","response_id":"r","item":${call("c")}}""")
        socket.done(call("c"), status = "cancelled")
        socket.created("second")
        val batch = "${call("one")},${call("two")}"
        socket.done(batch, id = "second")
        socket.done(batch, id = "second")
        for (id in listOf("one", "two")) {
            val result = socket.sent.receive().getJSONObject("item")
            assertEquals("function_call_output", result.getString("type"))
            assertEquals(id, result.getString("call_id"))
            assertEquals("done", result.getString("output"))
        }
        assertEquals("response.create", socket.sent.receive().getString("type"))
        assertEquals(listOf("one", "two"), actions)
        assertTrue(socket.sent.tryReceive().isFailure)
    }

    @Test fun speechCancelsSuspendedDecisionAndDiscardsOldResponse() = session {
        val stopped = CompletableDeferred<Unit>()
        decision = {
            try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }
        socket.created()
        socket.done(call("first"))
        assertEquals("phone", callbacks.receive())
        socket.receive("""{"type":"input_audio_buffer.speech_started","item_id":"u"}""")
        assertEquals("interrupt", callbacks.receive())
        stopped.await()
        assertEquals("first", socket.sent.receive().getJSONObject("item").getString("call_id"))
        socket.receive("""{"type":"input_audio_buffer.speech_stopped","item_id":"u"}""")
        socket.done(call("stale"))
        socket.created("new")
        socket.receive("""{"type":"response.output_audio_transcript.delta","response_id":"new","delta":"OK"}""")
        assertEquals("reply OK", callbacks.receive())
        assertTrue(socket.sent.tryReceive().isFailure)
        assertEquals(listOf("first"), actions)
    }

    @Test fun rejectsIncompleteCallBeforeAnySideEffects() {
        assertThrows(UserNotice::class.java) {
            session {
                socket.created()
                socket.done("${call("one")},${call("two", "incomplete")}")
                awaitCancellation()
            }
        }
        assertTrue(actions.isEmpty())
        assertTrue(socket.cancelled)
    }

    @Test fun dropsQueuedEventsOnDisconnect() {
        assertThrows(UserNotice::class.java) {
            session {
                socket.created()
                socket.receive("""{"type":"response.output_audio_transcript.delta","response_id":"r","delta":"stale"}""")
                socket.done(call("stale"))
                socket.listener.onFailure(socket, IOException(), null)
                awaitCancellation()
            }
        }
        assertTrue(actions.isEmpty())
        assertTrue(callbacks.tryReceive().isFailure)
        assertTrue(socket.cancelled)
    }

    @Test fun refusesReplayedCallIdEvenInAnotherResponse() {
        assertThrows(UserNotice::class.java) {
            session {
                socket.created()
                socket.done(call("same"))
                socket.sent.receive()
                assertEquals("response.create", socket.sent.receive().getString("type"))
                socket.created("another")
                socket.done(call("same"), id = "another")
                awaitCancellation()
            }
        }
        assertEquals(listOf("same"), actions)
    }

    @Test fun sanitizesFailuresAndClosesSocket() {
        for (failure in listOf<(FakeSocket) -> Unit>(
            { it.receive("""{"type":"error","error":{"message":"test-key"}}""") },
            { it.receive("bad test-key") },
            { it.listener.onClosing(it, 1008, "test-key") },
            { it.listener.onFailure(it, IOException("test-key"), null) }
        )) {
            val fake = FakeSocket()
            val error = assertThrows(UserNotice::class.java) {
                runBlocking {
                    launch { failure(fake) }
                    withTimeout(5_000) { engine.stream(fake, emptyFlow(), emptyFlow(), events) }
                }
            }
            assertFalse(error.stackTraceToString().contains("test-key"))
            assertTrue(fake.cancelled)
        }
    }

    @Test fun rejectsBackloggedSocket() {
        socket.pending = 3 * 1024 * 1024L
        assertThrows(UserNotice::class.java) {
            session(audio = flowOf(byteArrayOf(1, 2))) { awaitCancellation() }
        }
        assertTrue(socket.cancelled)
    }

    private fun call(id: String, status: String = "completed") = JSONObject()
        .put("type", "function_call").put("name", "phone").put("status", status)
        .put("call_id", id).put("arguments", JSONObject().put("action", id).toString()).toString()

    private class FakeSocket : WebSocket, WebSocket.Factory {
        lateinit var listener: WebSocketListener
        private lateinit var handshake: Request
        val sent = Channel<JSONObject>(16)
        var cancelled = false
        var pending = 0L

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            handshake = request
            this.listener = listener
            listener.onOpen(this, Response.Builder().request(request).code(101)
                .protocol(Protocol.HTTP_1_1).message("Switching Protocols").build())
            return this
        }

        fun receive(text: String) = listener.onMessage(this, text)
        fun created(id: String = "r") = receive("""{"type":"response.created","response":{"id":"$id"}}""")
        fun done(output: String, status: String = "completed", id: String = "r") =
            receive("""{"type":"response.done","response":{"id":"$id","status":"$status","output":[$output]}}""")
        override fun request() = handshake
        override fun queueSize() = pending
        override fun send(text: String) = sent.trySend(JSONObject(text)).isSuccess
        override fun send(bytes: ByteString) = error("Unexpected binary frame")
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { cancelled = true }
    }
}
