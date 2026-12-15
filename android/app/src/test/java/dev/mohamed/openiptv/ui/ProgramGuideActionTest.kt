package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.archiveCovers
import org.junit.Assert.assertEquals
import org.junit.Test

class ProgramGuideActionTest {
    @Test
    fun currentProgramPlaysLiveWithoutCatchupProgram() {
        val program = program(startAt = 1_000L, endAt = 2_000L)

        assertEquals(ProgramGuideAction.PlayCurrent, program.primaryGuideAction(hasCatchup = false, now = 1_500L))
        assertEquals(ProgramGuideAction.PlayCurrent, program.primaryGuideAction(hasCatchup = true, now = 1_500L))
    }

    @Test
    fun futureProgramRecordsEvenWhenCatchupIsAvailable() {
        val program = program(startAt = 2_000L, endAt = 3_000L)

        assertEquals(ProgramGuideAction.Record, program.primaryGuideAction(hasCatchup = false, now = 1_500L))
        assertEquals(ProgramGuideAction.Record, program.primaryGuideAction(hasCatchup = true, now = 1_500L))
    }

    @Test
    fun pastProgramUsesCatchupOnlyWhenChannelSupportsIt() {
        val program = program(startAt = 1_000L, endAt = 2_000L)

        assertEquals(ProgramGuideAction.Details, program.primaryGuideAction(hasCatchup = false, now = 2_500L))
        assertEquals(ProgramGuideAction.PlayCatchup, program.primaryGuideAction(hasCatchup = true, now = 2_500L))
    }

    @Test
    fun pastProgrammeOutsideTheArchiveOpensDetails() {
        val day = 86_400_000L
        val now = 30 * day
        val channel = MediaEntry(
            id = "1:live:1", providerId = 1L, remoteId = "1", type = ContentType.LIVE,
            name = "Channel", hasCatchup = true, catchupDays = 3,
        )
        val recent = program(startAt = now - day, endAt = now - day + 3_600_000L)
        val old = program(startAt = now - 5 * day, endAt = now - 5 * day + 3_600_000L)

        assertEquals(ProgramGuideAction.PlayCatchup, recent.primaryGuideAction(channel.archiveCovers(recent, now), now))
        assertEquals(ProgramGuideAction.Details, old.primaryGuideAction(channel.archiveCovers(old, now), now))
    }

    @Test
    fun theGuideNamesWhatOkDoesAndDrawsItTheSameWay() {
        val day = 86_400_000L
        val now = 30 * day
        val channel = MediaEntry(
            id = "1:live:1", providerId = 1L, remoteId = "1", type = ContentType.LIVE,
            name = "Channel", hasCatchup = true, catchupDays = 3,
        )
        val hints = mapOf(
            ProgramGuideAction.PlayCurrent to "OK: watch live",
            ProgramGuideAction.PlayCatchup to "OK: watch from the start",
            ProgramGuideAction.Record to "OK: record",
            ProgramGuideAction.Details to "OK: channel details",
        )
        val programmes = listOf(
            program(startAt = now - 1_000L, endAt = now + 1_000L),
            program(startAt = now - day, endAt = now - day + 3_600_000L),
            program(startAt = now + 1_000L, endAt = now + 2_000L),
            program(startAt = now - 5 * day, endAt = now - 5 * day + 3_600_000L),
        )

        programmes.forEach { programme ->
            val action = programme.primaryGuideAction(channel.archiveCovers(programme, now), now)
            assertEquals(hints.getValue(action), guideOkHint(channel.programmeAvailability(programme, now)))
        }
        assertEquals(hints.keys, programmes.map { it.primaryGuideAction(channel.archiveCovers(it, now), now) }.toSet())
    }

    private fun program(startAt: Long, endAt: Long): Program =
        Program(
            id = "program:$startAt:$endAt",
            providerId = 1L,
            channelId = "channel",
            title = "Programme",
            startAt = startAt,
            endAt = endAt,
        )
}
