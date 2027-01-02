package io.github.himanshujain112.skytaps.control

import java.util.concurrent.atomic.AtomicBoolean

/** Thread-safe gate for explicitly started training; a session end always clears it. */
internal class TrainingRecorderGate {
    private val active = AtomicBoolean(false)

    val isActive: Boolean get() = active.get()

    fun start(): Boolean = active.compareAndSet(false, true)

    fun stop(): Boolean = active.getAndSet(false)
}
