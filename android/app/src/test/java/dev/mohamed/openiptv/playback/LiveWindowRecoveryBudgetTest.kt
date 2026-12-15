package dev.mohamed.openiptv.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveWindowRecoveryBudgetTest {
    @Test
    fun repeatedWindowErrorsStopAutomaticRecoveryUntilExplicitRetry() {
        val budget = LiveWindowRecoveryBudget()
        repeat(3) { assertTrue(budget.tryAcquire()) }
        repeat(10) { assertFalse(budget.tryAcquire()) }

        budget.reset()
        assertTrue(budget.tryAcquire())
    }

    @Test
    fun readyFlappingAndFrozenPlaybackDoNotRestoreTheBudget() {
        val budget = exhaustedBudget()
        for (timeMs in 0L..120_000L step 500L) {
            budget.observePlayback(isPlaying = timeMs % 1_000L == 0L, positionMs = timeMs, nowMs = timeMs)
        }
        assertFalse(budget.tryAcquire())

        for (timeMs in 120_500L..180_000L step 500L) {
            budget.observePlayback(isPlaying = true, positionMs = 120_000L, nowMs = timeMs)
        }
        assertFalse(budget.tryAcquire())
    }

    @Test
    fun sustainedPlaybackProgressRestoresRecoveryForALaterWindowLoss() {
        val budget = exhaustedBudget()
        budget.observePlayback(isPlaying = true, positionMs = 5_000L, nowMs = 0L)
        budget.observePlayback(isPlaying = true, positionMs = 34_500L, nowMs = 29_500L)
        assertFalse(budget.tryAcquire())
        budget.observePlayback(isPlaying = true, positionMs = 35_000L, nowMs = 30_000L)
        assertTrue(budget.tryAcquire())
    }

    @Test
    fun seekingBackwardAndPausingRequireANewPeriodOfStableProgress() {
        val budget = exhaustedBudget()
        budget.observePlayback(isPlaying = true, positionMs = 40_000L, nowMs = 0L)
        budget.observePlayback(isPlaying = true, positionMs = 69_000L, nowMs = 29_000L)
        budget.observePlayback(isPlaying = true, positionMs = 10_000L, nowMs = 29_500L)
        budget.observePlayback(isPlaying = true, positionMs = 11_000L, nowMs = 30_500L)
        assertFalse(budget.tryAcquire())

        budget.observePlayback(isPlaying = false, positionMs = 11_000L, nowMs = 31_000L)
        budget.observePlayback(isPlaying = true, positionMs = 11_000L, nowMs = 120_000L)
        budget.observePlayback(isPlaying = true, positionMs = 40_000L, nowMs = 149_000L)
        assertFalse(budget.tryAcquire())
        budget.observePlayback(isPlaying = true, positionMs = 41_000L, nowMs = 150_000L)
        assertTrue(budget.tryAcquire())
    }

    private fun exhaustedBudget(): LiveWindowRecoveryBudget = LiveWindowRecoveryBudget().also { budget ->
        repeat(3) { assertTrue(budget.tryAcquire()) }
    }
}
