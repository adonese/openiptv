package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaWatchHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchEditionWatchHistoryTest {
    @Test
    fun resumeIdentifiesTheExactEpisodeTimeLeftAndFraction() {
        val history = history(positionMs = 1_440_000L, durationMs = 3_600_000L)

        assertEquals("Resume S2 E4 · 36 min left", searchEditionHistoryLabel(history))
        assertEquals(.4f, requireNotNull(searchEditionHistoryFraction(history)), .001f)
    }

    @Test
    fun explicitCompletionDescribesTheEpisodeWithoutClaimingTheSeriesIsFinished() {
        val completed = history(positionMs = 3_600_000L, durationMs = 3_600_000L).copy(completed = true)

        assertEquals("Watched S2 E4", searchEditionHistoryLabel(completed))
        assertNull(searchEditionHistoryFraction(completed))
        assertEquals("Watched", searchEditionHistoryLabel(completed.copy(episode = null)))
        val unnumberedEpisode = requireNotNull(completed.episode).copy(episodeNumber = 0)
        assertEquals("Watched episode in S2", searchEditionHistoryLabel(completed.copy(episode = unnumberedEpisode)))
        assertEquals(
            "Watched episode",
            searchEditionHistoryLabel(completed.copy(episode = unnumberedEpisode.copy(seasonNumber = -1))),
        )
    }

    @Test
    fun nearEndCheckpointIsStillLastPlayedRatherThanWatchedOrAResumeSuggestion() {
        val nearEnd = history(positionMs = 3_420_000L, durationMs = 3_600_000L)

        assertEquals("Last played S2 E4 · 3 min left", searchEditionHistoryLabel(nearEnd))
        assertNull(searchEditionHistoryFraction(nearEnd))
    }

    @Test
    fun unavailableEpisodeRemainsIdentifiableWithoutAPromiseToResumeIt() {
        val unavailable = history(positionMs = 1_440_000L, durationMs = 3_600_000L).copy(available = false)

        assertEquals("Last watched S2 E4 · 36 min left", searchEditionHistoryLabel(unavailable))
        assertNull(searchEditionHistoryFraction(unavailable))
    }

    @Test
    fun unknownDurationAndZeroPositionDoNotInventTimeLeft() {
        val unknown = history(positionMs = 150_000L, durationMs = 0L)

        assertEquals("Resume S2 E4 · 02:30", searchEditionHistoryLabel(unknown))
        assertNull(searchEditionHistoryFraction(unknown))
        // A minute and a half in is not progress worth naming.
        assertEquals("Resume S2 E4", searchEditionHistoryLabel(unknown.copy(positionMs = 90_000L)))
        assertEquals("Resume S2 E4", searchEditionHistoryLabel(history(positionMs = 90_000L)))
        val zero = unknown.copy(positionMs = 0L)
        assertEquals("Previously played S2 E4", searchEditionHistoryLabel(zero))
        assertNull(searchEditionHistoryFraction(zero))
    }

    @Test
    fun latestProgressMarkerUsesExactKeysAndTimestampsWhilePreservingProviderOrderOnTies() {
        val first = series("first")
        val second = series("second")
        val entries = listOf(first, second)
        val histories = mapOf(
            first.id to history().copy(playedAt = 1_000L),
            second.id to history().copy(playedAt = 2_000L),
            "another-group" to history().copy(playedAt = 3_000L),
        )

        assertEquals(second.id, latestSearchEditionHistoryId(entries, histories))
        assertEquals(first.id, latestSearchEditionHistoryId(entries, histories + (first.id to history().copy(playedAt = 2_000L))))
        assertNull(latestSearchEditionHistoryId(entries, mapOf("another-group" to history())))
        assertEquals(listOf(first.id, second.id), entries.map(MediaEntry::id))
    }

    @Test
    fun accountBoundaryClearsTheOpenVersionsAndTheirWatchHistory() {
        val edition = series("private")
        val state = AppUiState(
            route = AppRoute.SearchEditions(edition.id),
            searchEditions = listOf(edition),
            searchEditionsWatchHistory = mapOf(edition.id to history()),
        )

        val reset = state.resetForPersonalizationBoundary(AppRoute.Home)

        assertEquals(AppRoute.Home, reset.route)
        assertTrue(reset.searchEditions.isEmpty())
        assertTrue(reset.searchEditionsWatchHistory.isEmpty())
    }

    private fun history(positionMs: Long = 1_440_000L, durationMs: Long = 3_600_000L) = MediaWatchHistory(
        mediaId = "1:episode:show-2-4",
        positionMs = positionMs,
        durationMs = durationMs,
        completed = false,
        playedAt = 1_000L,
        episode = Episode(
            id = "1:episode:show-2-4", providerId = 1L, seriesRemoteId = "show",
            seasonNumber = 2, episodeNumber = 4, name = "Episode four", streamUrl = "",
        ),
    )

    private fun series(remoteId: String) = MediaEntry(
        id = "1:series:$remoteId", providerId = 1L, remoteId = remoteId, type = ContentType.SERIES, name = "The Sopranos",
    )
}
