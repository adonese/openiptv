package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class DetailsEpisodeActionsPresentationTest {
    @Test
    fun markUnwatchedMatchesANeverWatchedEpisodeOnItsRowAndInDetailsNextUp() {
        val first = watched(episode(1), playedAt = 1_000L)
        val second = watched(episode(2), playedAt = 2_000L)
        val third = episode(3).copy(resumePositionMs = 30_000L,
            watchProgress = WatchProgress(episode(3).id, 30_000L, 100_000L, false, 500L))
        val current = state(show, first, second, third)
        assertEquals(third.id, current.details.series!!.preferredEpisode()?.id)

        val updated = current.applyEpisodeUnwatched(second.id, playedAt = 3_000L,
            expectedSnapshot = show.playbackProgressSourceSnapshot(second, 1))

        val episodes = updated.details.series!!.seasons.getValue(1)
        val reversed = episodes[1]
        assertFalse(reversed.isWatched())
        assertFalse(reversed.hasMeaningfulResumePosition())
        assertNull(reversed.progressLabel())
        assertEquals(0L, reversed.resumePositionMs)
        assertEquals(100_000L, reversed.watchProgress?.durationMs)
        assertEquals("Play S1 E2", reversed.primaryActionLabel())
        assertSame(first, episodes[0])
        assertSame(third, episodes[2])
        // Without a feed tombstone the reversed episode is again the next one after E1; the older
        // partly watched E3 does not overtake that newer completion.
        assertEquals(second.id, updated.details.series!!.preferredEpisode()?.id)

        // The row (badge, bar, label) and Details' Resume/next-up match an E2 never watched.
        val neverWatched = state(show, first, episode(2), third).details.series!!
        fun Episode.rowFacts() = listOf(isWatched(), progressFraction(), progressLabel(), resumePositionMs)
        assertEquals(neverWatched.seasons.getValue(1)[1].rowFacts(), reversed.rowFacts())
        val next = requireNotNull(updated.details.series!!.preferredEpisode())
        val neverNext = requireNotNull(neverWatched.preferredEpisode())
        assertEquals(neverNext.id, next.id)
        assertEquals(neverNext.primaryActionLabel(), next.primaryActionLabel())
        assertEquals(neverNext.detailsInfoLabel(), next.detailsInfoLabel())
    }

    @Test
    fun markUnwatchedIgnoresAChangedProviderRevisionAnotherShowOrAStaleWrite() {
        val second = watched(episode(2), playedAt = 2_000L)
        val current = state(show, watched(episode(1), playedAt = 1_000L), second)
        val changedRevision = current.copy(providers = listOf(ProviderProfile(id = 4, name = "Fixture",
            type = ProviderType.M3U, configurationRevision = 2)))
        val otherShow = show.copy(name = "Another show", metadata = mapOf("tmdb_id" to "70523"))

        assertEquals(changedRevision, changedRevision.applyEpisodeUnwatched(second.id, 3_000L,
            show.playbackProgressSourceSnapshot(second, 1)))
        assertEquals(current, current.applyEpisodeUnwatched(second.id, 3_000L,
            otherShow.playbackProgressSourceSnapshot(second, 1)))
        assertEquals(current, current.applyEpisodeUnwatched(second.id, 1_500L,
            show.playbackProgressSourceSnapshot(second, 1)))
    }

    private val show = MediaEntry("4:series:show", 4, "show", ContentType.SERIES, name = "Lost",
        year = 2004, metadata = mapOf("tmdb_id" to "4607"))

    private fun episode(number: Int) = Episode("4:episode:show-1-$number", 4, "show", 1, number,
        "Episode $number", "https://x.invalid/$number", durationMs = 100_000L)

    private fun watched(episode: Episode, playedAt: Long) = episode.copy(lastPlayedAt = playedAt,
        watchProgress = WatchProgress(episode.id, 100_000L, 100_000L, true, playedAt))

    private fun state(series: MediaEntry, vararg episodes: Episode) = AppUiState(
        route = AppRoute.Details(series.id),
        providers = listOf(ProviderProfile(id = 4, name = "Fixture", type = ProviderType.M3U,
            configurationRevision = 1)),
        details = DetailsState(entry = series, series = SeriesDetails(series, mapOf(1 to episodes.toList()))),
    )
}
