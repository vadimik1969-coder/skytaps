package io.github.himanshujain112.skytaps.live

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

class FarewellShutdownTest {
    @Test fun shutdownRunsEvenWhenAudioDrainStalls() = runBlocking {
        var finished = false
        val started = System.nanoTime()

        finishAfterGoodbye(
            drain = { delay(5_000) },
            finish = { finished = true }
        )

        val elapsedMillis = (System.nanoTime() - started) / 1_000_000
        assertTrue("session must finish when audio drain stalls", finished)
        assertTrue("shutdown must be bounded, took ${elapsedMillis}ms", elapsedMillis < 4_000)
    }

    @Test fun shutdownWaitsForNormalAudioDrain() = runBlocking {
        var drained = false
        var finished = false

        finishAfterGoodbye(
            drain = { drained = true },
            finish = { finished = true }
        )

        assertTrue(drained)
        assertTrue(finished)
    }
}
