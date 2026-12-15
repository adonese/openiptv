package dev.mohamed.openiptv.ui

import android.graphics.Bitmap
import android.os.Looper
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.zIndex
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Root-tab returns must survive the production projection's empty asynchronous first frame. */
@RunWith(AndroidJUnit4::class)
class TvBrowseRouteRestorationUiTest {
    @get:Rule val compose = createComposeRule()

    private val seriesRoute = AppRoute.Library(ContentType.SERIES)
    private val moviesRoute = AppRoute.Library(ContentType.MOVIE)
    private val route = mutableStateOf<AppRoute>(seriesRoute)
    private val contentSignal = mutableIntStateOf(0)
    private val accountEpoch = mutableStateOf(0L)
    private val journey = BrowseJourneyState()
    private val preparationGate = AtomicReference<PreparationGate?>()
    private val loadMoreCalls = AtomicInteger()
    private val retryCalls = AtomicInteger()
    private val openedEntry = AtomicReference<MediaEntry?>()
    private val personalizedSections = mutableStateOf(emptyList<FeedSection>())
    private val heldMetadata = object : Map<String, String> by emptyMap() {
        override fun get(key: String): String? {
            // This is the real presentation path, as in TvBrowsePreparationUiTest. Main remains
            // responsive; only the background projection is held, never a replacement renderer.
            if (Looper.myLooper() != Looper.getMainLooper()) {
                preparationGate.get()?.let { gate ->
                    gate.started.countDown()
                    check(gate.release.await(45, TimeUnit.SECONDS)) { "Projection was not released" }
                }
            }
            return null
        }
    }
    private val initialSeries = library(ContentType.SERIES, "series", heldMetadata)
    private val seriesLibrary = mutableStateOf(initialSeries)
    private val moviesLibrary = library(ContentType.MOVIE, "movie", emptyMap())
    private val remote = DeviceRemote.create()
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test
    fun returningFromMoviesKeepsTheFavoritesViewportAndPresentedTitle() = withBrowse {
        enterSeries()
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        val target = initialSeries.favoriteItems[1]
        compose.waitUntilFocused(card(target))
        focusSeriesTab()
        val before = bounds(target)
        assertPresented(target)
        capture("route-return-favorites-before")

        repeat(2) { cycle ->
            val gate = beginHeldRoundTrip()
            gate.release.countDown()
            awaitPublishedCards()
            capture("route-return-favorites-after-" + cycle)
            assertRestored(target, before)
        }
    }

    @Test
    fun repeatedMoviesRoundTripsKeepProgressivelyDeeperShelvesAndHorizontalScroll() = withBrowse {
        enterSeries()
        // Move far enough that the favorite's horizontal LazyRow has dropped its first card.
        repeat(8) { press(NativeKeyEvent.KEYCODE_DPAD_RIGHT) }
        compose.waitUntilFocused(card(initialSeries.favoriteItems[8]))
        repeat(2) { press(NativeKeyEvent.KEYCODE_DPAD_DOWN) }
        var row = 1
        repeat(3) { press(NativeKeyEvent.KEYCODE_DPAD_RIGHT) }

        repeat(3) { cycle ->
            val target = initialSeries.items.single {
                it.categoryRemoteId == "category-" + row && it.remoteId.endsWith("-3")
            }
            compose.waitUntilFocused(card(target))
            focusSeriesTab()
            val before = bounds(target)
            assertPresented(target)
            capture("route-return-deep-before-" + cycle)
            val gate = beginHeldRoundTrip()
            gate.release.countDown()
            awaitPublishedCards()
            capture("route-return-deep-after-" + cycle)
            assertRestored(target, before)

            if (cycle < 2) {
                // Focus setup leaves the preserved viewport in place. Subsequent movement and
                // both root-tab switches go through Android's real remote-key dispatcher.
                requestFocus(card(target))
                press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
                row++
                repeat(3) { press(NativeKeyEvent.KEYCODE_DPAD_RIGHT) }
            }
        }
    }

    @Test
    fun lateContinueAndFavoritesKeepTheSelectedCategoryAcrossRootTabReturns() {
        seriesLibrary.value = initialSeries.copy(favoriteItems = emptyList())
        withBrowse {
            press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntilFocused(card(initialSeries.items.first()))
            repeat(3) { press(NativeKeyEvent.KEYCODE_DPAD_DOWN) }
            repeat(5) { press(NativeKeyEvent.KEYCODE_DPAD_RIGHT) }
            val original = initialSeries.items.single {
                it.categoryRemoteId == "category-3" && it.remoteId.endsWith("-5")
            }
            compose.waitUntilFocused(card(original))
            val beforeArrival = bounds(original)
            val target = original.copy(name = "Updated category 3 title 5")
            val continuing = initialSeries.items.last().copy(
                id = "late-continued-series", remoteId = "late-continued-series",
                name = "Late continued title", categoryRemoteId = "",
            )
            val arrivalGate = holdPreparation()
            compose.runOnIdle {
                seriesLibrary.value = seriesLibrary.value.copy(
                    items = seriesLibrary.value.items.map { if (it.id == target.id) target else it },
                    favoriteItems = initialSeries.favoriteItems,
                )
                personalizedSections.value = listOf(
                    FeedSection(
                        CONTINUE_WATCHING_SECTION_ID, "Continue series",
                        listOf(FeedItem("late-continue", FeedContinuationType.CONTINUE, continuing)),
                    ),
                )
            }
            awaitHeldPreparation(arrivalGate)
            // Same-route refreshes retain usable cards and active focus while the replacement
            // projection is held. The changed title then fences its atomic publication.
            compose.onNodeWithTag(card(original)).assertIsDisplayed().assertIsFocused()
            arrivalGate.release.countDown()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText(target.name, useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            compose.onNodeWithTag(card(target)).assertIsFocused()
            assertEquals("Late personal rows must preserve the selected category",
                beforeArrival.top, bounds(target).top, 2f)
            focusSeriesTab()
            val beforeReturn = bounds(target)
            assertPresented(target)
            capture("route-return-late-personal-before")
            repeat(2) { cycle ->
                val gate = beginHeldRoundTrip()
                gate.release.countDown()
                awaitPublishedCards()
                capture("route-return-late-personal-after-" + cycle)
                assertRestored(target, beforeReturn)
            }
            requestFocus(card(target))
            press(NativeKeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals("A restored card must open its current entry and title", target, openedEntry.get())
        }
    }

    @Test
    fun downDuringTheHeldSeriesRemountEntersTheFirstFavoriteOnceCardsPublish() = withBrowse {
        enterSeries()
        repeat(4) { press(NativeKeyEvent.KEYCODE_DPAD_DOWN) }
        repeat(5) { press(NativeKeyEvent.KEYCODE_DPAD_RIGHT) }
        focusSeriesTab()
        val gate = beginHeldRoundTrip()
        val beforeSignal = contentSignal.intValue
        press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Down must request content while the worker is held", contentSignal.intValue > beforeSignal)
        gate.release.countDown()
        val first = initialSeries.favoriteItems.first()
        compose.waitUntilFocused(card(first), timeoutMillis = 10_000)
        compose.onNodeWithTag(card(first)).assertIsDisplayed().assertIsFocused()
        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsSelected()
        compose.runOnIdle { assertNull(journey.pendingFocusRestore("library-series")) }
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(card(initialSeries.favoriteItems[1]))
    }

    @Test
    fun filterAndAccountChangesDiscardThePreviousDeepViewport() = withBrowse {
        enterSeries()
        repeat(5) { press(NativeKeyEvent.KEYCODE_DPAD_DOWN) }
        repeat(5) { press(NativeKeyEvent.KEYCODE_DPAD_RIGHT) }
        focusSeriesTab()
        val old = initialSeries.items.single {
            it.categoryRemoteId == "category-4" && it.remoteId.endsWith("-5")
        }

        val filtered = library(ContentType.SERIES, "filtered", heldMetadata).let {
            it.copy(
                items = it.items.filter { entry -> entry.categoryRemoteId == "category-2" },
                favoriteItems = emptyList(),
                filter = LibraryFilter(categoryRemoteId = "category-2"),
                loadedRequest = LibraryLoadRequest(ContentType.SERIES, null, LibraryFilter(categoryRemoteId = "category-2")),
            )
        }
        var gate = holdPreparation()
        compose.runOnIdle { seriesLibrary.value = filtered }
        awaitHeldPreparation(gate)
        compose.onNodeWithTag(card(old)).assertDoesNotExist()
        assertTab("Series")
        gate.release.countDown()
        awaitPublishedCards()
        compose.onNodeWithTag(card(filtered.items.first())).assertIsDisplayed()
        assertTab("Series")

        val nextAccount = library(ContentType.SERIES, "new-account", heldMetadata, providerId = 8L)
        gate = holdPreparation()
        compose.runOnIdle {
            accountEpoch.value = 1L
            seriesLibrary.value = nextAccount
        }
        awaitHeldPreparation(gate)
        compose.onNodeWithTag(card(filtered.items.first())).assertDoesNotExist()
        assertTab("Series")
        gate.release.countDown()
        awaitPublishedCards()
        compose.onNodeWithTag(card(nextAccount.favoriteItems.first())).assertIsDisplayed()
        press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(card(nextAccount.favoriteItems.first()))
    }

    @Test
    fun accountAndFilterChangesWhileInMoviesDiscardTheOldSeriesViewport() = withBrowse {
        enterSeries()
        repeat(4) { press(NativeKeyEvent.KEYCODE_DPAD_DOWN) }
        repeat(5) { press(NativeKeyEvent.KEYCODE_DPAD_RIGHT) }
        focusSeriesTab()
        press(NativeKeyEvent.KEYCODE_DPAD_LEFT)
        assertTab("Movies")
        val filtered = library(ContentType.SERIES, "away-filter", heldMetadata).let {
            it.copy(
                items = it.items.filter { entry -> entry.categoryRemoteId == "category-5" },
                favoriteItems = emptyList(),
                filter = LibraryFilter(categoryRemoteId = "category-5"),
                loadedRequest = LibraryLoadRequest(ContentType.SERIES, null, LibraryFilter(categoryRemoteId = "category-5")),
            )
        }
        var gate = holdPreparation()
        compose.runOnIdle { seriesLibrary.value = filtered }
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        awaitHeldPreparation(gate)
        assertTab("Series")
        gate.release.countDown()
        awaitPublishedCards()
        val filteredFirst = filtered.items.first()
        compose.onNodeWithTag(card(filteredFirst)).assertIsDisplayed()
        press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(card(filteredFirst))
        repeat(8) { press(NativeKeyEvent.KEYCODE_DPAD_RIGHT) }
        compose.waitUntilFocused(card(filtered.items[8]))
        focusSeriesTab()
        press(NativeKeyEvent.KEYCODE_DPAD_LEFT)
        assertTab("Movies")

        // Account namespaces can reuse provider IDs, category IDs and title IDs. Only the epoch
        // distinguishes ownership here; reset must not depend on coincidentally different keys.
        val nextAccount = filtered.copy(items = filtered.items.map {
            it.copy(name = "New account title " + it.remoteId)
        })
        gate = holdPreparation()
        compose.runOnIdle {
            accountEpoch.value = 1L
            seriesLibrary.value = nextAccount
        }
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        awaitHeldPreparation(gate)
        assertTab("Series")
        compose.onNodeWithTag(card(filtered.items[8])).assertDoesNotExist()
        gate.release.countDown()
        awaitPublishedCards()
        val nextFirst = nextAccount.items.first()
        compose.onNodeWithTag(card(nextFirst)).assertIsDisplayed()
        compose.onNodeWithText(nextFirst.name, useUnmergedTree = true).assertIsDisplayed()
        press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(card(nextFirst))
        press(NativeKeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(nextFirst, openedEntry.get())
    }

    @Test
    fun sourceLoadingBeforeTheFirstCardsPublishDoesNotAnchorThePassiveStatusFooter() {
        seriesLibrary.value = LibraryState(type = ContentType.SERIES, loading = true)
        withBrowse(awaitInitialCards = false) {
            // The empty off-Main projection is fast and completes while repository data is still
            // unavailable. Real tab disposal/remount and native idle checks exercise that stable
            // status-only window without substituting a fake renderer or suspending a frame.
            repeat(2) {
                press(NativeKeyEvent.KEYCODE_DPAD_LEFT)
                assertTab("Movies")
                press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
                assertTab("Series")
            }
            capture("route-return-source-loading-before")
            compose.runOnIdle { seriesLibrary.value = initialSeries }
            awaitPublishedCards()
            capture("route-return-source-loading-after")
            compose.onNodeWithTag(card(initialSeries.favoriteItems.first())).assertIsDisplayed()
            assertTab("Series")
            press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntilFocused(card(initialSeries.favoriteItems.first()))
        }
    }

    @Test
    fun explicitRootTabsCancelAPendingBackRestoreWithoutLosingTheSavedViewport() = withBrowse {
        val target = selectDeepSeriesCard()
        focusSeriesTab()
        val before = bounds(target)
        val gate = beginHeldRoundTrip()
        compose.runOnIdle { assertTrue(journey.requestFocusRestore("library-series")) }

        // The real navigation component owns this cancellation. Its fixture callback only
        // changes route; duplicating the boundary there would make a broken component pass.
        press(NativeKeyEvent.KEYCODE_DPAD_LEFT)
        assertTab("Movies")
        compose.runOnIdle {
            assertNull("Leaving Series must cancel its pending Back restore",
                journey.pendingFocusRestore("library-series"))
            // A target route can also receive a queued restore while another root tab is open.
            assertTrue(journey.requestFocusRestore("library-series"))
        }
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        assertTab("Series")
        compose.runOnIdle {
            assertNull("Explicitly choosing Series must cancel its queued target restore",
                journey.pendingFocusRestore("library-series"))
        }
        gate.release.countDown()
        awaitPublishedCards()
        capture("route-return-pending-back-after-explicit-tabs")
        assertRestored(target, before)
        press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(card(initialSeries.favoriteItems.first()))
    }

    @Test
    fun aPendingBackRestoreStillAttachesTheSavedCardWhenNoRootTabSupersedesIt() = withBrowse {
        val target = selectDeepSeriesCard()
        focusSeriesTab()
        val gate = beginHeldRoundTrip()
        compose.runOnIdle { assertTrue(journey.requestFocusRestore("library-series")) }
        gate.release.countDown()
        compose.waitUntilFocused(card(target), timeoutMillis = 10_000)
        compose.onNodeWithTag(card(target)).assertIsDisplayed().assertIsFocused()
        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsSelected()
        compose.runOnIdle { assertNull(journey.pendingFocusRestore("library-series")) }
        press(NativeKeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals("An ordinary Back restore must keep the current card action", target, openedEntry.get())
    }

    @Test
    fun completedFooterOnlyAndFailedLibrariesRemainReachableAfterReset() = withBrowse {
        enterSeries()
        repeat(5) { press(NativeKeyEvent.KEYCODE_DPAD_DOWN) }
        focusSeriesTab()
        compose.runOnIdle {
            seriesLibrary.value = initialSeries.copy(
                items = emptyList(), favoriteItems = emptyList(),
                filter = LibraryFilter(query = "no matching series"),
                loadedRequest = LibraryLoadRequest(ContentType.SERIES, null, LibraryFilter(query = "no matching series")),
            )
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(LibraryScreenTestTags.LoadMore).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("No results").assertIsDisplayed()
        compose.onNodeWithTag(LibraryScreenTestTags.LoadMore).assertIsDisplayed()
        requestFocus(LibraryScreenTestTags.LoadMore)
        press(NativeKeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, loadMoreCalls.get())

        focusSeriesTab()
        compose.runOnIdle {
            seriesLibrary.value = seriesLibrary.value.copy(
                filter = LibraryFilter(query = "failed library"),
                nextCursor = null, loadedRequest = null, error = "Unable to load series",
            )
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(LibraryScreenTestTags.Retry).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(LibraryScreenTestTags.Retry).assertIsDisplayed()
        press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(LibraryScreenTestTags.Retry)
        press(NativeKeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, retryCalls.get())
    }

    private fun withBrowse(awaitInitialCards: Boolean = true, block: () -> Unit) {
        val app = ApplicationProvider.getApplicationContext<OpenIptvApplication>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val store = ViewModelStore()
        lateinit var viewModel: AppViewModel
        instrumentation.runOnMainSync {
            viewModel = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[AppViewModel::class.java]
        }
        try {
            compose.setContent {
                OpenIptvTheme(darkTheme = true, dynamic = false) {
                    val navigation = remember { FocusRequester() }
                    val savedRoutes = rememberSaveableStateHolder()
                    val inputMode = LocalInputModeManager.current
                    LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
                    CompositionLocalProvider(
                        LocalAppDeviceClass provides AppDeviceClass.Television,
                        LocalTelevisionNavigationFocusRequester provides navigation,
                        LocalBrowseJourneyState provides journey,
                        LocalContentFocusSignal provides contentSignal.intValue,
                        LocalTvShellContentTopInset provides TvBrowseNavigationOverlayHeight,
                    ) {
                        KeepScreenOnForTest()
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize()) {
                                TelevisionTopNavigation(
                                    state = AppUiState(route = route.value),
                                    onNavigateRoot = { route.value = it },
                                    onSelectProvider = {}, onOpenProviderEditor = {},
                                    navFocusRequester = navigation,
                                    onRequestContentFocus = {
                                        journey.cancelFocusRestore(requireNotNull(it.browseJourneyKey()))
                                        contentSignal.intValue++
                                    },
                                    onModalActiveChange = {}, autoDim = true,
                                    revealSignal = 0, dimSignal = 0, modifier = Modifier.zIndex(2f),
                                )
                                val routeKey = requireNotNull(route.value.browseJourneyKey())
                                savedRoutes.SaveableStateProvider(routeKey) {
                                    CompositionLocalProvider(
                                        LocalBrowseJourneyRouteKey provides routeKey,
                                        LocalBrowseJourneyFocusRestoreSettled provides true,
                                    ) {
                                        val preview = rememberDiscoveryPreviewCoordinator(
                                            mode = PreviewMode.OFF,
                                            resolvePlayback = { error("Preview is disabled") },
                                        )
                                        TvLibraryBrowse(
                                            state = if (route.value == seriesRoute) seriesLibrary.value else moviesLibrary,
                                            footballFixtures = emptyList(), footballFixturesLoading = false,
                                            footballFixturesError = null,
                                            personalizedSections = if (route.value == seriesRoute) personalizedSections.value else emptyList(),
                                            personalizedLoading = false, personalizedError = null,
                                            personalizedHasMore = false, personalizedLoadingMore = false,
                                            showPersonalizedShelf = true, previewCoordinator = preview,
                                            onSortChange = {}, onSelectCategory = {},
                                            categoryPrefixOptions = emptyList(), selectedCategoryPrefix = null,
                                            onSelectCategoryPrefix = {},
                                            onRetryLibrary = { retryCalls.incrementAndGet() },
                                            onRetryPersonalized = {}, onLoadMorePersonalized = {},
                                            onOpenEntry = { openedEntry.set(it) }, onOpenMultiView = {},
                                            onLoadMore = { loadMoreCalls.incrementAndGet() },
                                            viewModel = viewModel, accountBoundaryEpoch = accountEpoch.value,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (awaitInitialCards) awaitPublishedCards()
            focusSeriesTab()
            block()
        } finally {
            preparationGate.get()?.release?.countDown()
            instrumentation.runOnMainSync { store.clear() }
        }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("uxCapture") != "true") return
        // Semantic focus can precede the painted navigation alpha and card state layer.
        // Settle their animation clock, then capture the entire Compose root after drawing.
        compose.mainClock.advanceTimeBy(400)
        repeat(2) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        try {
            val colors = buildSet {
                for (x in 1..16) for (y in 1..16) {
                    add(bitmap.getPixel(x * (bitmap.width - 1) / 17, y * (bitmap.height - 1) / 17))
                }
            }
            assertTrue("The route-return screenshot captured a blank frame: $name", colors.size > 2)
            File(instrumentation.targetContext.filesDir, "ux-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun enterSeries() {
        press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(card(initialSeries.favoriteItems.first()))
    }

    private fun selectDeepSeriesCard(): MediaEntry {
        enterSeries()
        repeat(3) { press(NativeKeyEvent.KEYCODE_DPAD_DOWN) }
        repeat(5) { press(NativeKeyEvent.KEYCODE_DPAD_RIGHT) }
        val target = initialSeries.items.single {
            it.categoryRemoteId == "category-2" && it.remoteId.endsWith("-5")
        }
        compose.waitUntilFocused(card(target))
        return target
    }

    private fun focusSeriesTab() {
        requestFocus(TelevisionNavigationTestTags.item("Series"))
        assertTab("Series")
    }

    private fun requestFocus(tag: String) {
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(tag)
        compose.waitForIdle()
    }

    private fun beginHeldRoundTrip(): PreparationGate {
        assertTab("Series")
        press(NativeKeyEvent.KEYCODE_DPAD_LEFT)
        assertTab("Movies")
        compose.runOnIdle { assertEquals(moviesRoute, route.value) }
        val gate = holdPreparation()
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        awaitHeldPreparation(gate)
        assertTab("Series")
        compose.runOnIdle { assertEquals(seriesRoute, route.value) }
        return gate
    }

    private fun holdPreparation() = PreparationGate().also { preparationGate.set(it) }

    private fun awaitHeldPreparation(gate: PreparationGate) {
        // A same-route state mutation must advance the test frame clock before its new
        // produceState worker can start. A blocking latch wait alone prevents that recomposition.
        compose.waitUntil(timeoutMillis = 5_000) { gate.started.count == 0L }
        compose.waitForIdle()
    }

    private fun awaitPublishedCards() {
        compose.waitUntil(10_000) {
            compose.onAllNodes(SemanticsMatcher("A prepared library card") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("tv-discovery-card-") == true
            }).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }

    private fun assertTab(label: String) {
        compose.onNodeWithTag(TelevisionNavigationTestTags.item(label)).assertIsSelected().assertIsFocused()
        assertTrue(
            "Android must also report the selected " + label + " tab focused",
            device.wait(Until.hasObject(By.focused(true).hasDescendant(By.text(label))), 3_000),
        )
    }

    private fun assertRestored(target: MediaEntry, before: Rect) {
        assertTab("Series")
        compose.onNodeWithTag(card(target)).assertIsDisplayed()
        val after = bounds(target)
        assertEquals("Vertical shelf offset must survive a root-tab return", before.top, after.top, 2f)
        assertEquals("Horizontal card offset must survive a root-tab return", before.left, after.left, 2f)
        assertEquals("Presented card width must survive preparation", before.width, after.width, 2f)
        assertEquals("Selected shelf height must survive preparation", before.height, after.height, 2f)
        assertPresented(target)
    }

    private fun assertPresented(entry: MediaEntry) {
        // The dwell-only DominantTitle tag intentionally clears when navigation owns focus.
        // The retained selected shelf must still render the same title below its featured card.
        compose.onNodeWithText(entry.name, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun bounds(entry: MediaEntry) = compose.onNodeWithTag(card(entry)).fetchSemanticsNode().boundsInRoot
    private fun card(entry: MediaEntry) = TvDiscoveryTestTags.card(entry.id)
    private fun press(key: Int) = remote.pressKey(key, compose)

    private fun library(
        type: ContentType,
        prefix: String,
        metadata: Map<String, String>,
        providerId: Long = 7L,
    ): LibraryState {
        fun media(id: String, title: String, category: String = "") = MediaEntry(
            id = providerId.toString() + ":" + type.name.lowercase() + ":" + id,
            providerId = providerId, remoteId = id, type = type, name = title,
            categoryRemoteId = category, metadata = metadata,
        )
        val categories = (0..7).map {
            Category(providerId = providerId, remoteId = "category-" + it, name = "Category " + it, type = type)
        }
        return LibraryState(
            type = type,
            categories = categories,
            items = categories.flatMapIndexed { row, category ->
                (0..11).map { index ->
                    media(prefix + "-catalog-" + row + "-" + index, prefix + " category " + row + " title " + index, category.remoteId)
                }
            },
            favoriteItems = (0..11).map {
                media(prefix + "-favorite-" + it, prefix + " favorite " + it).copy(favorite = true)
            },
            loadedRequest = LibraryLoadRequest(type, providerId = null, filter = LibraryFilter()),
            nextCursor = "second-page",
        )
    }

    private class PreparationGate {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
    }
}
