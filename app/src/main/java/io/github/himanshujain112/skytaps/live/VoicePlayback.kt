package io.github.himanshujain112.skytaps.live

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import io.github.himanshujain112.skytaps.chat.UserNotice
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A separate writer keeps tool calls responsive even when the platform audio buffer is full. */
internal class VoicePlayback(scope: CoroutineScope) {
    private val generation = AtomicInteger()
    private val queue = Channel<Pair<Int, ByteArray>>(96)
    private val queued = AtomicInteger()
    private val writtenFrames = AtomicLong()
    /** Estimated speaker playback tail; used to keep Gemini from hearing its own output. */
    private val outputUntil = AtomicLong()
    private val guard = Any()
    private var active: AudioTrack? = null

    init {
        scope.launch(Dispatchers.IO) {
            try {
                for ((epoch, pcm) in queue) {
                    try {
                        if (generation.get() != epoch) continue
                        val track = synchronized(guard) {
                            active ?: create().also { active = it }
                        }
                        var offset = 0
                        while (offset < pcm.size && isActive && epoch == generation.get()) {
                            val written = synchronized(guard) {
                                if (epoch != generation.get()) return@synchronized 0
                                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                                track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                            }
                            if (written < 0) throw UserNotice("Audio output disconnected.")
                            if (written == 0) delay(10)
                            else {
                                offset += written
                                writtenFrames.addAndGet(written.toLong() / 2L)
                            }
                        }
                    } finally {
                        queued.addAndGet(-pcm.size)
                    }
                }
            } finally {
                synchronized(guard) {
                    active?.release()
                    active = null
                    queue.close()
                }
            }
        }
    }

    fun outputActive(): Boolean = android.os.SystemClock.elapsedRealtime() < outputUntil.get()

    fun submit(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (bytes.size % 2 != 0) throw UserNotice("Invalid voice audio.")
        if (queued.addAndGet(bytes.size) > 48_000 * 15) {
            queued.addAndGet(-bytes.size)
            throw UserNotice("Voice playback fell behind. Start a new session.")
        }
        if (queue.trySend(generation.get() to bytes).isFailure) {
            queued.addAndGet(-bytes.size)
            throw UserNotice("Voice playback fell behind. Start a new session.")
        }
        // PCM output is 24 kHz, mono, 16-bit: 48,000 bytes per second.
        val now = android.os.SystemClock.elapsedRealtime()
        val durationMs = (bytes.size.toLong() * 1_000L + 47_999L) / 48_000L
        outputUntil.updateAndGet { previous -> maxOf(previous, now) + durationMs }
    }

    /** Wait until every submitted PCM frame has actually left AudioTrack before releasing the mic. */
    suspend fun drain() {
        val epoch = generation.get()
        withTimeoutOrNull(7_000) {
            while (queued.get() > 0 && generation.get() == epoch) delay(10)
            if (generation.get() != epoch) return@withTimeoutOrNull
            val target = writtenFrames.get()
            val track = synchronized(guard) { active }
            while (track != null && generation.get() == epoch &&
                (track.playbackHeadPosition.toLong() and 0xffff_ffffL) < target) delay(10)
        }
    }

    fun interrupt() {
        generation.incrementAndGet()
        outputUntil.set(android.os.SystemClock.elapsedRealtime() + 250L)
        writtenFrames.set(0)
        synchronized(guard) {
            active?.apply {
                if (playState == AudioTrack.PLAYSTATE_PLAYING) pause()
                flush()
            }
        }
        while (true) {
            val (_, data) = queue.tryReceive().getOrNull() ?: break
            queued.addAndGet(-data.size)
        }
    }

    fun close() {
        interrupt()
        queue.close()
    }

    private fun create(): AudioTrack {
        val rate = 24_000
        val channel = AudioFormat.CHANNEL_OUT_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val min = AudioTrack.getMinBufferSize(rate, channel, encoding)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(channel)
                .setEncoding(encoding).build())
            .setBufferSizeInBytes(maxOf(min, 4800)).setTransferMode(AudioTrack.MODE_STREAM).build()
    }
}
