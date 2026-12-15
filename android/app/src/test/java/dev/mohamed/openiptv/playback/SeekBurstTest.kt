package dev.mohamed.openiptv.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class SeekBurstTest {
    @Test
    fun repeatedForwardEventsAccumulateFiveMinutesWithoutMovingTheCommittedAnchor() {
        var pending: Long? = null

        repeat(30) {
            pending = accumulatedSeekTargetMs(
                committedPositionMs = 120_000L,
                pendingTargetMs = pending,
                deltaMs = 10_000L,
                durationMs = 3_600_000L,
            )
        }

        assertEquals(420_000L, pending)
    }

    @Test
    fun forwardAndBackwardEventsBounceAroundOnePendingTarget() {
        var pending: Long? = null
        repeat(8) {
            pending = accumulatedSeekTargetMs(60_000L, pending, 10_000L, 600_000L)
        }
        repeat(3) {
            pending = accumulatedSeekTargetMs(60_000L, pending, -10_000L, 600_000L)
        }

        assertEquals(110_000L, pending)
    }

    @Test
    fun pendingTargetClampsAtBothTimelineEdgesAndCannotOverflow() {
        assertEquals(0L, accumulatedSeekTargetMs(2_000L, null, -10_000L, 60_000L))
        assertEquals(60_000L, accumulatedSeekTargetMs(59_000L, null, 10_000L, 60_000L))
        assertEquals(
            60_000L,
            accumulatedSeekTargetMs(Long.MAX_VALUE - 1L, null, 10_000L, 60_000L),
        )
        assertEquals(0L, accumulatedSeekTargetMs(0L, null, Long.MIN_VALUE, 60_000L))
    }

    @Test
    fun unknownDurationStillPreventsNegativeTargets() {
        assertEquals(0L, accumulatedSeekTargetMs(1_000L, null, -10_000L, 0L))
        assertEquals(11_000L, accumulatedSeekTargetMs(1_000L, null, 10_000L, 0L))
    }
}
