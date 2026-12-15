package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.RecommendationAction
import dev.mohamed.openiptv.domain.RecommendationReasonCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TvCompactRecommendationsTest {
    @Test
    fun warmFeedHasOnlyContinuationPicksAndInterleavedDiscoveryDespiteManyCachedTaxonomyRows() {
        val continued = item("continued").copy(continuationType = FeedContinuationType.CONTINUE)
        val history = item("history")
        val genre = item("genre")
        val recent = item("recent")
        val explore = item("explore")
        val popular = item("popular")
        val ranked = listOf(
            FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue", listOf(continued)),
            FeedSection("because_you_watched", "History", listOf(history)),
            FeedSection("your_genres", "Genres", listOf(genre)),
            FeedSection("new_for_you", "Modern Picks", listOf(recent)),
            FeedSection("explore", "Explore Something Different", listOf(explore)),
            FeedSection("diverse_popular", "Around the World", listOf(popular)),
        )
        val shelves = tvPrimaryPersonalizedShelves(cachedTaxonomy(ranked.flatMap { it.items }) + ranked)

        assertEquals(listOf(CONTINUE_WATCHING_SECTION_ID, "picks_for_you", "discover"), shelves.map { it.sectionId })
        assertEquals(listOf("Continue watching", "Picks for you", "More to explore"), shelves.map { it.title })
        assertEquals(listOf("history", "genre"), shelves[1].entries.map { it.item.id })
        assertEquals(listOf("recent", "explore", "popular"), shelves[2].entries.map { it.item.id })
        assertEquals(tvPrimaryPersonalizedShelves(ranked), shelves)
    }

    @Test
    fun coldAndEmptyProfilesDoNotInventPersonalizedRowsOrPromoteSemanticOnlyCandidates() {
        val sections = listOf(
            FeedSection("because_you_watched", "History", emptyList()),
            FeedSection("your_genres", "Genres", emptyList()),
            FeedSection("new_for_you", "Modern Picks", listOf(item("recent"))),
            FeedSection("explore", "Explore", listOf(item("explore"))),
        )
        val semantics = cachedTaxonomy(listOf(item("semantic-only"), item("another-semantic-only")))
        val shelves = tvPrimaryPersonalizedShelves(semantics + sections)
        assertEquals(listOf("discover"), shelves.map { it.sectionId })
        assertEquals(listOf("recent", "explore"), shelves.single().entries.map { it.item.id })
        val resumedCold = listOf(FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue",
            listOf(item("continued").copy(continuationType = FeedContinuationType.CONTINUE)))) + sections
        assertEquals(listOf(CONTINUE_WATCHING_SECTION_ID, "discover"),
            tvPrimaryPersonalizedShelves(resumedCold).map { it.sectionId })
        assertTrue(tvPrimaryPersonalizedShelves(semantics).isEmpty())
        assertTrue(tvPrimaryPersonalizedShelves(emptyList()).isEmpty())
        assertTrue(tvPrimaryPersonalizedShelves(sections, limit = 0).isEmpty())
    }

    @Test
    fun seriesTypeProjectionRetainsPrimaryRecommendationsWithAndWithoutContinuation() {
        val series = item("series", ContentType.SERIES)
        val genreSeries = item("genre-series", ContentType.SERIES)
        val discover = item("discover-series", ContentType.SERIES)
        val continued = item("continued-series", ContentType.SERIES)
            .copy(continuationType = FeedContinuationType.NEXT)
        val mixed = listOf(
            FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue", listOf(continued, item("movie-continue"))),
            FeedSection("because_you_watched", "History", listOf(item("movie"), series)),
            FeedSection("your_genres", "Genres", listOf(genreSeries)),
            FeedSection("explore", "Explore", listOf(item("movie-explore"), discover)),
        ) + cachedTaxonomy(listOf(series, discover), ContentType.SERIES)

        val shelves = tvPrimaryPersonalizedShelves(mixed.forLibraryType(ContentType.SERIES))
        assertEquals(listOf(CONTINUE_WATCHING_SECTION_ID, "picks_for_you", "discover"), shelves.map { it.sectionId })
        assertEquals(listOf(series, genreSeries), shelves[1].entries.map { it.item })
        assertEquals(listOf(discover), shelves[2].entries.map { it.item })
        val withoutContinuation = tvPrimaryPersonalizedShelves(
            mixed.filterNot { it.id == CONTINUE_WATCHING_SECTION_ID }.forLibraryType(ContentType.SERIES),
        )
        assertEquals(shelves.drop(1), withoutContinuation)
    }

    @Test
    fun continuationAndCoreWinOverDuplicatesAcrossAllDiscoverySources() {
        val continued = item("continued").copy(
            continuationType = FeedContinuationType.CONTINUE,
            media = item("continued").media.copy(metadata = mapOf("imdb_id" to "tt0000001")),
        )
        // Different canonical/provider identities still collide through the external identity.
        val continuedCopy = continued.copy(
            id = "continued-copy",
            canonicalWorkId = "different-work",
            media = continued.media.copy(id = "other-offer", providerId = 2),
        )
        val core = item("core")
        val coreCopy = core.copy(id = "core-copy", media = core.media.copy(id = "core-offer", providerId = 2))
        val discovery = item("discovery")
        val sections = listOf(
            FeedSection("explore", "Explore", listOf(continuedCopy, coreCopy, discovery)),
            FeedSection("your_genres", "Genres", listOf(coreCopy)),
            FeedSection("new_for_you", "New", listOf(discovery.copy(id = "discovery-copy"), core)),
            FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue", listOf(continued)),
            FeedSection("because_you_watched", "History", listOf(continuedCopy, core)),
        )
        val shelves = tvPrimaryPersonalizedShelves(sections)
        val entries = shelves.flatMap { it.entries }
        assertEquals(3, entries.size)
        assertEquals(listOf(continued.canonicalWorkId, core.canonicalWorkId, discovery.canonicalWorkId),
            entries.map { it.item.canonicalWorkId })
        val identities = entries.flatMap { it.item.feedIdentityKeys() }
        assertEquals(identities.size, identities.distinct().size)
    }

    @Test
    fun discoveryKeepsEachRankedItemsOriginalSourceReasonAndActions() {
        val recent = item("recent").copy(
            sectionId = "new_for_you", reason = "Recently added for discovery",
            reasonCode = RecommendationReasonCode.NEW_FOR_YOU, reasonParameters = mapOf("seed" to "recent"),
            allowedActions = setOf(RecommendationAction.PLAY, RecommendationAction.NOT_INTERESTED),
            offerId = "offer-recent", deliveryId = "delivery", snapshotId = "snapshot",
            feedRevision = "revision", algorithmVersion = "algorithm", rowIndex = 2, rank = 9,
        )
        val explore = item("explore").copy(
            sectionId = "explore", reason = "A different pick to explore",
            reasonCode = RecommendationReasonCode.EXPLORE,
            allowedActions = setOf(RecommendationAction.DETAILS, RecommendationAction.MORE_LIKE_THIS),
        )
        val shelf = tvPrimaryPersonalizedShelves(listOf(
            FeedSection("new_for_you", "Modern Picks", listOf(recent)),
            FeedSection("explore", "Explore Something Different", listOf(explore)),
        )).single()

        assertEquals("discover", shelf.sectionId)
        assertEquals(listOf("new_for_you", "explore"), shelf.entries.map { it.sectionId })
        assertEquals(listOf("Modern Picks", "Explore Something Different"), shelf.entries.map { it.sectionTitle })
        assertSame(recent, shelf.entries[0].item)
        assertSame(explore, shelf.entries[1].item)
    }

    @Test
    fun appendedDiscoveryPagesRemainReachableBeyondPreviewCapsWithStableItemKeys() {
        fun section(id: String, range: IntRange, cursor: String?) = FeedSection(
            id, id, range.map { item("$id-$it").copy(sectionId = id) }, nextCursor = cursor,
        )
        val firstSections = listOf(
            section("new_for_you", 1..35, "next-recent"),
            section("explore", 1..35, "next-explore"),
        )
        val firstState = ContinuationFeedState().finishLoad(null, firstSections, "next-recent")
        val first = tvPrimaryPersonalizedShelves(firstState.sections).single()
        val partial = firstState.appendPage(null, listOf(section("new_for_you", 36..60, null)))
        assertEquals(95, tvPrimaryPersonalizedShelves(partial.sections).single().entries.size)
        assertEquals("next-explore", partial.sections.nextPrimaryRecommendationCursor())
        val appended = partial.appendPage(null, listOf(section("explore", 36..60, null)))
        val after = tvPrimaryPersonalizedShelves(appended.sections).single()

        assertEquals(70, first.entries.size)
        assertEquals(120, after.entries.size)
        assertEquals("discover", after.sectionId)
        assertEquals(first.entries, after.entries.take(first.entries.size))
        assertEquals(listOf("new_for_you-60", "explore-60"), after.entries.takeLast(2).map { it.item.id })
        assertEquals(120, after.entries.map { it.focusKey }.distinct().size)
        assertEquals(null, appended.sections.nextPrimaryRecommendationCursor())
        val beforeHome = tvHomeBrowseAdapter("home", firstState.sections, emptyList(), emptyMap())
        val afterHome = tvHomeBrowseAdapter("home", appended.sections, emptyList(), emptyMap())
        assertEquals(beforeHome.shelves.single().key, afterHome.shelves.single().key)
        assertTrue(afterHome.continuationByItemKey.keys.containsAll(beforeHome.continuationByItemKey.keys))
        assertEquals(after.entries.map { it.item }, afterHome.continuationByItemKey.values.toList())
    }

    @Test
    fun hiddenTaxonomyCursorsCannotConsumeRankedLoadMore() {
        val taxonomy = FeedSection(
            "opaque-future", "Future taxonomy", listOf(item("taxonomy")), nextCursor = "hidden-page",
            semantic = FeedSectionSemantic("FUTURE_DIMENSION", "future", ContentType.MOVIE),
        )
        val ranked = FeedSection("explore", "Explore", listOf(item("ranked")), nextCursor = "ranked-page")
        assertEquals("ranked-page", listOf(taxonomy, ranked).nextPrimaryRecommendationCursor())
        assertEquals(null, listOf(taxonomy, ranked.copy(nextCursor = null)).nextPrimaryRecommendationCursor())
        assertEquals(listOf("ranked"), tvPrimaryPersonalizedShelves(listOf(taxonomy, ranked))
            .single().entries.map { it.item.id })
    }

    @Test
    fun homeUsesCompactRowsAndOriginalActionItemsWhileKeepingFixturesAndProviderRows() {
        val continued = item("continued").copy(continuationType = FeedContinuationType.CONTINUE)
        val core = item("core")
        val discover = item("discover").copy(
            sectionId = "explore", reason = "A different pick to explore",
            allowedActions = setOf(RecommendationAction.DETAILS, RecommendationAction.NOT_INTERESTED),
        )
        val sections = listOf(
            FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue", listOf(continued)),
            FeedSection("because_you_watched", "History", listOf(core)),
            FeedSection("explore", "Explore", listOf(core.copy(id = "duplicate"), discover)),
        )
        val rows = listOf(HomeRow("Provider movies", listOf(item("provider").media), ContentType.MOVIE, directPlay = true))
        val fixture = FootballFixture("fixture", 1, league = "League", kickoffAt = 1_787_493_600_000L,
            homeTeam = "Home", awayTeam = "Away", broadcaster = "Broadcaster")
        val fixtureProjection = footballFixtureBrowseProjection("home", listOf(fixture), fixture.kickoffAt - 60_000L)
        assertNotNull("The fixture must actually contribute a football row", fixtureProjection.shelf)
        val adapter = tvHomeBrowseAdapter("home", sections + cachedTaxonomy(listOf(core, discover)),
            rows, emptyMap(), fixtures = listOf(fixture), fixtureProjection = fixtureProjection)
        val providerOnly = tvHomeBrowseAdapter("home", emptyList(), rows, emptyMap(),
            fixtures = listOf(fixture), fixtureProjection = fixtureProjection)

        // Football follows Continue watching; without anything in progress it leads.
        assertEquals("Continue watching", adapter.shelves.first().title)
        assertEquals(providerOnly.shelves.first(), adapter.shelves[1])
        assertEquals(adapter.sportsShelfKey, adapter.shelves[1].key)
        assertEquals(listOf("Picks for you", "More to explore"), adapter.shelves.drop(2).dropLast(1).map { it.title })
        assertEquals(providerOnly.shelves.last(), adapter.shelves.last())
        val noProgress = tvHomeBrowseAdapter("home", sections.drop(1), rows, emptyMap(),
            fixtures = listOf(fixture), fixtureProjection = fixtureProjection)
        assertEquals(adapter.sportsShelfKey, noProgress.shelves.first().key)
        assertEquals(providerOnly.directPlayItemKeys, adapter.directPlayItemKeys)
        assertEquals(providerOnly.libraryTypeByShelfKey, adapter.libraryTypeByShelfKey)
        assertEquals(providerOnly.fixtureByItemKey, adapter.fixtureByItemKey)
        assertEquals(providerOnly.sportsShelfKey, adapter.sportsShelfKey)
        assertEquals(listOf(continued.id, core.id, discover.id), adapter.continuationByItemKey.values.map { it.id })
        val discoveryCard = adapter.shelves[3].items.single()
        assertSame(discover, adapter.continuationByItemKey[discoveryCard.key])
        assertEquals(HomeTestTags.continuationCard(discover.id), discoveryCard.testTag)
        assertEquals(discover.reason, discoveryCard.supportingText)
        assertFalse(adapter.shelves.any { it.title.startsWith("Taxonomy") })
        val continuationKey = tvBrowseItemKey("home", tvBrowseStableKey("home-feed", CONTINUE_WATCHING_SECTION_ID),
            continued.tvPersonalizedFocusKey())
        assertEquals(continued.id, adapter.continuationByItemKey.getValue(continuationKey).id)
    }

    @Test
    fun prependedCompatibilityAggregateCannotOverrideRankedMembershipOrderOrObjects() {
        val continued = item("continued", ContentType.SERIES).copy(
            sectionId = CONTINUE_WATCHING_SECTION_ID, continuationType = FeedContinuationType.NEXT,
        )
        val history = item("history", ContentType.SERIES).copy(sectionId = "because_you_watched")
        val history2 = item("history2", ContentType.SERIES).copy(sectionId = "because_you_watched")
        val genre = item("genre", ContentType.SERIES).copy(sectionId = "your_genres")
        val recent = item("recent", ContentType.SERIES).copy(
            sectionId = "new_for_you", reasonCode = RecommendationReasonCode.NEW_FOR_YOU,
            reason = "Recently added for discovery",
            allowedActions = setOf(RecommendationAction.DETAILS, RecommendationAction.NOT_INTERESTED),
            offerId = "original-offer", deliveryId = "original-delivery", snapshotId = "original-snapshot",
            feedRevision = "revision", algorithmVersion = "algorithm", rowIndex = 2, rank = 0,
        )
        val explore = item("explore").copy(sectionId = "explore")
        val ranked = listOf(
            FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue", listOf(continued)),
            FeedSection("because_you_watched", "History", listOf(history, history2)),
            FeedSection("your_genres", "Genres", listOf(genre)),
            FeedSection("new_for_you", "Modern Picks", listOf(recent), nextCursor = "recent-page"),
            FeedSection("explore", "Explore", listOf(explore)),
        )
        // Real server shape: discovery first, continuation mixed in, then copies of ranked picks.
        // Deliberately conflicting source/metadata and alternate offer still share work identity.
        val wrapper = FeedSection("personalized", "For you", listOf(
            recent.copy(id = "recent-wrapper", sectionId = "because_you_watched", reason = "stale",
                media = recent.media.copy(id = "other-offer", providerId = 2), offerId = "stale-offer"),
            continued.copy(sectionId = "personalized"),
            genre.copy(sectionId = "personalized"), history2, history, explore,
        ), nextCursor = "ignored-wrapper-page")
        val expected = tvPrimaryPersonalizedShelves(ranked)
        val actual = tvPrimaryPersonalizedShelves(listOf(wrapper) + ranked)
        assertEquals(expected, actual)
        assertEquals(expected.flatMap { it.entries }.map { it.focusKey },
            actual.flatMap { it.entries }.map { it.focusKey })
        expected.flatMap { it.entries }.zip(actual.flatMap { it.entries }).forEach { (before, after) ->
            if (after.sectionId == CONTINUE_WATCHING_SECTION_ID) {
                assertEquals(before.item, after.item)
                assertSame(before.item.media, after.item.media)
            } else assertSame(before.item, after.item)
        }
        assertEquals(listOf("history", "genre", "history2"), actual[1].entries.map { it.item.id })
        assertSame(recent, actual[2].entries.first().item)
        assertEquals(tvPrimaryPersonalizedShelves(ranked, limit = 1),
            tvPrimaryPersonalizedShelves(listOf(wrapper) + ranked, limit = 1))
        assertEquals(tvPrimaryPersonalizedShelves(ranked.forLibraryType(ContentType.SERIES)),
            tvPrimaryPersonalizedShelves((listOf(wrapper) + ranked).forLibraryType(ContentType.SERIES)))
        assertEquals(tvHomeBrowseAdapter("home", ranked, emptyList(), emptyMap()),
            tvHomeBrowseAdapter("home", listOf(wrapper) + ranked, emptyList(), emptyMap()))
        assertEquals("recent-page", (listOf(wrapper) + ranked).nextPrimaryRecommendationCursor())
    }

    @Test
    fun wrapperOnlyMixedFeedUsesOriginalSourcesWithoutInventingPersonalPicksForColdProfiles() {
        val recent = item("recent").copy(sectionId = "new_for_you",
            reasonCode = RecommendationReasonCode.NEW_FOR_YOU, reason = "Recently added for discovery")
        val continued = item("continued").copy(sectionId = CONTINUE_WATCHING_SECTION_ID,
            continuationType = FeedContinuationType.CONTINUE)
        val personal = item("personal").copy(sectionId = "because_you_watched")
        val explore = item("explore").copy(sectionId = "explore")
        val popular = item("popular").copy(sectionId = "diverse_popular")
        val items = listOf(recent, continued, personal, explore, popular)
        fun project(items: List<FeedItem>) = tvPrimaryPersonalizedShelves(
            listOf(FeedSection("personalized", "For you", items)),
        )
        val shelves = project(items)
        assertEquals(listOf(CONTINUE_WATCHING_SECTION_ID, "picks_for_you", "discover"),
            shelves.map { it.sectionId })
        assertEquals(listOf(personal), shelves[1].entries.map { it.item })
        assertEquals(listOf(recent, explore, popular), shelves[2].entries.map { it.item })
        assertEquals(listOf("new_for_you", "explore", "diverse_popular"),
            shelves[2].entries.map { it.sectionId })
        shelves.flatMap { it.entries }.forEach { entry ->
            val original = items.single { it.id == entry.item.id }
            if (entry.sectionId == CONTINUE_WATCHING_SECTION_ID) {
                assertEquals(original, entry.item)
                assertSame(original.media, entry.item.media)
            } else assertSame(original, entry.item)
        }
        assertEquals(listOf(CONTINUE_WATCHING_SECTION_ID, "discover"),
            project(items.filterNot { it === personal }).map { it.sectionId })
        assertEquals(listOf("discover"),
            project(listOf(recent, explore, popular)).map { it.sectionId })
    }

    @Test
    fun legacyWrapperUsesContinuationAndDiscoveryEvidenceButKeepsUnattributedPersonalItems() {
        val resumed = item("resumed").copy(continuationType = FeedContinuationType.CONTINUE)
        val next = item("next").copy(sectionId = "personalized", continuationType = FeedContinuationType.NEXT)
        val legacy = item("legacy")
        val reasons = listOf(RecommendationReasonCode.NEW_FOR_YOU, RecommendationReasonCode.EXPLORE,
            RecommendationReasonCode.DIVERSE_POPULAR).map { code ->
            item(code.name).copy(sectionId = "personalized", reasonCode = code)
        }
        val unknownSource = item("unknown").copy(sectionId = "future_discovery")
        val shelves = tvPrimaryPersonalizedShelves(listOf(FeedSection("personalized", "For you",
            listOf(resumed, next, legacy) + reasons + unknownSource)))
        assertEquals(setOf(resumed, next), shelves[0].entries.map { it.item }.toSet())
        assertEquals(listOf(legacy), shelves[1].entries.map { it.item })
        assertEquals((reasons + unknownSource).toSet(), shelves[2].entries.map { it.item }.toSet())
        val genuineCore = FeedSection("recommended_for_you", "Recommended", listOf(legacy))
        assertSame(legacy, tvPrimaryPersonalizedShelves(listOf(
            FeedSection("personalized", "For you", listOf(legacy.copy(sectionId = "explore"))),
            genuineCore,
        )).single().entries.single().item)
    }

    @Test
    fun aggregateDuplicatesDoNotHideAppendedRankedPagesOrChangeTheirKeys() {
        fun section(range: IntRange, cursor: String?) = FeedSection("new_for_you", "New",
            range.map { item("recent-$it").copy(sectionId = "new_for_you") }, nextCursor = cursor)
        val initial = section(1..35, "next-page")
        val wrapper = FeedSection("personalized", "For you", initial.items.reversed(),
            nextCursor = "wrapper-page")
        val state = ContinuationFeedState().finishLoad(null, listOf(wrapper, initial), "next-page")
        val before = tvPrimaryPersonalizedShelves(state.sections).single()
        val appended = state.appendPage(null, listOf(section(36..70, null)))
        val after = tvPrimaryPersonalizedShelves(appended.sections).single()
        assertEquals("discover", after.sectionId)
        assertEquals(70, after.entries.size)
        assertEquals(before.entries, after.entries.take(35))
        assertEquals(tvPrimaryPersonalizedShelves(listOf(initial.copy(items = initial.items +
            section(36..70, null).items))), listOf(after))
        assertEquals(70, after.entries.map { it.focusKey }.distinct().size)
        assertEquals(null, appended.sections.nextPrimaryRecommendationCursor())
    }

    @Test
    fun missingWrapperItemsAppendToTheirAuthoritativeSourceWithoutStealingOtherRows() {
        val first = item("first").copy(sectionId = "because_you_watched")
        val second = item("second").copy(sectionId = "because_you_watched")
        val last = item("last").copy(sectionId = "because_you_watched")
        val genre = item("genre").copy(sectionId = "your_genres")
        val discovery = item("discovery").copy(sectionId = "explore")
        val shelves = tvPrimaryPersonalizedShelves(listOf(
            FeedSection("personalized", "For you", listOf(last, discovery.copy(sectionId = "your_genres"))),
            FeedSection("because_you_watched", "History", listOf(first, second)),
            FeedSection("your_genres", "Genres", listOf(genre)),
            FeedSection("explore", "Explore", listOf(discovery)),
        ))
        assertEquals(listOf(first, genre, second, last), shelves[0].entries.map { it.item })
        assertSame(discovery, shelves[1].entries.single().item)
    }

    private fun cachedTaxonomy(items: List<FeedItem>, type: ContentType = ContentType.MOVIE) =
        (0 until 28).map { index ->
            FeedSection("opaque-$index", "Taxonomy $index", items,
                semantic = FeedSectionSemantic(
                    listOf("GENRE", "ORIGINAL_LANGUAGE", "ORIGIN_COUNTRY", "FUTURE_DIMENSION")[index % 4],
                    "value-$index", type,
                ),
            )
        }

    private fun item(id: String, type: ContentType = ContentType.MOVIE) = FeedItem(
        id, FeedContinuationType.START,
        MediaEntry(id, 1, id, type, name = "Title $id"),
        canonicalWorkId = "work-$id",
    )
}
