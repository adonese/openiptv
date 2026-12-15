package dev.mohamed.openiptv.ui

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
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.zIndex
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A single Down into an attached Live header must not replay when its cards publish. */
@RunWith(AndroidJUnit4::class)
class TvLiveHeaderPreparationUiTest {
    @get:Rule val compose = createComposeRule()

    private val liveRoute = AppRoute.Library(ContentType.LIVE)
    private val route = mutableStateOf<AppRoute>(liveRoute)
    private val contentSignal = mutableIntStateOf(0)
    private val journey = BrowseJourneyState()
    private val gate = AtomicReference<PreparationGate?>()
    private val heldMetadata = object : Map<String, String> by emptyMap() {
        override fun get(key: String): String? {
            // Hold only the actual background presentation worker; Main and remote input run.
            if (Looper.myLooper() != Looper.getMainLooper()) {
                gate.get()?.let { pending ->
                    pending.started.countDown()
                    check(pending.release.await(45, TimeUnit.SECONDS)) {
                        "Live presentation worker was not released"
                    }
                }
            }
            return null
        }
    }
    private val populated = library()
    private val libraryState = mutableStateOf(populated)
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test
    fun sourceLoadingDoesNotReplayDownAfterRightMovesToTheSecondLiveControl() {
        libraryState.value = LibraryState(type = ContentType.LIVE, loading = true)
        withBrowse {
            assertNoPreparedFirstCard()
            enterFirstControlAndMoveRight()
            assertNoPreparedFirstCard()
            captureUiUxScreen("live-header-source-loading-before-publication")

            compose.runOnIdle { libraryState.value = populated }
            awaitPublishedFirstCard()

            captureUiUxScreen("live-header-source-loading-after-publication")
            compose.onNodeWithTag(TvLibraryBrowseTestTags.More).assertIsDisplayed().assertIsFocused()
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Live TV")).assertIsSelected()
        }
    }

    @Test
    fun heldPreparationDoesNotReplayDownAfterRightMovesToTheSecondLiveControl() {
        val pending = holdPreparation()
        withBrowse {
            awaitHeldPreparation(pending)
            assertNoPreparedFirstCard()
            enterFirstControlAndMoveRight()
            assertNoPreparedFirstCard()
            captureUiUxScreen("live-header-held-preparation-before-publication")

            pending.release.countDown()
            awaitPublishedFirstCard()

            captureUiUxScreen("live-header-held-preparation-after-publication")
            compose.onNodeWithTag(TvLibraryBrowseTestTags.More).assertIsDisplayed().assertIsFocused()
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Live TV")).assertIsSelected()
        }
    }

    @Test
    fun downOnADeepHeldReturnAttachesTheHeaderBeforeCardsAndKeepsTheNextControlFocused() {
        withBrowse {
            awaitPublishedFirstCard()
            press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntilFocused(TvLibraryBrowseTestTags.CategorySelector)
            press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntilFocused("live-pick:" + populated.items.first().id)
            press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntilFocused(TvDiscoveryTestTags.card(populated.items.first().id))
            repeat(5) { press(NativeKeyEvent.KEYCODE_DPAD_DOWN) }
            val deep = populated.items.single {
                it.categoryRemoteId == "group-5" && it.remoteId.endsWith("-0")
            }
            compose.waitUntilFocused(TvDiscoveryTestTags.card(deep.id))

            // Set up navigation ownership without scrolling the saved deep viewport to its header.
            // Root switches and the pending Down/Right below use the production remote-key handlers.
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Live TV"))
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            compose.waitUntilFocused(TelevisionNavigationTestTags.item("Live TV"))
            compose.onNodeWithTag(TvLibraryBrowseTestTags.Chrome).assertDoesNotExist()
            val pending = holdPreparation()
            press(NativeKeyEvent.KEYCODE_DPAD_LEFT)
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Home"))
                .assertIsSelected().assertIsFocused()
            press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
            awaitHeldPreparation(pending)
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Live TV"))
                .assertIsSelected().assertIsFocused()
            compose.onNodeWithTag(TvLibraryBrowseTestTags.Chrome).assertDoesNotExist()

            val signalBeforeDown = contentSignal.intValue
            enterFirstControlAndMoveRight()
            assertEquals("Down must request the remounted route's controls once",
                signalBeforeDown + 1, contentSignal.intValue)
            assertTrue("Header entry must complete while card preparation is still held",
                pending.release.count == 1L)
            assertNoPreparedFirstCard()
            captureUiUxScreen("live-header-deep-held-before-publication")

            pending.release.countDown()
            awaitPublishedFirstCard()

            captureUiUxScreen("live-header-deep-held-after-publication")
            compose.onNodeWithTag(TvLibraryBrowseTestTags.More).assertIsDisplayed().assertIsFocused()
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Live TV")).assertIsSelected()
        }
    }

    private fun withBrowse(block: () -> Unit) {
        val app = ApplicationProvider.getApplicationContext<OpenIptvApplication>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val store = ViewModelStore()
        lateinit var viewModel: AppViewModel
        instrumentation.runOnMainSync {
            viewModel = ViewModelProvider(
                store, ViewModelProvider.AndroidViewModelFactory(app),
            )[AppViewModel::class.java]
        }
        try {
            compose.setContent {
                OpenIptvTheme(darkTheme = true, dynamic = false) {
                    val navigation = remember { FocusRequester() }
                    val savedRoutes = rememberSaveableStateHolder()
                    val input = LocalInputModeManager.current
                    LaunchedEffect(Unit) {
                        input.requestInputMode(InputMode.Keyboard)
                        navigation.requestFocus()
                    }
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
                                    state = AppUiState(initialized = true, route = route.value),
                                    onNavigateRoot = { route.value = it },
                                    onSelectProvider = {}, onOpenProviderEditor = {},
                                    navFocusRequester = navigation,
                                    onRequestContentFocus = { target ->
                                        journey.cancelFocusRestore(requireNotNull(target.browseJourneyKey()))
                                        contentSignal.intValue++
                                    },
                                    onModalActiveChange = {}, autoDim = false,
                                    revealSignal = 0, dimSignal = 0,
                                    modifier = Modifier.zIndex(2f),
                                )
                                if (route.value == liveRoute) {
                                    savedRoutes.SaveableStateProvider("library-live") {
                                        CompositionLocalProvider(
                                            LocalBrowseJourneyRouteKey provides "library-live",
                                            LocalBrowseJourneyFocusRestoreSettled provides true,
                                        ) {
                                            val preview = rememberDiscoveryPreviewCoordinator(
                                                mode = PreviewMode.OFF,
                                                resolvePlayback = { error("Preview is disabled") },
                                            )
                                            TvLibraryBrowse(
                                                state = libraryState.value,
                                                footballFixtures = emptyList(),
                                                footballFixturesLoading = false, footballFixturesError = null,
                                                personalizedSections = emptyList(),
                                                personalizedLoading = false, personalizedError = null,
                                                personalizedHasMore = false, personalizedLoadingMore = false,
                                                showPersonalizedShelf = false, previewCoordinator = preview,
                                                onSortChange = {}, onSelectCategory = {},
                                                categoryPrefixOptions = emptyList(), selectedCategoryPrefix = null,
                                                onSelectCategoryPrefix = {}, onRetryLibrary = {},
                                                onRetryPersonalized = {}, onLoadMorePersonalized = {},
                                                onOpenEntry = {}, onOpenMultiView = {}, onLoadMore = {},
                                                viewModel = viewModel,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            compose.waitUntilFocused(TelevisionNavigationTestTags.item("Live TV"))
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Live TV"))
                .assertIsSelected().assertIsFocused()
            block()
        } finally {
            gate.get()?.release?.countDown()
            instrumentation.runOnMainSync { store.clear() }
        }
    }

    // Live TV controls are [category, when loaded] then More. Down enters the first one; the
    // header must then keep More focused while the cards publish underneath it.
    private fun enterFirstControlAndMoveRight() {
        press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        val focusedTag = { tag: String ->
            compose.onAllNodes(hasTestTag(tag) and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(10_000) {
            focusedTag(TvLibraryBrowseTestTags.CategorySelector) || focusedTag(TvLibraryBrowseTestTags.More)
        }
        compose.onNodeWithTag(TvLibraryBrowseTestTags.More).assertIsDisplayed()
        if (focusedTag(TvLibraryBrowseTestTags.CategorySelector)) {
            press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        }
        compose.waitUntilFocused(TvLibraryBrowseTestTags.More)
        compose.onNodeWithTag(TvLibraryBrowseTestTags.More).assertIsDisplayed().assertIsFocused()
    }

    private fun holdPreparation() = PreparationGate().also { gate.set(it) }

    private fun awaitHeldPreparation(pending: PreparationGate) {
        compose.waitUntil(timeoutMillis = 5_000) { pending.started.count == 0L }
        compose.waitForIdle()
    }

    private fun assertNoPreparedFirstCard() {
        compose.onAllNodesWithTag("live-pick:" + populated.items.first().id).assertCountEquals(0)
        compose.onAllNodesWithTag(TvDiscoveryTestTags.card(populated.items.first().id)).assertCountEquals(0)
    }

    private fun awaitPublishedFirstCard() {
        // Live picks are the first painted row; the catalog can remain outside the lazy viewport.
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithTag("live-pick:" + populated.items.first().id)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        device.waitForIdle()
        compose.waitForIdle()
    }

    // Deliver the key through this fixture's focused node using the shared remote helper.
    private fun press(key: Int) = compose.onNode(isFocused()).pressRemoteKey(key, compose)

    private fun library(): LibraryState {
        val categories = (0..7).map { row ->
            Category(
                providerId = 7L, remoteId = "group-" + row, name = "Channels " + row,
                type = ContentType.LIVE, sortOrder = row,
            )
        }
        return LibraryState(
            type = ContentType.LIVE,
            categories = categories,
            items = categories.flatMapIndexed { row, category ->
                (0..5).map { column ->
                    val id = "live-" + row + "-" + column
                    MediaEntry(
                        id = "7:live:" + id, providerId = 7L, remoteId = id,
                        type = ContentType.LIVE, name = "Channel " + row + " title " + column,
                        categoryRemoteId = category.remoteId, metadata = heldMetadata,
                    )
                }
            },
            loadedRequest = LibraryLoadRequest(ContentType.LIVE, null, LibraryFilter()),
            nextCursor = "next-channels",
        )
    }

    private class PreparationGate {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
    }
}
