package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.playerQualityBadgeLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerQuietChromeTest {
    @Test
    fun qualityBadgeOnlyNamesFourKAndAbove() {
        assertNull(playerQualityBadgeLabel(720, 576))
        assertNull(playerQualityBadgeLabel(1280, 720))
        assertNull(playerQualityBadgeLabel(1920, 1080))
        assertNull(playerQualityBadgeLabel(2560, 1440))
        assertNull(playerQualityBadgeLabel(0, 0))
        assertEquals("4K", playerQualityBadgeLabel(3840, 2160))
        assertEquals("8K", playerQualityBadgeLabel(7680, 4320))
    }

    @Test
    fun goLiveOnlyWhenPausedOrBehindTheBroadcast() {
        // At the live edge, with or without a measured offset.
        assertFalse(liveBehindLiveEdge(paused = false, pausedSinceLive = false, liveOffsetMs = null, targetOffsetMs = null))
        assertFalse(liveBehindLiveEdge(paused = false, pausedSinceLive = false, liveOffsetMs = 20_000L, targetOffsetMs = 18_000L))
        assertFalse(liveBehindLiveEdge(paused = false, pausedSinceLive = false, liveOffsetMs = 30_000L, targetOffsetMs = null))
        // Paused, or resumed from a pause on a stream that cannot measure its delay.
        assertTrue(liveBehindLiveEdge(paused = true, pausedSinceLive = false, liveOffsetMs = null, targetOffsetMs = null))
        assertTrue(liveBehindLiveEdge(paused = false, pausedSinceLive = true, liveOffsetMs = null, targetOffsetMs = null))
        // Measurably behind the stream's own delay.
        assertTrue(liveBehindLiveEdge(paused = false, pausedSinceLive = false, liveOffsetMs = 90_000L, targetOffsetMs = 18_000L))
        assertTrue(liveBehindLiveEdge(paused = false, pausedSinceLive = false, liveOffsetMs = 60_000L, targetOffsetMs = null))
    }

    @Test
    fun episodeHeadingLeadsWithTheShowNotTheProviderFilename() {
        val heading = episodeSpec(
            name = "FR - The Good Fight - S02E04",
            series = "FR - The Good Fight",
            season = 2,
            number = 4,
        ).playerHeading()

        assertEquals("The Good Fight", heading.title)
        assertEquals("S2 E4", heading.subtitle)
    }

    @Test
    fun episodeHeadingKeepsTheEpisodesOwnTitle() {
        val heading = episodeSpec(
            name = "The Good Fight - S02E04 - Day 425",
            series = "The Good Fight",
            season = 2,
            number = 4,
        ).playerHeading()

        assertEquals("The Good Fight", heading.title)
        assertEquals("S2 E4 · Day 425", heading.subtitle)
    }

    @Test
    fun moviesAndChannelsKeepTheirCleanedTitle() {
        val movie = PlaybackSpec(mediaId = "1:movie:m", title = "Heat", subtitle = "", uri = "https://example.invalid/m.mp4")
        assertEquals(PlayerHeading("Heat", ""), movie.playerHeading())

        val channel = PlaybackSpec(mediaId = "1:live:c", title = "beIN SPORTS 1", uri = "https://example.invalid/c.ts", isLive = true)
        assertEquals("beIN SPORTS 1", channel.playerHeading().title)
    }

    private fun episodeSpec(name: String, series: String, season: Int, number: Int): PlaybackSpec {
        val episode = Episode(
            id = "1:episode:e",
            providerId = 1L,
            seriesRemoteId = "s",
            seasonNumber = season,
            episodeNumber = number,
            name = name,
            streamUrl = "https://example.invalid/e.mkv",
        )
        return PlaybackSpec(
            mediaId = episode.id,
            title = episode.name,
            subtitle = "$series · S$season E$number",
            uri = episode.streamUrl,
            episodeQueue = listOf(episode),
            selectedEpisodeIndex = 0,
            seriesTitle = series,
        )
    }
}
