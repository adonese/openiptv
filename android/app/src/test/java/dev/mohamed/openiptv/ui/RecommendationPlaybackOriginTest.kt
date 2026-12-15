package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.DEFAULT_PERSONALIZATION_PROFILE_ID
import dev.mohamed.openiptv.data.recommendationPlaybackOrigin
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.RecommendationPlaybackOrigin
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationPlaybackOriginTest {
    @Test
    fun feedOriginContainsAttributionButNeverPlaybackTransportData() {
        val item = FeedItem(
            id = "7:item-1",
            continuationType = FeedContinuationType.START,
            media = media(
                id = "7:movie:one",
                metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "movie:one"),
            ).copy(
                streamUrl = "https://user:password@example.invalid/video?token=secret",
                headers = mapOf("Authorization" to "Bearer secret"),
            ),
            canonicalWorkId = "work-1",
            offerId = "offer-1",
            deliveryId = "delivery-1",
            snapshotId = "snapshot-1",
            feedRevision = "feed-1",
            algorithmVersion = "content-v1",
            sectionId = "your-genres",
            rowIndex = 2,
            rank = 3,
        )

        val origin = requireNotNull(item.recommendationPlaybackOrigin())
        assertEquals(DEFAULT_PERSONALIZATION_PROFILE_ID, origin.profileId)
        assertEquals("item-1", origin.itemId)
        assertEquals("movie:one", origin.playableMediaId)
        assertFalse(origin.toString().contains("https://"))
        assertFalse(origin.toString().contains("Authorization"))
        assertFalse(origin.toString().contains("secret"))
    }

    @Test
    fun detailsLoadAndRetryPreserveOriginWhileChannelSwitchClearsIt() {
        val origin = origin(localMediaId = "7:movie:one")
        val request = DetailsLoadRequest("7:movie:one", origin)
        val loaded = requireNotNull(
            AppUiState(route = AppRoute.Details(request.mediaId))
                .applyDetailsEntryResult(request, media(request.mediaId)),
        )
        assertSame(origin, loaded.details.recommendationOrigin)

        val playback = spec("7:movie:one").copy(
            recommendationOrigin = origin,
            playbackAttempt = 1L,
            playbackAttemptStartedAt = 1_000L,
        )
        val retry = playback.withRetryAttempt(attempt = 2L, attemptStartedAt = 2_000L)
        assertSame(origin, retry.recommendationOrigin)
        assertEquals(2_000L, retry.playbackAttemptStartedAt)

        val live = playback.copy(
            isLive = true,
            channelList = listOf(media("7:live:one", ContentType.LIVE), media("7:live:two", ContentType.LIVE)),
            selectedChannelIndex = 0,
        )
        val target = requireNotNull(live.channelSwitchTarget(1))
        assertNull(live.withPendingChannelSwitchTarget(target).recommendationOrigin)
    }

    @Test
    fun episodeAttributionAllowsRecommendedEpisodeOrChosenEpisodeFromRecommendedSeriesOnly() {
        val directEpisode = origin(
            localMediaId = "7:episode:one",
            parentSeriesMediaId = "7:series:show",
        )
        assertTrue(directEpisode.appliesToDetails("7:series:show"))
        assertTrue(directEpisode.appliesToEpisode("7:episode:one", "7:series:show"))
        assertFalse(directEpisode.appliesToEpisode("7:episode:two", "7:series:show"))

        val recommendedSeries = origin(localMediaId = "7:series:show")
        assertTrue(recommendedSeries.appliesToEpisode("7:episode:two", "7:series:show"))
        assertFalse(recommendedSeries.appliesToEpisode("7:episode:two", "7:series:other"))
    }

    private fun origin(
        localMediaId: String,
        parentSeriesMediaId: String? = null,
    ) = RecommendationPlaybackOrigin(
        providerId = 7L,
        profileId = DEFAULT_PERSONALIZATION_PROFILE_ID,
        itemId = "item-1",
        localMediaId = localMediaId,
        parentSeriesMediaId = parentSeriesMediaId,
        canonicalWorkId = "work-1",
        playableMediaId = "movie:one",
        offerId = "offer-1",
        deliveryId = "delivery-1",
    )

    private fun media(
        id: String,
        type: ContentType = ContentType.MOVIE,
        metadata: Map<String, String> = emptyMap(),
    ) = MediaEntry(
        id = id,
        providerId = 7L,
        remoteId = id.substringAfterLast(':'),
        type = type,
        name = "Media",
        metadata = metadata,
    )

    private fun spec(mediaId: String) = PlaybackSpec(
        mediaId = mediaId,
        title = "Media",
        uri = "https://example.invalid/video",
    )
}
