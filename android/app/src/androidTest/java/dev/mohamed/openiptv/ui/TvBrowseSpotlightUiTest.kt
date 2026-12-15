package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SortMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvBrowseSpotlightUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun downFromNavigationRestoresLiveControlsAfterTheirHeaderLeavesComposition() {
        val signal = mutableIntStateOf(0)
        val journey = BrowseJourneyState()
        val shelves = (0..7).map { row ->
            TvBrowseShelf("live-$row", "Channels $row", (0..3).map { column ->
                val id = "live-$row-$column"
                val entry = MediaEntry(id = id, providerId = 1, remoteId = id, type = ContentType.LIVE, name = id)
                TvBrowseItem(id, entry, entry.name, "Live TV", testTag = id)
            })
        }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputModeManager.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                    LocalBrowseJourneyState provides journey,
                    LocalBrowseJourneyRouteKey provides "live-header",
                ) {
                    KeepScreenOnForTest()
                    Column(Modifier.width(960.dp).height(540.dp)) {
                        Box(Modifier.width(120.dp).height(48.dp).focusable().testTag("live-navigation"))
                        TvBrowseRenderer(
                            routeKey = "live-header",
                            resetKey = "live-header",
                            shelves = shelves,
                            previewCoordinator = null,
                            header = { _, firstCardFocusRequester ->
                                TvLibraryBrowseChrome(
                                    type = ContentType.LIVE,
                                    itemCount = 32,
                                    loading = false,
                                    hasMore = false,
                                    sortMode = SortMode.PROVIDER_ORDER,
                                    categories = emptyList(),
                                    selectedCategoryRemoteId = null,
                                    selectedCategoryProviderId = null,
                                    onSortChange = {},
                                    onSelectCategory = {},
                                    firstCardFocusRequester = firstCardFocusRequester,
                                )
                            },
                            onItemClick = {},
                            cardOwnsContentFocus = false,
                        )
                    }
                }
            }
        }

        // Re-enter twice: a header recreated by the first request must not swallow the next one.
        repeat(2) {
            compose.onNodeWithTag("live-navigation")
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            compose.onNodeWithTag(TvBrowseRendererTestTags.List).performScrollToIndex(6)
            compose.onNodeWithTag(TvLibraryBrowseTestTags.Chrome).assertDoesNotExist()
            compose.onNodeWithTag("live-navigation").assertIsFocused()
            compose.runOnIdle { signal.intValue++ }
            compose.waitUntilFocused(TvLibraryBrowseTestTags.More)
            compose.onNodeWithTag(TvLibraryBrowseTestTags.More)
                .assertIsDisplayed().assertIsFocused()
            compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
            compose.waitUntilFocused("live-0-0")
        }
    }

    @Test
    fun liveControlsDownRestoresFirstChannelAfterFavoritesScrollSideways() {
        val journey = BrowseJourneyState()
        val favorites = (0..11).map { index ->
            val id = "favorite-$index"
            val entry = MediaEntry(id = id, providerId = 1, remoteId = id, type = ContentType.LIVE, name = id)
            TvBrowseItem(id, entry, entry.name, "Live TV", testTag = id)
        }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputModeManager.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalBrowseJourneyState provides journey,
                    LocalBrowseJourneyRouteKey provides "live-sideways",
                ) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        TvBrowseRenderer(
                            routeKey = "live-sideways",
                            resetKey = "live-sideways",
                            shelves = listOf(TvBrowseShelf("favorites", "Favorites", favorites)),
                            previewCoordinator = null,
                            header = { _, firstCardFocusRequester ->
                                TvLibraryBrowseChrome(
                                    type = ContentType.LIVE,
                                    itemCount = favorites.size,
                                    loading = false,
                                    hasMore = false,
                                    sortMode = SortMode.PROVIDER_ORDER,
                                    categories = emptyList(),
                                    categoryPrefixOptions = listOf(
                                        LibraryCategoryPrefixOption(LibraryCategoryPrefix(1L, "Sports"), "Sports"),
                                    ),
                                    selectedCategoryRemoteId = null,
                                    selectedCategoryProviderId = null,
                                    onSortChange = {},
                                    onSelectCategory = {},
                                    firstCardFocusRequester = firstCardFocusRequester,
                                )
                            },
                            onItemClick = {},
                            cardOwnsContentFocus = false,
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag("favorite-0")
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        // Exercise both the country selector and the More button, as on the physical Fire TV.
        repeat(2) { controlIndex ->
            repeat(10) {
                compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            }
            compose.waitUntilFocused("favorite-10")
            compose.onNodeWithTag(LibraryCategoryPrefixTestTags.Selector)
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            repeat(controlIndex) {
                compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            }
            compose.onNodeWithTag(
                if (controlIndex == 0) LibraryCategoryPrefixTestTags.Selector
                else TvLibraryBrowseTestTags.More,
            ).assertIsFocused()
            compose.onNodeWithTag("favorite-0").assertDoesNotExist()
            compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
            compose.waitUntilFocused("favorite-0")
            compose.onNodeWithTag("favorite-0").assertIsDisplayed().assertIsFocused()
            compose.runOnIdle { assertEquals(null, journey.pendingFocusRestore("live-sideways")) }
        }
    }

    @Test
    fun downFromNavigationRecomposesAnOffscreenEntryBeforeRequestingFocus() {
        val signal = mutableIntStateOf(0)
        val journey = BrowseJourneyState()
        val shelves = (0..7).map { row ->
            TvBrowseShelf("shelf-$row", "Collection $row", (0..7).map { column ->
                val id = "$row-$column"
                val entry = MediaEntry(id = id, providerId = 1, remoteId = id, type = ContentType.MOVIE, name = id)
                TvBrowseItem(id, entry, entry.name, "Movie", testTag = id)
            })
        }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                    LocalBrowseJourneyState provides journey,
                    LocalBrowseJourneyRouteKey provides "offscreen",
                ) {
                    KeepScreenOnForTest()
                    Column(Modifier.width(960.dp).height(540.dp)) {
                        Box(Modifier.width(120.dp).height(48.dp).focusable().testTag("navigation"))
                        TvBrowseRenderer("offscreen", "offscreen", shelves, null, onItemClick = {})
                    }
                }
            }
        }
        compose.onNodeWithTag(TvBrowseRendererTestTags.List).performScrollToIndex(5)
        compose.onNodeWithTag("navigation").performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.runOnIdle { signal.intValue++ }
        compose.waitUntil(timeoutMillis = 5_000) {
            runCatching { compose.onNodeWithTag("0-0").assertIsFocused() }.isSuccess
        }
        compose.onNodeWithTag("0-0").assertIsFocused()
    }

    @Test
    fun remoteMovesWideSelectionAndDetailsBelowItAndOkOpensFocusedItem() {
        val shelves = (0..4).map { row ->
            TvBrowseShelf("shelf-$row", "Collection $row", (0..7).map { column ->
                val id = "$row-$column"
                val entry = MediaEntry(id = id, providerId = 1, remoteId = id, type = ContentType.MOVIE, name = "Movie $id")
                TvBrowseItem(id, entry, entry.name, "Adventure", testTag = id)
            })
        }
        var opened = ""
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        TvBrowseRenderer("inline-details", "inline-details", shelves, null, onItemClick = { opened = it.key })
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("0-0").performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag(TvBrowseRendererTestTags.Spotlight).assertDoesNotExist()
        compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
            .assertTextEquals("Movie 0-0")
        val originalBounds = (0..2).associate { column ->
            val tag = "0-$column"
            tag to unclippedCardBounds(tag)
        }
        fun press(key: Int) {
            compose.onRoot().performKeyPress(KeyEvent(NativeKeyEvent(NativeKeyEvent.ACTION_DOWN, key)))
            compose.onRoot().performKeyPress(KeyEvent(NativeKeyEvent(NativeKeyEvent.ACTION_UP, key)))
        }
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        compose.mainClock.advanceTimeBy(200)
        compose.onNodeWithTag("0-1").assertIsFocused()
        compose.mainClock.advanceTimeBy(800)
        val title = compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
            .assertIsDisplayed().assertTextEquals("Movie 0-1")
        compose.onNodeWithText("Adventure", useUnmergedTree = true).assertIsDisplayed()
        val focusedBounds = compose.onNodeWithTag("0-1").fetchSemanticsNode().boundsInRoot
        val titleBounds = title.fetchSemanticsNode().boundsInRoot
        assertEquals(focusedBounds.left, titleBounds.left, 2f)
        assertTrue(titleBounds.top >= focusedBounds.bottom)
        val settledBounds = listOf("0-1", "0-2").associateWith(::unclippedCardBounds)
        assertEquals(16f / 9f, focusedBounds.width / focusedBounds.height, .02f)
        val neighbor = settledBounds.getValue("0-2")
        assertEquals(2f / 3f, neighbor.width / neighbor.height, .02f)
        assertEquals(originalBounds.getValue("0-0").top, focusedBounds.top, 2f)
        compose.mainClock.advanceTimeBy(500)
        settledBounds.forEach { (tag, bounds) ->
            assertEquals("Settled details must not trigger a second alignment", bounds, unclippedCardBounds(tag))
        }
        var selectedTag = "0-1"
        (1..3).forEach { row ->
            press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
            compose.mainClock.advanceTimeBy(1_000)
            selectedTag = focusedCardTag()
            assertEquals("An unvisited shelf starts with its first title", "$row-0", selectedTag)
        }
        compose.onNodeWithTag(selectedTag).assertIsFocused()
        compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
            .assertTextEquals("Movie $selectedTag")
        compose.onNodeWithTag(TvBrowseRendererTestTags.Spotlight).assertDoesNotExist()
        press(NativeKeyEvent.KEYCODE_DPAD_CENTER)
        compose.mainClock.advanceTimeByFrame()
        assertEquals(selectedTag, opened)
    }

    @Test
    fun descriptionFitsBelowTheLiveCardWithLargeTextAndKeepsNextShelfReachable() {
        val shelves = (0..2).map { row ->
            TvBrowseShelf("large-shelf-$row", "Collection $row", (0..3).map { column ->
                val id = "large-$row-$column"
                val entry = MediaEntry(
                    id = id,
                    providerId = 1,
                    remoteId = id,
                    type = ContentType.LIVE,
                    name = "4K: SPORTS UHD (EVENT ONLY) - VERY LONG BROADCAST TITLE $id",
                )
                TvBrowseItem(id, entry, entry.name, "Live TV", testTag = id)
            })
        }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(density = 2f, fontScale = 1.75f),
                ) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        TvBrowseRenderer("large-text", "large-text", shelves, null, onItemClick = {})
                    }
                }
            }
        }
        compose.onNodeWithTag("large-0-0").performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused("large-0-0")
        compose.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
                    .assertIsDisplayed()
            }.isSuccess
        }
        compose.onNodeWithTag(TvBrowseRendererTestTags.Spotlight).assertDoesNotExist()
        val titleBounds = compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
            .assertTextEquals(shelves.first().items.first().displayTitle).fetchSemanticsNode().boundsInRoot
        val metadataBounds = compose.onNodeWithTag(TvFocusCarouselTestTags.DominantMetadata, useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val detailBounds = compose.onNodeWithText("Live TV", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val firstCardBounds = compose.onNodeWithTag("large-0-0").fetchSemanticsNode().boundsInRoot
        assertTrue(titleBounds.width > 0f && titleBounds.height > 0f)
        assertTrue(titleBounds.left >= metadataBounds.left && titleBounds.right <= metadataBounds.right)
        assertTrue(titleBounds.top >= metadataBounds.top && titleBounds.bottom <= metadataBounds.bottom)
        assertTrue(detailBounds.top >= titleBounds.bottom && detailBounds.bottom <= metadataBounds.bottom)
        assertTrue(metadataBounds.top >= firstCardBounds.bottom)
        val shelfTitleBounds = compose.onNodeWithTag(TvFocusCarouselTestTags.title("large-shelf-0"))
            .fetchSemanticsNode().boundsInRoot
        assertTrue("The focused card must not obscure its shelf heading", firstCardBounds.top >= shelfTitleBounds.bottom)

        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused("large-1-0")
        compose.onNodeWithTag(focusedCardTag()).assertIsDisplayed().assertIsFocused()
    }

    private fun focusedCardTag(): String = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        .singleOrNull()?.config?.getOrNull(SemanticsProperties.TestTag).orEmpty()

    private fun unclippedCardBounds(tag: String): androidx.compose.ui.geometry.Rect {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        return androidx.compose.ui.geometry.Rect(
            node.positionInRoot,
            androidx.compose.ui.geometry.Size(node.size.width.toFloat(), node.size.height.toFloat()),
        )
    }

}
