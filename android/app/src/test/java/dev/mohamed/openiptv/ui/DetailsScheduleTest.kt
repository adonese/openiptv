package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailsScheduleTest {
    private val minute = 60_000L
    private val hour = 3_600_000L
    private val dubai = TimeZone.getTimeZone("Asia/Dubai")
    private val now = 1_795_410_000_000L // 2026-11-23 05:00 UTC, 09:00 in Dubai
    private val today = 1_795_377_600_000L // 2026-11-23 00:00 in Dubai
    private val clock: (Long) -> String = { at ->
        SimpleDateFormat("HH:mm", Locale.UK).apply { timeZone = dubai }.format(Date(at))
    }

    @Test
    fun detailsReadsTheGuideBackToTheStartOfTheArchive() {
        assertEquals(now - 7 * DAY_MS, channel(catchupDays = 7).detailsScheduleFromAt(now))
        // The browsable archive is capped at a week, like the day chips.
        assertEquals(now - CATCHUP_MAX_DAYS * DAY_MS, channel(catchupDays = 14).detailsScheduleFromAt(now))
        // Without an archive, the last two hours still show what was just on.
        assertEquals(now - 2 * hour, channel(catchupDays = 0).detailsScheduleFromAt(now))
        assertEquals(now + 48 * hour, detailsScheduleToAt(now))
    }

    @Test
    fun daysRunFromTheArchivesFirstDayToTwoDaysAhead() {
        val archived = channel(catchupDays = 3).detailsSchedule(emptyList(), now, dubai, clock)
        assertEquals((-3..2).map { today + it * DAY_MS }, archived.map { it.startAt })
        assertEquals(archived.map { it.startAt + DAY_MS }, archived.map { it.endAt })

        val live = channel(catchupDays = 0).detailsSchedule(emptyList(), now, dubai, clock)
        assertEquals(listOf(today, today + DAY_MS, today + 2 * DAY_MS), live.map { it.startAt })
        assertTrue(live.all { it.rows.isEmpty() && !it.hourBlocks })
    }

    @Test
    fun aProgrammeAcrossLocalMidnightIsListedOnBothDaysInAirOrder() {
        val lateYesterday = program(today - 2 * hour, today - hour)
        val acrossMidnight = program(today - 30 * minute, today + 30 * minute)
        val earlyToday = program(today + hour, today + 2 * hour)
        val schedule = channel(catchupDays = 3).detailsSchedule(
            listOf(earlyToday, acrossMidnight, lateYesterday, earlyToday),
            now, dubai, clock,
        )
        val yesterday = schedule.single { it.startAt == today - DAY_MS }
        val todays = schedule.single { it.startAt == today }

        assertEquals(listOf(lateYesterday, acrossMidnight), yesterday.rows)
        assertEquals(listOf(acrossMidnight, earlyToday), todays.rows)
        assertFalse(yesterday.hourBlocks)
        assertFalse(todays.hourBlocks)
    }

    @Test
    fun anArchivedDayWithoutListingsOffersEveryHourToReplay() {
        val channel = channel(catchupDays = 7)
        val listedToday = program(today + 6 * hour, today + 7 * hour)
        val schedule = channel.detailsSchedule(listOf(listedToday), now, dubai, clock)
        val yesterday = schedule.single { it.startAt == today - DAY_MS }

        assertTrue(yesterday.hourBlocks)
        assertEquals((0 until 24).map { today - DAY_MS + it * hour }, yesterday.rows.map { it.startAt })
        assertEquals(yesterday.rows.map { it.startAt + hour }, yesterday.rows.map { it.endAt })
        val first = yesterday.rows.first()
        assertEquals("00:00 – 01:00", first.title)
        assertEquals("23:00 – 00:00", yesterday.rows.last().title)
        assertEquals(channel.providerId, first.providerId)
        assertEquals(channel.remoteId, first.channelId)
        assertNull(first.hasArchive)
        assertTrue(yesterday.rows.all { channel.programmeAvailability(it, now) == ProgrammeAvailability.CatchUp })
        // Ids stay put across clock ticks, so Back from the player finds the same hour.
        val later = channel.detailsSchedule(listOf(listedToday), now + 10 * minute, dubai, clock)
        assertEquals(yesterday.rows.map(Program::id), later.single { it.startAt == today - DAY_MS }.rows.map(Program::id))
        assertEquals(yesterday.rows.size, yesterday.rows.map(Program::id).toSet().size)
        // A day with its own listings keeps them, even when they do not fill the day.
        assertEquals(listOf(listedToday), schedule.single { it.startAt == today }.rows)
    }

    @Test
    fun hourBlocksStayInsideTheArchiveAndStopAtTheHourOnAir() {
        val channel = channel(catchupDays = 3).copy(epgChannelId = "bbc.one")
        val at = now + 20 * minute // 09:20 in Dubai
        val schedule = channel.detailsSchedule(emptyList(), at, dubai, clock)

        // The archive starts at 09:20 three days ago: its first whole hour is 10:00.
        val oldest = schedule.first()
        assertEquals(today - 3 * DAY_MS, oldest.startAt)
        assertEquals(at - 3 * DAY_MS + 40 * minute, oldest.rows.first().startAt)
        assertEquals(14, oldest.rows.size)
        assertTrue(oldest.rows.all { channel.programmeAvailability(it, at) == ProgrammeAvailability.CatchUp })
        assertEquals("bbc.one", oldest.rows.first().channelId)

        // Today runs to the hour on air, which plays live.
        val todays = schedule.single { it.startAt == today }
        assertEquals((0..9).map { today + it * hour }, todays.rows.map { it.startAt })
        assertEquals(ProgrammeAvailability.Live, channel.programmeAvailability(todays.rows.last(), at))

        // The days ahead have nothing to replay.
        val tomorrow = schedule.single { it.startAt == today + DAY_MS }
        assertTrue(tomorrow.rows.isEmpty())
        assertFalse(tomorrow.hourBlocks)
    }

    @Test
    fun theScheduleOpensOnTodayAndKeepsAChosenDayWhileItIsOffered() {
        val schedule = channel(catchupDays = 3).detailsSchedule(emptyList(), now, dubai, clock)

        assertEquals(today, schedule.displayedDay(null, now)?.startAt)
        assertEquals(today - DAY_MS, schedule.displayedDay(today - DAY_MS, now)?.startAt)
        // A day that has left the archive falls back to today.
        assertEquals(today, schedule.displayedDay(today - 5 * DAY_MS, now)?.startAt)
    }

    @Test
    fun backFromThePlayerReopensTheDayOfTheProgrammeThatPlayed() {
        val acrossMidnight = program(today - 30 * minute, today + 30 * minute)
        val earlyToday = program(today + hour, today + 2 * hour)
        val schedule = channel(catchupDays = 3).detailsSchedule(listOf(acrossMidnight, earlyToday), now, dubai, clock)
        val hourBlock = schedule.first().rows.first()

        assertEquals(today, schedule.dayListing(earlyToday.id, preferredDayStart = null)?.startAt)
        // Across midnight: the day it was chosen from, else the first day listing it.
        assertEquals(today, schedule.dayListing(acrossMidnight.id, preferredDayStart = today)?.startAt)
        assertEquals(today - DAY_MS, schedule.dayListing(acrossMidnight.id, preferredDayStart = null)?.startAt)
        assertEquals(today - 3 * DAY_MS, schedule.dayListing(hourBlock.id, preferredDayStart = today)?.startAt)
        assertNull(schedule.dayListing("gone", preferredDayStart = today))
    }

    @Test
    fun downFromTheDaysLandsOnTheProgrammeOnAirTodayAndOnTheFirstOfAnotherDay() {
        val earlier = program(today + 6 * hour, today + 7 * hour)
        val before = program(today + 7 * hour, today + 8 * hour)
        val onAir = program(today + 8 * hour, today + 9 * hour + 30 * minute)
        val next = program(today + 9 * hour + 30 * minute, today + 10 * hour)
        fun day(vararg rows: Program) = DetailsScheduleDay(today, today + DAY_MS, rows.toList())

        assertEquals(2, day(earlier, before, onAir, next).entryRowIndex(now))
        // Between programmes, the next one.
        assertEquals(2, day(earlier, before, next).entryRowIndex(now))
        // Listings that stop before now: the latest.
        assertEquals(1, day(earlier, before).entryRowIndex(now))
        assertNull(day().entryRowIndex(now))
        val yesterday = DetailsScheduleDay(today - DAY_MS, today, listOf(program(today - 3 * hour, today - 2 * hour), program(today - hour, today + hour)))
        assertEquals(0, yesterday.entryRowIndex(now - 9 * hour + 30 * minute))
        assertEquals(0, yesterday.entryRowIndex(now))
    }

    @Test
    fun headingAndRowLabels() {
        assertEquals("Replay anything from the last 7 days", channel(catchupDays = 7).detailsScheduleSubtitle(now))
        assertEquals("Replay anything from the last 7 days", channel(catchupDays = 30).detailsScheduleSubtitle(now))
        assertEquals("Replay anything from the last 3 days", channel(catchupDays = 3).detailsScheduleSubtitle(now))
        assertEquals("Replay anything from the last 24 hours", channel(catchupDays = 1).detailsScheduleSubtitle(now))
        assertNull(channel(catchupDays = 0).detailsScheduleSubtitle(now))

        assertEquals("45m", scheduleDurationLabel(45 * minute))
        assertEquals("1h", scheduleDurationLabel(hour))
        assertEquals("1h 30m", scheduleDurationLabel(90 * minute))
        assertEquals("2h 5m", scheduleDurationLabel(125 * minute + 10_000L))
        assertEquals("1m", scheduleDurationLabel(10_000L))
    }

    private fun channel(catchupDays: Int) = MediaEntry(
        id = "1:live:bbc",
        providerId = 1,
        remoteId = "bbc",
        type = ContentType.LIVE,
        name = "BBC One",
        hasCatchup = catchupDays > 0,
        catchupDays = catchupDays,
    )

    private fun program(startAt: Long, endAt: Long) = Program(
        id = "1:program:bbc:$startAt",
        providerId = 1,
        channelId = "bbc",
        title = "Programme at $startAt",
        startAt = startAt,
        endAt = endAt,
    )
}
