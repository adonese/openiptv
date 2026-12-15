package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EpisodeProgressProofPresentationTest {
    @Test
    fun aCatalogCorrectionAfterCheckpointAcceptanceCannotPaintLostProgressOntoDark() {
        val lost = root("Lost", 2004, "4607")
        val dark = root("Dark", 2017, "70523")
        val original = lost.playbackProgressSourceSnapshot(episode(), 1)
        val state = state(dark)

        assertEquals(state, state.applyEpisodePlaybackProgress(
            episode().id, 40_000, 100_000, false, 5_000, expectedSnapshot = original,
        ))
    }

    @Test
    fun missingFactsCanBecomeKnownWithoutSuppressingTheSameShowProgress() {
        val original = root("Lost", null, null).playbackProgressSourceSnapshot(episode(), 1)
        val current = state(root("Lost", 2004, "4607"))

        val updated = current.applyEpisodePlaybackProgress(
            episode().id, 40_000, 100_000, false, 5_000, expectedSnapshot = original,
        )

        assertEquals(40_000L, updated.details.series!!.seasons.getValue(1).single().resumePositionMs)
    }

    @Test
    fun aReusedCoordinateOrProviderRevisionCannotReceiveTheOldCheckpoint() {
        val lost = root("Lost", 2004, "4607")
        val proof = lost.playbackProgressSourceSnapshot(episode(), 1)
        val reusedCoordinate = state(lost, episode().copy(episodeNumber = 2))
        val changedProvider = state(lost).copy(
            providers = listOf(ProviderProfile(id = 4, name = "Fixture", type = ProviderType.M3U,
                configurationRevision = 2)),
        )

        listOf(reusedCoordinate, changedProvider).forEach { current ->
            assertEquals(current, current.applyEpisodePlaybackProgress(
                episode().id, 40_000, 100_000, false, 5_000, expectedSnapshot = proof,
            ))
        }
    }

    @Test
    fun retainedLostDetailsDoNotAlterANewDarkPlayersQueueWithTheSameIds() {
        val lost = root("Lost", 2004, "4607")
        val dark = root("Dark", 2017, "70523")
        val darkEpisode = episode().copy(name = "Dark episode")
        val current = state(lost).copy(currentPlayback = PlaybackSpec(
            mediaId = darkEpisode.id, title = "Dark", uri = "https://proof-ui.invalid/dark",
            episodeQueue = listOf(darkEpisode), progressSourceSnapshot = dark.playbackProgressSourceSnapshot(darkEpisode, 1),
        ))

        val updated = current.applyEpisodePlaybackProgress(
            episode().id, 40_000, 100_000, false, 5_000,
            expectedSnapshot = lost.playbackProgressSourceSnapshot(episode(), 1),
        )

        assertEquals(40_000L, updated.details.series!!.seasons.getValue(1).single().resumePositionMs)
        val playback = requireNotNull(updated.currentPlayback)
        assertEquals(listOf(darkEpisode), playback.episodeQueue)
        assertNull(playback.episodeQueue.single().watchProgress)
    }

    @Test
    fun aCachedFeedPositionCannotOverwriteFreshResumeOrExplicitStartOver() {
        val lost = root("Lost", 2004, "4607")
        val ep = episode()
        val item = FeedItem(
            "cached", FeedContinuationType.CONTINUE, lost.copy(id = ep.id, type = ContentType.EPISODE),
            episode = ep, parentSeries = lost, episodeQueue = listOf(ep),
            progress = WatchProgress(ep.id, 20_000, 100_000, false, 1_000),
        )
        val fresh = PlaybackSpec(mediaId = ep.id, title = "Episode", uri = "https://proof-ui.invalid/episode",
            startPositionMs = 70_000, resumeCheckpointMs = 80_000)

        assertEquals(70_000L, fresh.withFeedEpisodeContext(item).startPositionMs)
        assertEquals(80_000L, fresh.withFeedEpisodeContext(item).resumeCheckpointMs)
        val reset = fresh.copy(startPositionMs = 0, resumeCheckpointMs = 0).withFeedEpisodeContext(item, 0)
        assertEquals(0L, reset.startPositionMs)
        assertEquals(0L, reset.resumeCheckpointMs)
    }

    private fun state(series: MediaEntry, ep: Episode = episode()) = AppUiState(
        route = AppRoute.Player,
        providers = listOf(ProviderProfile(id = 4, name = "Fixture", type = ProviderType.M3U,
            configurationRevision = 1)),
        details = DetailsState(entry = series, series = SeriesDetails(series, mapOf(1 to listOf(ep)))),
    )

    private fun root(title: String, year: Int?, tmdb: String?) =
        MediaEntry("4:series:reused", 4, "reused", ContentType.SERIES, name = title, year = year,
            metadata = tmdb?.let { mapOf("tmdb_id" to it) }.orEmpty())

    private fun episode() = Episode(
        "4:episode:reused", 4, "reused", 1, 1, "Episode", "https://proof-ui.invalid/episode",
        durationMs = 100_000,
    )
}
