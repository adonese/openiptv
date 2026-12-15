package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.domain.CatchupContext
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CatchupTimelineTest {
    private val second = 1_000L
    private val minute = 60_000L
    private val hour = 3_600_000L
    private val start = 1_795_325_400_000L // 2026-11-22 05:30 UTC
    private val program = Program(
        id = "graham-norton",
        providerId = 1L,
        channelId = "bbc1.uk",
        title = "The Graham Norton Show",
        startAt = start,
        endAt = start + 50 * minute,
    )
    private val context = CatchupContext(channelId = "1:live:1569", channelName = "BBC One London", program = program)
    private val afterwards = start + 3 * hour

    @Test
    fun theTimelineIsTheProgrammesOwn() {
        assertEquals(50 * minute, context.programDurationMs())
        assertEquals(0L, context.streamOffsetMs())
        assertEquals(59 * second, context.programPositionMs(59 * second))
        // A wrapped transport-stream clock never stretches the programme.
        assertEquals(50 * minute, context.programPositionMs(26 * hour + 17 * minute + 53 * second))

        // After a seek reopened the archive 20 minutes in, the new stream starts there.
        val reopened = context.copy(streamStartAt = start + 20 * minute)
        assertEquals(20 * minute, reopened.streamOffsetMs())
        assertEquals(20 * minute + 30 * second, reopened.programPositionMs(30 * second))
        assertEquals(20 * minute, reopened.programPositionMs(-5L))
        assertEquals(5 * minute, reopened.streamPositionMs(25 * minute))
        // Before the reopened stream's start: only another reopen reaches it.
        assertEquals(-10 * minute, reopened.streamPositionMs(10 * minute))
    }

    @Test
    fun onlyAPlausibleStreamDurationIsTrusted() {
        assertTrue(context.streamDurationPlausible(50 * minute))
        assertTrue(context.streamDurationPlausible(51 * minute))
        assertTrue(context.streamDurationPlausible(31 * minute))
        assertTrue(context.streamDurationPlausible(69 * minute))
        assertFalse(context.streamDurationPlausible(29 * minute))
        assertFalse(context.streamDurationPlausible(71 * minute))
        assertFalse(context.streamDurationPlausible(26 * hour + 17 * minute + 53 * second))
        assertFalse(context.streamDurationPlausible(0L))
        assertFalse(context.streamDurationPlausible(-1L))

        // The expected length is from the stream's own start to the programme's end.
        val reopened = context.copy(streamStartAt = start + 20 * minute)
        assertTrue(reopened.streamDurationPlausible(30 * minute))
        assertTrue(reopened.streamDurationPlausible(31 * minute))
        assertFalse(reopened.streamDurationPlausible(50 * minute))

        assertTrue(context.seeksNatively(50 * minute, seekable = true))
        assertFalse(context.seeksNatively(50 * minute, seekable = false))
        assertFalse(context.seeksNatively(26 * hour, seekable = true))
        assertFalse(context.seeksNatively(0L, seekable = true))
    }

    @Test
    fun theArchiveReopensAtTheTargetsMinute() {
        assertEquals(start + 12 * minute, context.reopenStartAt(12 * minute + 40 * second, afterwards))
        // Back 10 s lands in the same or an earlier minute.
        assertEquals(start + 12 * minute, context.reopenStartAt(12 * minute + 20 * second, afterwards, fromMs = 12 * minute + 30 * second))
        // Forward 10 s inside the same minute would go back; it takes the next minute instead.
        assertEquals(start + 13 * minute, context.reopenStartAt(12 * minute + 40 * second, afterwards, fromMs = 12 * minute + 30 * second))
        // Forward across a minute boundary floors as usual.
        assertEquals(start + 13 * minute, context.reopenStartAt(13 * minute + 5 * second, afterwards, fromMs = 12 * minute + 55 * second))
        assertEquals(start + 15 * minute, context.reopenStartAt(15 * minute + 59 * second, afterwards, fromMs = 2 * minute))
    }

    @Test
    fun theArchiveReopensInsideTheProgrammeAndBehindTheBroadcast() {
        assertEquals(start, context.reopenStartAt(-5 * minute, afterwards))
        assertEquals(start, context.reopenStartAt(0L, afterwards))
        // Never in its last minute, so the stream has something to play.
        assertEquals(start + 49 * minute, context.reopenStartAt(50 * minute, afterwards))
        assertEquals(start + 49 * minute, context.reopenStartAt(2 * hour, afterwards))
        assertEquals(start + 49 * minute, context.reopenStartAt(49 * minute + 59 * second, afterwards, fromMs = 49 * minute + 50 * second))

        // Started over while on air: a minute behind the broadcast at most.
        val onAir = start + 30 * minute + 20 * second
        assertEquals(start + 29 * minute, context.reopenStartAt(45 * minute, onAir))
        assertEquals(start + 10 * minute, context.reopenStartAt(10 * minute, onAir))

        // A guide start off the minute: its own start, then whole minutes.
        val offMinute = context.copy(program = program.copy(startAt = start + 30 * second))
        assertEquals(start + 30 * second, offMinute.reopenStartAt(0L, afterwards))
        assertEquals(start + minute, offMinute.reopenStartAt(minute, afterwards))
    }

    @Test
    fun seeksStopAtWhatHasAired() {
        assertEquals(50 * minute, context.airedMs(afterwards))
        assertEquals(50 * minute, context.seekableEndMs(afterwards))
        val onAir = start + 30 * minute
        assertEquals(30 * minute, context.airedMs(onAir))
        assertEquals(29 * minute, context.seekableEndMs(onAir))
        assertEquals(0L, context.seekableEndMs(start + 30 * second))
        assertEquals(0L, context.airedMs(start - minute))
    }

    @Test
    fun minutesFloorOnTheClock() {
        assertEquals(start, floorToMinute(start))
        assertEquals(start, floorToMinute(start + 59_999L))
        assertEquals(start + minute, floorToMinute(start + minute))
    }
}
