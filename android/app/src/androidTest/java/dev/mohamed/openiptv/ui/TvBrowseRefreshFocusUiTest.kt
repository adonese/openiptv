package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Uses the real renderer/carousel, including Lazy key retention and remote focus dispatch. */
@RunWith(AndroidJUnit4::class)
class TvBrowseRefreshFocusUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun focusedSingleCardKeepsInlineDetailsWhenAnotherRecommendationArrives() {
        val row = shelves().first()
        val feed = mutableStateOf(listOf(row.copy(items = row.items.take(1))))
        compose.mainClock.autoAdvance = false
        showBrowse(feed)
        compose.mainClock.advanceTimeBy(1_000)
        focus("0-0")
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
            .assertTextEquals("Movie 0-0")

        compose.runOnUiThread { feed.value = listOf(row.copy(items = row.items.take(2))) }
        compose.mainClock.advanceTimeBy(64)

        compose.onNodeWithTag("0-0").assertIsFocused()
        compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
            .assertTextEquals("Movie 0-0")
    }

    @Test
    fun rapidRemoteNavigationAndRecommendationRefreshRetainSelectedContentAndBothOffsets() {
        val original = shelves()
        val feed = mutableStateOf(original)
        val supplements = mutableStateOf(false)
        var opened = ""
        compose.mainClock.autoAdvance = false
        showBrowse(feed, supplements, onOpen = { opened = it })
        compose.mainClock.advanceTimeBy(1_000)
        focus("0-0")
        compose.mainClock.advanceTimeBy(1_000)

        // Exercise held-remote cadence, then separate the navigation animation from the
        // background-refresh assertion: scrolling toward the center is intentional movement.
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        compose.mainClock.advanceTimeByFrame()
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("0-2").assertIsFocused()
        compose.mainClock.advanceTimeBy(1_000)
        val selectedBounds = bounds("0-2")
        compose.runOnUiThread {
            val row = original.first()
            val cards = row.items
            feed.value = listOf(shelf("sports")) + listOf(
                row.copy(items = listOf(cards[0], card("new"), cards[1], cards[3],
                    cards[2].copy(metadata = "Updated recommendation")) + cards.drop(4)),
            ) + original.drop(1)
            supplements.value = true
        }
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithTag("0-2").assertIsFocused()
        assertSameAnchor(selectedBounds, bounds("0-2"))
        compose.mainClock.advanceTimeBy(1_000)
        assertSameAnchor(selectedBounds, bounds("0-2"))

        // Establish the native navigation destination without a refresh. The parent TV pivot
        // can legitimately realign vertically on the next focus event after a shelf prepend.
        press(NativeKeyEvent.KEYCODE_DPAD_LEFT)
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("0-3").assertIsFocused()
        val navigationDestination = bounds("0-3")
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("0-2").assertIsFocused()

        // Repeat the same movement, now with a reorder before focus settles. Its final pivot
        // must match navigation without a refresh, including when anchoring interrupts scrolling.
        press(NativeKeyEvent.KEYCODE_DPAD_LEFT)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("0-3").assertIsFocused()
        compose.runOnUiThread {
            feed.value = feed.value.map { row ->
                if (row.key != "shelf-0") row else row.copy(
                    items = row.items.filter { it.key != "new" }.let { listOf(card("newer"), card("newest")) + it },
                )
            }
        }
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithTag("0-3").assertIsFocused()
        // The in-flight Left animation may continue, but refresh must not move this shelf
        // vertically or select a different recommendation. It must finish at the same pivot.
        assertEquals(navigationDestination.top, bounds("0-3").top, 1f)
        compose.mainClock.advanceTimeBy(1_000)
        assertSameAnchor(navigationDestination, bounds("0-3"))
        press(NativeKeyEvent.KEYCODE_DPAD_CENTER)
        compose.mainClock.advanceTimeByFrame()
        assertEquals("0-3", opened)
    }

    @Test
    fun removedFocusedRecommendationFallsForwardAndOkOpensItsReplacement() {
        val feed = mutableStateOf(shelves())
        var opened = ""
        showBrowse(feed, onOpen = { opened = it })
        focus("0-1")
        compose.runOnIdle {
            feed.value = feed.value.map { row -> row.copy(items = row.items.filter { it.key != "0-1" }) }
        }
        compose.waitUntilFocused("0-2")
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals("0-2", opened)
    }

    @Test
    fun focusedCardRemovedWhileLoadingMovesToItsNeighborInsteadOfNavigation() {
        val feed = mutableStateOf(shelves())
        // The Series route disables general missing-target resolution while its feed refreshes.
        showBrowse(feed, resolveMissingFocusTarget = false)
        focus("1-1")
        compose.runOnIdle {
            // Playback moved the focused show from this shelf into Continue watching.
            feed.value = listOf(feed.value[0].copy(items = listOf(card("1-1-progress")) + feed.value[0].items)) +
                feed.value.drop(1).map { row -> row.copy(items = row.items.filter { it.key != "1-1" }) }
        }
        compose.waitUntilFocused("1-2")
    }

    @Test
    fun downFromNavigationEntersTheVisibleShelfAtItsSelection() {
        val feed = mutableStateOf(shelves())
        val signal = mutableStateOf(0)
        showBrowse(feed, contentFocusSignal = signal)
        focus("0-0")
        // Scroll the page down to the third shelf with the remote, as a viewer would.
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused("1-0")
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused("2-0")
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused("2-1")
        focus("navigation")
        compose.runOnIdle { signal.value++ }
        compose.waitUntilFocused("2-1")
    }

    @Test
    fun refreshAfterMovingToNavigationDoesNotStealFocusOrAnchorTheOldCard() {
        val original = shelves()
        val feed = mutableStateOf(original)
        val journey = BrowseJourneyState()
        showBrowse(feed, journey = journey)
        focus("0-1")
        focus("navigation")
        // The gallery's leading pivot can scroll the controls out. Establish a different
        // viewport while navigation owns focus; refresh must not re-anchor the old card.
        compose.onNodeWithTag(TvBrowseRendererTestTags.List).performScrollToIndex(0)
        val originalChrome = bounds("chrome")
        compose.runOnIdle {
            feed.value = listOf(shelf("sports")) + original.map { row ->
                row.copy(items = row.items.filter { it.key != "0-1" })
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation").assertIsFocused()
        assertSameAnchor(originalChrome, bounds("chrome"))
        compose.runOnIdle { assertNull(journey.pendingFocusRestore("refresh")) }
    }

    /** 2026-11-14: Home drew Live sports first; Continue watching arrived above it and stayed off screen. */
    @Test
    fun lateContinueWatchingAboveAnUntouchedFirstRowIsShownAndFocused() {
        val original = shelves()
        val feed = mutableStateOf(original)
        showBrowse(feed)
        focus("0-0")
        compose.runOnIdle { feed.value = listOf(shelf("continue").copy(revealWhenAdded = true)) + original }
        compose.waitUntilFocused("continue-0")
        compose.onNodeWithTag("continue-0").assertIsDisplayed()
    }

    @Test
    fun lateContinueWatchingDoesNotMoveAViewerWhoIsBrowsing() {
        val original = shelves()
        val feed = mutableStateOf(original)
        showBrowse(feed)
        focus("0-1")
        compose.waitForIdle()
        val selected = bounds("0-1")
        compose.runOnIdle { feed.value = listOf(shelf("continue").copy(revealWhenAdded = true)) + original }
        compose.waitForIdle()
        compose.onNodeWithTag("0-1").assertIsFocused()
        assertSameAnchor(selected, bounds("0-1"))
    }

    private fun showBrowse(
        feed: MutableState<List<TvBrowseShelf>>,
        supplements: MutableState<Boolean> = mutableStateOf(false),
        journey: BrowseJourneyState = BrowseJourneyState(),
        onOpen: (String) -> Unit = {},
        resolveMissingFocusTarget: Boolean = true,
        contentFocusSignal: MutableState<Int> = mutableStateOf(0),
    ) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalBrowseJourneyState provides journey,
                    LocalBrowseJourneyRouteKey provides "refresh",
                    LocalContentFocusSignal provides contentFocusSignal.value,
                ) {
                    KeepScreenOnForTest()
                    Column(Modifier.width(960.dp).height(540.dp)) {
                        Box(Modifier.width(120.dp).height(48.dp).focusable().testTag("navigation"))
                        TvBrowseRenderer(
                            routeKey = "refresh",
                            resetKey = "refresh",
                            shelves = feed.value,
                            previewCoordinator = null,
                            header = { _, _ -> Box(Modifier.height(48.dp).testTag("chrome")) },
                            leadingContent = if (supplements.value) listOf(
                                TvBrowseSupplement("late-status", "status") { Box(Modifier.height(24.dp)) },
                            ) else emptyList(),
                            onItemClick = { onOpen(it.key) },
                            resolveMissingFocusTarget = resolveMissingFocusTarget,
                        )
                    }
                }
            }
        }
    }

    private fun focus(tag: String) {
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.onNodeWithTag(tag).assertIsFocused()
    }

    private fun press(key: Int) {
        compose.onRoot().performKeyPress(nativeKeyEvent(key, NativeKeyEvent.ACTION_DOWN))
        compose.onRoot().performKeyPress(nativeKeyEvent(key, NativeKeyEvent.ACTION_UP))
    }

    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun assertSameAnchor(expected: Rect, actual: Rect) {
        assertEquals("Refresh moved selected content horizontally", expected.left, actual.left, 1f)
        assertEquals("Refresh moved selected content vertically", expected.top, actual.top, 1f)
        assertEquals(expected.width, actual.width, 1f)
        assertEquals(expected.height, actual.height, 1f)
    }

    private fun shelves() = (0..4).map { index ->
        TvBrowseShelf("shelf-$index", "Collection $index", (0..19).map { card("$index-$it") })
    }

    private fun shelf(key: String) = TvBrowseShelf(key, key, (0..9).map { card("$key-$it") })

    private fun card(id: String): TvBrowseItem {
        val entry = MediaEntry(id = id, providerId = 1, remoteId = id, type = ContentType.MOVIE, name = "Movie $id")
        return TvBrowseItem(id, entry, entry.name, "Adventure", testTag = id)
    }
}
