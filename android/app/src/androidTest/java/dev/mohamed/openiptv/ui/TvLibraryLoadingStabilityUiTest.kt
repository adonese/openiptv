package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.RecommendationReasonCode
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvLibraryLoadingStabilityUiTest {
    @get:Rule
    val compose = createComposeRule()

    private fun setRecommendationContent(content: @Composable () -> Unit) {
        compose.setContent {
            // A fresh phone emulator starts in touch mode. The TV fixture must enter
            // remote input mode before its initial semantic RequestFocus.
            val inputModeManager = LocalInputModeManager.current
            LaunchedEffect(Unit) { inputModeManager.requestInputMode(InputMode.Keyboard) }
            content()
        }
    }

    @Test
    fun liveRecommendationsKeepFocusWhenGuideArrivesAndRemoveHiddenChannels() {
        val now = System.currentTimeMillis()
        val first = media("first-live", "Provider first", ContentType.LIVE)
        val recent = media("recent-live", "Recently watched", ContentType.LIVE).copy(lastPlayedAt = now)
        val library = mutableStateOf(LibraryState(type = ContentType.LIVE, items = listOf(first, recent)))
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        setRecommendationContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    LibraryScreen(state = library.value, continuationFeed = ContinuationFeedState(),
                        viewModel = viewModel, previewMode = PreviewMode.OFF)
                }
            }
        }
        val recentTag = "live-pick:" + recent.id
        val firstTag = "live-pick:" + first.id
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(recentTag).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Live for you").assertIsDisplayed()
        compose.onNodeWithTag(recentTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(recentTag)
        val before = compose.onNodeWithTag(recentTag).fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            library.value = library.value.copy(programs = mapOf(recent.id to listOf(
                dev.mohamed.openiptv.domain.Program("current", recent.providerId, recent.remoteId,
                    "Current programme", startAt = now - 60_000, endAt = now + 3_600_000),
            )))
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Current programme", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(recentTag).assertIsFocused()
        assertEquals(before, compose.onNodeWithTag(recentTag).fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag(recentTag).performKeyInput { pressKey(Key.DirectionRight) }
        compose.waitUntilFocused(firstTag)
        compose.runOnIdle { library.value = library.value.copy(items = listOf(first)) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(recentTag).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag(firstTag).assertIsFocused()
    }

    @Test
    fun aPreviewMeasurementKeepsTheFocusedLiveChannelCardInPlace() {
        val now = System.currentTimeMillis()
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val entertainment = Category(providerId = 7L, remoteId = "ent", name = "Entertainment", type = ContentType.LIVE)
        val fhd = media("mbc-fhd", "AR: MBC 1 FHD", ContentType.LIVE, categoryRemoteId = "ent")
        val hd = media("mbc-hd", "AR: MBC 1 HD", ContentType.LIVE, categoryRemoteId = "ent")
        val drama = media("drama", "AR: Rotana Drama HD", ContentType.LIVE, categoryRemoteId = "ent")
        val library = mutableStateOf(LibraryState(
            type = ContentType.LIVE,
            categories = listOf(entertainment),
            items = listOf(fhd, hd, drama),
            loadedRequest = LibraryLoadRequest(ContentType.LIVE, providerId = 7L, filter = LibraryFilter()),
        ))
        setRecommendationContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    LibraryScreen(state = library.value, continuationFeed = ContinuationFeedState(),
                        viewModel = viewModel, previewMode = PreviewMode.OFF)
                }
            }
        }
        val fhdTag = TvDiscoveryTestTags.card(fhd.id)
        val hdTag = TvDiscoveryTestTags.card(hd.id)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(fhdTag).fetchSemanticsNodes().isNotEmpty() }
        // One card per channel: the FHD label leads and the HD copy is merged into it.
        assertTrue(compose.onAllNodesWithTag(hdTag).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag(fhdTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(fhdTag)
        val before = compose.onNodeWithTag(fhdTag).fetchSemanticsNode().boundsInRoot

        // The preview measures the focused "FHD" copy at 576p. The same batch carries a guide
        // update, whose text proves the re-projected row has been published.
        compose.runOnIdle {
            library.value = library.value.copy(
                items = listOf(
                    fhd.copy(
                        observedVideoWidth = 1_024,
                        observedVideoHeight = 576,
                        videoTrackObservedAt = now,
                        videoTrackVerificationScope = dev.mohamed.openiptv.domain.MEDIA3_PREVIEW_SOURCE,
                    ),
                    hd,
                    drama,
                ),
                programs = mapOf(fhd.id to listOf(
                    dev.mohamed.openiptv.domain.Program("current", fhd.providerId, fhd.remoteId,
                        "Evening drama", startAt = now - 60_000, endAt = now + 3_600_000),
                )),
            )
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Evening drama", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        assertTrue("The HD copy replaced the focused card",
            compose.onAllNodesWithTag(hdTag).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag(fhdTag).assertIsFocused()
        assertEquals(before, compose.onNodeWithTag(fhdTag).fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun cachedSemanticShelvesStayHiddenAsTheyGrowWithoutMovingTheFocusedCatalog() {
        val catalog = media("catalog", "Catalog movie", ContentType.MOVIE)
        val first = FeedItem("pick-1", FeedContinuationType.START, media("pick-1", "First pick", ContentType.MOVIE))
        val duplicate = first.copy(id = "duplicate", media = first.media.copy(id = "duplicate", providerId = 8L))
        val section = FeedSection(
            "semantic-drama", "Drama picks", listOf(first, duplicate),
            semantic = FeedSectionSemantic("GENRE", "Drama", ContentType.MOVIE),
        )
        val feed = mutableStateOf(ContinuationFeedState(sections = listOf(section)))
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        setRecommendationContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    LibraryScreen(
                        state = LibraryState(type = ContentType.MOVIE, items = listOf(catalog)),
                        continuationFeed = feed.value,
                        viewModel = viewModel,
                        previewMode = PreviewMode.OFF,
                    )
                }
            }
        }
        val catalogTag = TvDiscoveryTestTags.card(catalog.id)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(catalogTag).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Drama picks").assertDoesNotExist()
        compose.onNodeWithTag(catalogTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(catalogTag)
        val before = compose.onNodeWithTag(catalogTag).fetchSemanticsNode().boundsInRoot
        val ranked = FeedItem("ranked", FeedContinuationType.START, media("ranked", "Ranked pick", ContentType.MOVIE))
        compose.runOnIdle {
            val second = first.copy(id = "pick-2", media = media("pick-2", "Second pick", ContentType.MOVIE))
            feed.value = feed.value.copy(sections = listOf(
                section.copy(items = section.items + second),
                FeedSection("because_you_watched", "History", listOf(ranked)),
            ))
        }
        // The real ranked card proves the refreshed projection has published before asserting
        // that even a now-populated taxonomy section remains absent.
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(TvPersonalizedRailTestTags.card(ranked.id)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Drama picks").assertDoesNotExist()
        compose.onNodeWithTag(TvPersonalizedRailTestTags.card(first.id)).assertDoesNotExist()
        compose.waitUntilFocused(catalogTag)
        compose.onNodeWithTag(catalogTag).assertIsFocused()
        val after = compose.onNodeWithTag(catalogTag).fetchSemanticsNode().boundsInRoot
        assertTrue("A cached taxonomy refresh must not move the catalog: $before -> $after", abs(before.top - after.top) <= 1f)
    }

    @Test
    fun seriesPrimaryRecommendationsAreReachableAfterContinuation() {
        assertSeriesRecommendationsAreReachable(hasContinuation = true)
    }

    @Test
    fun seriesPrimaryRecommendationsKeepCatalogLeadingWithoutContinuation() {
        assertSeriesRecommendationsAreReachable(hasContinuation = false)
    }

    private fun assertSeriesRecommendationsAreReachable(hasContinuation: Boolean) {
        val catalog = media("catalog-series", "Catalog series", ContentType.SERIES)
        val continued = FeedItem("continued-series", FeedContinuationType.CONTINUE,
            media("continued-series", "Continued series", ContentType.SERIES))
        val pick = FeedItem("ranked-series", FeedContinuationType.START,
            media("ranked-series", "Ranked series", ContentType.SERIES))
        val discovery = FeedItem("discovery-series", FeedContinuationType.START,
            media("discovery-series", "Discovery series", ContentType.SERIES))
        val sections = buildList {
            if (hasContinuation) add(FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue", listOf(continued)))
            add(FeedSection("because_you_watched", "History", listOf(pick)))
            add(FeedSection("explore", "Explore", listOf(discovery)))
            add(FeedSection("cached-genre", "Cached taxonomy", listOf(pick, discovery),
                semantic = FeedSectionSemantic("GENRE", "Drama", ContentType.SERIES)))
        }
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        setRecommendationContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    LibraryScreen(
                        state = LibraryState(type = ContentType.SERIES, items = listOf(catalog)),
                        continuationFeed = ContinuationFeedState(sections = sections),
                        viewModel = viewModel,
                        previewMode = PreviewMode.OFF,
                    )
                }
            }
        }
        val leadingTag = if (hasContinuation) TvPersonalizedRailTestTags.card(continued.id)
            else TvDiscoveryTestTags.card(catalog.id)
        val pickTag = TvPersonalizedRailTestTags.card(pick.id)
        val discoveryTag = TvPersonalizedRailTestTags.card(discovery.id)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(pickTag).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Cached taxonomy").assertDoesNotExist()
        val leadingTop = compose.onNodeWithTag(leadingTag).fetchSemanticsNode().boundsInRoot.top
        val picksTop = compose.onNodeWithTag(pickTag).fetchSemanticsNode().boundsInRoot.top
        assertTrue("Series must retain its existing leading-shelf policy", leadingTop < picksTop)
        compose.onNodeWithTag(leadingTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(leadingTag)
        compose.onNodeWithTag(leadingTag).performKeyInput { pressKey(Key.DirectionDown) }
        compose.waitUntilFocused(pickTag)
        compose.onNodeWithTag(pickTag).assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText("Series for you").assertIsDisplayed()
        compose.onNodeWithTag(pickTag).performKeyInput { pressKey(Key.DirectionDown) }
        compose.waitUntilFocused(discoveryTag)
        compose.onNodeWithTag(discoveryTag).assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText("More to explore").assertIsDisplayed()
    }

    @Test
    fun mergedDiscoveryLoadsMoreAndAppendedCardsRemainReachableByRemote() {
        assertMergedRecommendationsLoadMore(core = false)
    }

    @Test
    fun mergedPicksLoadMoreAndAppendedCardsRemainReachableByRemote() {
        assertMergedRecommendationsLoadMore(core = true)
    }

    private fun assertMergedRecommendationsLoadMore(core: Boolean) {
        val sourceIds = if (core) listOf("because_you_watched", "your_genres") else listOf("new_for_you", "explore")
        fun recommendation(source: String, index: Int) = FeedItem(
            "$source-$index", FeedContinuationType.START,
            media("$source-$index", "$source title $index", ContentType.MOVIE),
            canonicalWorkId = "$source-work-$index", sectionId = source,
        )
        fun sections(count: Int) = buildList {
            if (!core) add(FeedSection("because_you_watched", "History", listOf(
                FeedItem("core-pick", FeedContinuationType.START, media("core-pick", "Core pick")),
            )))
            sourceIds.forEach { source ->
                add(FeedSection(source, source, (1..count).map { recommendation(source, it) }))
            }
            add(FeedSection("cached-taxonomy", "Cached taxonomy",
                listOf(recommendation("semantic-only", 1), recommendation("semantic-only", 2)),
                semantic = FeedSectionSemantic("GENRE", "Drama", ContentType.MOVIE)))
        }
        val feed = mutableStateOf(sections(2))
        val loadingMore = mutableStateOf(false)
        val hasMore = mutableStateOf(true)
        val calls = AtomicInteger()
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        setRecommendationContent {
            OpenIptvTheme(dynamic = false) {
                val previewCoordinator = rememberDiscoveryPreviewCoordinator(
                    mode = PreviewMode.OFF,
                    resolvePlayback = { error("Preview is disabled in this test") },
                )
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(600.dp)) {
                        TvLibraryBrowse(
                            state = LibraryState(type = ContentType.MOVIE),
                            footballFixtures = emptyList(), footballFixturesLoading = false, footballFixturesError = null,
                            personalizedSections = feed.value, personalizedLoading = false, personalizedError = null,
                            personalizedHasMore = hasMore.value, personalizedLoadingMore = loadingMore.value,
                            showPersonalizedShelf = true, previewCoordinator = previewCoordinator,
                            onSortChange = {}, onSelectCategory = {}, categoryPrefixOptions = emptyList(),
                            selectedCategoryPrefix = null, onSelectCategoryPrefix = {}, onRetryLibrary = {},
                            onRetryPersonalized = {}, onOpenEntry = {}, onOpenMultiView = {}, onLoadMore = {},
                            onLoadMorePersonalized = {
                                calls.incrementAndGet()
                                loadingMore.value = true
                            },
                            viewModel = viewModel,
                        )
                    }
                }
            }
        }
        fun tag(source: String, index: Int) = TvPersonalizedRailTestTags.card("$source-$index")
        val firstTag = tag(sourceIds[0], 1)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(firstTag).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(firstTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(firstTag)
        var focused = firstTag
        listOf(tag(sourceIds[1], 1), tag(sourceIds[0], 2), tag(sourceIds[1], 2)).forEach { next ->
            compose.onNodeWithTag(focused).performKeyInput { pressKey(Key.DirectionRight) }
            compose.waitUntilFocused(next)
            compose.onNodeWithTag(next).assertIsDisplayed().assertIsFocused()
            focused = next
        }
        // Browse callbacks follow settled focus; immediate semantics focus is not the page request.
        compose.waitUntil(timeoutMillis = 5_000L) { calls.get() > 0 }
        compose.onNodeWithTag(focused).assertIsFocused()
        assertEquals("Reaching the merged row end must request the next ranked page", 1, calls.get())
        compose.runOnIdle {
            feed.value = sections(4)
            loadingMore.value = false
            hasMore.value = false
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(tag(sourceIds[0], 3)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntilFocused(focused)
        compose.onNodeWithTag(focused).assertIsFocused()
        (3..4).flatMap { index -> sourceIds.map { tag(it, index) } }.forEach { next ->
            compose.onNodeWithTag(focused).performKeyInput { pressKey(Key.DirectionRight) }
            compose.waitUntilFocused(next)
            compose.onNodeWithTag(next).assertIsDisplayed().assertIsFocused()
            focused = next
        }
        compose.onNodeWithText("Cached taxonomy").assertDoesNotExist()
        assertEquals(1, calls.get())
    }

    @Test
    fun seriesFavoritesLeadTheCatalogWhenAlreadyAvailable() {
        val favorite = media("saved-series", "Saved series", ContentType.SERIES).copy(favorite = true)
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    LibraryScreen(
                        state = LibraryState(
                            type = ContentType.SERIES,
                            items = listOf(media("catalog", "Catalog series", ContentType.SERIES)),
                            favoriteItems = listOf(favorite),
                            loadedRequest = LibraryLoadRequest(ContentType.SERIES, 7L, LibraryFilter()),
                        ),
                        continuationFeed = ContinuationFeedState(),
                        viewModel = viewModel,
                        previewMode = PreviewMode.OFF,
                    )
                }
            }
        }
        compose.waitUntil(timeoutMillis = 10_000L) {
            compose.onAllNodesWithTag(TvDiscoveryTestTags.card(favorite.id)).fetchSemanticsNodes().isNotEmpty()
        }
        val favoritesTop = compose.onNodeWithText(MY_LIST_LABEL).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val catalogTop = compose.onNodeWithText("Other Series").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Saved series must be reachable before catalog categories", favoritesTop < catalogTop)
    }

    @Test
    fun lateSeriesHistoryAndFavoritesAreReachableBeforeTheRemainingCatalog() {
        assertLatePersonalShelvesStayNearTheTop(ContentType.SERIES)
    }

    @Test
    fun lateMovieHistoryAndFavoritesAreReachableBeforeTheRemainingCatalog() {
        assertLatePersonalShelvesStayNearTheTop(ContentType.MOVIE)
    }

    @Test
    fun latePersonalShelvesPreserveTheThirdCatalogRowWhileBrowsing() {
        assertLatePersonalShelvesStayNearTheTop(ContentType.SERIES, focusedRow = 2)
    }

    private fun assertLatePersonalShelvesStayNearTheTop(type: ContentType, focusedRow: Int = 0) {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val categories = (1..12).map {
            Category(providerId = 7L, remoteId = "category-$it", name = "Category $it", type = type)
        }
        val catalog = categories.mapIndexed { index, category ->
            media("catalog-$index", "Catalog $index", type, category.remoteId)
        }
        val library = mutableStateOf(LibraryState(
            type = type, categories = categories, items = catalog,
            loadedRequest = LibraryLoadRequest(type, 7L, LibraryFilter()),
        ))
        val feed = mutableStateOf(ContinuationFeedState(loading = true))
        val favorite = media("saved", "Saved title", type).copy(favorite = true)
        val continuing = FeedItem(
            id = "continue-title", continuationType = FeedContinuationType.CONTINUE,
            media = media("watched", "Watched title", type),
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    LibraryScreen(
                        state = library.value, continuationFeed = feed.value,
                        viewModel = viewModel, previewMode = PreviewMode.OFF,
                    )
                }
            }
        }
        val initialTag = TvDiscoveryTestTags.card(catalog.first().id)
        compose.waitUntil(timeoutMillis = 10_000L) {
            compose.onAllNodesWithTag(initialTag).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(initialTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(initialTag)
        repeat(focusedRow) { index ->
            compose.onNodeWithTag(TvDiscoveryTestTags.card(catalog[index].id)).performKeyInput { pressKey(Key.DirectionDown) }
            compose.waitUntilFocused(TvDiscoveryTestTags.card(catalog[index + 1].id))
        }
        val firstTag = TvDiscoveryTestTags.card(catalog[focusedRow].id)
        val before = compose.onNodeWithTag(firstTag).fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            library.value = library.value.copy(favoriteItems = listOf(favorite))
            feed.value = ContinuationFeedState(
                sections = listOf(FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue watching", listOf(continuing))),
                loadedProviderId = 7L,
            )
        }
        val continueTag = TvPersonalizedRailTestTags.card(continuing.id)
        compose.waitUntil(timeoutMillis = 10_000L) {
            compose.onAllNodesWithTag(continueTag).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(firstTag).assertIsFocused()
        val after = compose.onNodeWithTag(firstTag).fetchSemanticsNode().boundsInRoot
        assertEquals("Late personal shelves must preserve the selected catalog position", before.top, after.top, 1f)
        compose.onNodeWithTag(firstTag).performKeyInput { pressKey(Key.DirectionDown) }
        compose.waitUntilFocused(continueTag)
        compose.onNodeWithTag(continueTag).assertIsDisplayed().assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionDown) }
        compose.waitUntilFocused(TvDiscoveryTestTags.card(favorite.id))
        compose.onNodeWithTag(TvDiscoveryTestTags.card(favorite.id)).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun loadMoreRetainsFocusWhileLoadingAndAfterShelvesAreInserted() {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val existing = listOf(
            media("existing-1", "Existing series 1", ContentType.SERIES),
            media("existing-2", "Existing series 2", ContentType.SERIES),
        )
        val newlyLoaded = media(
            id = "newly-loaded",
            name = "Newly loaded series",
            type = ContentType.SERIES,
            categoryRemoteId = "new-category",
        )
        val state = mutableStateOf(
            LibraryState(
                type = ContentType.SERIES,
                categories = listOf(
                    Category(
                        providerId = 7L,
                        remoteId = "new-category",
                        name = "New category",
                        type = ContentType.SERIES,
                    ),
                ),
                items = existing,
                nextCursor = "page-2",
                loadedRequest = LibraryLoadRequest(
                    ContentType.SERIES,
                    providerId = 7L,
                    filter = LibraryFilter(),
                ),
            ),
        )
        val loadMoreCalls = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val journeyState = remember { BrowseJourneyState() }
                val previewCoordinator = rememberDiscoveryPreviewCoordinator(
                    mode = PreviewMode.OFF,
                    resolvePlayback = { error("Preview is disabled in this test") },
                )
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalBrowseJourneyState provides journeyState,
                    LocalBrowseJourneyRouteKey provides "library-series",
                ) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(600.dp)) {
                        TvLibraryBrowse(
                            state = state.value,
                            footballFixtures = emptyList(),
                            footballFixturesLoading = false,
                            footballFixturesError = null,
                            personalizedSections = emptyList(),
                            personalizedLoading = false,
                            personalizedError = null,
                            personalizedHasMore = false,
                            personalizedLoadingMore = false,
                            showPersonalizedShelf = false,
                            previewCoordinator = previewCoordinator,
                            onSortChange = {},
                            onSelectCategory = {},
                            categoryPrefixOptions = emptyList(),
                            selectedCategoryPrefix = null,
                            onSelectCategoryPrefix = {},
                            onRetryLibrary = {},
                            onRetryPersonalized = {},
                            onLoadMorePersonalized = {},
                            onOpenEntry = {},
                            onOpenMultiView = {},
                            onLoadMore = {
                                loadMoreCalls.incrementAndGet()
                                state.value = state.value.copy(loadingMore = true)
                            },
                            viewModel = viewModel,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(LibraryCategoryRowTestTags.All).assertDoesNotExist()
        compose.onNodeWithTag(SortSelectorTestTags.Row).assertDoesNotExist()

        compose.onNodeWithTag(TvBrowseRendererTestTags.List)
            .performScrollToNode(hasTestTag(LibraryScreenTestTags.LoadMore))
        // A paging count ("2 loaded") is not shown; Load more says there is more.
        compose.onNodeWithTag(TvLibraryBrowseTestTags.ChromeStatus).assertDoesNotExist()
        val loadMore = compose.onNodeWithTag(LibraryScreenTestTags.LoadMore)
        loadMore.performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitUntilFocused(LibraryScreenTestTags.LoadMore)

        loadMore.performClick()
        loadMore.assertIsEnabled().assertIsFocused().assertTextContains("Loading…")
        loadMore.performClick()
        assertEquals(1, loadMoreCalls.get())

        compose.runOnIdle {
            state.value = state.value.copy(
                items = existing + newlyLoaded,
                loadingMore = false,
                nextCursor = "page-3",
            )
        }

        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(TvDiscoveryTestTags.card(newlyLoaded.id))
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntilFocused(LibraryScreenTestTags.LoadMore)
        loadMore.assertIsDisplayed().assertIsEnabled().assertIsFocused().assertTextContains("Load more")
    }

    @Test
    fun recommendationArrivalDoesNotMoveOrStealFocusFromCatalogTile() {
        assertRecommendationArrivalKeepsCatalogTile(ContentType.MOVIE, "hidden_gems")
    }

    @Test
    fun seriesContinuationArrivalDoesNotMoveOrStealFocusFromCatalogTile() {
        assertRecommendationArrivalKeepsCatalogTile(ContentType.SERIES, CONTINUE_WATCHING_SECTION_ID)
    }

    private fun assertRecommendationArrivalKeepsCatalogTile(type: ContentType, sectionId: String) {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val continuationFeed = mutableStateOf(ContinuationFeedState(loading = true))
        val catalog = (1..6).map { index -> media("catalog-$index", "Catalog $index", type) }
        val library = LibraryState(
            type = type,
            items = catalog,
            loadedRequest = LibraryLoadRequest(type, providerId = 7L, filter = LibraryFilter()),
        )
        val density = Density(density = 1f, fontScale = 1f)

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides density,
                ) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(600.dp)) {
                        LibraryScreen(
                            state = library,
                            continuationFeed = continuationFeed.value,
                            viewModel = viewModel,
                            previewMode = PreviewMode.OFF,
                        )
                    }
                }
            }
        }

        val catalogTag = TvDiscoveryTestTags.card(catalog.first().id)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(catalogTag).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(catalogTag)
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitUntilFocused(catalogTag)
        compose.onNodeWithTag(catalogTag).assertIsFocused()
        val before = compose.onNodeWithTag(catalogTag).fetchSemanticsNode().boundsInRoot

        compose.runOnIdle {
            continuationFeed.value = ContinuationFeedState(
                sections = listOf(
                    FeedSection(
                        id = sectionId,
                        title = "Hidden gems",
                        items = listOf(
                            FeedItem(
                                id = "recommendation-1",
                                continuationType = if (sectionId == CONTINUE_WATCHING_SECTION_ID) {
                                    FeedContinuationType.CONTINUE
                                } else {
                                    FeedContinuationType.START
                                },
                                media = media("recommendation-1", "A Hidden Gem", type),
                                canonicalWorkId = "work:hidden-gem",
                            ),
                        ),
                    ),
                ),
                loading = false,
                loadedProviderId = 7L,
            )
        }
        val recommendationTag = TvPersonalizedRailTestTags.card("recommendation-1")
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(recommendationTag).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(recommendationTag).assertIsDisplayed()
        compose.waitUntilFocused(catalogTag)
        compose.onNodeWithTag(catalogTag).assertIsFocused()
        val after = compose.onNodeWithTag(catalogTag).fetchSemanticsNode().boundsInRoot
        val tolerancePx = with(density) { 1.dp.toPx() }
        val boundsDiagnostic = "Focused catalog bounds moved: before=$before, after=$after"
        assertTrue(boundsDiagnostic, abs(before.left - after.left) <= tolerancePx)
        assertTrue(boundsDiagnostic, abs(before.top - after.top) <= tolerancePx)
        assertTrue(boundsDiagnostic, abs(before.width - after.width) <= tolerancePx)
        assertTrue(boundsDiagnostic, abs(before.height - after.height) <= tolerancePx)
    }

    @Test
    fun localWatchedCardRetainsFocusWhenTheServerFeedReplacesItsIdentity() {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val watched = media("watched", "Watched locally")
        val next = media("next", "Next recommendation")
        val localItem = FeedItem(
            id = "local:${watched.id}:CONTINUE",
            continuationType = FeedContinuationType.CONTINUE,
            media = watched,
        )
        val remoteItem = localItem.copy(id = "profile:server-item-for-watched")
        val nextItem = FeedItem(
            id = "profile:next-recommendation",
            continuationType = FeedContinuationType.START,
            media = next,
            canonicalWorkId = "work:next",
        )
        val continuationFeed = mutableStateOf(
            ContinuationFeedState(
                sections = listOf(FeedSection("continue_watching", "Continue watching", listOf(localItem))),
                loading = true,
                loadedProviderId = 7L,
            ),
        )
        val library = LibraryState(
            type = ContentType.MOVIE,
            items = listOf(media("catalog", "Catalog item")),
            loading = true,
            loadedRequest = LibraryLoadRequest(ContentType.MOVIE, providerId = 7L, filter = LibraryFilter()),
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(600.dp)) {
                        LibraryScreen(
                            state = library,
                            continuationFeed = continuationFeed.value,
                            viewModel = viewModel,
                            previewMode = PreviewMode.OFF,
                        )
                    }
                }
            }
        }

        val localTag = TvPersonalizedRailTestTags.card(localItem.id)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(localTag).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(localTag)
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitUntilFocused(localTag)
        compose.onNodeWithTag(TvBrowseRendererTestTags.StatusOverlay).assertDoesNotExist()

        compose.runOnIdle {
            continuationFeed.value = ContinuationFeedState(
                sections = listOf(
                    FeedSection("continue_watching", "Continue watching", listOf(remoteItem, nextItem)),
                ),
                loading = false,
                loadedProviderId = 7L,
            )
        }
        val remoteTag = TvPersonalizedRailTestTags.card(remoteItem.id)
        val nextTag = TvPersonalizedRailTestTags.card(nextItem.id)
        compose.waitUntilFocused(remoteTag)
        compose.onNodeWithTag(remoteTag).assertIsFocused()
        compose.onNodeWithTag(TvBrowseRendererTestTags.StatusOverlay).assertDoesNotExist()
        compose.onNodeWithTag(remoteTag).performKeyInput { pressKey(Key.DirectionRight) }
        compose.waitUntilFocused(nextTag)
        compose.onNodeWithTag(nextTag).assertIsFocused()
    }

    @Test
    fun lateFavoritesAndLibraryCountDoNotMoveFocusedRecommendations() {
        // Late favorites must preserve the already-focused primary recommendation.
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val pick = media("pick", "Recommended movie", ContentType.MOVIE)
        val favorite = media("favorite", "Favorite movie", ContentType.MOVIE).copy(favorite = true)
        val feed = ContinuationFeedState(
            sections = listOf(
                FeedSection(
                    "recommended_for_you",
                    "Picks for you",
                    listOf(FeedItem(
                        id = "profile:pick",
                        continuationType = FeedContinuationType.START,
                        media = pick,
                        canonicalWorkId = "work:pick",
                    )),
                ),
            ),
            loadedProviderId = 7L,
        )
        val library = mutableStateOf(LibraryState(type = ContentType.MOVIE, loading = true))
        val continuation = mutableStateOf(feed)

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(600.dp)) {
                        LibraryScreen(
                            state = library.value,
                            continuationFeed = continuation.value,
                            viewModel = viewModel,
                            previewMode = PreviewMode.OFF,
                        )
                    }
                }
            }
        }

        val pickTag = TvPersonalizedRailTestTags.card("profile:pick")
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(pickTag).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(pickTag)
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitUntilFocused(pickTag)
        val before = compose.onNodeWithTag(pickTag).fetchSemanticsNode().boundsInRoot

        compose.runOnIdle {
            library.value = library.value.copy(
                items = listOf(pick, favorite),
                favoriteItems = listOf(favorite),
                nextCursor = "next-page",
                loading = false,
                loadedRequest = LibraryLoadRequest(ContentType.MOVIE, providerId = 7L, filter = LibraryFilter()),
            )
            continuation.value = feed.copy(error = "Recommendations could not refresh. Showing saved picks.")
        }

        compose.waitUntilFocused(pickTag)
        val after = compose.onNodeWithTag(pickTag).fetchSemanticsNode().boundsInRoot
        assertTrue("Late shelves moved the recommendation: before=$before after=$after", abs(before.top - after.top) <= 1f)
        compose.onNodeWithTag(TvBrowseRendererTestTags.StatusOverlay).assertDoesNotExist()
        // Saved picks stay on screen quietly; no footer warning or retry under the rows.
        compose.onNodeWithTag(TvLibraryBrowseTestTags.RecommendationRetry).assertDoesNotExist()
    }

    @Test
    fun homeSavedPicksFailureDoesNotCoverTheCards() {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val pick = media("home-pick", "A saved pick", ContentType.SERIES)
        val state = AppUiState(
            initialized = true,
            continuationFeed = ContinuationFeedState(
                sections = listOf(FeedSection(
                    "recommended_for_you",
                    "Picks for you",
                    listOf(FeedItem(
                        id = "profile:home-pick",
                        continuationType = FeedContinuationType.START,
                        media = pick,
                        canonicalWorkId = "work:home-pick",
                    )),
                )),
                error = "Recommendations could not refresh. Showing saved picks.",
            ),
        )

        setRecommendationContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(600.dp)) {
                        TvHomeBrowse(state = state, viewModel = viewModel)
                    }
                }
            }
        }

        compose.onNodeWithTag(HomeTestTags.continuationCard("profile:home-pick")).assertIsDisplayed()
        compose.onNodeWithTag(TvBrowseRendererTestTags.StatusOverlay).assertDoesNotExist()
        // Saved picks stay on screen quietly; no footer warning or retry under the rows.
        compose.onNodeWithTag(TvLibraryBrowseTestTags.RecommendationRetry).assertDoesNotExist()
    }

    @Test
    fun returningToMoviesKeepsTheFirstVisibleShelfAheadOfNewlyCachedPicks() {
        // Movies preserves the first published shelf when primary picks arrive later.
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val favorite = media("favorite-revisit", "My favorite", ContentType.MOVIE).copy(favorite = true)
        val pick = media("pick-revisit", "A new pick", ContentType.MOVIE)
        val library = LibraryState(
            type = ContentType.MOVIE,
            favoriteItems = listOf(favorite),
            loadedRequest = LibraryLoadRequest(ContentType.MOVIE, providerId = 7L, filter = LibraryFilter()),
        )
        val feed = mutableStateOf(ContinuationFeedState(loading = true))
        val showMovies = mutableStateOf(true)

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    val savedRoutes = rememberSaveableStateHolder()
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(600.dp)) {
                        if (showMovies.value) {
                            savedRoutes.SaveableStateProvider("library-movies") {
                                LibraryScreen(
                                    state = library,
                                    continuationFeed = feed.value,
                                    viewModel = viewModel,
                                    previewMode = PreviewMode.OFF,
                                )
                            }
                        }
                    }
                }
            }
        }

        compose.onNodeWithText(MY_LIST_LABEL).assertIsDisplayed()
        compose.waitForIdle() // Persist the first visible shelf before route disposal.
        compose.runOnIdle { showMovies.value = false }
        compose.waitForIdle()
        compose.runOnIdle {
            feed.value = ContinuationFeedState(
                sections = listOf(FeedSection(
                    "recommended_for_you",
                    "Picks for you",
                    listOf(FeedItem(
                        id = "profile:revisit-pick",
                        continuationType = FeedContinuationType.START,
                        media = pick,
                        canonicalWorkId = "work:revisit-pick",
                    )),
                )),
                loadedProviderId = 7L,
            )
            showMovies.value = true
        }
        compose.waitForIdle()

        val favoriteTop = compose.onNodeWithText(MY_LIST_LABEL).fetchSemanticsNode().boundsInRoot.top
        val picksTop = compose.onNodeWithText("Picks for you").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Revisited Movies changed its first shelf: favorite=$favoriteTop picks=$picksTop",
            favoriteTop < picksTop)
    }

    @Test
    fun seriesBrowseRowsFollowContinueWatchingWithoutCatalogAndBackReturnsToTop() {
        fun pick(id: String, section: String) = FeedItem(
            id = "profile:$id", continuationType = FeedContinuationType.START,
            media = media(id, "Series $id", ContentType.SERIES), canonicalWorkId = "work:$id",
            reasonCode = RecommendationReasonCode.BECAUSE_YOU_WATCHED, sectionId = section,
        )
        val continued = FeedItem(
            id = "profile:continued", continuationType = FeedContinuationType.CONTINUE,
            media = media("continued", "Continued series", ContentType.SERIES), canonicalWorkId = "work:continued",
        )
        val favorite = media("saved", "Saved series", ContentType.SERIES).copy(favorite = true)
        val catalog = media("catalog", "Catalog series", ContentType.SERIES)
        val browse = BrowseFeedState(
            published = true,
            sections = listOf(
                FeedSection("because_you_watched:lost", "Because you watched Lost", listOf(pick("fringe", "because_you_watched"))),
                FeedSection("your_genres", "Top picks for you", listOf(pick("hacks", "your_genres"))),
                FeedSection("new_for_you", "New series for you", listOf(pick("audacity", "new_for_you"))),
            ),
        )
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        setRecommendationContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(600.dp)) {
                        LibraryScreen(
                            state = LibraryState(
                                type = ContentType.SERIES,
                                items = listOf(catalog),
                                favoriteItems = listOf(favorite),
                                nextCursor = "catalog-page-2",
                                loadedRequest = LibraryLoadRequest(ContentType.SERIES, 7L, LibraryFilter()),
                            ),
                            continuationFeed = ContinuationFeedState(
                                sections = listOf(FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue", listOf(continued))),
                            ),
                            viewModel = viewModel,
                            previewMode = PreviewMode.OFF,
                            browseFeed = browse,
                        )
                    }
                }
            }
        }
        val continuedTag = TvPersonalizedRailTestTags.card(continued.id)
        val newTag = TvPersonalizedRailTestTags.card("profile:audacity")
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(continuedTag).fetchSemanticsNodes().isNotEmpty() }
        // No provider categories, no catalog paging and no per-card reason under a named row.
        compose.onNodeWithTag(TvDiscoveryTestTags.card(catalog.id)).assertDoesNotExist()
        compose.onNodeWithTag(LibraryScreenTestTags.LoadMore).assertDoesNotExist()
        compose.onNodeWithText("Inspired by your viewing history").assertDoesNotExist()

        compose.onNodeWithTag(continuedTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(continuedTag)
        // Each row's header is checked while that row has focus: rows scrolled far above are no
        // longer composed.
        val order = listOf(
            TvPersonalizedRailTestTags.card("profile:fringe") to "Because you watched Lost",
            TvPersonalizedRailTestTags.card("profile:hacks") to "Top picks for you",
            TvDiscoveryTestTags.card(favorite.id) to "My list",
            newTag to "New series for you",
        )
        var current = continuedTag
        order.forEach { (next, header) ->
            compose.onNodeWithTag(current).performKeyInput { pressKey(Key.DirectionDown) }
            compose.waitUntilFocused(next)
            compose.onNodeWithText(header).assertExists()
            current = next
        }

        // Back from a lower row returns to the top row instead of leaving the content.
        compose.onNodeWithTag(newTag).performKeyInput { pressKey(Key.Back) }
        compose.waitUntilFocused(continuedTag)
        compose.onNodeWithTag(continuedTag).assertIsDisplayed()
    }

    @Test
    fun movieBrowseRowsReplaceTheCatalogAndItsPagingFooter() {
        fun pick(id: String, section: String) = FeedItem(
            id = "profile:$id", continuationType = FeedContinuationType.START,
            media = media(id, "Movie $id"), canonicalWorkId = "work:$id",
            reasonCode = RecommendationReasonCode.BECAUSE_YOU_WATCHED, sectionId = section,
        )
        val continued = FeedItem(
            id = "profile:heat", continuationType = FeedContinuationType.CONTINUE,
            media = media("heat", "Heat"), canonicalWorkId = "work:heat",
        )
        val favorite = media("saved-movie", "Saved movie").copy(favorite = true)
        val catalog = media("catalog-movie", "Catalog movie", categoryRemoteId = "action")
        val browse = BrowseFeedState(
            published = true,
            sections = listOf(
                FeedSection("your_genres", "Top picks for you", listOf(pick("ronin", "your_genres"))),
                FeedSection("new_for_you", "New movies for you", listOf(pick("civil-war", "new_for_you"))),
            ),
        )
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        setRecommendationContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(600.dp)) {
                        LibraryScreen(
                            state = LibraryState(
                                type = ContentType.MOVIE,
                                items = listOf(catalog),
                                favoriteItems = listOf(favorite),
                                nextCursor = "catalog-page-2",
                                loadedRequest = LibraryLoadRequest(ContentType.MOVIE, 7L, LibraryFilter()),
                            ),
                            continuationFeed = ContinuationFeedState(
                                sections = listOf(FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue", listOf(continued))),
                            ),
                            viewModel = viewModel,
                            previewMode = PreviewMode.OFF,
                            browseFeed = browse,
                        )
                    }
                }
            }
        }
        val continuedTag = TvPersonalizedRailTestTags.card(continued.id)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(continuedTag).fetchSemanticsNodes().isNotEmpty() }
        // Continue watching leads; no provider category row, no Load more and no "N loaded".
        compose.onNodeWithText("Continue watching").assertExists()
        compose.onNodeWithTag(TvDiscoveryTestTags.card(catalog.id)).assertDoesNotExist()
        compose.onNodeWithTag(LibraryScreenTestTags.LoadMore).assertDoesNotExist()
        compose.onNodeWithTag(TvLibraryBrowseTestTags.ChromeStatus).assertDoesNotExist()

        compose.onNodeWithTag(continuedTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(continuedTag)
        val order = listOf(
            TvPersonalizedRailTestTags.card("profile:ronin") to "Top picks for you",
            TvDiscoveryTestTags.card(favorite.id) to MY_LIST_LABEL,
            TvPersonalizedRailTestTags.card("profile:civil-war") to "New movies for you",
        )
        var current = continuedTag
        order.forEach { (next, header) ->
            compose.onNodeWithTag(current).performKeyInput { pressKey(Key.DirectionDown) }
            compose.waitUntilFocused(next)
            compose.onNodeWithText(header).assertExists()
            current = next
        }
    }

    private fun media(
        id: String,
        name: String,
        type: ContentType = ContentType.MOVIE,
        categoryRemoteId: String = "",
    ) = MediaEntry(
        id = "7:${type.name.lowercase()}:$id",
        providerId = 7L,
        remoteId = id,
        type = type,
        categoryRemoteId = categoryRemoteId,
        name = name,
        streamUrl = "https://example.invalid/$id.m3u8",
        durationMs = 5_400_000L,
    )
}
