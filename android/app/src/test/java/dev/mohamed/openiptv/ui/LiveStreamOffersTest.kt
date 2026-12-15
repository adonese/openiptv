package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.*
import org.junit.Test

class LiveStreamOffersTest {
    private fun live(id: String, provider: Long = 1L) = MediaEntry(id, provider, id, ContentType.LIVE, name = "Match")

    @Test fun everyDistinctLiveOfferSurvivesIdenticalTitlesAndProviderOrder() {
        val result = liveStreamOffers(listOf(live("a"), live("b"), live("a"), live("c", 2), live("movie").copy(type = ContentType.MOVIE)))
        assertEquals(listOf("a", "b", "c"), result.map { it.entry.id })
        assertEquals(listOf("Stream 1/2", "Stream 2/2", null), result.map { it.streamLabel })
    }

    @Test fun metadataUpdatesAndAppendedOffersRetainExistingIdentityAndOrder() {
        val original = liveStreamOffers(listOf(live("a"), live("b")))
        val updated = liveStreamOffers(listOf(live("b").copy(metadata = mapOf("video_height" to "1080")), live("c"), live("a")), original.map { it.entry.id })
        assertEquals(listOf("a", "b", "c"), updated.map { it.entry.id })
        assertEquals("1080", updated[1].entry.metadata["video_height"])
        assertEquals(listOf("Stream 1/3", "Stream 2/3", "Stream 3/3"), updated.map { it.streamLabel })
    }
    @Test fun mixedTvResultsNeverPutLiveOffersIntoEditions() {
        val movie = live("movie").copy(type = ContentType.MOVIE, name = "A film")
        val grouped = tvSearchResultGroups(listOf(live("a"), movie, live("b")))
        assertEquals(listOf("a", "movie", "b"), grouped.map { it.primary.id })
        assertEquals(listOf(1, 1), grouped.filter { it.primary.isLive }.map { it.editions.size })
    }

}
