package dev.mohamed.openiptv.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveWindowTest {
    private val day = 86_400_000L
    private val now = 100 * day

    @Test
    fun archiveCoversProgrammesThatStartedInsideTheCatchupWindow() {
        val channel = channel(hasCatchup = true, catchupDays = 3)

        assertTrue(channel.archiveCovers(program(now - 2 * day, now - 2 * day + 3_600_000L), now))
        // A programme still on air can start over from its beginning.
        assertTrue(channel.archiveCovers(program(now - 600_000L, now + 600_000L), now))
        assertFalse(channel.archiveCovers(program(now - 4 * day, now - 4 * day + 3_600_000L), now))
        assertFalse(channel.archiveCovers(program(now + 60_000L, now + 3_600_000L), now))
    }

    @Test
    fun theCatalogArchiveFlagWithdrawsAnEndedProgrammeOnly() {
        val channel = channel(hasCatchup = true, catchupDays = 3)
        val ended = program(now - day, now - day + 3_600_000L)
        val onAir = program(now - 600_000L, now + 600_000L)

        assertFalse(channel.archiveCovers(ended.copy(hasArchive = false), now))
        assertTrue(channel.archiveCovers(ended.copy(hasArchive = true), now))
        // Sources that do not say keep the archive window.
        assertTrue(channel.archiveCovers(ended, now))
        // The catalog marks only ended programmes; one on air can still start over.
        assertTrue(channel.archiveCovers(onAir.copy(hasArchive = false), now))
        // The flag never reaches past the channel's archive window.
        assertFalse(channel.archiveCovers(program(now - 4 * day, now - 4 * day + 3_600_000L).copy(hasArchive = true), now))
    }

    @Test
    fun channelsWithoutAnArchiveNeverCoverAProgramme() {
        val past = program(now - day, now - day + 3_600_000L)

        assertFalse(channel(hasCatchup = false, catchupDays = 3).archiveCovers(past, now))
        assertFalse(channel(hasCatchup = true, catchupDays = 0).archiveCovers(past, now))
        assertFalse(channel(hasCatchup = true, catchupDays = 3, type = ContentType.MOVIE).archiveCovers(past, now))
    }

    private fun channel(hasCatchup: Boolean, catchupDays: Int, type: ContentType = ContentType.LIVE) = MediaEntry(
        id = "1:live:1569",
        providerId = 1L,
        remoteId = "1569",
        type = type,
        name = "UK: BBC ONE",
        hasCatchup = hasCatchup,
        catchupDays = catchupDays,
    )

    private fun program(startAt: Long, endAt: Long) = Program(
        id = "p:$startAt",
        providerId = 1L,
        channelId = "bbc1.uk",
        title = "Programme",
        startAt = startAt,
        endAt = endAt,
    )
}
