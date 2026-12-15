package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProgrammeScheduleTest {
    private val hour = 3_600_000L
    private val dubai = TimeZone.getTimeZone("Asia/Dubai")
    private val now = 1_795_410_000_000L // 2026-11-23 05:00 UTC, 09:00 in Dubai

    @Test
    fun availabilityFollowsAirTimeAndTheArchive() {
        val channel = channel(catchupDays = 3)
        assertEquals(ProgrammeAvailability.Upcoming, channel.programmeAvailability(program(now + hour, now + 2 * hour), now))
        assertEquals(ProgrammeAvailability.Live, channel.programmeAvailability(program(now - hour, now + hour), now))
        assertEquals(ProgrammeAvailability.CatchUp, channel.programmeAvailability(program(now - 2 * hour, now - hour), now))
        // Older than the archive, or withdrawn by the catalog's own flag.
        assertEquals(ProgrammeAvailability.Missed, channel.programmeAvailability(program(now - 4 * DAY_MS, now - 4 * DAY_MS + hour), now))
        assertEquals(
            ProgrammeAvailability.Missed,
            channel.programmeAvailability(program(now - 2 * hour, now - hour, hasArchive = false), now),
        )
        assertEquals(ProgrammeAvailability.Missed, channel(catchupDays = 0).programmeAvailability(program(now - 2 * hour, now - hour), now))
    }

    @Test
    fun archiveHorizonIsCappedAtAWeek() {
        assertEquals(now - 3 * DAY_MS, channel(catchupDays = 3).archiveHorizonAt(now))
        assertEquals(now - CATCHUP_MAX_DAYS * DAY_MS, channel(catchupDays = 14).archiveHorizonAt(now))
        assertNull(channel(catchupDays = 0).archiveHorizonAt(now))
    }

    @Test
    fun daysAreLocalAndLabelledRelativeToToday() {
        val today = scheduleDayStart(now, dubai)
        assertEquals(1_795_377_600_000L, today) // 2026-11-23 00:00 in Dubai
        val days = scheduleDays(now - 2 * DAY_MS, now + DAY_MS, dubai)
        assertEquals(listOf(today - 2 * DAY_MS, today - DAY_MS, today, today + DAY_MS), days)
        assertEquals(
            listOf("Sat 21 Nov", "Yesterday", "Today", "Tomorrow"),
            days.map { scheduleDayLabel(it, now, dubai, Locale.UK) },
        )
    }

    private fun channel(catchupDays: Int) = MediaEntry(
        id = "bbc",
        providerId = 1,
        remoteId = "1",
        type = ContentType.LIVE,
        name = "BBC One",
        hasCatchup = catchupDays > 0,
        catchupDays = catchupDays,
    )

    private fun program(startAt: Long, endAt: Long, hasArchive: Boolean? = null) = Program(
        id = "p$startAt",
        providerId = 1,
        channelId = "bbc",
        title = "Programme",
        startAt = startAt,
        endAt = endAt,
        hasArchive = hasArchive,
    )
}
