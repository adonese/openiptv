package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.domain.RecommendationAction as DomainRecommendationAction
import dev.mohamed.openiptv.domain.RecommendationReasonCode as DomainRecommendationReasonCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationFeedCacheTest {
    @Test
    fun completeServerSnapshotRoundTripsAcrossRestartWithoutContinueWatching() {
        val media = media("7:movie:one", 7L)
        val remote = remoteFeed(
            sections = listOf(
                FeedSection(
                    CONTINUATION_SECTION_ID,
                    "Continue watching",
                    listOf(recommendationItem(media, id = "continue-one")),
                ),
                FeedSection(
                    "recommended_for_you",
                    "Recommended for you",
                    listOf(recommendationItem(media)),
                ),
            ),
        )

        val snapshot = requireNotNull(remote.toCachedRecommendationSnapshotOrNull(providerId = 7L))
        assertEquals(listOf("recommended_for_you"), snapshot.sections.map(CachedRecommendationSection::sectionId))
        assertEquals(media.id, snapshot.sections.single().items.single().playableMediaId)
        assertEquals("offer-one", snapshot.sections.single().items.single().offerId)
        assertFalse(snapshot.toString().contains("streams.invalid"))
        assertFalse(snapshot.toString().contains("Bearer secret"))

        // A new repository process only needs the stored snapshot plus the reopened catalog row.
        val reopened = StoredRecommendationSnapshot(snapshot, storedAt = 2_100L, stale = false)
            .materializeRecommendationFeed(
                includeLocked = true,
                limit = 30,
                resolveMedia = { id -> media.takeIf { it.id == id } },
                isSuppressed = { false },
            )

        assertEquals(remote.generatedAt, reopened.generatedAt)
        assertEquals(remote.snapshotId, reopened.snapshotId)
        assertEquals(remote.feedRevision, reopened.feedRevision)
        assertEquals(remote.algorithmVersion, reopened.algorithmVersion)
        assertEquals(remote.expiresAt, reopened.expiresAt)
        assertFalse(reopened.stale)
        assertEquals(listOf("recommended_for_you"), reopened.sections.map(FeedSection::id))
        assertEquals(media, reopened.sections.single().items.single().media)
        assertEquals("offer-one", reopened.sections.single().items.single().offerId)
        assertEquals(remote.feedRevision, reopened.sections.single().items.single().feedRevision)
    }

    @Test
    fun offlineMaterializationPreservesExpiredStaleState() {
        val snapshot = requireNotNull(
            remoteFeed(
                generatedAt = 1_000L,
                expiresAt = 1_500L,
                sections = listOf(
                    FeedSection("for_you", "For you", listOf(recommendationItem(media("7:movie:one", 7L)))),
                ),
            ).toCachedRecommendationSnapshotOrNull(providerId = 7L),
        )

        val restored = StoredRecommendationSnapshot(snapshot, storedAt = 1_100L, stale = true)
            .materializeRecommendationFeed(
                includeLocked = true,
                limit = 30,
                resolveMedia = { media("7:movie:one", 7L) },
                isSuppressed = { false },
            )

        assertTrue(restored.stale)
        assertEquals(1_500L, restored.expiresAt)
    }

    @Test
    fun offlineMaterializationDropsUnavailableSuppressedAndOutOfBoundaryRows() {
        val available = media("7:movie:available", 7L)
        val unavailable = media("7:movie:unavailable", 7L)
        val suppressed = media("7:movie:suppressed", 7L)
        val wrongProvider = media("7:movie:wrong-provider", 7L)
        val locked = media("7:movie:locked", 7L).copy(locked = true)
        val items = listOf(available, unavailable, suppressed, wrongProvider, locked).mapIndexed { index, item ->
            recommendationItem(
                media = item,
                id = "item-$index",
                canonicalWorkId = "work-$index",
                deliveryId = "delivery-$index",
            )
        }
        val snapshot = requireNotNull(
            remoteFeed(sections = listOf(FeedSection("for_you", "For you", items)))
                .toCachedRecommendationSnapshotOrNull(providerId = 7L),
        )
        val catalog = mapOf(
            available.id to available,
            suppressed.id to suppressed,
            wrongProvider.id to wrongProvider.copy(providerId = 99L),
            locked.id to locked,
        )

        val restored = StoredRecommendationSnapshot(snapshot, storedAt = 2_100L, stale = false)
            .materializeRecommendationFeed(
                includeLocked = false,
                limit = 30,
                resolveMedia = catalog::get,
                isSuppressed = { it == "work-2" },
            )

        assertEquals(listOf(available.id), restored.sections.single().items.map { it.media.id })
    }

    @Test
    fun diversePopularReasonRoundTripsExactly() {
        val media = media("7:movie:one", 7L)
        val feed = remoteFeed(
            sections = listOf(
                FeedSection(
                    "diverse_popular",
                    "Popular picks",
                    listOf(
                        recommendationItem(media).copy(
                            reasonCode = DomainRecommendationReasonCode.DIVERSE_POPULAR,
                        ),
                    ),
                ),
            ),
        )

        val snapshot = requireNotNull(feed.toCachedRecommendationSnapshotOrNull(providerId = 7L))
        assertEquals(RecommendationReasonCode.DIVERSE_POPULAR, snapshot.sections.single().items.single().reasonCode)

        val restored = StoredRecommendationSnapshot(snapshot, storedAt = 2_100L, stale = false)
            .materializeRecommendationFeed(true, 30, { media }, { false })
        assertEquals(DomainRecommendationReasonCode.DIVERSE_POPULAR, restored.sections.single().items.single().reasonCode)
    }

    @Test
    fun oneSnapshotDeliveryRoundTripsAcrossRowsWithDistinctItemIdentity() {
        val sharedDelivery = "delivery-snapshot-one"
        val first = recommendationItem(
            media = media("7:movie:one", 7L),
            id = "item-one",
            canonicalWorkId = "work-one",
            deliveryId = sharedDelivery,
        )
        val second = recommendationItem(
            media = media("7:movie:two", 7L),
            id = "item-two",
            canonicalWorkId = "work-two",
            deliveryId = sharedDelivery,
        ).copy(offerId = "offer-two", sectionId = "explore")
        val snapshot = requireNotNull(
            remoteFeed(
                sections = listOf(
                    FeedSection("new_for_you", "New for you", listOf(first)),
                    FeedSection("explore", "Explore", listOf(second)),
                ),
            ).toCachedRecommendationSnapshotOrNull(providerId = 7L),
        )

        assertEquals(
            listOf(sharedDelivery, sharedDelivery),
            snapshot.sections.flatMap { section -> section.items.map(CachedRecommendationItem::deliveryId) },
        )
        assertEquals(
            listOf("item-one", "item-two"),
            snapshot.sections.flatMap { section -> section.items.map(CachedRecommendationItem::itemId) },
        )
    }

    @Test
    fun offlineRestorePreservesSourceRowIndexAndDerivesLegacyIndexBeforeDroppingSections() {
        val missing = media("7:movie:missing", 7L)
        val available = media("7:movie:available", 7L)
        val snapshot = requireNotNull(
            remoteFeed(
                sections = listOf(
                    FeedSection("first", "First", listOf(recommendationItem(missing))),
                    FeedSection(
                        "second",
                        "Second",
                        listOf(
                            recommendationItem(
                                media = available,
                                id = "item-two",
                                canonicalWorkId = "work-two",
                                deliveryId = "delivery-two",
                            ).copy(rowIndex = 27),
                        ),
                    ),
                ),
            ).toCachedRecommendationSnapshotOrNull(providerId = 7L),
        )

        val restored = StoredRecommendationSnapshot(snapshot, storedAt = 2_100L, stale = false)
            .materializeRecommendationFeed(
                includeLocked = true,
                limit = 30,
                resolveMedia = { id -> available.takeIf { it.id == id } },
                isSuppressed = { false },
            )

        assertEquals(listOf("second"), restored.sections.map(FeedSection::id))
        assertEquals(27, restored.sections.single().items.single().rowIndex)

        val legacySnapshot = snapshot.copy(sections = snapshot.sections.map { section ->
            section.copy(items = section.items.map { it.copy(sourceRowIndex = null) })
        })
        val legacyRestored = StoredRecommendationSnapshot(legacySnapshot, storedAt = 2_100L, stale = false)
            .materializeRecommendationFeed(
                includeLocked = true,
                limit = 30,
                resolveMedia = { id -> available.takeIf { it.id == id } },
                isSuppressed = { false },
            )
        assertEquals(listOf("second"), legacyRestored.sections.map(FeedSection::id))
        assertEquals(1, legacyRestored.sections.single().items.single().rowIndex)
    }

    @Test
    fun incompleteEmptyLegacyFeedDoesNotReplaceLastCompleteSnapshot() {
        assertNull(
            PersonalizedFeed(generatedAt = 1_000L, sections = emptyList())
                .toCachedRecommendationSnapshotOrNull(providerId = 7L),
        )
    }

    @Test
    fun nonDefaultProfileCannotCrossTheDefaultCacheBoundary() {
        val feed = remoteFeed(
            sections = listOf(
                FeedSection("for_you", "For you", listOf(recommendationItem(media("7:movie:one", 7L)))),
            ),
        ).copy(profileId = "another-profile")

        assertThrows(IllegalArgumentException::class.java) {
            feed.toCachedRecommendationSnapshotOrNull(providerId = 7L)
        }
    }

    @Test
    fun opaqueAccountNamespaceOwnsItsRecommendationCache() {
        val namespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val snapshot = requireNotNull(
            remoteFeed(
                sections = listOf(
                    FeedSection(
                        "for_you",
                        "For you",
                        listOf(recommendationItem(media("7:movie:one", 7L))),
                    ),
                ),
            ).copy(profileId = namespace)
                .toCachedRecommendationSnapshotOrNull(providerId = 7L),
        )

        assertEquals(PersonalizationScope(7L, namespace), snapshot.scope)
    }

    private fun remoteFeed(
        generatedAt: Long = 2_000L,
        expiresAt: Long = 3_000L,
        sections: List<FeedSection>,
    ) = PersonalizedFeed(
        generatedAt = generatedAt,
        sections = sections,
        profileId = DEFAULT_PERSONALIZATION_PROFILE_ID,
        snapshotId = "snapshot-one",
        feedRevision = "feed-revision-one",
        algorithmVersion = "model-one",
        expiresAt = expiresAt,
    )

    private fun recommendationItem(
        media: MediaEntry,
        id: String = "item-one",
        canonicalWorkId: String = "work-one",
        deliveryId: String = "delivery-one",
    ) = FeedItem(
        id = id,
        continuationType = FeedContinuationType.START,
        media = media,
        canonicalWorkId = canonicalWorkId,
        offerId = "offer-one",
        deliveryId = deliveryId,
        snapshotId = "snapshot-one",
        algorithmVersion = "model-one",
        sectionId = "recommended_for_you",
        rank = 0,
        reasonCode = DomainRecommendationReasonCode.BECAUSE_GENRE,
        reasonParameters = mapOf("genre" to "Drama"),
        allowedActions = setOf(DomainRecommendationAction.PLAY, DomainRecommendationAction.NOT_INTERESTED),
    )

    private fun media(id: String, providerId: Long) = MediaEntry(
        id = id,
        providerId = providerId,
        remoteId = id.substringAfterLast(':'),
        type = ContentType.MOVIE,
        name = id,
        streamUrl = "https://streams.invalid/secret.m3u8",
        headers = mapOf("Authorization" to "Bearer secret"),
    )
}
