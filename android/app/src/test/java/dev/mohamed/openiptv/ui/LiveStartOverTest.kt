package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStartOverTest {
    private val now = 100 * 86_400_000L
    private val channel = MediaEntry(
        id = "1:live:1569",
        providerId = 1L,
        remoteId = "1569",
        type = ContentType.LIVE,
        name = "UK: BBC ONE",
        hasCatchup = true,
        catchupDays = 3,
    )
    private val spec = PlaybackSpec(
        mediaId = channel.id,
        title = channel.name,
        uri = "https://example.invalid/1569.ts",
        isLive = true,
        startOverAvailable = true,
        channelList = listOf(channel),
    )
    private val earlier = program(now - 7_200_000L, now - 600_000L)
    private val onAir = program(now - 600_000L, now + 1_200_000L)

    @Test
    fun startOverNeedsTheProgrammeOnAirFromTheGuide() {
        // No guide data for the channel: nothing to start over from, so no button.
        assertFalse(AppUiState().liveStartOverAvailable(spec, now))
        // Only past programmes are known.
        assertFalse(state(earlier).liveStartOverAvailable(spec, now))

        assertTrue(state(earlier, onAir).liveStartOverAvailable(spec, now))
        assertEquals(onAir, channel.startOverProgram(listOf(earlier, onAir), now))
    }

    @Test
    fun startOverNeedsTheArchiveToHoldTheProgramme() {
        // The catalog says the programme is not archived.
        assertFalse(state(onAir.copy(hasArchive = false)).liveStartOverAvailable(spec, now))
        assertTrue(state(onAir.copy(hasArchive = true)).liveStartOverAvailable(spec, now))
        // A channel without catch-up, or a stream the provider cannot restart.
        assertNull(channel.copy(hasCatchup = false).startOverProgram(listOf(onAir), now))
        assertFalse(state(onAir).liveStartOverAvailable(spec.copy(startOverAvailable = false), now))
        // The channel must be known to judge its archive window.
        assertFalse(state(onAir).liveStartOverAvailable(spec.copy(channelList = emptyList()), now))
        // A programme that started before the archive window began.
        val longAgo = program(now - 4 * 86_400_000L, now + 600_000L)
        assertNull(channel.startOverProgram(listOf(longAgo), now))
    }

    private fun state(vararg programs: Program) =
        AppUiState(livePlayerPrograms = mapOf(channel.id to programs.toList()))

    private fun program(startAt: Long, endAt: Long) = Program(
        id = "p:$startAt",
        providerId = 1L,
        channelId = "bbc1.uk",
        title = "Programme",
        startAt = startAt,
        endAt = endAt,
    )
}
