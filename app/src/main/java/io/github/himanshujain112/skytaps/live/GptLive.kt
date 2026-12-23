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

internal class GptLive(private val apiKey: String) : RealtimeEngine {
    override suspend fun run(audio: Flow<ByteArray>, frames: Flow<String>, events: RealtimeEvents) =
        stream(client, audio, events)

    internal suspend fun stream(factory: WebSocket.Factory, audio: Flow<ByteArray>, events: RealtimeEvents) {
        try {
            coroutineScope {
                ensureActive()
                if (apiKey.isBlank() || apiKey.any { it !in '!'..'~' }) throw UserNotice(KEY_ERROR)
                val request = Request.Builder().url("wss://api.openai.com/v1/live/sessions")
                    .header("Authorization", "Bearer $apiKey").build()
                val listener = Listener()
                val socket = factory.newWebSocket(request, listener)
                var started = false
                try {
                    val first = withTimeoutOrNull(15_000) { listener.messages.receive() }
                        ?: throw UserNotice("GPT Live setup timed out. Try again.")
                    if (first.getString("type") != "session.started") throw UserNotice(CONNECTION_ERROR)
                    ensureActive()
                    started = true
                    events.ready()
                    launch(Dispatchers.IO) {
                        audio.collect { pcm ->
                            ensureActive()
                            if (pcm.isEmpty()) return@collect
                            if (pcm.size > 48_000 || pcm.size % 2 != 0)
                                throw UserNotice("Invalid microphone audio.")
                            val data = Base64.getEncoder().encodeToString(pcm)
                            socket.write("""{"type":"session.input_audio.append","audio":"$data"}""")
                        }
                    }
                    val session = Session(this, socket, events)
                    for (message in listener.messages) {
                        ensureActive()
                        session.receive(message)
                    }
                } finally {
                    coroutineContext.cancelChildren()
                    listener.finish(socket, started)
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

    // Live is full duplex. Transcript deltas have session times, but no turn IDs or final events.
    private class Session(
        private val scope: CoroutineScope,
        private val socket: WebSocket,
        private val events: RealtimeEvents
    ) {
        private var heard = ""
        private var reply = ""
        private var inputEnd = 0L
        private var outputEnd = 0L
        private var finalizeInput: Job? = null
        private val seenCalls = mutableSetOf<String>()
        private val delegations = mutableSetOf<String>()
        private val interrupted = mutableSetOf<String>()
        private data class Pending(val id: String, val delegation: String?, val job: Job)
        private var pending: Pending? = null

        fun receive(event: JSONObject) {
            when (event.getString("type")) {
                "session.input_transcript.delta" -> {
                    val delta = event.getString("delta")
                    if (delta.isEmpty()) return
                    finalizeInput?.cancel()
                    val start = event.getLong("start_ms")
                    if (start - inputEnd >= PAUSE_MS || (outputEnd > inputEnd && start >= outputEnd) ||
                        pending != null) finishInput()
                    if (heard.isEmpty()) {
                        reply = ""
                        interrupted.addAll(delegations)
                        pending?.job?.cancel()
                        events.interrupt()
                        pending?.let { result(it.id, INTERRUPTED) }
                        pending = null
                    }
                    inputEnd = event.getLong("end_ms")
                    heard += delta
                    events.heard(heard, false)
                    finalizeInput = scope.launch {
                        delay(PAUSE_MS)
                        finishInput()
                    }
                }
                "session.output_transcript.delta" -> {
                    if (event.getLong("start_ms") - outputEnd >= PAUSE_MS) reply = ""
                    outputEnd = event.getLong("end_ms")
                    reply += event.getString("delta")
                    events.reply(reply)
                }
                "session.output_audio.delta" -> {
                    val pcm = Base64.getDecoder().decode(event.getString("delta"))
                    if (pcm.isEmpty() || pcm.size % 2 != 0) throw UserNotice(CONNECTION_ERROR)
                    events.playback(pcm)
                }
                "session.delegation.created" -> delegations.add(event.getJSONObject("delegation").getString("id"))
                "response.event" -> backend(event)
                "session.closed" -> throw UserNotice("GPT Live session ended.")
            }
        }

        private fun finishInput() {
            if (heard.isNotEmpty()) events.heard(heard, true)
            heard = ""
        }

        private fun backend(envelope: JSONObject) {
            val delegation = envelope.opt("delegation_id") as? String
            if (delegation != null) delegations.add(delegation)
            val event = envelope.getJSONObject("event")
            when (event.getString("type")) {
                "error", "response.failed", "response.incomplete" ->
                    throw UserNotice("GPT Live couldn't finish the delegated request. Try again.")
                "response.cancelled" -> {
                    if (delegation != null) interrupted.add(delegation)
                    pending?.takeIf { it.delegation == delegation }?.let {
                        it.job.cancel()
                        pending = null
                        events.interrupt()
                    }
                    return
                }
                "response.output_item.done" -> Unit
                else -> return
            }
            // Lifecycle snapshots omit output. An arguments.done event alone does not identify a call.
            val item = event.getJSONObject("item")
            if (item.optString("type") != "function_call" ||
                item.optString("status", "completed") != "completed") return
            val id = item.opt("call_id") as? String
            if (id.isNullOrBlank()) throw UserNotice(CONNECTION_ERROR)
            if (!seenCalls.add(id)) return
            if (delegation in interrupted) return result(id, INTERRUPTED)
            // parallel_tool_calls=false. Keep processing audio and interruptions during phone reviews.
            if (pending != null) throw UserNotice(CONNECTION_ERROR)
            val arguments = try {
                JSONObject(item.getString("arguments"))
            } catch (_: JSONException) {
                null
            }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val output = if (item.optString("name") == PhoneTool.NAME && arguments != null)
                    events.phone(arguments) else "Invalid phone call. No action taken."
                ensureActive()
                result(id, output)
                pending = null
            }
            pending = Pending(id, delegation, job)
            job.start()
        }

        private fun result(id: String, output: String) {
            val item = JSONObject().put("type", "function_call_output").put("call_id", id).put("output", output)
            socket.write(JSONObject().put("type", "response.item.create").put("item", item).toString())
            socket.write("""{"type":"response.create"}""")
        }
    }

    private class Listener : WebSocketListener() {
        val messages = Channel<JSONObject>(64)
        private val finalized = CompletableDeferred<Boolean>()

        suspend fun finish(socket: WebSocket, started: Boolean) {
            var closed = false
            try {
                // Give the server a bounded chance to finalize, even when the caller cancelled.
                if (started && (finalized.isCompleted || socket.send("""{"type":"session.close"}"""))) {
                    closed = withContext(NonCancellable) { withTimeoutOrNull(1_000) { finalized.await() } } == true
                }
            } finally {
                messages.cancel()
                if (!closed || !socket.close(1000, null)) socket.cancel()
            }
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!webSocket.send(start())) fail()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text.length > 512 * 1024) return fail()
            val event = try {
                JSONObject(text)
            } catch (_: JSONException) {
                return fail()
            }
            if (event.optString("type") == "error") {
                return fail(when (event.optJSONObject("error")?.optString("code")) {
                    "invalid_api_key", "model_not_found" -> 403
                    "insufficient_quota", "rate_limit_exceeded" -> 429
                    "responses_validation_failed" -> 400
                    else -> null
                })
            }
            if (event.optString("type") == "session.closed") finalized.complete(true)
            if (messages.trySend(event).isFailure) fail()
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = fail()
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = fail()
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = fail()
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail(response?.code)

        private fun fail(code: Int? = null) {
            finalized.complete(false)
            val notice = when (code) {
                400 -> "Check your OpenAI access to the GPT Live delegation model."
                401, 403 -> KEY_ERROR
                429 -> "GPT Live limit reached. Try again later."
                else -> CONNECTION_ERROR
            }
            messages.close(UserNotice(notice))
        }
    }

    private companion object {
        const val KEY_ERROR = "Check your OpenAI API key and GPT Live access."
        const val CONNECTION_ERROR = "GPT Live disconnected. Try again."
        const val INTERRUPTED = "Interrupted by new speech. Outcome unconfirmed. Stop this task."
        const val PAUSE_MS = 1_200L
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .pingInterval(15, TimeUnit.SECONDS).build()

        fun start(): String {
            val format = JSONObject().put("type", "audio/pcm").put("rate", 24000)
            val audio = JSONObject().put("format", format).put("output", JSONObject().put("voice", "marin"))
            val tool = JSONObject().put("type", "function").put("name", PhoneTool.NAME)
                .put("description", PhoneTool.description).put("parameters", PhoneTool.schema()).put("strict", false)
            val responses = JSONObject().put("model", "gpt-6-luna").put("instructions", PhoneTool.instructions)
                .put("tools", JSONArray().put(tool)).put("tool_choice", "auto").put("parallel_tool_calls", false)
            val delegation = JSONObject().put("type", "responses").put("responses", responses)
            val instructions = "You are Nimbus. Speak concisely in the user's language. Delegate all phone and " +
                "screen requests to the backend. Never claim an action succeeded without its result. " +
                "When interrupted, abandon the old request. The phone handles confirmations directly."
            val session = JSONObject().put("model", "gpt-live-1.2").put("instructions", instructions)
                .put("audio", audio).put("delegation", delegation)
            return JSONObject().put("type", "session.start").put("session", session).toString()
        }

        fun WebSocket.write(frame: String) {
            if (queueSize() + frame.length > 256 * 1024 || !send(frame))
                throw UserNotice("GPT Live couldn't keep up with the session. Try again.")
        }
    }
}
