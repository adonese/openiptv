package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.subtitle.SubtitleMediaIdentity
import dev.mohamed.openiptv.subtitle.SubtitleMediaType
import org.junit.Assert.*
import org.junit.Test

class NextEpisodeSubtitleTest {
    private val current = Episode("episode:1", 1L, "series", 1, 10, "Finale", "https://example.invalid/1")
    private val next = current.copy(id = "episode:2", seasonNumber = 2, episodeNumber = 1, durationMs = 2_400_000L)
    private val playback = PlaybackSpec(
        mediaId = current.id, title = "Show", uri = current.streamUrl, parentSeriesMediaId = "series:1",
        episodeQueue = listOf(current, next), selectedEpisodeIndex = 0,
        subtitleIdentity = SubtitleMediaIdentity("Show", seasonNumber = 1, episodeNumber = 10, type = SubtitleMediaType.EPISODE, imdbId = "tt1234"),
    )

    @Test fun nextEpisodeUsesItsOwnNumbersAndDurationIncludingSeasonTransitions() {
        val target = requireNotNull(playback.nextEpisodeSubtitle())
        assertEquals(next.id, target.mediaId)
        assertEquals(2, target.identity.seasonNumber)
        assertEquals(1, target.identity.episodeNumber)
        assertEquals(next.durationMs, target.identity.runtimeMs)
        assertEquals("tt1234", target.identity.imdbId)
    }

    @Test fun staleSelectedIndexCannotPrefetchTheWrongEpisode() {
        assertEquals(next.id, playback.copy(selectedEpisodeIndex = 99).nextEpisodeSubtitle()?.mediaId)
    }

    @Test fun missingQueueOrCurrentEpisodeOrNextEpisodeNeverGuesses() {
        listOf(
            playback.copy(episodeQueue = emptyList()), playback.copy(episodeQueue = listOf(next)),
            playback.copy(mediaId = next.id), playback.copy(episodeQueue = listOf(current)),
        ).forEach { assertNull(it.nextEpisodeSubtitle()) }
    }

    @Test fun oneOffLiveAndMissingIdentityNeverPrefetch() {
        listOf(
            playback.copy(isOneOff = true), playback.copy(isLive = true),
            playback.copy(parentSeriesMediaId = null), playback.copy(subtitleIdentity = null),
        ).forEach { assertNull(it.nextEpisodeSubtitle()) }
    }
}
