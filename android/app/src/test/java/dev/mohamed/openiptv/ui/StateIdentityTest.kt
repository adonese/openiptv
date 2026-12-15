package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.VideoTrackObservation
import dev.mohamed.openiptv.data.withVerifiedSelectableSubtitleTracks
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.MEDIA3_PREVIEW_SOURCE
import dev.mohamed.openiptv.domain.PREVIEW_VIDEO_OBSERVATION_TTL_MS
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.videoQualityBadgeLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class StateIdentityTest {
    @Test
    fun unchangedListsAndMapsKeepTheirInstance() {
        val list = listOf("a", "b", "c")
        assertSame(list, list.mapPreservingIdentity { it })
        val map = mapOf(1 to list, 2 to listOf("d"))
        assertSame(map, map.mapValuesPreservingIdentity { it })
    }

    @Test
    fun aChangedElementCopiesOnlyThatListAndKeepsOrderAndNeighbours() {
        val first = media("first")
        val second = media("second")
        val third = media("third")
        val list = listOf(first, second, third)
        val updated = list.mapPreservingIdentity { if (it === second) it.copy(name = "changed") else it }
        assertNotSame(list, updated)
        assertEquals(listOf("first", "changed", "third"), updated.map(MediaEntry::name))
        assertSame(first, updated[0])
        assertSame(third, updated[2])
        assertEquals(listOf(first, second, third), list)
    }

    @Test
    fun aPreviewOfOneChannelLeavesHomeFeedGuideSearchAndDetailsIdentical() {
        val channel = media("channel")
        val other = media("other")
        val state = browseState(channel, other)
        val updated = state.withObservedVideoTrack(observation(channel.id))

        assertEquals("HD", updated.library.items.first().videoQualityBadgeLabel())
        assertSame(other, updated.library.items.last())
        assertSame(state.homeRows, updated.homeRows)
        assertSame(state.continuationFeed, updated.continuationFeed)
        assertSame(state.guide, updated.guide)
        assertSame(state.searchResults, updated.searchResults)
        assertSame(state.details, updated.details)
        assertSame(state.library.favoriteItems, updated.library.favoriteItems)
        assertEquals(state.route, updated.route)
    }

    @Test
    fun aRepeatedPreviewReportOfTheSameDimensionsReturnsTheSameState() {
        val state = browseState(media("channel"), media("other"))
        val first = observation("channel")
        val observed = state.withObservedVideoTrack(first)
        assertNotSame(state, observed)
        // Bitrate-only switches and revisits report the same dimensions again; re-publishing them
        // re-prepared every browse surface while the preview started.
        assertSame(observed, observed.withObservedVideoTrack(first.copy(updatedAt = first.updatedAt + 60_000L)))
        assertNotSame(observed, observed.withObservedVideoTrack(first.copy(width = 1920, height = 1080)))
        // A preview sample expires, so a report well into its lifetime still refreshes it.
        val later = first.copy(updatedAt = first.updatedAt + PREVIEW_VIDEO_OBSERVATION_TTL_MS / 2)
        assertEquals(later.updatedAt, observed.withObservedVideoTrack(later).library.items.first().videoTrackObservedAt)
    }

    @Test
    fun anObservationForMediaThatIsNotVisibleReturnsTheSameState() {
        val state = browseState(media("channel"), media("other"))
        assertSame(state, state.withObservedVideoTrack(observation("not-visible")))
        assertSame(
            state,
            state.withVerifiedSelectableSubtitleTracks("not-visible", setOf("en")),
        )
    }

    @Test
    fun aFeedItemObservationCopiesOnlyItsSectionAndKeepsTheOtherSections() {
        val movie = media("movie").copy(type = ContentType.MOVIE)
        val unrelated = media("unrelated").copy(type = ContentType.MOVIE)
        val watched = FeedSection("continue", "Continue watching", listOf(feedItem(movie), feedItem(unrelated)))
        val picks = FeedSection("picks", "Picks for you", listOf(feedItem(unrelated)))
        val state = AppUiState(
            continuationFeed = ContinuationFeedState(sections = listOf(watched, picks)),
            homeRows = listOf(HomeRow("Movies", listOf(unrelated))),
        )
        val updated = state.withVerifiedSelectableSubtitleTracks(movie.id, setOf("en"))

        val section = updated.continuationFeed.sections.first()
        assertEquals(movie.withVerifiedSelectableSubtitleTracks(setOf("en")), section.items.first().media)
        assertSame(watched.items.last(), section.items.last())
        assertSame(picks, updated.continuationFeed.sections.last())
        assertSame(state.homeRows, updated.homeRows)
        assertSame(state.library, updated.library)
    }

    @Test
    fun anEpisodeObservationCopiesOnlyItsSeason() {
        val series = media("series").copy(type = ContentType.SERIES)
        val pilot = Episode("pilot", 1, "series", 1, 1, "Pilot", "https://example.test/pilot")
        val later = Episode("later", 1, "series", 2, 1, "Later", "https://example.test/later")
        val seasons = mapOf(1 to listOf(pilot), 2 to listOf(later))
        val state = AppUiState(details = DetailsState(entry = series, series = SeriesDetails(series, seasons)))
        val updated = state.withObservedVideoTrack(observation(pilot.id))

        val details = requireNotNull(updated.details.series)
        assertEquals("HD", details.seasons.getValue(1).single().videoQualityBadgeLabel())
        assertSame(seasons.getValue(2), details.seasons.getValue(2))
        assertSame(series, details.series)
        assertSame(series, updated.details.entry)
        assertEquals(listOf(1, 2), details.seasons.keys.toList())
    }

    @Test
    fun aRevalidatedButEqualFeedKeepsThePublishedInstances() {
        val shown = feed()
        val revalidated = feed()
        assertEquals(shown, revalidated)
        assertNotSame(shown, revalidated)
        assertSame(shown, revalidated.sharingEqualWith(shown))
    }

    @Test
    fun aChangedCardSharesEveryEqualSectionAndCardInIncomingOrder() {
        val shown = feed()
        val changedMovie = media("movie-2").copy(type = ContentType.MOVIE, name = "renamed")
        val incoming = listOf(
            FeedSection("new", "New shelf", listOf(feedItem(media("movie-9")))),
            feed()[1].copy(items = listOf(feedItem(media("movie-1")), feedItem(changedMovie))),
            feed()[0],
        )
        val shared = incoming.sharingEqualWith(shown)

        assertEquals(incoming, shared)
        assertEquals(listOf("new", "picks", "continue"), shared.map(FeedSection::id))
        assertSame(incoming[0], shared[0])
        assertSame(shown[0], shared[2])
        assertSame(shown[1].items[0], shared[1].items[0])
        assertSame(incoming[1].items[1], shared[1].items[1])
    }

    @Test
    fun anEqualLocalContinuationKeepsThePublishedSectionsList() {
        val shown = ContinuationFeedState(sections = feed(continueId = CONTINUE_WATCHING_SECTION_ID), loadedProviderId = 1L)
        val local = feed(continueId = CONTINUE_WATCHING_SECTION_ID).sharingEqualWith(shown.sections)
        val published = shown.publishLocal(1L, local)

        assertSame(shown.sections, published.sections)
        assertEquals(true, published.loading)
    }

    private fun browseState(channel: MediaEntry, other: MediaEntry): AppUiState {
        val movie = media("movie").copy(type = ContentType.MOVIE)
        return AppUiState(
            homeRows = listOf(HomeRow("Movies", listOf(movie))),
            continuationFeed = ContinuationFeedState(
                sections = listOf(FeedSection("continue", "Continue watching", listOf(feedItem(movie)))),
            ),
            library = LibraryState(items = listOf(channel, other), favoriteItems = listOf(other)),
            guide = GuideState(channels = listOf(other)),
            searchResults = listOf(movie),
            details = DetailsState(entry = movie),
        )
    }

    private fun feed(continueId: String = "continue") = listOf(
        FeedSection(continueId, "Continue watching", listOf(feedItem(media("movie-1").copy(type = ContentType.MOVIE)))),
        FeedSection(
            "picks", "Picks for you",
            listOf(feedItem(media("movie-1")), feedItem(media("movie-2").copy(type = ContentType.MOVIE))),
        ),
    )

    private fun feedItem(media: MediaEntry) = FeedItem(
        id = "feed-${media.id}", continuationType = FeedContinuationType.CONTINUE, media = media,
    )

    private fun media(id: String) = MediaEntry(
        id = id, providerId = 1, remoteId = id, type = ContentType.LIVE, name = id,
    )

    private fun observation(id: String) = VideoTrackObservation(
        id, "fingerprint", 1280, 720, System.currentTimeMillis(), MEDIA3_PREVIEW_SOURCE,
    )
}
