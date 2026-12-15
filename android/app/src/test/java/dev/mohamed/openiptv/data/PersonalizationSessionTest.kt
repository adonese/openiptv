package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.network.WIRE_ITEM_ID
import dev.mohamed.openiptv.network.WIRE_OFFER_ID
import dev.mohamed.openiptv.network.WIRE_ROW_INDEX
import dev.mohamed.openiptv.network.stablePersonalizationEventId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PersonalizationSessionTest {
    @Test
    fun exposureTimeCapturesFirstVisibilityAndRemainsStableForRetry() {
        val session = PersonalizationSession("session-1")
        val key = personalizationExposureKey("delivery-1", "item-1")

        assertEquals(1_200L, session.exposureAt(key, 1_200L))
        assertEquals(1_200L, session.exposureAt(key, 9_999L))
        assertEquals(2_000L, session.exposureAt(personalizationExposureKey("delivery-2", "item-1"), 2_000L))

        val firstId = stablePersonalizationEventId("exposure", session.id, "delivery-1", "item-1")
        assertEquals(firstId, stablePersonalizationEventId("exposure", session.id, "delivery-1", "item-1"))
        assertNotEquals(firstId, stablePersonalizationEventId("exposure", session.id, "delivery-2", "item-1"))
    }

    @Test
    fun exposureKeyIsUnambiguousAcrossConcatenatedInputs() {
        assertNotEquals(
            personalizationExposureKey("ab", "c"),
            personalizationExposureKey("a", "bc"),
        )
    }

    @Test
    fun searchSelectionKeepsStableTimeWithinBrowsingSession() {
        val session = PersonalizationSession("session-1")

        assertEquals(2_000L, session.searchSelectionAt("work:media", 2_000L))
        assertEquals(2_000L, session.searchSelectionAt("work:media", 9_000L))
        assertEquals(3_000L, session.searchSelectionAt("other:media", 3_000L))
    }

    @Test
    fun favoriteKeepsStableTimeWithinRecommendationDelivery() {
        val session = PersonalizationSession("session-1")
        val key = personalizationExposureKey("delivery-1", "item-1")

        assertEquals(4_000L, session.favoriteAt(key, 4_000L))
        assertEquals(4_000L, session.favoriteAt(key, 9_000L))
        assertEquals(
            5_000L,
            session.favoriteAt(personalizationExposureKey("delivery-2", "item-1"), 5_000L),
        )
    }

    @Test
    fun feedItemInteractionContextPreservesValidatedRowIndex() {
        val item = FeedItem(
            id = "7:item-one",
            continuationType = FeedContinuationType.START,
            media = MediaEntry(
                id = "7:movie:one",
                providerId = 7L,
                remoteId = "one",
                type = ContentType.MOVIE,
                name = "One",
            ),
            offerId = "offer-one",
            rowIndex = 3,
        )

        assertEquals(
            mapOf(
                WIRE_ITEM_ID to "item-one",
                WIRE_OFFER_ID to "offer-one",
                WIRE_ROW_INDEX to "3",
            ),
            item.personalizationInteractionContext(includeItemId = true),
        )
        assertThrows(IllegalArgumentException::class.java) {
            item.copy(rowIndex = 1_001).personalizationInteractionContext()
        }
    }
}
