package dev.mohamed.openiptv.subtitle

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class Media3SubtitleTimelineTest {
    private val timeline = SubtitleCueTimelineIndex(
        startTimesMs = longArrayOf(1_000L, 2_000L, 4_000L),
        endTimesMs = longArrayOf(3_000L, 5_000L, 4_500L),
    )

    @Test
    fun activeGroupIndicesAt_combinesOverlappingGroupsInSourceOrder() {
        assertArrayEquals(intArrayOf(0, 1), timeline.activeGroupIndicesAt(2_500L, delayMs = 0L))
        assertArrayEquals(intArrayOf(1, 2), timeline.activeGroupIndicesAt(4_250L, delayMs = 0L))
    }

    @Test
    fun activeGroupIndicesAt_usesStartInclusiveAndEndExclusiveIntervals() {
        assertArrayEquals(intArrayOf(0), timeline.activeGroupIndicesAt(1_000L, delayMs = 0L))
        assertArrayEquals(intArrayOf(1), timeline.activeGroupIndicesAt(3_000L, delayMs = 0L))
        assertArrayEquals(intArrayOf(), timeline.activeGroupIndicesAt(5_000L, delayMs = 0L))
    }

    @Test
    fun activeGroupIndicesAt_positiveDelayDisplaysCuesLater() {
        assertArrayEquals(intArrayOf(), timeline.activeGroupIndicesAt(1_250L, delayMs = 500L))
        assertArrayEquals(intArrayOf(0), timeline.activeGroupIndicesAt(1_500L, delayMs = 500L))
    }

    @Test
    fun activeGroupIndicesAt_negativeDelayDisplaysCuesEarlier() {
        assertArrayEquals(intArrayOf(0), timeline.activeGroupIndicesAt(750L, delayMs = -250L))
    }

    @Test
    fun subtitleSourcePositionMs_clampsDelayToTheSupportedRange() {
        assertEquals(-599_000L, subtitleSourcePositionMs(1_000L, Long.MAX_VALUE))
        assertEquals(601_000L, subtitleSourcePositionMs(1_000L, Long.MIN_VALUE))
    }

    @Test
    fun lateFilmPollsAndBackwardSeeksKeepAnOldLongRunningOverlap() {
        val starts = LongArray(50_000) { it * 1_000L }
        val ends = LongArray(starts.size) { starts[it] + 500L }
        ends[0] = 50_000_000L
        val longTimeline = SubtitleCueTimelineIndex(starts, ends)

        // A very old cue can overlap a late one; the other 49,998 expired cues must not be
        // returned. Repeated forward/backward lookups must not depend on a playback cursor.
        for (positionMs in listOf(49_999_250L, 250L, 12_345_250L, 49_999_250L)) {
            val expected = if (positionMs < 500L) intArrayOf(0) else intArrayOf(0, (positionMs / 1_000L).toInt())
            assertArrayEquals(expected, longTimeline.activeGroupIndicesAt(positionMs, delayMs = 0L))
        }
        assertArrayEquals(intArrayOf(0), longTimeline.activeGroupIndicesAt(49_999_750L, delayMs = 0L))
        assertArrayEquals(intArrayOf(), longTimeline.activeGroupIndicesAt(50_000_000L, delayMs = 0L))
    }

    @Test
    fun manySimultaneousGroupsGrowTheResultWithoutDroppingCuesOrChangingOrder() {
        val count = 137
        val overlapping = SubtitleCueTimelineIndex(
            startTimesMs = LongArray(count) { it * 10L },
            endTimesMs = LongArray(count) { 10_000L },
        )

        val result = overlapping.activeGroupIndicesAt(2_000L, delayMs = 0L)
        assertArrayEquals(IntArray(count) { it }, result)
        // Callers own nonempty results; changing a previously returned array must not poison
        // subsequent subtitle frames or a seek back into the same interval.
        result[0] = -1
        assertArrayEquals(IntArray(count) { it }, overlapping.activeGroupIndicesAt(2_000L, delayMs = 0L))
    }

    @Test
    fun changingDelayAndSeekDirectionMatchesIndependentIntervalFiltering() {
        val random = Random(721)
        val starts = LongArray(400) { random.nextLong(0L, 30_000L) }.sortedArray()
        val ends = LongArray(starts.size) { starts[it] + random.nextLong(1L, 10_000L) }
        val indexed = SubtitleCueTimelineIndex(starts, ends)
        repeat(500) {
            val positionMs = random.nextLong(-2_000L, 42_000L)
            val delayMs = listOf(-2_000L, -250L, 0L, 500L, 2_000L)[random.nextInt(5)]
            val sourcePositionMs = positionMs - delayMs
            val expected = starts.indices.filter { index ->
                starts[index] <= sourcePositionMs && sourcePositionMs < ends[index]
            }.toIntArray()
            assertArrayEquals(expected, indexed.activeGroupIndicesAt(positionMs, delayMs))
        }
    }

    @Test
    fun sourcePositionSaturatesAtLongBoundsInsteadOfWrappingIntoAnotherCue() {
        assertEquals(Long.MIN_VALUE, subtitleSourcePositionMs(Long.MIN_VALUE, 500L))
        assertEquals(Long.MAX_VALUE, subtitleSourcePositionMs(Long.MAX_VALUE, -500L))
        assertArrayEquals(intArrayOf(), timeline.activeGroupIndicesAt(Long.MIN_VALUE, delayMs = 500L))
        assertArrayEquals(intArrayOf(), timeline.activeGroupIndicesAt(Long.MAX_VALUE, delayMs = -500L))
    }
}
