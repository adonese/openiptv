package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LiveChannels
import dev.mohamed.openiptv.domain.LiveRecommendations
import dev.mohamed.openiptv.domain.MEDIA3_PREVIEW_SOURCE
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.liveOffAirAt
import dev.mohamed.openiptv.domain.withLiveOffAirAt
import dev.mohamed.openiptv.playback.LiveOffAirObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveOffAirPresentationTest {
    private val now = System.currentTimeMillis()

    private fun channel(id: String, name: String, category: String = "sports") =
        MediaEntry(id, 1, id, ContentType.LIVE, name = name, categoryRemoteId = category)

    @Test
    fun anOffAirCardSaysSoAndDropsTheQualityMeasuredFromThePlaceholder() {
        val entry = channel("bein", "4K: BEIN 4K UHD (EVENT ONLY)").withLiveOffAirAt(now).copy(
            observedVideoWidth = 1_920,
            observedVideoHeight = 1_080,
            videoTrackObservedAt = now,
            videoTrackVerificationScope = MEDIA3_PREVIEW_SOURCE,
        )
        val item = tvBrowseMediaItem("live", "shelf", entry, programs = emptyList(), now = now)
        assertEquals(TV_LIVE_OFF_AIR_LABEL, item.metadata)
        assertNull(item.artworkBadgeLabel)
        assertTrue(tvBrowseMediaItem("live", "shelf", channel("news", "News"), emptyList(), now).metadata != TV_LIVE_OFF_AIR_LABEL)
    }

    @Test
    fun liveForYouDropsOffAirPicksOnTheNextVisitButNotFromUnderTheRemote() {
        val off = channel("off", "Event only").withLiveOffAirAt(now)
        val on = channel("on", "News")
        val state = LibraryState(type = ContentType.LIVE, liveRecommendationItems = listOf(off, on))
        assertEquals(listOf(on), liveLibraryRecommendations(state, now))
        assertEquals(listOf(off, on), liveLibraryRecommendations(state, now, onScreen = setOf("off", "on")))
    }

    @Test
    fun picksSkipChannelsWithNothingOnUnlessTheCallerKeepsThem() {
        val off = channel("off", "Event").copy(favorite = true).withLiveOffAirAt(now)
        val on = channel("on", "News").copy(favorite = true)
        assertEquals(listOf(on), LiveRecommendations.rank(listOf(off, on), now = now))
        assertEquals(2, LiveRecommendations.rank(listOf(off, on), now = now, includeOffAir = true).size)
    }

    @Test
    fun anOffAirCopyGivesWayButTheCardOnScreenStays() {
        val off = channel("a", "AR: MBC 1 FHD").withLiveOffAirAt(now)
        val on = channel("b", "AR: MBC 1 HD")
        assertEquals(on, LiveChannels.collapse(listOf(off, on), now = now) { "AR" }.single().best)
        assertEquals(off, LiveChannels.collapse(listOf(off, on), onScreen = setOf("a"), now = now) { "AR" }.single().best)
    }

    @Test
    fun theOtherCopyComesFromTheSameCollectionAndMayBeOn() {
        val playing = channel("a", "AR: MBC 1 FHD", "ar-ent")
        val copy = channel("b", "AR: MBC 1 HD", "ar-ent")
        val offCopy = channel("c", "AR: MBC 1 SD", "ar-ent").withLiveOffAirAt(now)
        val otherCountry = channel("d", "UK: MBC 1 HD", "uk-ent")
        val unrelated = channel("e", "AR: Rotana Drama", "ar-ent")
        val state = AppUiState(
            library = LibraryState(
                type = ContentType.LIVE,
                categories = listOf(
                    Category(providerId = 1, remoteId = "ar-ent", name = "AR | ENT", type = ContentType.LIVE, prefix = "AR"),
                    Category(providerId = 1, remoteId = "uk-ent", name = "UK | ENT", type = ContentType.LIVE, prefix = "UK"),
                ),
                items = listOf(playing, copy, offCopy, otherCountry, unrelated),
            ),
        )
        assertEquals(listOf(copy), state.liveChannelCopies("a", now))
        assertEquals(emptyList<MediaEntry>(), state.liveChannelCopies("e", now))
        assertEquals(emptyList<MediaEntry>(), state.liveChannelCopies("missing", now))
    }

    @Test
    fun anObservationReachesCategoryFillsAndLeavesOtherListsAlone() {
        val filled = channel("f", "AR: Rotana", "ar-ent")
        val key = TvLibraryCategoryKey(1, "ar-ent")
        val state = AppUiState(
            library = LibraryState(
                type = ContentType.LIVE,
                items = listOf(channel("x", "X")),
                categoryFills = LibraryCategoryFills(entries = mapOf(key to listOf(filled))),
            ),
        )
        val observation = LiveOffAirObservation("f", now, offAir = true)
        val updated = state.withLiveOffAirObservation(observation)
        assertEquals(now, updated.library.categoryFills.entries.getValue(key).single().liveOffAirAt())
        assertSame(state.library.items, updated.library.items)
        assertSame(updated, updated.withLiveOffAirObservation(observation))
        val cleared = updated.withLiveOffAirObservation(LiveOffAirObservation("f", now + 1, offAir = false))
        assertNull(cleared.library.categoryFills.entries.getValue(key).single().liveOffAirAt())
    }
}
