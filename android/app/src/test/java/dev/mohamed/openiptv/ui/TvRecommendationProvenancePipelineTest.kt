package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.RecommendationCursorOwner
import dev.mohamed.openiptv.data.encodeRecommendationCursor
import dev.mohamed.openiptv.data.mergePersonalizedFeeds
import dev.mohamed.openiptv.data.recommendationCursorOwners
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.domain.RecommendationReasonCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TvRecommendationProvenancePipelineTest {
    @Test
    fun tvMergeAndDirectVisibilityKeepAuthoritativeOrderAndObjectsBeforeProjection() {
        val a = item("a")
        val b = item("b").copy(reason = "Fresh personal reason", offerId = "fresh")
        val c = item("c")
        val new = item("new", source = "NEW_FOR_YOU")
        val extra = item("extra")
        val continued = item("continued", source = "CONTINUATION")
            .copy(continuationType = FeedContinuationType.CONTINUE)
        val staleB = b.copy(id = "stale-b", reason = "Stale wrapper reason", offerId = "stale",
            media = b.media.copy(id = "alternate-offer", providerId = 9))
        val source = listOf(
            FeedSection("personalized", "For you", listOf(new, staleB, extra, continued)),
            FeedSection("because_you_watched", "History", listOf(a, b, c, continued)),
            FeedSection("new_for_you", "New", listOf(new)),
            FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue", listOf(continued)),
        )
        fun assertTv(sections: List<FeedSection>) {
            val visible = sections.visibleContinuationSections(null,
                preferAuthoritativeRecommendations = true)
            val authoritative = visible.single { it.id == "because_you_watched" }.items
            assertEquals(listOf(a, b, c), authoritative)
            assertSame(b, authoritative[1])
            val shelves = tvPrimaryPersonalizedShelves(visible)
            assertEquals(listOf(CONTINUE_WATCHING_SECTION_ID, "picks_for_you", "discover"),
                shelves.map { it.sectionId })
            assertEquals(listOf(a, b, c, extra), shelves[1].entries.map { it.item })
            assertSame(b, shelves[1].entries[1].item)
            assertEquals(continued, shelves[0].entries.single().item)
            assertSame(continued.media, shelves[0].entries.single().item.media)
            assertSame(new, shelves[2].entries.single().item)
        }
        // Wire-shaped/cached inputs can bypass repository merging.
        assertTv(source)
        val merged = mergePersonalizedFeeds(PersonalizedFeed(0, emptyList()),
            listOf(PersonalizedFeed(1, source)), 30, preferAuthoritativeRecommendations = true)
        assertEquals(listOf(CONTINUE_WATCHING_SECTION_ID, "personalized", "because_you_watched", "new_for_you"),
            merged.sections.map { it.id })
        assertSame(b, merged.sections.single { it.id == "because_you_watched" }.items[1])
        assertTv(merged.sections)

        // Phone/default policy intentionally keeps the previous first-seen aggregate result.
        val phone = mergePersonalizedFeeds(PersonalizedFeed(0, emptyList()),
            listOf(PersonalizedFeed(1, source)), 30)
        assertEquals(phone, mergePersonalizedFeeds(PersonalizedFeed(0, emptyList()),
            listOf(PersonalizedFeed(1, source)), 30, preferAuthoritativeRecommendations = false))
        assertEquals(listOf(a, c), phone.sections.single { it.id == "because_you_watched" }.items)
        assertSame(staleB, phone.sections.single { it.id == "personalized" }.items[1])
        val directPhone = source.visibleContinuationSections(null)
        assertEquals(directPhone, source.visibleContinuationSections(null,
            preferAuthoritativeRecommendations = false))
        assertEquals(listOf(a, c), directPhone.single { it.id == "because_you_watched" }.items)
        assertSame(staleB, directPhone.single { it.id == "personalized" }.items[1])
    }

    @Test
    fun providerPagesKeepAuthoritativeBudgetsAndExhaustionWithStableLoadedKeys() {
        fun page(provider: Long, range: IntRange, cursor: String?): PersonalizedFeed {
            val originals = range.map { item("p$provider-$it", provider) }
            return PersonalizedFeed(1, listOf(
                FeedSection("personalized", "For you", originals.reversed().map {
                    it.copy(reason = "Stale aggregate")
                }),
                FeedSection("because_you_watched", "History", originals,
                    nextCursor = cursor?.let { encodeRecommendationCursor(RecommendationCursorOwner(provider, 1, it)) }),
            ))
        }
        fun merge(feeds: List<PersonalizedFeed>) = mergePersonalizedFeeds(
            PersonalizedFeed(0, emptyList()), feeds, 30, preferAuthoritativeRecommendations = true,
        ).sections.visibleContinuationSections(null, preserveEmptySections = true,
            preferAuthoritativeRecommendations = true)
        val firstFeeds = listOf(page(7, 1..30, "seven-next"), page(9, 1..30, "nine-next"))
        val first = merge(firstFeeds)
        val originals = firstFeeds.flatMap { it.sections[1].items }.associateBy { it.id }
        first.single { it.id == "because_you_watched" }.items.forEach { assertSame(originals[it.id], it) }
        assertEquals(listOf("p7-1", "p9-1", "p7-2", "p9-2"),
            first.single { it.id == "because_you_watched" }.items.take(4).map { it.id })
        assertEquals(listOf(7L, 9L), recommendationCursorOwners(first.nextPrimaryRecommendationCursor()!!)!!.map { it.providerId })
        val state = ContinuationFeedState().finishLoad(null, first, first.nextPrimaryRecommendationCursor())
        val before = tvPrimaryPersonalizedShelves(state.sections).single()
        val second = merge(listOf(page(7, 31..40, "seven-last"), page(9, 31..35, null)))
        val partial = state.appendPage(null, second)
        assertEquals(listOf(7L), recommendationCursorOwners(partial.sections.nextPrimaryRecommendationCursor()!!)!!.map { it.providerId })
        val completed = partial.appendPage(null, merge(listOf(page(7, 41..45, null))))
        val after = tvPrimaryPersonalizedShelves(completed.sections).single()
        assertEquals(80, after.entries.size)
        assertEquals(before.entries, after.entries.take(60))
        assertEquals(80, after.entries.map { it.focusKey }.distinct().size)
        assertEquals(null, completed.sections.nextPrimaryRecommendationCursor())
        assertTrue(after.entries.all { it.item.reason != "Stale aggregate" })
    }

    @Test
    fun laterExplicitPageOwnsWrapperDuplicateAndFutureSemanticsCannotClaimRankedItemsOnTv() {
        val a = item("a")
        val b = item("b")
        val c = item("c")
        val staleB = b.copy(reason = "Wrapper metadata")
        val wrapperOnly = item("wrapper-only")
        val taxonomy = FeedSection("future", "Taxonomy", listOf(b.copy(reason = "Taxonomy copy")),
            semantic = FeedSectionSemantic("FUTURE_DIMENSION", "future", ContentType.MOVIE))
        val initial = listOf(
            taxonomy,
            FeedSection("personalized", "For you", listOf(staleB, wrapperOnly)),
            FeedSection("because_you_watched", "History", listOf(a), nextCursor = "next"),
        ).visibleContinuationSections(null, preferAuthoritativeRecommendations = true)
        val state = ContinuationFeedState().finishLoad(null, initial, "next")
        val appended = state.appendPage(null, listOf(
            taxonomy,
            FeedSection("because_you_watched", "History", listOf(b, c)),
        ).visibleContinuationSections(null, preserveEmptySections = true,
            preferAuthoritativeRecommendations = true))
        val after = tvPrimaryPersonalizedShelves(appended.sections).single()
        assertEquals(listOf(a, b, c, wrapperOnly), after.entries.map { it.item })
        assertSame(b, after.entries[1].item)
        assertEquals(tvPrimaryPersonalizedShelves(initial).single().entries.first().focusKey,
            after.entries.first().focusKey)
        assertEquals(null, appended.sections.nextPrimaryRecommendationCursor())
        val source = listOf(taxonomy, FeedSection("because_you_watched", "History", listOf(b)))
        assertSame(b, source.visibleContinuationSections(null, preferAuthoritativeRecommendations = true)
            .single { it.id == "because_you_watched" }.items.single())
        assertTrue(source.visibleContinuationSections(null).none { it.id == "because_you_watched" })
    }

    @Test
    fun rawWireAliasesAndAllKnownDiscoveryReasonsRouteWithoutRewritingAttribution() {
        val continued = item("continued", source = "CONTINUATION").copy(continuationType = FeedContinuationType.CONTINUE)
        val next = item("next", source = "CONTINUATION").copy(continuationType = FeedContinuationType.NEXT)
        val personal = item("personal", source = " RECOMMENDATIONS ")
        val discovery = listOf(RecommendationReasonCode.NEW_FOR_YOU, RecommendationReasonCode.EXPLORE,
            RecommendationReasonCode.DIVERSE_POPULAR, RecommendationReasonCode.HIDDEN_GEM,
            RecommendationReasonCode.EDITORIAL).mapIndexed { index, reason ->
            item("discovery-$index", source = if (reason == RecommendationReasonCode.EXPLORE) "PERSONALIZED" else "").copy(reasonCode = reason)
        }
        val legacy = item("legacy", source = "").copy(continuationType = FeedContinuationType.REWATCH)
        val items = listOf(continued, next, personal, legacy) + discovery
        val wrapper = FeedSection("personalized", "For you", items)
        val shelves = tvPrimaryPersonalizedShelves(listOf(wrapper))
        assertEquals(setOf(continued, next), shelves[0].entries.map { it.item }.toSet())
        assertEquals(listOf(personal, legacy), shelves[1].entries.map { it.item })
        assertEquals(discovery, shelves[2].entries.map { it.item })
        shelves.flatMap { it.entries }.forEach { entry ->
            val original = items.single { it.id == entry.item.id }
            if (entry.sectionId == CONTINUE_WATCHING_SECTION_ID) {
                assertEquals(original, entry.item)
                assertSame(original.media, entry.item.media)
            } else assertSame(original, entry.item)
        }
        assertEquals("CONTINUATION", shelves[0].entries.first().item.sectionId)
        assertEquals(" RECOMMENDATIONS ", shelves[1].entries.first().item.sectionId)
        val authoritative = FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue", listOf(continued, next))
        val explicitContinuation = tvPrimaryPersonalizedShelves(listOf(wrapper, authoritative))[0]
        assertEquals(shelves[0].entries.map { it.focusKey }, explicitContinuation.entries.map { it.focusKey })
        assertEquals(shelves[0].entries.map { it.item }, explicitContinuation.entries.map { it.item })
        explicitContinuation.entries.forEach { entry ->
            assertEquals("Continue", entry.sectionTitle)
            val original = items.single { it.id == entry.item.id }
            assertEquals(original, entry.item)
            assertSame(original.media, entry.item.media)
        }
        assertEquals(listOf("picks_for_you"), tvPrimaryPersonalizedShelves(listOf(
            FeedSection("RECOMMENDATIONS", "Personal", listOf(personal)))).map { it.sectionId })
    }

    private fun item(id: String, provider: Long = 7, source: String = "because_you_watched") =
        FeedItem(id, FeedContinuationType.START,
            MediaEntry("$provider:movie:$id", provider, id, ContentType.MOVIE, name = "Title $id"),
            canonicalWorkId = "work-$id", sectionId = source)
}
