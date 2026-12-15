package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.RecommendationPlaybackOrigin
import dev.mohamed.openiptv.network.WIRE_DURATION_MS
import dev.mohamed.openiptv.network.WIRE_ENGAGED_MS
import dev.mohamed.openiptv.network.WIRE_FAILURE_CATEGORY
import dev.mohamed.openiptv.network.WIRE_FAILURE_CODE
import dev.mohamed.openiptv.network.WIRE_FAILURE_HTTP_STATUS
import dev.mohamed.openiptv.network.WIRE_ITEM_ID
import dev.mohamed.openiptv.network.WIRE_OFFER_ID
import dev.mohamed.openiptv.network.WIRE_POSITION_MS
import dev.mohamed.openiptv.network.WIRE_ROW_INDEX
import dev.mohamed.openiptv.playback.RecommendationPlaybackSignal
import dev.mohamed.openiptv.playback.SafePlaybackFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationPlaybackEventTest {
    @Test
    fun ordinaryPlaybackUsesMediaTargetAndAttemptScopedCumulativeSession() {
        val ordinary = origin.copy(canonicalWorkId = "", deliveryId = "", itemId = "", offerId = null)
        val start = recommendationPlaybackStartEvent("install", "app-session", ordinary, "attempt-one", 1_000L)
        val checkpoint = recommendationPlaybackEvent("install", "app-session", ordinary, "attempt-one", 1_000L,
            RecommendationPlaybackSignal.Engagement(900_000L, 1_000_000L, 60_000L))
        val otherAttempt = recommendationPlaybackStartEvent("install", "app-session", ordinary, "attempt-two", 2_000L)
        assertEquals(start.sessionId, checkpoint.sessionId)
        assertNotEquals("app-session", start.sessionId)
        assertNotEquals(start.sessionId, otherAttempt.sessionId)
        assertEquals(null, checkpoint.deliveryId)
        assertEquals("", checkpoint.canonicalWorkId)
        assertTrue(WIRE_ITEM_ID !in checkpoint.context)
        assertEquals("60000", checkpoint.context[WIRE_ENGAGED_MS])
        val spec = dev.mohamed.openiptv.domain.PlaybackSpec("media", "Title", uri = "https://example.invalid/video", catalogInteractionOrigin = ordinary)
        assertEquals(ordinary, spec.interactionOrigin)
        assertEquals(null, spec.copy(isOneOff = true).interactionOrigin)
        assertEquals(null, spec.copy(durableProgressAllowed = false).interactionOrigin)
        assertEquals(null, spec.copy(isLive = true).interactionOrigin)
    }

    @Test
    fun qualifiedEventIsIdenticalAcrossRecompositionAndOutboxRetry() {
        val first = event(RecommendationPlaybackSignal.QualifiedPlay(30_000L))
        val recomposed = event(RecommendationPlaybackSignal.QualifiedPlay(30_000L))

        assertEquals(first, recomposed)
        assertEquals(PersonalizationInteractionType.QUALIFIED_PLAY, first.type)
        assertEquals(1_030_000L, first.occurredAt)
        assertEquals(expectedOriginContext + (WIRE_ENGAGED_MS to "30000"), first.context)
        assertNotEquals(
            first.eventId,
            recommendationPlaybackEvent(
                "installation-1",
                "session-1",
                origin,
                "attempt-2",
                1_000_000L,
                RecommendationPlaybackSignal.QualifiedPlay(30_000L),
            ).eventId,
        )
    }

    @Test
    fun progressCompletionAndFailureUseOnlyExistingBoundedWireFields() {
        val progress = event(RecommendationPlaybackSignal.Progress(50, 50_000L, 100_000L, 35_000L))
        assertEquals(
            expectedOriginContext + mapOf(
                WIRE_POSITION_MS to "50000",
                WIRE_DURATION_MS to "100000",
                WIRE_ENGAGED_MS to "35000",
            ),
            progress.context,
        )
        assertEquals(PersonalizationInteractionType.PROGRESS, progress.type)

        val completion = event(RecommendationPlaybackSignal.Completion(100_000L, 100_000L, 80_000L))
        assertEquals(PersonalizationInteractionType.COMPLETION, completion.type)
        assertEquals("100000", completion.context[WIRE_POSITION_MS])
        assertEquals("100000", completion.context[WIRE_DURATION_MS])
        assertEquals("80000", completion.context[WIRE_ENGAGED_MS])

        val failure = event(
            RecommendationPlaybackSignal.Failure(
                SafePlaybackFailure("http", "bad_http_status", 503),
            ),
        )
        assertEquals(PersonalizationInteractionType.PLAYBACK_FAILURE, failure.type)
        assertEquals(
            expectedOriginContext + mapOf(
                WIRE_FAILURE_CATEGORY to "http",
                WIRE_FAILURE_CODE to "bad_http_status",
                WIRE_FAILURE_HTTP_STATUS to "503",
            ),
            failure.context,
        )
        val qualified = event(RecommendationPlaybackSignal.QualifiedPlay(30_000L))
        val laterFailure = event(
            RecommendationPlaybackSignal.Failure(
                SafePlaybackFailure("network", "io_unspecified"),
                occurredAfterAttemptMs = 40_000L,
            ),
        )
        assertEquals(1_030_000L, qualified.occurredAt)
        assertEquals(1_040_000L, laterFailure.occurredAt)
        assertTrue(laterFailure.occurredAt > qualified.occurredAt)
        assertEquals(null, laterFailure.context[WIRE_ENGAGED_MS])
    }

    @Test
    fun favoriteEventIsStableAndCarriesExactRecommendationAttribution() {
        val first = recommendationFavoriteEvent(
            installationId = "installation-1",
            sessionId = "session-1",
            origin = origin,
            occurredAt = 1_100_000L,
        )
        val retried = recommendationFavoriteEvent(
            installationId = "installation-1",
            sessionId = "session-1",
            origin = origin,
            occurredAt = 1_100_000L,
        )

        assertEquals(first, retried)
        assertEquals(PersonalizationInteractionType.FAVORITE, first.type)
        assertEquals("work-1", first.canonicalWorkId)
        assertEquals("delivery-1", first.deliveryId)
        assertEquals("snapshot-1", first.snapshotId)
        assertEquals("content-v1", first.algorithmVersion)
        assertEquals("your-genres", first.sectionId)
        assertEquals(3, first.rank)
        assertEquals(expectedOriginContext, first.context)
        assertNotEquals(
            first.eventId,
            recommendationFavoriteEvent(
                installationId = "installation-1",
                sessionId = "session-2",
                origin = origin,
                occurredAt = 1_100_000L,
            ).eventId,
        )
    }

    private fun event(signal: RecommendationPlaybackSignal) = recommendationPlaybackEvent(
        installationId = "installation-1",
        sessionId = "session-1",
        origin = origin,
        attemptKey = "attempt-1",
        attemptStartedAt = 1_000_000L,
        signal = signal,
    )

    private companion object {
        val origin = RecommendationPlaybackOrigin(
            providerId = 7L,
            profileId = DEFAULT_PERSONALIZATION_PROFILE_ID,
            itemId = "item-1",
            localMediaId = "7:movie:one",
            canonicalWorkId = "work-1",
            playableMediaId = "movie:one",
            offerId = "offer-1",
            deliveryId = "delivery-1",
            snapshotId = "snapshot-1",
            feedRevision = "feed-1",
            algorithmVersion = "content-v1",
            sectionId = "your-genres",
            rowIndex = 2,
            rank = 3,
        )
        val expectedOriginContext = mapOf(
            WIRE_ITEM_ID to "item-1",
            WIRE_OFFER_ID to "offer-1",
            WIRE_ROW_INDEX to "2",
        )
    }
}
