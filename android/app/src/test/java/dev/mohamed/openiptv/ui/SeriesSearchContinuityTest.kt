package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeriesSearchContinuityTest {
    @Test
    fun searchSectionsPreserveSourceOrderWithoutComparingTitles() {
        val entries = listOf(
            media("live", ContentType.LIVE, "Mystery Channel", plot = "Lost classics all day"),
            media("movie", ContentType.MOVIE, "The Lost City"),
            media("series", ContentType.SERIES, "AR-SUBS - Lost (2004) (US)"),
        )

        assertEquals(
            listOf(ContentType.LIVE, ContentType.MOVIE, ContentType.SERIES),
            searchResultTypesByRelevance(entries),
        )
    }

    @Test
    fun seriesLibrarySearchUsesTheOrderDeliveredByTheServer() {
        val items = listOf(
            media("citadel", ContentType.SERIES, "4K-AMZ - Citadel", plot = "A lost agent returns"),
            media("space", ContentType.SERIES, "4K-NF - Lost in Space"),
            media("lost", ContentType.SERIES, "AR-SUBS - Lost (2004) (US)"),
        )

        val filter = LibraryFilter(query = "Lost")
        val request = LibraryLoadRequest(ContentType.SERIES, null, filter)
        val state = LibraryState(type = ContentType.SERIES, filter = filter)
        val loaded = requireNotNull(state.applyLoadResult(request, null, emptyList(), items, emptyMap()))
        assertEquals(listOf("citadel", "space", "lost"), loaded.items.map(MediaEntry::id))
    }

    @Test
    fun searchRefreshReplacesTheOldOrderAndDropsOldLaterPages() {
        val filter = LibraryFilter(query = "Lost")
        val request = LibraryLoadRequest(ContentType.SERIES, null, filter)
        val oldFirst = media("old-first", ContentType.SERIES, "Lost")
        val newFirst = media("new-first", ContentType.SERIES, "A newly relevant title")
        val later = media("old-later-page", ContentType.SERIES, "Lost Again")
        val state = LibraryState(
            type = ContentType.SERIES, filter = filter, loadedRequest = request,
            items = listOf(oldFirst, newFirst, later), nextCursor = "old-cursor",
        )

        val refreshed = requireNotNull(state.applyLoadResult(
            request, null, emptyList(), listOf(newFirst, oldFirst), emptyMap(), nextCursor = "new-cursor",
        ))

        assertEquals(listOf("new-first", "old-first"), refreshed.items.map(MediaEntry::id))
        assertEquals("new-cursor", refreshed.nextCursor)
        assertTrue(refreshed.pendingRefreshItemIds.isEmpty())
    }

    @Test
    fun nextSearchPageCannotPromoteALocalExactTitleOrFavoriteAheadOfEarlierResults() {
        val filter = LibraryFilter(query = "Lost")
        val first = media("server-first", ContentType.SERIES, "Zed", plot = "Lost")
        val second = media("server-second", ContentType.SERIES, "Lost").copy(favorite = true)
        val state = LibraryState(type = ContentType.SERIES, filter = filter, items = listOf(first), nextCursor = "page-2")
        val request = LibraryMoreLoadRequest(ContentType.SERIES, null, filter, "page-2")

        val loaded = requireNotNull(state.applyMoreLoadResult(request, null, listOf(second), null))

        assertEquals(listOf("server-first", "server-second"), loaded.items.map(MediaEntry::id))
    }

    @Test
    fun preferredEpisodeUsesTheMostRecentlyPlayedMeaningfulResume() {
        val series = media("lost", ContentType.SERIES, "Lost")
        val oldResume = episode(13, resume = 20_000L, lastPlayedAt = 100L)
        val currentResume = episode(14, resume = 40_000L, lastPlayedAt = 200L)
        val nearComplete = episode(15, resume = 95_000L, lastPlayedAt = 300L)
        val details = SeriesDetails(series, mapOf(1 to listOf(oldResume, currentResume, nearComplete)))

        assertEquals(currentResume.id, details.preferredEpisode()?.id)
        assertEquals("Resume S1 E14", currentResume.primaryActionLabel())
        // 40 s of a 100 s fixture: too little watched to say how much is left.
        assertEquals("Resume", currentResume.progressLabel())
        assertTrue(currentResume.hasMeaningfulResumePosition())
        assertFalse(nearComplete.hasMeaningfulResumePosition())
        assertNull(nearComplete.progressLabel())
    }

    @Test
    fun seriesWithoutProgressDefaultsToItsFirstEpisode() {
        val series = media("show", ContentType.SERIES, "Show")
        val seasonTwo = episode(number = 1, season = 2)
        val seasonOne = episode(number = 1, season = 1)
        val details = SeriesDetails(series, linkedMapOf(2 to listOf(seasonTwo), 1 to listOf(seasonOne)))

        assertEquals(seasonOne.id, details.preferredEpisode()?.id)
        assertEquals("Play S1 E1", seasonOne.primaryActionLabel())
        assertEquals(2, details.seasonForEpisodeFocusKey("episode:${seasonTwo.id}"))
        assertNull(details.seasonForEpisodeFocusKey("episode:missing"))
    }

    @Test
    fun completedEpisodeAdvancesToTheNextUnwatchedEpisodeAndRemainsVisibleAsWatched() {
        val series = media("lost", ContentType.SERIES, "Lost")
        val staleResume = episode(number = 5, resume = 20_000L, lastPlayedAt = 100L)
        val completed = completedEpisode(number = 13, playedAt = 500L)
        val next = episode(number = 14)
        val details = SeriesDetails(series, mapOf(1 to listOf(staleResume, completed, next)))

        assertTrue(completed.isWatched())
        assertEquals("Watched", completed.progressLabel())
        assertEquals("Replay S1 E13", completed.primaryActionLabel())
        assertEquals(next.id, details.preferredEpisode()?.id)
        assertEquals("Play S1 E14", details.preferredEpisode()?.primaryActionLabel())
    }

    @Test
    fun completingTheLastAvailableEpisodeOffersReplayInsteadOfStartingAtEpisodeOne() {
        val series = media("lost", ContentType.SERIES, "Lost")
        val first = completedEpisode(number = 13, playedAt = 400L)
        val latest = completedEpisode(number = 14, playedAt = 500L)
        val details = SeriesDetails(series, mapOf(1 to listOf(first, latest)))

        assertEquals(latest.id, details.preferredEpisode()?.id)
        assertEquals("Replay S1 E14", details.preferredEpisode()?.primaryActionLabel())
    }

    @Test
    fun playerProgressOptimisticallyRefreshesThePreservedDetailsState() {
        val series = media("lost", ContentType.SERIES, "Lost")
        val previous = episode(number = 13)
        val current = episode(number = 14)
        val initial = AppUiState(
            route = AppRoute.Player,
            details = DetailsState(
                entry = series,
                series = SeriesDetails(series, mapOf(1 to listOf(previous, current))),
            ),
        )

        val resumed = initial.applyEpisodePlaybackProgress(
            mediaId = current.id,
            positionMs = 40_000L,
            durationMs = 100_000L,
            ended = false,
            playedAt = 500L,
        )
        val resumedSeries = requireNotNull(resumed.details.series)
        val resumedEpisode = resumedSeries.seasons.getValue(1)[1]
        assertEquals(40_000L, resumedEpisode.resumePositionMs)
        assertEquals("Resume S1 E14", resumedSeries.preferredEpisode()?.primaryActionLabel())

        val nearEnd = resumed.applyEpisodePlaybackProgress(
            mediaId = current.id,
            positionMs = 95_000L,
            durationMs = 100_000L,
            ended = false,
            playedAt = 600L,
        )
        val nearEndEpisode = requireNotNull(nearEnd.details.series).seasons.getValue(1)[1]
        assertFalse(nearEndEpisode.isWatched())
        assertEquals(95_000L, nearEndEpisode.resumePositionMs)

        val completed = nearEnd.applyEpisodePlaybackProgress(
            mediaId = current.id,
            positionMs = 100_000L,
            durationMs = 100_000L,
            ended = true,
            playedAt = 700L,
        )
        val completedSeries = requireNotNull(completed.details.series)
        val completedEpisode = completedSeries.seasons.getValue(1)[1]
        assertTrue(completedEpisode.isWatched())
        assertEquals(0L, completedEpisode.resumePositionMs)
        assertEquals("Replay S1 E14", completedSeries.preferredEpisode()?.primaryActionLabel())

        val stale = completed.applyEpisodePlaybackProgress(
            mediaId = current.id,
            positionMs = 10_000L,
            durationMs = 100_000L,
            ended = false,
            playedAt = 650L,
        )
        assertEquals(completed, stale)
    }

    private fun media(id: String, type: ContentType, name: String, plot: String = "") = MediaEntry(
        id = id,
        providerId = 1L,
        remoteId = id,
        type = type,
        name = name,
        plot = plot,
    )

    private fun episode(
        number: Int,
        season: Int = 1,
        resume: Long = 0L,
        lastPlayedAt: Long? = null,
    ) = Episode(
        id = "episode-$season-$number",
        providerId = 1L,
        seriesRemoteId = "lost",
        seasonNumber = season,
        episodeNumber = number,
        name = "Episode $number",
        streamUrl = "https://example.invalid/$season/$number.mp4",
        durationMs = 100_000L,
        resumePositionMs = resume,
        lastPlayedAt = lastPlayedAt,
    )

    private fun completedEpisode(number: Int, season: Int = 1, playedAt: Long) =
        episode(number = number, season = season, lastPlayedAt = playedAt).copy(
            watchProgress = WatchProgress(
                mediaId = "episode-$season-$number",
                positionMs = 100_000L,
                durationMs = 100_000L,
                completed = true,
                playedAt = playedAt,
            ),
        )
}
