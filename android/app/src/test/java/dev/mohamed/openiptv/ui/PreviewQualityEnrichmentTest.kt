package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.VideoTrackObservation
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MEDIA3_PREVIEW_SOURCE
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.videoQualityBadgeLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreviewQualityEnrichmentTest {
    @Test
    fun previewUpdatesExistingBrowseSnapshotsWithoutChangingUnrelatedMediaOrNavigation() {
        val channel = media("channel")
        val other = media("other")
        val state = AppUiState(
            route = AppRoute.Search,
            homeRows = listOf(HomeRow("Live", listOf(channel, other))),
            library = LibraryState(items = listOf(channel), favoriteItems = listOf(channel)),
            searchResults = listOf(channel, other),
            details = DetailsState(entry = channel),
        )
        val updated = state.withObservedVideoTrack(observation(channel.id))
        val snapshots = listOf(
            updated.homeRows.single().items.first(), updated.library.items.single(),
            updated.library.favoriteItems.single(), updated.searchResults.first(), requireNotNull(updated.details.entry),
        )
        snapshots.forEach { assertEquals("HD", it.videoQualityBadgeLabel()) }
        assertEquals(other, updated.searchResults.last())
        assertEquals(state.route, updated.route)
    }

    @Test
    fun episodePreviewEnrichesOnlyThatEpisodeWithoutPromotingItsQualityToTheWholeSeries() {
        val series = media("series").copy(type = ContentType.SERIES)
        val episode = Episode("episode", 1, "series", 1, 1, "Pilot", "https://example.test/pilot")
        val state = AppUiState(details = DetailsState(entry = series,
            series = SeriesDetails(series, mapOf(1 to listOf(episode, episode.copy(id = "other"))))))
        val updated = state.withObservedVideoTrack(observation(episode.id))
        val details = requireNotNull(updated.details.series)
        assertEquals("HD", details.seasons.getValue(1).first().videoQualityBadgeLabel())
        assertNull(details.seasons.getValue(1).last().videoQualityBadgeLabel())
        assertNull(details.series.videoQualityBadgeLabel())
        assertEquals(series, updated.details.entry)
    }

    private fun media(id: String) = MediaEntry(
        id = id, providerId = 1, remoteId = id, type = ContentType.LIVE, name = id,
    )
    private fun observation(id: String) = VideoTrackObservation(
        id, "fingerprint", 1280, 720, System.currentTimeMillis(), MEDIA3_PREVIEW_SOURCE,
    )
}
