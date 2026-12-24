package io.github.himanshujain112.skytaps.live

import kotlinx.coroutines.withTimeoutOrNull

/** Always release the live session after Gemini's farewell, even if audio drain stalls. */
internal suspend fun finishAfterGoodbye(
    drain: suspend () -> Unit,
    finish: () -> Unit
) {
    try {
        withTimeoutOrNull(2_500) { drain() }
    } finally {
        finish()
    }
}
