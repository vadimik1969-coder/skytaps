package io.github.himanshujain112.skytaps.live

import io.github.himanshujain112.skytaps.chat.UserNotice
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

internal class OpenAiRealtime(private val apiKey: String) : RealtimeEngine {
    override suspend fun run(audio: Flow<ByteArray>, frames: Flow<String>, events: RealtimeEvents) =
        stream(client, audio, frames, events)

    internal suspend fun stream(
        factory: WebSocket.Factory,
        audio: Flow<ByteArray>,
        frames: Flow<String>,
        events: RealtimeEvents
    ) {
        try {
            coroutineScope {
                ensureActive()
                if (apiKey.isBlank() || apiKey.any { it !in '!'..'~' }) throw UserNotice(KEY_ERROR)
                val request = Request.Builder().url("wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1")
                    .header("Authorization", "Bearer $apiKey").build()
                val listener = Listener()
                val socket = factory.newWebSocket(request, listener)
                try {
                    withTimeoutOrNull(15_000) {
                        while (listener.next().getString("type") != "session.updated") ensureActive()
                    } ?: throw UserNotice("OpenAI voice setup timed out. Try again.")
                    ensureActive()
                    events.ready()
                    launch(Dispatchers.IO) {
                        audio.collect { bytes ->
                            ensureActive()
                            if (bytes.isEmpty()) return@collect
                            if (bytes.size > 48_000 || bytes.size % 2 != 0)
                                throw UserNotice("Invalid microphone audio.")
                            val data = Base64.getEncoder().encodeToString(bytes)
                            socket.write("""{"type":"input_audio_buffer.append","audio":"$data"}""")
                        }
                    }
                    launch(Dispatchers.IO) {
                        frames.collect { jpeg ->
                            ensureActive()
                            // Prefer live audio to queuing stale screenshots.
                            if (jpeg.isBlank() || jpeg.length > MAX_FRAME || socket.queueSize() > 64 * 1024)
                                return@collect
                            val image = JSONObject().put("type", "input_image")
                                .put("image_url", "data:image/jpeg;base64,$jpeg")
                            socket.addItem(JSONObject().put("type", "message").put("role", "user")
                                .put("content", JSONArray().put(image)))
                        }
                    }
                    val session = Session(this, socket, events)
                    while (true) {
                        val message = listener.next()
                        ensureActive()
                        session.receive(message)
                    }
                } finally {
                    listener.messages.cancel()
                    socket.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UserNotice) {
            throw e
        } catch (_: Exception) {
            throw UserNotice(CONNECTION_ERROR)
        }
    }

    // The receive loop and phone job both inherit the caller's dispatcher.
    private class Session(
        private val scope: CoroutineScope,
        private val socket: WebSocket,
        private val events: RealtimeEvents
    ) {
        private var inputId: String? = null
        private var responseId: String? = null
        private var speaking = false
        private var heard = ""
        private var reply = ""
        private var playback: Playback? = null
        private var toolJob: Job? = null
        private val seen = mutableSetOf<String>()
        private val pending = mutableSetOf<String>()

        fun receive(event: JSONObject) {
            val type = event.getString("type")
            when (type) {
                "input_audio_buffer.speech_started" -> {
                    speaking = true
                    inputId = event.getString("item_id")
                    heard = ""
                    responseId = null // Server VAD cancels generation. Discard any trailing events.
                    toolJob?.cancel()
                    events.interrupt()
                    playback?.truncate(socket)
                    playback = null
                    for (id in pending) result(id, "Interrupted by new speech. Outcome unconfirmed.")
                    pending.clear()
                }
                "input_audio_buffer.speech_stopped", "input_audio_buffer.committed" -> speaking = false
                "conversation.item.input_audio_transcription.delta",
                "conversation.item.input_audio_transcription.completed" -> {
                    if (event.getString("item_id") != inputId) return
                    val final = type.endsWith(".completed")
                    heard = transcript(event, heard, final)
                    events.heard(heard, final)
                    if (final) inputId = null
                }
                "response.created" -> if (!speaking) {
                    responseId = event.getJSONObject("response").getString("id")
                    reply = ""
                }
                "response.output_audio_transcript.delta", "response.output_audio_transcript.done" -> {
                    if (event.getString("response_id") != responseId) return
                    reply = transcript(event, reply, type.endsWith(".done"))
                    events.reply(reply)
                }
                "response.output_audio.delta" -> {
                    if (event.getString("response_id") != responseId) return
                    val pcm = Base64.getDecoder().decode(event.getString("delta"))
                    if (pcm.isEmpty() || pcm.size % 2 != 0) throw UserNotice(CONNECTION_ERROR)
                    val id = event.getString("item_id")
                    if (playback?.id != id) playback = Playback(id, event.getInt("content_index"))
                    playback?.append(pcm.size)
                    events.playback(pcm)
                }
                "response.done" -> finish(event.getJSONObject("response"))
            }
        }

        private fun transcript(event: JSONObject, previous: String, final: Boolean): String {
            val text = if (final) event.getString("transcript") else previous + event.getString("delta")
            if (text.length > 64 * 1024) throw UserNotice(CONNECTION_ERROR)
            return text
        }

        private fun finish(response: JSONObject) {
            if (response.getString("id") != responseId) return
            responseId = null
            when (response.getString("status")) {
                "cancelled" -> return
                "completed" -> Unit
                else -> throw UserNotice("OpenAI couldn't finish the voice response. Try again.")
            }
            // Argument and item done events can also arrive for a cancelled response.
            val output = response.getJSONArray("output")
            val calls = (0 until output.length()).map { output.getJSONObject(it) }
                .filter { it.optString("type") == "function_call" }
            if (calls.isEmpty()) return
            if (pending.isNotEmpty()) throw UserNotice(CONNECTION_ERROR)
            for (call in calls) {
                val id = call.getString("call_id")
                if (call.optString("status") != "completed" || id.isBlank() || !seen.add(id))
                    throw UserNotice(CONNECTION_ERROR)
                pending.add(id)
            }
            toolJob = scope.launch {
                for (call in calls) {
                    ensureActive()
                    val id = call.getString("call_id")
                    val args = try {
                        JSONObject(call.getString("arguments"))
                    } catch (_: JSONException) {
                        null
                    }
                    val outputText = if (call.optString("name") == PhoneTool.NAME && args != null)
                        events.phone(args) else "Invalid phone call. No action taken."
                    ensureActive()
                    result(id, outputText)
                    pending.remove(id)
                }
                socket.write("""{"type":"response.create"}""")
            }
        }

        private fun result(id: String, text: String) {
            socket.addItem(JSONObject().put("type", "function_call_output")
                .put("call_id", id).put("output", text))
        }
    }

    // Playback exposes no device cursor. Estimate played PCM from elapsed time, excluding gaps.
    private class Playback(val id: String, private val index: Int) {
        private var end = 0L
        private var duration = 0L

        fun append(bytes: Int) {
            val nanos = bytes * 1_000_000_000L / 48_000
            end = maxOf(System.nanoTime(), end) + nanos
            duration += nanos
        }

        fun truncate(socket: WebSocket) {
            val remaining = end - System.nanoTime()
            if (remaining <= 0) return
            socket.write(JSONObject().put("type", "conversation.item.truncate").put("item_id", id)
                .put("content_index", index).put("audio_end_ms", (duration - remaining) / 1_000_000).toString())
        }
    }

    private class Listener : WebSocketListener() {
        val messages = Channel<JSONObject>(64)
        @Volatile private var failure: UserNotice? = null

        suspend fun next(): JSONObject {
            val event = messages.receive()
            // Closing a buffered channel leaves already queued phone calls available to receive.
            failure?.let { throw it }
            return event
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!webSocket.send(setup())) fail()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text.length > MAX_MESSAGE) return fail()
            val event = try {
                JSONObject(text)
            } catch (_: JSONException) {
                return fail()
            }
            if (event.optString("type") == "error") {
                return fail(when (event.optJSONObject("error")?.optString("code")) {
                    "invalid_api_key", "model_not_found" -> 403
                    "rate_limit_exceeded", "insufficient_quota" -> 429
                    else -> null
                })
            }
            if (messages.trySend(event).isFailure) fail()
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = fail()
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail()
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = fail()
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail(response?.code)

        private fun fail(code: Int? = null) {
            val notice = when (code) {
                401, 403 -> KEY_ERROR
                429 -> "OpenAI voice limit reached. Try again later."
                else -> CONNECTION_ERROR
            }
            val error = UserNotice(notice)
            failure = error
            messages.close(error)
        }
    }

    private companion object {
        const val KEY_ERROR = "Check your OpenAI API key and Realtime access."
        const val CONNECTION_ERROR = "OpenAI voice disconnected. Try again."
        const val MAX_MESSAGE = 512 * 1024
        const val MAX_FRAME = 768 * 1024
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .pingInterval(15, TimeUnit.SECONDS).build()

        fun setup(): String {
            val pcm = JSONObject().put("type", "audio/pcm").put("rate", 24000)
            val vad = JSONObject().put("type", "server_vad")
                .put("create_response", true).put("interrupt_response", true)
            val input = JSONObject().put("format", pcm).put("turn_detection", vad)
                .put("transcription", JSONObject().put("model", "gpt-transcribe"))
            val audio = JSONObject().put("input", input).put("output", JSONObject().put("format", pcm))
            val tool = JSONObject().put("type", "function").put("name", PhoneTool.NAME)
                .put("description", PhoneTool.description).put("parameters", PhoneTool.schema())
            val session = JSONObject().put("type", "realtime").put("instructions", PhoneTool.instructions)
                .put("audio", audio).put("output_modalities", JSONArray().put("audio"))
                .put("tools", JSONArray().put(tool)).put("tool_choice", "auto")
            return JSONObject().put("type", "session.update").put("session", session).toString()
        }

        fun WebSocket.addItem(item: JSONObject) {
            write(JSONObject().put("type", "conversation.item.create").put("item", item).toString())
        }

        fun WebSocket.write(frame: String) {
            if (queueSize() + frame.length > 1024 * 1024 || !send(frame))
                throw UserNotice("OpenAI couldn't keep up with the live session. Try again.")
        }
    }
}
