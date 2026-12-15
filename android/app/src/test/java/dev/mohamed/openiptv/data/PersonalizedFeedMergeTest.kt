package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.domain.PlaybackSourceOrigin
import dev.mohamed.openiptv.domain.PlaybackOriginEvidence
import dev.mohamed.openiptv.domain.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PersonalizedFeedMergeTest {
    @Test
    fun aTargetsOlderPartialCheckpointCannotHideItsNewerActualSeriesSource() {
        val root = MediaEntry("7:series:hd", 7, "hd", ContentType.SERIES, name = "Bad Sisters",
            metadata = mapOf("tmdb_id" to "124008"))
        val target = MediaEntry("7:episode:hd-e2", 7, "hd-e2", ContentType.EPISODE, name = "Episode two")
        val older = PlaybackSourceOrigin(target.id, root.id, 7, "older-e2", 1_000L)
        val wire = PlaybackSourceOrigin("7:episode:hd-e1", root.id, 7, "latest-e1", 2_000L)
        val actual = PlaybackSourceOrigin("9:episode:4k-e1", "9:series:4k", 9,
            wire.eventId, wire.playedAt, evidence = PlaybackOriginEvidence.LOCAL)
        val item = FeedItem("server-next", FeedContinuationType.CONTINUE, target, parentSeries = root,
            progress = WatchProgress(target.id, 20_000L, 100_000L, false, older.playedAt, older.eventId, sourceOrigin = older),
            sourceOrigin = wire)
        val retained = retainedContinuationOrigin(item, mapOf(target.id to older, wire.mediaId to actual))
        assertEquals(actual, retained)
        assertEquals(older, item.progress!!.sourceOrigin)
        assertEquals(target.id, item.media.id)

        val sameTimeNewer = older.copy(playedAt = wire.playedAt, eventId = "z-newer-e2")
        assertEquals(sameTimeNewer, retainedContinuationOrigin(item,
            mapOf(target.id to sameTimeNewer, wire.mediaId to actual)))
    }

    @Test
    fun mergedPagesKeepEachProvidersBudgetBeforeAdvancingTheirCursors() {
        fun page(providerId: Long, ids: List<String>, cursor: String?) = feed(
            providerId,
            continuation = emptyList(),
            recommendations = ids.map { recommendation(providerId, it, "work-$it") },
        ).copy(sections = listOf(FeedSection(
            RECOMMENDATION_SECTION_ID,
            "Recommended",
            ids.map { recommendation(providerId, it, "work-$it") },
            nextCursor = cursor?.let { encodeRecommendationCursor(RecommendationCursorOwner(providerId, 1, it)) },
        )))
        val first = mergePersonalizedFeeds(
            local = PersonalizedFeed(0L, emptyList()),
            remoteFeeds = listOf(page(7, listOf("a", "b"), "seven-next"), page(9, listOf("c", "d"), "nine-next")),
            limit = 2,
        ).sections.single()
        assertEquals(listOf("a", "c", "b", "d"), first.items.map { it.media.remoteId })
        assertEquals(listOf(7L, 9L), recommendationCursorOwners(requireNotNull(first.nextCursor))?.map { it.providerId })

        val second = mergePersonalizedFeeds(
            local = PersonalizedFeed(0L, emptyList()),
            remoteFeeds = listOf(page(7, listOf("e", "f"), "seven-last"), page(9, listOf("g"), null)),
            limit = 2,
        ).sections.single()
        assertEquals(listOf("e", "g", "f"), second.items.map { it.media.remoteId })
        assertEquals(listOf(7L), recommendationCursorOwners(requireNotNull(second.nextCursor))?.map { it.providerId })

        val last = mergePersonalizedFeeds(
            local = PersonalizedFeed(0L, emptyList()),
            remoteFeeds = listOf(page(7, listOf("h"), null)),
            limit = 2,
        ).sections.single()
        assertNull(last.nextCursor)
        assertEquals(('a'..'h').map(Char::toString), (first.items + second.items + last.items).map { it.media.remoteId }.sorted())
    }

    @Test
    fun providerBudgetsApplyAfterVisibilityAndDuplicateFilteringWhileContinuationStaysGlobal() {
        val hidden = recommendation(7, "hidden", "hidden").let { it.copy(media = it.media.copy(hidden = true)) }
        val duplicate = recommendation(9, "alternate-a", "a")
        val merged = mergePersonalizedFeeds(
            local = PersonalizedFeed(0L, emptyList()),
            remoteFeeds = listOf(
                feed(7, listOf(continuation(7, "old", 1), continuation(7, "new", 4)),
                    listOf(hidden, recommendation(7, "a", "a"), recommendation(7, "b", "b"))),
                feed(9, listOf(continuation(9, "middle", 2), continuation(9, "newer", 3)),
                    listOf(duplicate, recommendation(9, "c", "c"), recommendation(9, "d", "d"))),
            ),
            limit = 2,
        )
        assertEquals(listOf("new", "newer"), merged.sections.first().items.map { it.media.remoteId })
        assertEquals(listOf("a", "b", "c", "d"), merged.sections.last().items.map { it.canonicalWorkId })
    }

    @Test
    fun completedTitlesAreExcludedEvenWhenAbsentFromContinueWatching() {
        val watched = recommendation(7L, "watched", "watched-work")
        val unseen = recommendation(7L, "unseen", "unseen-work")
        val merged = mergePersonalizedFeeds(
            local = PersonalizedFeed(0L, emptyList()),
            remoteFeeds = listOf(feed(7L, continuation = emptyList(), recommendations = listOf(watched, unseen))),
            limit = 30,
            excludedRecommendationMediaIds = setOf(watched.media.id),
        )
        assertEquals(listOf(unseen.id), merged.sections.flatMap { it.items }.map { it.id })
    }

    @Test
    fun selectedProviderIsFilteredBeforeEitherSectionSpendsItsLimit() {
        val firstProvider = providerFeed(7L, 30)
        val selectedProvider = providerFeed(9L, 35)

        val merged = mergePersonalizedFeeds(
            local = PersonalizedFeed(0L, emptyList()),
            remoteFeeds = listOf(firstProvider, selectedProvider),
            limit = 30,
            providerId = 9L,
        )

        assertEquals(listOf(CONTINUATION_SECTION_ID, RECOMMENDATION_SECTION_ID), merged.sections.map(FeedSection::id))
        merged.sections.forEach { section ->
            assertEquals(30, section.items.size)
            assertEquals(setOf(9L), section.items.map { it.media.providerId }.toSet())
        }
    }

    @Test
    fun allProvidersUseGlobalContinuationRecencyAndFairDiscoveryOrder() {
        val first = feed(
            7L,
            continuation = listOf(continuation(7L, "older", 100L), continuation(7L, "newest", 400L)),
            recommendations = (1..4).map { recommendation(7L, "first-$it", "first-work-$it") },
        )
        val second = feed(
            9L,
            continuation = listOf(continuation(9L, "middle", 300L), continuation(9L, "newer", 350L)),
            recommendations = (1..2).map { recommendation(9L, "second-$it", "second-work-$it") },
        )

        val merged = mergePersonalizedFeeds(
            local = PersonalizedFeed(0L, emptyList()),
            remoteFeeds = listOf(first, second),
            limit = 6,
        )

        assertEquals(
            listOf("newest", "newer", "middle", "older"),
            merged.sections.first { it.id == CONTINUATION_SECTION_ID }.items.map { it.media.remoteId },
        )
        assertEquals(
            listOf(7L, 9L, 7L, 9L, 7L, 7L),
            merged.sections.first { it.id == RECOMMENDATION_SECTION_ID }.items.map { it.media.providerId },
        )
    }

    @Test
    fun canonicalWorkIsDisplayedOnceAcrossContinuationRowsAndProviderOffersWithoutUnderfill() {
        val continued = continuation(7L, "continued", 500L).copy(canonicalWorkId = "shared-work")
        val firstRow = FeedSection(
            "because_you_watched",
            "Because you watched",
            listOf(
                recommendation(7L, "shared-first", "shared-work"),
                recommendation(7L, "first-distinct", "first-distinct-work"),
            ),
        )
        val secondRow = FeedSection(
            "explore",
            "Explore",
            listOf(
                recommendation(9L, "shared-offer", "shared-work"),
                recommendation(9L, "second-distinct", "second-distinct-work"),
                recommendation(7L, "third-distinct", "third-distinct-work"),
            ),
        )

        val merged = mergePersonalizedFeeds(
            local = PersonalizedFeed(0L, emptyList()),
            remoteFeeds = listOf(
                PersonalizedFeed(
                    generatedAt = 1L,
                    sections = listOf(
                        FeedSection(CONTINUATION_SECTION_ID, "Continue watching", listOf(continued)),
                        firstRow,
                        secondRow,
                    ),
                ),
            ),
            limit = 3,
        )

        assertEquals(listOf("continued"), merged.sections[0].items.map { it.media.remoteId })
        assertEquals(listOf("first-distinct"), merged.sections[1].items.map { it.media.remoteId })
        assertEquals(
            listOf("third-distinct", "second-distinct"),
            merged.sections[2].items.map { it.media.remoteId },
        )
        assertEquals(
            1,
            merged.sections.flatMap(FeedSection::items).count { it.canonicalWorkId == "shared-work" },
        )
    }

    @Test
    fun semanticShelvesMayReusePlayableWorksFromThePrimaryRail() {
        val primary = recommendation(7L, "dune-primary", "dune-work")
        val semantic = primary.copy(id = "dune-scifi", media = primary.media.copy(remoteId = "dune-offer"))

        val merged = mergePersonalizedFeeds(
            local = PersonalizedFeed(0L, emptyList()),
            remoteFeeds = listOf(
                PersonalizedFeed(
                    generatedAt = 1L,
                    sections = listOf(
                        FeedSection("new_for_you", "New for you", listOf(primary)),
                        FeedSection(
                            "semantic-movie-genre-science-fiction",
                            "Science fiction",
                            listOf(semantic),
                            semantic = FeedSectionSemantic(
                                "GENRE",
                                "science fiction",
                                ContentType.MOVIE,
                            ),
                        ),
                    ),
                ),
            ),
            limit = 30,
        )

        assertEquals(
            listOf("new_for_you", "semantic-movie-genre-science-fiction"),
            merged.sections.map(FeedSection::id),
        )
        assertEquals(listOf("dune-work", "dune-work"), merged.sections.flatMap(FeedSection::items).map(FeedItem::canonicalWorkId))
    }

    private fun providerFeed(providerId: Long, size: Int): PersonalizedFeed = feed(
        providerId = providerId,
        continuation = (1..size).map { index -> continuation(providerId, "continue-$index", index.toLong()) },
        recommendations = (1..size).map { index ->
            recommendation(providerId, "recommendation-$index", "work-$providerId-$index")
        },
    )

    private fun feed(
        providerId: Long,
        continuation: List<FeedItem>,
        recommendations: List<FeedItem>,
    ): PersonalizedFeed = PersonalizedFeed(
        generatedAt = providerId,
        sections = listOf(
            FeedSection(CONTINUATION_SECTION_ID, "Continue watching", continuation),
            FeedSection(RECOMMENDATION_SECTION_ID, "Recommended", recommendations),
        ),
        snapshotId = "snapshot-$providerId",
        feedRevision = "feed-$providerId",
        algorithmVersion = "algorithm-1",
    )

    private fun continuation(providerId: Long, remoteId: String, playedAt: Long): FeedItem = FeedItem(
        id = "$providerId:continue:$remoteId",
        continuationType = FeedContinuationType.CONTINUE,
        media = media(providerId, remoteId),
        progress = WatchProgress(
            mediaId = "$providerId:movie:$remoteId",
            positionMs = 10L,
            durationMs = 100L,
            completed = false,
            playedAt = playedAt,
        ),
    )

    private fun recommendation(providerId: Long, remoteId: String, workId: String): FeedItem = FeedItem(
        id = "$providerId:item:$remoteId",
        continuationType = FeedContinuationType.START,
        media = media(providerId, remoteId),
        canonicalWorkId = workId,
        deliveryId = "delivery-$providerId-$remoteId",
    )

    private fun media(providerId: Long, remoteId: String): MediaEntry = MediaEntry(
        id = "$providerId:movie:$remoteId",
        providerId = providerId,
        remoteId = remoteId,
        type = ContentType.MOVIE,
        name = remoteId,
    )

    private companion object {
        const val CONTINUATION_SECTION_ID = "continue_watching"
        const val RECOMMENDATION_SECTION_ID = "recommended_for_you"
    }
}
