package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackLoadErrorPolicyTest {
    private fun retryDelay(responseCode: Int? = null, dropped: Boolean = false, failures: Int = 1, failingForMs: Long = 0L) =
        playbackLoadRetryDelayMs(responseCode, dropped, failures, failingForMs)

    @Test
    fun refusedOrMissingStreamsFailAtOnce() {
        for (code in listOf(401, 403, 404, 410)) {
            assertEquals(C.TIME_UNSET, retryDelay(code))
        }
    }

    @Test
    fun aConnectionInUseIsRetriedEverySecondForTenSeconds() {
        for (code in listOf(458, 511)) {
            assertEquals(1_000L, retryDelay(code))
            assertEquals(1_000L, retryDelay(code, failures = 9, failingForMs = CONNECTION_IN_USE_RETRY_BUDGET_MS - 1))
            assertEquals(C.TIME_UNSET, retryDelay(code, failures = 10, failingForMs = CONNECTION_IN_USE_RETRY_BUDGET_MS))
        }
    }

    @Test
    fun serverErrorsBackOffUpToFourSecondsWithinTheBudget() {
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 4_000L), (1..5).map { retryDelay(503, failures = it, failingForMs = 10_000L) })
        assertEquals(C.TIME_UNSET, retryDelay(500, failures = 12, failingForMs = LOAD_RETRY_BUDGET_MS))
    }

    @Test
    fun aDroppedConnectionReconnectsAtOnceThenEveryHalfSecond() {
        assertEquals(0L, retryDelay(dropped = true))
        assertEquals(500L, retryDelay(dropped = true, failures = 2, failingForMs = 15_000L))
        assertEquals(500L, retryDelay(dropped = true, failures = 6, failingForMs = LOAD_RETRY_BUDGET_MS - 1))
        assertEquals(C.TIME_UNSET, retryDelay(dropped = true, failures = 7, failingForMs = LOAD_RETRY_BUDGET_MS))
    }

    @Test
    fun otherErrorsUseMedia3sDelayWithinTheBudget() {
        assertNull(retryDelay())
        assertNull(retryDelay(400, failures = 3, failingForMs = 5_000L))
        assertEquals(C.TIME_UNSET, retryDelay(failures = 9, failingForMs = LOAD_RETRY_BUDGET_MS))
    }
}
