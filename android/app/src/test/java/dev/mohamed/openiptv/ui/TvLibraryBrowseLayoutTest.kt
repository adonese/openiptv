package dev.mohamed.openiptv.ui

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TvLibraryBrowseLayoutTest {
    @Test
    fun televisionLibraryHeaderUsesTwoCompactFocusSafeRows() {
        assertEquals(104.dp, TvBrowseNavigationOverlayHeight + tvLibraryChromeHeight())
        assertTrue(TvBrowseNavigationOverlayHeight >= 48.dp)
        assertTrue(tvLibraryChromeHeight() >= 48.dp)
    }

    @Test
    fun libraryChromeStaysCompactAtDefaultTextAndGrowsForAccessibilityText() {
        assertEquals(52.dp, tvLibraryChromeHeight())
        assertEquals(88.dp, tvLibraryChromeHeight(fontScale = 1.75f))
    }

    @Test
    fun libraryChromeOnlyShowsLoadingNeverAPagingCount() {
        assertEquals(null, tvLibraryVisibleStatusLabel(itemCount = 42, loading = false))
        assertEquals("Updating…", tvLibraryVisibleStatusLabel(itemCount = 42, loading = true))
        assertEquals("Loading…", tvLibraryVisibleStatusLabel(itemCount = 0, loading = true))
    }

    @Test
    fun favoritesShelfIsDiscoverableAtEachLibraryRootAndStaysContextual() {
        val favorite = media("saved", providerId = 7L, categoryRemoteId = "drama")
            .copy(type = ContentType.MOVIE, favorite = true)
        val root = LibraryState(
            type = ContentType.MOVIE,
            favoriteItems = listOf(favorite),
        )

        assertTrue(shouldShowLibraryFavoritesShelf(root))
        assertFalse(shouldShowLibraryFavoritesShelf(root.copy(filter = LibraryFilter(query = "dune"))))
        assertFalse(
            shouldShowLibraryFavoritesShelf(
                root.copy(filter = LibraryFilter(categoryRemoteId = "drama")),
            ),
        )
        // Favorites are personal and span collections, so they stay above a chosen collection.
        assertTrue(
            shouldShowLibraryFavoritesShelf(
                root.copy(categoryPrefix = LibraryCategoryPrefix(providerId = 7L, value = "AR")),
            ),
        )
        assertEquals("Favorite channels", libraryFavoriteShelfTitle(ContentType.LIVE))
        assertEquals("Favorite movies", libraryFavoriteShelfTitle(ContentType.MOVIE))
        assertEquals("Favorite series", libraryFavoriteShelfTitle(ContentType.SERIES))
    }

    @Test
    fun browseFocusLeavesRoomForTheDescriptionAndTheNextShelf() {
        val geometry = tvFocusCarouselGeometry(960.dp)
        val viewport = 540f - TvBrowseNavigationOverlayHeight.value
        val offset = 300f
        val card = geometry.cardHeight.value
        val scroll = tvBrowsePivotScrollDistance(offset, size = card, containerSize = viewport)
        assertTrue("Selected artwork must settle near the top", offset - scroll in 34f..54f)
        assertTrue(
            "Description must fit below the selected artwork",
            offset - scroll + card + geometry.verticalCardPadding.value + geometry.detailsHeight.value < viewport,
        )
    }

    @Test
    fun fireTv1080pHasAHalfWidthSelectionTwoPortraitNeighborsAndAContinuationCue() {
        val geometry = tvFocusCarouselGeometry(960.dp)
        assertEquals(16f / 9f, geometry.featuredWidth / geometry.cardHeight, .01f)
        assertEquals(2f / 3f, geometry.posterWidth / geometry.cardHeight, .01f)
        // Inside the 48 dp screen margins the selection is a little under half the screen.
        assertEquals(TvScreenGutter, geometry.horizontalPadding)
        assertTrue("The selected preview spans about half the screen", geometry.featuredWidth >= 960.dp * .45f)
        val occupied = geometry.horizontalPadding + geometry.featuredWidth +
            geometry.posterWidth * 2 + geometry.itemSpacing * 3
        assertTrue(occupied <= 960.dp)
        assertTrue("A third poster should be discoverable", 960.dp - occupied > geometry.posterWidth * .4f)
        val nextArtworkVisibleHeight = tvBrowseNextShelfCardCueHeight(960.dp) - geometry.verticalCardPadding
        assertTrue(nextArtworkVisibleHeight >= 40.dp)
    }

    @Test
    fun galleryGeometryMirrorsAtRtlAndReservesReadableLargeText() {
        val ltr = tvFocusCarouselPixelBounds(1_920, density = 2f)
        val rtl = tvFocusCarouselPixelBounds(1_920, density = 2f, layoutDirection = LayoutDirection.Rtl)
        assertEquals(1_920 - ltr.focusedRight, rtl.focusedLeft)
        assertEquals(1_920 - ltr.focusedLeft, rtl.focusedRight)
        assertEquals(1_920 - ltr.firstTrailingRight, rtl.firstTrailingLeft)
        assertEquals(1_920 - ltr.secondTrailingLeft, rtl.secondTrailingRight)
        val normal = tvFocusCarouselGeometry(960.dp)
        val large = tvFocusCarouselGeometry(960.dp, fontScale = 1.75f)
        assertTrue(large.detailsHeight > normal.detailsHeight)
        assertTrue(large.cardHeight < normal.cardHeight)
        assertTrue(large.totalHeight < 400.dp)
        assertTrue(tvBrowseNextShelfCardCueHeight(960.dp, fontScale = 1.75f) >= 40.dp)
    }

    @Test
    fun galleryCardsFitNarrowAndWideTelevisionsWithoutFocusOverlap() {
        listOf(640.dp, 784.dp, 960.dp, 1_280.dp).forEach { width ->
            listOf(1f, 1.3f, 1.75f).forEach { fontScale ->
                val geometry = tvFocusCarouselGeometry(width, fontScale)
                assertTrue(geometry.focusScaleSafetyInset() >= 0.dp)
                val neighbors = if (width >= 800.dp) 2 else 1
                assertTrue(geometry.featuredWidth + geometry.posterWidth * neighbors +
                    geometry.itemSpacing * neighbors + geometry.horizontalPadding * 2 <= width)
                assertEquals(16f / 9f, geometry.featuredWidth / geometry.cardHeight, .01f)
                assertEquals(2f / 3f, geometry.posterWidth / geometry.cardHeight, .01f)
            }
        }
    }

    @Test
    fun categoryFillExtendsOnlyItsShownShelfAfterTheLoadedCards() {
        val categories = listOf(
            category(providerId = 1, remoteId = "reality", name = "Reality"),
            category(providerId = 1, remoteId = "kids", name = "Kids"),
            category(providerId = 1, remoteId = "unshown", name = "Unshown"),
        )
        val entries = listOf(
            media("b", providerId = 1, categoryRemoteId = "reality"),
            media("a", providerId = 1, categoryRemoteId = "reality"),
            media("k", providerId = 1, categoryRemoteId = "kids"),
        )
        val reality = TvLibraryCategoryKey(1, "reality")
        val fills = mapOf(
            // The category's own page starts with the cards already shown, in its own order.
            reality to listOf(
                media("a", providerId = 1, categoryRemoteId = "reality"),
                media("b", providerId = 1, categoryRemoteId = "reality"),
                media("c", providerId = 1, categoryRemoteId = "reality"),
                media("stray", providerId = 1, categoryRemoteId = "kids"),
            ),
            TvLibraryCategoryKey(1, "unshown") to listOf(media("u", providerId = 1, categoryRemoteId = "unshown")),
        )

        val shelves = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = entries,
            categories = categories,
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
            categoryFills = fills,
        )

        assertEquals(
            listOf(tvLibraryCategoryTitleShelfKey(1, "Reality"), tvLibraryCategoryTitleShelfKey(1, "Kids")),
            shelves.map(TvLibraryBrowseShelf::key),
        )
        assertEquals(listOf("b", "a", "c"), shelves[0].entries.map(MediaEntry::remoteId))
        assertEquals(listOf("k"), shelves[1].entries.map(MediaEntry::remoteId))
        assertEquals(listOf(reality), shelves[0].categoryKeys)
        assertTrue(shelves[1].needsCategoryFill(catalogHasMore = true, filled = setOf(reality)))
        assertFalse(shelves[1].needsCategoryFill(catalogHasMore = false, filled = emptySet()))
        assertFalse(shelves[1].needsCategoryFill(catalogHasMore = true, filled = setOf(TvLibraryCategoryKey(1, "kids"))))
    }

    @Test
    fun allSnapshotGroupsEachMediaItemIntoOneStableProviderCategoryShelf() {
        val categories = listOf(
            category(providerId = 1, remoteId = "drama", name = "Drama"),
            category(providerId = 1, remoteId = "empty", name = "Empty"),
            category(providerId = 2, remoteId = "drama", name = "Provider two drama"),
        )
        val entries = listOf(
            media("one", providerId = 1, categoryRemoteId = "drama"),
            media("two", providerId = 2, categoryRemoteId = "drama"),
            media("unknown", providerId = 1, categoryRemoteId = "not-in-snapshot"),
            media("blank", providerId = 1, categoryRemoteId = ""),
            media("one", providerId = 1, categoryRemoteId = "drama"),
        )

        val shelves = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = entries,
            categories = categories,
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
        )

        assertEquals(
            listOf(
                tvLibraryCategoryTitleShelfKey(1, "Drama"),
                tvLibraryCategoryTitleShelfKey(2, "Provider two drama"),
                tvLibraryOtherShelfKey(1, ContentType.SERIES),
            ),
            shelves.map(TvLibraryBrowseShelf::key),
        )
        assertEquals(listOf("one"), shelves[0].entries.map(MediaEntry::remoteId))
        assertEquals(listOf("two"), shelves[1].entries.map(MediaEntry::remoteId))
        assertEquals(listOf("unknown", "blank"), shelves[2].entries.map(MediaEntry::remoteId))
        assertEquals(4, shelves.flatMap(TvLibraryBrowseShelf::entries).map(MediaEntry::id).distinct().size)
        assertEquals(4, shelves.sumOf { it.entries.size })
    }

    @Test
    fun liveSnapshotCollapsesServerGroupedCategoriesIntoOrderedShelves() {
        val categories = listOf(
            category(7, "premier-league", "Premier League").copy(
                type = ContentType.LIVE,
                sortOrder = 9,
                groupId = "football",
                groupName = "Football",
                groupSortOrder = 2,
            ),
            category(7, "champions-league", "Champions League").copy(
                type = ContentType.LIVE,
                sortOrder = 3,
                groupId = "football",
                groupName = "Football",
                groupSortOrder = 2,
            ),
            category(7, "world-news", "World News").copy(
                type = ContentType.LIVE,
                groupId = "news",
                groupName = "News",
                groupSortOrder = 1,
            ),
        )
        val entries = listOf(
            media("premier", 7, "premier-league").copy(type = ContentType.LIVE),
            media("champions", 7, "champions-league").copy(type = ContentType.LIVE),
            media("news", 7, "world-news").copy(type = ContentType.LIVE),
        )

        val shelves = tvLibraryBrowseShelves(
            type = ContentType.LIVE,
            entries = entries,
            categories = categories,
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
        )

        assertEquals(listOf("News", "Football"), shelves.map(TvLibraryBrowseShelf::title))
        assertEquals(listOf("news"), shelves[0].entries.map(MediaEntry::remoteId))
        assertEquals(listOf("champions", "premier"), shelves[1].entries.map(MediaEntry::remoteId))
        assertEquals(tvLibraryCategoryGroupShelfKey(7, "football"), shelves[1].key)
        assertEquals("Football · Premier League", categories.first().libraryControlLabel())
    }

    @Test
    fun liveCategoryPrefixFilterIsOffByDefaultAndProviderScopedWhenSelected() {
        val categories = listOf(
            category(1, "arabic-news", "AR| NEWS").copy(
                type = ContentType.LIVE,
                prefix = "AR",
                description = "NEWS",
            ),
            category(1, "uk-news", "UK| NEWS").copy(
                type = ContentType.LIVE,
                prefix = "UK",
                description = "NEWS",
            ),
            category(2, "provider-two-ar", "AR| GENERAL").copy(
                type = ContentType.LIVE,
                prefix = "AR",
                description = "GENERAL",
            ),
        )
        val entries = listOf(
            media("arabic", 1, "arabic-news").copy(type = ContentType.LIVE),
            media("uk", 1, "uk-news").copy(type = ContentType.LIVE),
            media("provider-two", 2, "provider-two-ar").copy(type = ContentType.LIVE),
        )
        val unfiltered = LibraryState(type = ContentType.LIVE, categories = categories, items = entries)

        assertEquals(null, unfiltered.categoryPrefix)
        assertEquals(entries, unfiltered.filteredByCategoryPrefix().items)

        val filtered = unfiltered.copy(
            categoryPrefix = LibraryCategoryPrefix(providerId = 1L, value = "AR"),
        ).filteredByCategoryPrefix()

        assertEquals(listOf("arabic-news"), filtered.categories.map(Category::remoteId))
        assertEquals(listOf("arabic"), filtered.items.map(MediaEntry::remoteId))
        assertEquals(
            listOf("AR · Living room", "UK · Living room", "AR · Bedroom"),
            libraryCategoryPrefixOptions(
                categories,
                providerLabels = mapOf(1L to "Living room", 2L to "Bedroom"),
            ).map(LibraryCategoryPrefixOption::label),
        )
    }

    @Test
    fun categoryDescriptionsDriveLabelsWhileRawNamesKeepShelfIdentity() {
        val categories = listOf(
            category(7, "ar-news", "AR| NEWS").copy(
                type = ContentType.LIVE,
                prefix = "AR",
                description = "NEWS",
            ),
            category(7, "uk-news", "UK| NEWS").copy(
                type = ContentType.LIVE,
                prefix = "UK",
                description = "NEWS",
            ),
        )
        val shelves = tvLibraryBrowseShelves(
            type = ContentType.LIVE,
            entries = listOf(
                media("ar", 7, "ar-news").copy(type = ContentType.LIVE),
                media("uk", 7, "uk-news").copy(type = ContentType.LIVE),
            ),
            categories = categories,
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
        )

        assertEquals(listOf("NEWS · AR", "NEWS · UK"), shelves.map(TvLibraryBrowseShelf::title))
        assertEquals(
            listOf(
                tvLibraryCategoryTitleShelfKey(7, "AR| NEWS"),
                tvLibraryCategoryTitleShelfKey(7, "UK| NEWS"),
            ),
            shelves.map(TvLibraryBrowseShelf::key),
        )
        assertEquals("NEWS · AR", categories.first().libraryControlLabel())
    }

    @Test
    fun prefixProjectionKeepsServerGroupShelvesIntact() {
        val categories = listOf(
            category(7, "ar-football", "AR| Football").copy(
                type = ContentType.LIVE,
                prefix = "AR",
                description = "Football",
                groupId = "football",
                groupName = "Football",
            ),
            category(7, "uk-football", "UK| Football").copy(
                type = ContentType.LIVE,
                prefix = "UK",
                description = "Football",
                groupId = "football",
                groupName = "Football",
            ),
        )
        val state = LibraryState(
            type = ContentType.LIVE,
            categoryPrefix = LibraryCategoryPrefix(7L, "AR"),
            categories = categories,
            items = listOf(
                media("ar", 7, "ar-football").copy(type = ContentType.LIVE),
                media("uk", 7, "uk-football").copy(type = ContentType.LIVE),
            ),
        ).filteredByCategoryPrefix()

        val shelf = tvLibraryBrowseShelves(
            type = state.type,
            entries = state.items,
            categories = state.categories,
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
        ).single()

        assertEquals("Football", shelf.title)
        assertEquals(tvLibraryCategoryGroupShelfKey(7, "football"), shelf.key)
        assertEquals(listOf("ar"), shelf.entries.map(MediaEntry::remoteId))
    }

    @Test
    fun searchAndPersistedCategoryUseOneNonDuplicatedFallbackShelf() {
        val entries = listOf(
            media("one", providerId = 1, categoryRemoteId = "drama"),
            media("two", providerId = 1, categoryRemoteId = "drama"),
        )
        val categories = listOf(category(1, "drama", "Drama"))

        val search = tvLibraryBrowseShelves(
            type = ContentType.MOVIE,
            entries = entries,
            categories = categories,
            query = "  dune  ",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
        )
        val selected = tvLibraryBrowseShelves(
            type = ContentType.MOVIE,
            entries = entries,
            categories = categories,
            query = "",
            selectedCategoryRemoteId = "drama",
            selectedCategoryProviderId = 1,
        )

        assertEquals(listOf("search:movie:dune"), search.map(TvLibraryBrowseShelf::key))
        assertEquals("Search results", search.single().title)
        assertEquals(listOf(tvLibraryCategoryShelfKey(1, "drama")), selected.map(TvLibraryBrowseShelf::key))
        assertEquals("Drama", selected.single().title)
        assertEquals(entries.map(MediaEntry::id), search.single().entries.map(MediaEntry::id))
        assertEquals(entries.map(MediaEntry::id), selected.single().entries.map(MediaEntry::id))
    }

    @Test
    fun explicitProviderFilterUsesOneResultsShelfWithoutCategoryFanOut() {
        val entries = listOf(
            media("one", providerId = 9, categoryRemoteId = "drama"),
            media("two", providerId = 9, categoryRemoteId = "comedy"),
        )

        val shelves = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = entries,
            categories = listOf(
                category(9, "drama", "Drama"),
                category(9, "comedy", "Comedy"),
            ),
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
            selectedProviderId = 9,
        )

        assertEquals(listOf("results:provider:9:series"), shelves.map(TvLibraryBrowseShelf::key))
        assertEquals(entries.map(MediaEntry::id), shelves.single().entries.map(MediaEntry::id))
    }

    @Test
    fun onlyCollidingHeadingsReceiveHumanProviderDisambiguation() {
        val shelves = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = listOf(
                media("one", providerId = 1, categoryRemoteId = "drama"),
                media("two", providerId = 2, categoryRemoteId = "drama"),
                media("three", providerId = 2, categoryRemoteId = "comedy"),
                media("other-one", providerId = 1, categoryRemoteId = "unknown"),
                media("other-two", providerId = 2, categoryRemoteId = "unknown"),
            ),
            categories = listOf(
                category(1, "drama", "Drama"),
                category(2, "drama", "Drama"),
                category(2, "comedy", "Comedy"),
            ),
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
            providerLabels = mapOf(1L to "Living room", 2L to "Family server"),
        )

        assertEquals(
            listOf(
                "Drama · Living room",
                "Drama · Family server",
                "Comedy",
                "Other Series · Living room",
                "Other Series · Family server",
            ),
            shelves.map(TvLibraryBrowseShelf::title),
        )
        assertEquals(
            listOf(
                tvLibraryCategoryTitleShelfKey(1, "Drama"),
                tvLibraryCategoryTitleShelfKey(2, "Drama"),
                tvLibraryCategoryTitleShelfKey(2, "Comedy"),
                tvLibraryOtherShelfKey(1, ContentType.SERIES),
                tvLibraryOtherShelfKey(2, ContentType.SERIES),
            ),
            shelves.map(TvLibraryBrowseShelf::key),
        )
    }

    @Test
    fun sameProviderCategoryIdsWithTheSameVisibleTitleMergeIntoOneShelf() {
        val shelves = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = listOf(
                media("dolby-one", providerId = 7, categoryRemoteId = "dolby-a"),
                media("dolby-two", providerId = 7, categoryRemoteId = "dolby-b"),
            ),
            categories = listOf(
                category(7, "dolby-a", "4K 3840P DOLBY AUDIO"),
                category(7, "dolby-b", " 4k 3840p dolby audio "),
            ),
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
            providerLabels = mapOf(7L to "OpenIPTV Server"),
        )

        assertEquals(1, shelves.size)
        assertEquals(tvLibraryCategoryTitleShelfKey(7, "4K 3840P DOLBY AUDIO"), shelves.single().key)
        assertEquals("Dolby Audio", shelves.single().title)
        assertEquals(listOf("dolby-one", "dolby-two"), shelves.single().entries.map(MediaEntry::remoteId))
    }

    @Test
    fun mergedCategoryTitleKeepsOneShelfKeyAsAdditionalRemoteIdsPopulate() {
        val categories = listOf(
            category(7, "dolby-a", "4K 3840P DOLBY AUDIO"),
            category(7, "dolby-b", "4K 3840P DOLBY AUDIO"),
        )
        val initial = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = listOf(media("dolby-two", providerId = 7, categoryRemoteId = "dolby-b")),
            categories = categories,
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
        )
        val appended = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = listOf(
                media("dolby-one", providerId = 7, categoryRemoteId = "dolby-a"),
                media("dolby-two", providerId = 7, categoryRemoteId = "dolby-b"),
            ),
            categories = categories,
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
        )

        assertEquals(initial.single().key, appended.single().key)
        assertEquals(
            tvLibraryCategoryTitleShelfKey(7, "4K 3840P DOLBY AUDIO"),
            initial.single().key,
        )
    }

    @Test
    fun equivalentCatalogServerProvidersProjectAsOneDeduplicatedShelf() {
        val entries = listOf(
            media("shared", providerId = 2, categoryRemoteId = "dolby"),
            media("shared", providerId = 1, categoryRemoteId = "dolby"),
            media("unique", providerId = 1, categoryRemoteId = "dolby"),
        )
        val canonicalProviderIds = mapOf(1L to 1L, 2L to 1L)

        val shelves = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = entries,
            categories = listOf(
                category(2, "dolby", "4K 3840P DOLBY AUDIO"),
                category(1, "dolby", "4K 3840P DOLBY AUDIO"),
            ),
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
            providerLabels = mapOf(1L to "OpenIPTVServer", 2L to "OpenIPTVServer"),
            canonicalProviderIds = canonicalProviderIds,
        )

        assertEquals(mapOf(1L to 1L, 2L to 1L), canonicalProviderIds)
        assertEquals(1, shelves.size)
        assertEquals(tvLibraryCategoryTitleShelfKey(1, "4K 3840P DOLBY AUDIO"), shelves.single().key)
        assertEquals("Dolby Audio", shelves.single().title)
        assertEquals(listOf("shared", "unique"), shelves.single().entries.map(MediaEntry::remoteId))
    }

    @Test
    fun sameNamedSeparateProvidersReceiveDistinctSourceLabels() {
        val shelves = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = listOf(
                media("account-one", providerId = 1, categoryRemoteId = "drama"),
                media("account-two", providerId = 2, categoryRemoteId = "drama"),
            ),
            categories = listOf(
                category(1, "drama", "Drama"),
                category(2, "drama", "Drama"),
            ),
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
            providerLabels = mapOf(1L to "OpenIPTVServer", 2L to "OpenIPTVServer"),
            canonicalProviderIds = mapOf(1L to 1L, 2L to 2L),
        )
        assertEquals(
            listOf(
                "Drama · OpenIPTVServer · Source 1",
                "Drama · OpenIPTVServer · Source 2",
            ),
            shelves.map(TvLibraryBrowseShelf::title),
        )
    }

    @Test
    fun categoryControlsCollapseOnlyProvidersWithAnEstablishedAlias() {
        val categories = listOf(
            category(2, "drama", "Drama"),
            category(1, "drama", "Drama"),
            category(1, "drama-alt", "Drama"),
            category(3, "drama", "Drama"),
        )

        val controls = tvLibraryControlCategories(
            categories = categories,
            canonicalProviderIds = mapOf(1L to 1L, 2L to 1L, 3L to 3L),
        )

        assertEquals(listOf(1L, 1L, 3L), controls.map(Category::providerId))
        assertEquals(listOf("drama", "drama-alt", "drama"), controls.map(Category::remoteId))
    }

    @Test
    fun equivalentCatalogServerSearchResultsDoNotRepeatTheSameRemoteItem() {
        val entries = listOf(
            media("shared", providerId = 2, categoryRemoteId = "dolby"),
            media("shared", providerId = 1, categoryRemoteId = "dolby"),
            media("unique", providerId = 1, categoryRemoteId = "dolby"),
        )

        val shelves = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = entries,
            categories = emptyList(),
            query = "lost",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
            canonicalProviderIds = mapOf(1L to 1L, 2L to 1L),
        )

        assertEquals(listOf("shared", "unique"), shelves.single().entries.map(MediaEntry::remoteId))
    }

    @Test
    fun loadMoreAppendPreservesShelfAndSourceOrder() {
        val categories = listOf(
            category(1, "drama", "Drama"),
            category(1, "comedy", "Comedy"),
        )
        val initialEntries = listOf(
            media("drama-one", 1, "drama"),
            media("comedy-one", 1, "comedy"),
            media("drama-two", 1, "drama"),
        )
        val initial = tvLibraryBrowseShelves(
            ContentType.SERIES,
            initialEntries,
            categories,
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
        )
        val appended = tvLibraryBrowseShelves(
            ContentType.SERIES,
            initialEntries + listOf(
                media("comedy-two", 1, "comedy"),
                media("drama-three", 1, "drama"),
            ),
            categories,
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
        )

        assertEquals(initial.map(TvLibraryBrowseShelf::key), appended.map(TvLibraryBrowseShelf::key))
        assertEquals(
            listOf("drama-one", "drama-two", "drama-three"),
            appended[0].entries.map(MediaEntry::remoteId),
        )
        assertEquals(
            listOf("comedy-one", "comedy-two"),
            appended[1].entries.map(MediaEntry::remoteId),
        )
    }

    @Test
    fun providerFilterSuppressesPersonalizedShelfAndKeepsExactlyOneResultsShelf() {
        val filter = LibraryFilter(providerId = 9)
        val shelves = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = listOf(
                media("one", providerId = 9, categoryRemoteId = "drama"),
                media("two", providerId = 9, categoryRemoteId = "comedy"),
            ),
            categories = listOf(
                category(9, "drama", "Drama"),
                category(9, "comedy", "Comedy"),
            ),
            query = filter.query,
            selectedCategoryRemoteId = filter.categoryRemoteId,
            selectedCategoryProviderId = filter.categoryProviderId,
            selectedProviderId = filter.providerId,
        )

        assertFalse(shouldShowTvLibraryPersonalizedShelf(ContentType.SERIES, filter))
        assertTrue(shouldShowTvLibraryPersonalizedShelf(ContentType.SERIES, LibraryFilter()))
        assertEquals(1, shelves.size)
        assertEquals("results:provider:9:series", shelves.single().key)
        assertFalse(
            shouldShowTvLibraryPersonalizedError(
                showPersonalizedShelf = shouldShowTvLibraryPersonalizedShelf(ContentType.SERIES, filter),
                personalizedEntriesEmpty = true,
                personalizedError = "stale feed error",
            ),
        )
        assertFalse(
            shouldShowTvLibraryPersonalizedError(
                showPersonalizedShelf = shouldShowTvLibraryPersonalizedShelf(
                    ContentType.LIVE,
                    LibraryFilter(),
                ),
                personalizedEntriesEmpty = true,
                personalizedError = "stale feed error",
            ),
        )
    }

    @Test
    fun libraryRefreshKeepsOnlyLibraryFailuresInTheOverlay() {
        var libraryRetries = 0
        val loading = tvLibraryBrowseStatus(
            libraryLoading = true,
            libraryError = null,
            onRetryLibrary = { libraryRetries++ },
        )
        assertEquals(TvBrowseStatusKind.LOADING, loading?.kind)
        assertEquals("Refreshing library…", loading?.message)

        val error = requireNotNull(
            tvLibraryBrowseStatus(
                libraryLoading = false,
                libraryError = "Refresh failed",
                onRetryLibrary = { libraryRetries++ },
            ),
        )
        assertEquals(TvBrowseStatusKind.ERROR, error.kind)
        requireNotNull(error.onRetry).invoke()
        assertEquals(1, libraryRetries)

        assertEquals(
            null,
            tvLibraryBrowseStatus(
                libraryLoading = false,
                libraryError = null,
                onRetryLibrary = { libraryRetries++ },
            ),
        )
    }

    @Test
    fun syntheticOtherShelfKeyCannotCollideWithAdversarialRealRemoteId() {
        val adversarialRemoteId = "other:series"
        val shelves = tvLibraryBrowseShelves(
            type = ContentType.SERIES,
            entries = listOf(
                media("real-other", providerId = 1, categoryRemoteId = adversarialRemoteId),
                media("unmatched", providerId = 1, categoryRemoteId = "missing"),
            ),
            categories = listOf(category(1, adversarialRemoteId, "Other from provider")),
            query = "",
            selectedCategoryRemoteId = null,
            selectedCategoryProviderId = null,
        )

        assertEquals(2, shelves.size)
        assertEquals(tvLibraryCategoryTitleShelfKey(1, "Other from provider"), shelves[0].key)
        assertEquals(tvLibraryOtherShelfKey(1, ContentType.SERIES), shelves[1].key)
        assertNotEquals(shelves[0].key, shelves[1].key)
    }

    @Test
    fun verticalRestoreKeepsCatalogIndexWhenReservedPersonalizedSlotResolves() {
        val routeKey = "library:series"
        fun shelf(sourceKey: String, media: MediaEntry) = TvBrowseShelf(
            key = tvBrowseShelfKey(routeKey, sourceKey),
            title = sourceKey,
            items = listOf(
                TvBrowseItem(
                    key = tvBrowseItemKey(routeKey, sourceKey, media.id),
                    entry = media,
                    displayTitle = media.name,
                    metadata = "Series",
                ),
            ),
        )
        val personalized = shelf("personalized", media("personalized", 1, "personalized"))
        val first = shelf("first", media("first", 1, "first"))
        val second = shelf("second", media("second", 1, "second"))
        val resolvedShelves = listOf(personalized, first, second)
        assertEquals(
            2,
            tvBrowseVerticalRestoreIndex(
                pendingFocusKey = first.items.single().key,
                leadingContentCount = 1,
                shelves = listOf(first, second),
            ),
        )
        assertEquals(
            3,
            tvBrowseVerticalRestoreIndex(
                pendingFocusKey = second.items.single().key,
                leadingContentCount = 1,
                shelves = listOf(first, second),
            ),
        )
        assertEquals(
            2,
            tvBrowseVerticalRestoreIndex(
                pendingFocusKey = first.items.single().key,
                leadingContentCount = 0,
                shelves = resolvedShelves,
            ),
        )
        assertEquals(
            3,
            tvBrowseVerticalRestoreIndex(
                pendingFocusKey = second.items.single().key,
                leadingContentCount = 0,
                shelves = resolvedShelves,
            ),
        )
    }

    @Test
    fun navigationEntryUsesTheVisibleShelfSelectionInsteadOfTheRouteFirstCard() {
        fun shelf(name: String, count: Int) = TvBrowseShelf(
            key = name,
            title = name,
            items = (0 until count).map { index ->
                val media = media("$name-$index", 1, name)
                TvBrowseItem(key = "$name-$index", entry = media, displayTitle = media.name, metadata = "Series")
            },
        )
        val shelves = listOf(shelf("favorites", 3), shelf("for-you", 4), shelf("explore", 4))
        val selections = mapOf("for-you" to "for-you-2", "favorites" to "favorites-1")

        // The page is scrolled to For you; a footer or other non-shelf key is ignored.
        assertEquals(
            "for-you-2",
            tvBrowseNavigationEntryKey(shelves, listOf("footer", "for-you", "explore"), selections::get),
        )
        // A removed selection falls back to the visible shelf's first card, not the route's.
        assertEquals(
            "explore-0",
            tvBrowseNavigationEntryKey(shelves, listOf("explore"), mapOf("explore" to "gone")::get),
        )
        // Before the list has measured, the first shelf keeps its selection.
        assertEquals("favorites-1", tvBrowseNavigationEntryKey(shelves, emptyList(), selections::get))
        assertEquals(null, tvBrowseNavigationEntryKey(emptyList(), listOf("for-you"), selections::get))
    }

    @Test
    fun verticalRestoreFindsFocusableSupplementsWithoutTreatingNullAsFocus() {
        val routeKey = "library:series"
        val media = media("catalog", 1, "catalog")
        val shelf = TvBrowseShelf(
            key = tvBrowseShelfKey(routeKey, "catalog"),
            title = "Catalog",
            items = listOf(
                TvBrowseItem(
                    key = tvBrowseItemKey(routeKey, "catalog", media.id),
                    entry = media,
                    displayTitle = media.name,
                    metadata = "Series",
                ),
            ),
        )

        assertEquals(
            2,
            tvBrowseVerticalRestoreIndex(
                pendingFocusKey = "leading-action",
                leadingContentCount = 2,
                shelves = listOf(shelf),
                leadingContentFocusKeys = listOf(null, "leading-action"),
                footerContentFocusKeys = listOf(null, "load-more"),
            ),
        )
        assertEquals(
            3,
            tvBrowseVerticalRestoreIndex(
                pendingFocusKey = shelf.items.single().key,
                leadingContentCount = 2,
                shelves = listOf(shelf),
                leadingContentFocusKeys = listOf(null, "leading-action"),
                footerContentFocusKeys = listOf(null, "load-more"),
            ),
        )
        assertEquals(
            5,
            tvBrowseVerticalRestoreIndex(
                pendingFocusKey = "load-more",
                leadingContentCount = 2,
                shelves = listOf(shelf),
                leadingContentFocusKeys = listOf(null, "leading-action"),
                footerContentFocusKeys = listOf(null, "load-more"),
            ),
        )
        assertEquals(
            2,
            tvBrowseVerticalRestoreIndex(
                pendingFocusKey = "empty-footer",
                leadingContentCount = 0,
                shelves = emptyList(),
                footerContentFocusKeys = listOf("empty-footer"),
                hasEmptyContent = true,
            ),
        )
        assertEquals(
            null,
            tvBrowseVerticalRestoreIndex(
                pendingFocusKey = null,
                leadingContentCount = 2,
                shelves = listOf(shelf),
                leadingContentFocusKeys = listOf(null, null),
            ),
        )
    }

    @Test
    fun sharedChromeRefreshPolicyPrioritizesFocusableErrorsWithoutIdleStatus() {
        var retries = 0

        assertEquals(
            null,
            tvBrowseRefreshStatus(false, null, "Refreshing…") { retries++ },
        )
        val loading = requireNotNull(
            tvBrowseRefreshStatus(true, null, "Refreshing…") { retries++ },
        )
        assertEquals(TvBrowseStatusKind.LOADING, loading.kind)
        assertEquals("Refreshing…", loading.message)
        assertEquals(null, loading.onRetry)

        val error = requireNotNull(
            tvBrowseRefreshStatus(true, "Provider timed out", "Refreshing…") { retries++ },
        )
        assertEquals(TvBrowseStatusKind.ERROR, error.kind)
        assertEquals("Provider timed out", error.message)
        requireNotNull(error.onRetry).invoke()
        assertEquals(1, retries)
    }

    @Test
    fun sharedKeysAreUnambiguousAcrossRouteShelfAndItemSegments() {
        val first = tvBrowseItemKey(routeKey = "ab", sourceShelfKey = "c", sourceItemKey = "d:e")
        val second = tvBrowseItemKey(routeKey = "a", sourceShelfKey = "bc", sourceItemKey = "d:e")
        val third = tvBrowseItemKey(routeKey = "ab", sourceShelfKey = "c:d", sourceItemKey = "e")

        assertNotEquals(first, second)
        assertNotEquals(first, third)
        assertNotEquals(tvBrowseShelfKey("ab", "c:d"), tvBrowseShelfKey("ab:c", "d"))
        assertEquals(first, tvBrowseItemKey("ab", "c", "d:e"))
    }

    @Test
    fun liveAdapterProvidesNowNextAndProgressWithoutChangingSharedGeometry() {
        val now = 1_000L
        val live = MediaEntry(
            id = "1:live:news",
            providerId = 1,
            remoteId = "news",
            type = ContentType.LIVE,
            name = "News channel",
        )
        val programs = listOf(
            Program(
                id = "now",
                providerId = 1,
                channelId = live.id,
                title = "Morning news",
                description = "Headlines from around the world.",
                startAt = 0L,
                endAt = 2_000L,
            ),
            Program(
                id = "next",
                providerId = 1,
                channelId = live.id,
                title = "Weather",
                startAt = 2_000L,
                endAt = 3_000L,
            ),
        )

        val item = tvBrowseMediaItem(
            routeKey = "library:live",
            sourceShelfKey = "news",
            entry = live,
            programs = programs,
            now = now,
        )

        assertEquals("Now · Morning news", item.metadata)
        assertEquals("Next · Weather", item.supportingText)
        assertEquals("Headlines from around the world.", item.description)
        assertEquals(.5f, item.progress ?: -1f, .001f)
        assertEquals(TvDiscoveryTestTags.ProgramProgress, item.progressTestTag)
        assertEquals(tvBrowseItemKey("library:live", "news", live.id), item.key)
    }

    private fun category(providerId: Long, remoteId: String, name: String) = Category(
        providerId = providerId,
        remoteId = remoteId,
        name = name,
        type = ContentType.SERIES,
    )

    private fun media(id: String, providerId: Long, categoryRemoteId: String) = MediaEntry(
        id = "$providerId:series:$id",
        providerId = providerId,
        remoteId = id,
        type = ContentType.SERIES,
        categoryRemoteId = categoryRemoteId,
        name = "Series $id",
    )
}
