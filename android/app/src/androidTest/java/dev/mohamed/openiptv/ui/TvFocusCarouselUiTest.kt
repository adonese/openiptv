package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SortMode
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.Collections

@RunWith(AndroidJUnit4::class)
class TvFocusCarouselUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun horizontalSelectionDoesNotRebindUnchangedCards() {
        val neighboringBindings = AtomicInteger()
        val unchangedPosterBindings = AtomicInteger()
        val shelves = listOf("active", "neighbor").map { shelf ->
            TvBrowseShelf(
                key = shelf, title = shelf,
                items = (0..5).map { index ->
                    val entry = media(shelf, index)
                    TvBrowseItem(
                        key = entry.id, entry = entry, displayTitle = entry.name,
                        metadata = "Series", testTag = cardTag(shelf, index),
                    )
                },
            )
        }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(1f),
                ) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(800.dp)) {
                        TvBrowseRenderer(
                            routeKey = "isolated-focus", resetKey = "isolated-focus",
                            shelves = shelves, previewCoordinator = null, onItemClick = {},
                            hasLongClick = { item ->
                                if (item.displayTitle.startsWith("neighbor")) neighboringBindings.incrementAndGet()
                                if (item.testTag == cardTag("active", 3)) unchangedPosterBindings.incrementAndGet()
                                false
                            },
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag(cardTag("active", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitForSettledCard(cardTag("active", 0))
        compose.onNodeWithTag(cardTag("neighbor", 0)).assertIsDisplayed()
        compose.onNodeWithTag(cardTag("active", 3)).assertIsDisplayed()
        assertTrue("The neighboring shelf must be composed before measuring", neighboringBindings.get() > 0)
        compose.runOnIdle {
            neighboringBindings.set(0)
            unchangedPosterBindings.set(0)
        }
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitForSettledCard(cardTag("active", 1))
        assertEquals("Horizontal selection must not rebuild an unchanged visible poster", 0, unchangedPosterBindings.get())
        assertEquals("Horizontal selection must not rebuild an untouched shelf", 0, neighboringBindings.get())
    }

    @Test
    fun focusedCardShowsItsDetailsWithin150Milliseconds() {
        val entries = (0..2).map { media("prompt-details", it) }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(420.dp)) {
                        carousel("prompt-details", entries)
                    }
                }
            }
        }

        val card = compose.onNodeWithTag(cardTag("prompt-details", 1))
        card.performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.mainClock.advanceTimeBy(144L)

        card.assertIsFocused()
        compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextContains(entries[1].name)
    }

    @Test
    fun focusedCardKeepsStableLayoutBoundsWhileItsDetailsSettle() {
        val entries = (0..2).map { media("morph", it) }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(420.dp)) {
                        carousel("morph", entries)
                    }
                }
            }
        }

        val card = compose.onNodeWithTag(cardTag("morph", 0))
        val initialWidth = card.fetchSemanticsNode().boundsInRoot.width
        val initialLeft = card.fetchSemanticsNode().boundsInRoot.left
        card.performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.mainClock.advanceTimeByFrame()
        val firstFrameWidth = card.fetchSemanticsNode().boundsInRoot.width

        compose.mainClock.advanceTimeBy(TV_FOCUS_CAROUSEL_DOMINANT_DWELL_MILLIS - 48L)
        val widthBeforeDwell = card.fetchSemanticsNode().boundsInRoot.width

        compose.mainClock.advanceTimeBy(96L)
        val widthAfterDwell = card.fetchSemanticsNode().boundsInRoot.width

        compose.mainClock.advanceTimeBy(500L)
        val settledWidth = card.assertIsFocused().fetchSemanticsNode().boundsInRoot.width
        val settledLeft = card.fetchSemanticsNode().boundsInRoot.left

        assertTrue(abs(firstFrameWidth - initialWidth) <= 1f)
        assertTrue(abs(widthBeforeDwell - initialWidth) <= 1f)
        assertTrue(abs(widthAfterDwell - initialWidth) <= 1f)
        assertTrue(abs(settledWidth - initialWidth) <= 1f)
        assertTrue("First preview left an empty leading gutter", abs(settledLeft - initialLeft) <= 4f)
        compose.onNodeWithTag(
            TvFocusCarouselTestTags.DominantMetadata,
            useUnmergedTree = true,
        ).assertIsDisplayed()
    }

    @Test
    fun dpadUsesNaturalHorizontalItemsAndKeepsTheNearestCategoryColumn() {
        val first = (0..4).map { media("first", it) }
        val second = (0..4).map { media("second", it) }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            carousel("first", first)
                            carousel("second", second)
                        }
                    }
                }
            }
        }

        compose.onNodeWithTag(cardTag("first", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.onNodeWithTag(cardTag("first", 0)).assertIsFocused()

        compose.onNodeWithTag(cardTag("first", 0))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(cardTag("first", 1)).assertIsFocused()

        val nearest = nearestVisibleCardTags(cardTag("first", 1), "second", 0..4)
        compose.onNodeWithTag(cardTag("first", 1))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        val secondTag = compose.focusedTag()
        assertTrue("Down must select a nearest visible card: $secondTag from $nearest", secondTag in nearest)
        val secondIndex = secondTag.removePrefix("carousel-second-").toInt()

        compose.onNodeWithTag(secondTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(cardTag("second", secondIndex + 1)).assertIsFocused()

        compose.onNodeWithTag(cardTag("second", secondIndex + 1))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        assertTrue(compose.focusedTag().startsWith("carousel-first-"))

        compose.onAllNodes(isFocused()).assertCountEquals(1)
    }

    @Test
    @OptIn(ExperimentalFoundationApi::class)
    fun crossShelfFocusDoesNotAddASecondHorizontalAlignmentAfterSettling() {
        val first = (0..4).map { media("vertical-first", it) }
        val second = (0..4).map { media("vertical-second", it) }
        val showDetails = mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalBringIntoViewSpec provides TvBrowseBringIntoViewSpec,
                ) {
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            carousel("vertical-first", first, showFocusedDetails = showDetails.value)
                            carousel("vertical-second", second, showFocusedDetails = showDetails.value)
                        }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(500L)
        compose.onNodeWithTag(cardTag("vertical-first", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.mainClock.advanceTimeBy(500L)

        val root = compose.onRoot()
        repeat(2) {
            root.performKeyPress(
                nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.ACTION_DOWN),
            )
            root.performKeyPress(
                nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.ACTION_UP),
            )
            compose.mainClock.advanceTimeByFrame()
        }
        compose.mainClock.advanceTimeBy(500L)
        compose.onNodeWithTag(cardTag("vertical-first", 2)).assertIsFocused()

        val nearest = nearestVisibleCardTags(cardTag("vertical-first", 2), "vertical-second", 0..4)
        root.performKeyPress(
            nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_DOWN, NativeKeyEvent.ACTION_DOWN),
        )
        root.performKeyPress(
            nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_DOWN, NativeKeyEvent.ACTION_UP),
        )
        compose.mainClock.advanceTimeByFrame()
        val focusedTag = compose.focusedTag()
        assertTrue("Down must select a nearest visible card", focusedTag in nearest)
        val target = compose.onNodeWithTag(focusedTag).assertIsFocused()

        // The native bring-into-view spring may outlast the short details dwell. Finish that
        // first alignment, then reveal the details explicitly so a second alignment cannot
        // hide inside the first animation or depend on the presentation delay constant.
        compose.mainClock.advanceTimeBy(640L)
        val entryLeft = target.fetchSemanticsNode().boundsInRoot.left

        compose.runOnIdle { showDetails.value = true }
        compose.mainClock.advanceTimeBy(500L)
        val settledLeft = target.assertIsFocused().fetchSemanticsNode().boundsInRoot.left

        assertTrue(
            "Cross-shelf focus moved sideways from $entryLeft to $settledLeft after settling",
            abs(settledLeft - entryLeft) <= 4f,
        )
        compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onAllNodes(isFocused()).assertCountEquals(1)
    }

    @Test
    fun rapidRepeatedRightSettlesOnOneStableFocusTarget() {
        val entries = (0..6).map { media("rapid", it) }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(420.dp)) {
                        carousel("rapid", entries)
                    }
                }
            }
        }
        compose.onNodeWithTag(cardTag("rapid", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }

        val root = compose.onRoot()
        repeat(5) {
            root.performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.ACTION_DOWN))
            root.performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.ACTION_UP))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(cardTag("rapid", 5)).assertIsFocused()
        compose.onAllNodes(isFocused()).assertCountEquals(1)
    }

    @Test
    fun rapidDirectionReversalRestoresTheWideSelectedCardAndPortraitNeighbor() {
        val entries = (0..3).map { media("reverse", it) }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(420.dp)) { carousel("reverse", entries) }
                }
            }
        }
        val first = compose.onNodeWithTag(cardTag("reverse", 0))
        first.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitForSettledCard(cardTag("reverse", 0))
        val original = first.fetchSemanticsNode().boundsInRoot
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(cardTag("reverse", 1)).assertIsFocused()
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.waitForSettledCard(cardTag("reverse", 0))
        val restored = first.assertIsFocused().fetchSemanticsNode().boundsInRoot
        val neighbor = compose.onNodeWithTag(cardTag("reverse", 1)).fetchSemanticsNode().boundsInRoot
        assertSameBounds(original, restored)
        assertEquals(16f / 9f, restored.width / restored.height, .02f)
        assertEquals(2f / 3f, neighbor.width / neighbor.height, .02f)
        assertTrue(neighbor.left > restored.right)
        compose.onAllNodes(isFocused()).assertCountEquals(1)
    }

    @Test
    fun rapidFocusChangesStartOnlyTheSettledItemsRichPreview() {
        val entries = (0..3).map { media("settled-preview", it) }
        val reportedFocus = Collections.synchronizedList(mutableListOf<String>())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(420.dp)) {
                        TvFocusCarousel(
                            shelfKey = "settled-preview",
                            title = "Settled preview",
                            items = entries,
                            itemKey = MediaEntry::id,
                            mediaEntry = { it },
                            displayTitle = MediaEntry::name,
                            metadata = { "Series" },
                            supportingText = { null },
                            onFocusedItemChange = { item, focused ->
                                if (focused) reportedFocus += item.id
                            },
                            onClick = {},
                            itemTestTag = { item ->
                                cardTag("settled-preview", item.channelNumber ?: 0)
                            },
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag(cardTag("settled-preview", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.mainClock.advanceTimeBy(500L)
        reportedFocus.clear()

        val root = compose.onRoot()
        root.performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.ACTION_DOWN))
        root.performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.ACTION_UP))
        compose.mainClock.advanceTimeBy(48L)
        root.performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.ACTION_DOWN))
        root.performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.ACTION_UP))
        compose.mainClock.advanceTimeBy(48L)
        root.performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_LEFT, NativeKeyEvent.ACTION_DOWN))
        root.performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_LEFT, NativeKeyEvent.ACTION_UP))
        compose.mainClock.advanceTimeBy(TV_FOCUS_CAROUSEL_DOMINANT_DWELL_MILLIS + 64L)

        assertEquals(listOf(entries[1].id), reportedFocus.toList())
        compose.onNodeWithTag(cardTag("settled-preview", 1)).assertIsFocused()
    }

    @Test
    fun focusedVisualFillsOnlyTheCurrentlyDominantCard() {
        val entries = (0..2).map { media("preview", it) }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(420.dp)) {
                        TvFocusCarousel(
                            shelfKey = "preview",
                            title = "Preview",
                            items = entries,
                            itemKey = MediaEntry::id,
                            mediaEntry = { it },
                            displayTitle = MediaEntry::name,
                            metadata = { "Series" },
                            supportingText = { null },
                            focusedVisual = { item ->
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .testTag("preview-slot-${item.id}"),
                                )
                            },
                            onClick = {},
                            itemTestTag = { item -> cardTag("preview", item.channelNumber ?: 0) },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(cardTag("preview", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitForSettledCard(cardTag("preview", 0))
        val firstCard = compose.onNodeWithTag(cardTag("preview", 0)).fetchSemanticsNode().boundsInRoot
        val firstPreview = compose.onNodeWithTag("preview-slot-${entries[0].id}", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        // Canvas emphasis leaves descendant semantics in the stable layout coordinates.
        val firstVisualBounds = firstCard
        val firstMetadata = compose.onNodeWithTag(
            TvFocusCarouselTestTags.DominantMetadata,
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot
        assertSameBounds(firstPreview, firstVisualBounds)
        assertTrue(firstMetadata.top >= firstVisualBounds.bottom)
        assertEquals(firstVisualBounds.left, firstMetadata.left, 2f)
        val focusedArtworkExists = compose.onAllNodesWithTag(
            TvFocusCarouselTestTags.FeaturedArtwork,
            useUnmergedTree = true,
        ).fetchSemanticsNodes().any { node ->
            runCatching { assertSameBounds(node.boundsInRoot, firstVisualBounds) }.isSuccess
        }
        assertTrue(focusedArtworkExists)
        val trailingCard = compose.onNodeWithTag(cardTag("preview", 1)).fetchSemanticsNode().boundsInRoot
        val trailingArtworkExists = compose.onAllNodesWithTag(
            TvFocusCarouselTestTags.PosterArtwork,
            useUnmergedTree = true,
        ).fetchSemanticsNodes().any { node ->
            runCatching { assertSameBounds(node.boundsInRoot, trailingCard) }.isSuccess
        }
        assertTrue(trailingArtworkExists)
        compose.onAllNodesWithTag("preview-slot-${entries[0].id}", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithTag("preview-slot-${entries[1].id}", useUnmergedTree = true).assertCountEquals(0)

        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitForSettledCard(cardTag("preview", 1))
        compose.onNodeWithTag(cardTag("preview", 1)).assertIsFocused()
        compose.onAllNodesWithTag("preview-slot-${entries[0].id}", useUnmergedTree = true).assertCountEquals(0)
        val secondCard = compose.onNodeWithTag(cardTag("preview", 1)).fetchSemanticsNode().boundsInRoot
        val secondPreview = compose.onNodeWithTag("preview-slot-${entries[1].id}", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val secondMetadata = compose.onNodeWithTag(
            TvFocusCarouselTestTags.DominantMetadata,
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot
        val secondVisualBounds = secondCard
        assertSameBounds(secondPreview, secondVisualBounds)
        assertTrue(secondMetadata.top >= secondVisualBounds.bottom)
        assertEquals(secondVisualBounds.left, secondMetadata.left, 2f)
        compose.onAllNodes(isFocused()).assertCountEquals(1)
    }

    @Test
    fun rtlSelectedDetailsStayBelowTheCardAndAlignToItsLeadingEdge() {
        val entry = media("rtl", 0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                ) {
                    Box(Modifier.width(960.dp).height(420.dp)) {
                        carousel("rtl", listOf(entry, media("rtl", 1), media("rtl", 2)))
                    }
                }
            }
        }
        val card = compose.onNodeWithTag(cardTag("rtl", 0))
        card.performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitForSettledCard(cardTag("rtl", 0))
        val cardBounds = card.fetchSemanticsNode().boundsInRoot
        val metadataBounds = compose.onNodeWithTag(
            TvFocusCarouselTestTags.DominantMetadata,
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot
        val cardVisualBounds = cardBounds.focusedVisualBounds()

        assertTrue(metadataBounds.top >= cardVisualBounds.bottom)
        assertEquals(cardVisualBounds.right, metadataBounds.right, 2f)
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.waitForSettledCard(cardTag("rtl", 1))
        val next = compose.onNodeWithTag(cardTag("rtl", 1)).assertIsFocused().fetchSemanticsNode().boundsInRoot
        assertEquals(cardBounds.right, next.right, 2f)
        assertEquals(cardBounds.width, next.width, 2f)
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(cardTag("rtl", 0)).assertIsFocused()
    }

    @Test
    fun resetTokenReturnsADeepRetainedShelfToItsLeadingItems() {
        val entries = (0..8).map { media("reset", it) }
        var resetToken by mutableStateOf("all")
        val visibleIndexes = AtomicReference<List<Int>>(emptyList())
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(420.dp)) {
                        TvFocusCarousel(
                            shelfKey = "reset",
                            title = "Reset",
                            items = entries,
                            itemKey = MediaEntry::id,
                            mediaEntry = { it },
                            displayTitle = MediaEntry::name,
                            metadata = { "Series" },
                            supportingText = { null },
                            resetKey = resetToken,
                            onVisibleItemsChange = { visible ->
                                visibleIndexes.set(visible.mapNotNull(MediaEntry::channelNumber))
                            },
                            onClick = {},
                            itemTestTag = { item -> cardTag("reset", item.channelNumber ?: 0) },
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag(cardTag("reset", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        repeat(5) { compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose) }
        compose.onNodeWithTag(cardTag("reset", 5)).assertIsFocused()
        compose.waitUntil(timeoutMillis = 5_000) { 0 !in visibleIndexes.get() }

        compose.runOnIdle { resetToken = "movie" }
        compose.waitUntil(timeoutMillis = 5_000) { 0 in visibleIndexes.get() }
        compose.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                compose.onNodeWithTag(cardTag("reset", 0)).assertIsDisplayed()
            }.isSuccess
        }
    }

    @Test
    fun firstAndFinalCardsStayAtContentEdgesAndBackRestoresTheSelectedCard() =
        assertEdgeAlignedCarouselAndBackRestore(fontScale = 1f)

    @Test
    fun largeTextCardsKeepTheContentEdgesAndBackRestoresTheSelectedCard() =
        assertEdgeAlignedCarouselAndBackRestore(fontScale = 1.75f)

    private fun assertEdgeAlignedCarouselAndBackRestore(fontScale: Float) {
        val remote = DeviceRemote.create()
        val entries = (0..6).map { media("center", it) }
        val routeKey = "center-route"
        val shelf = TvBrowseShelf(
            key = tvBrowseShelfKey(routeKey, "center"),
            title = "Centered shelf",
            items = entries.map { entry ->
                TvBrowseItem(
                    key = entry.id,
                    entry = entry,
                    displayTitle = entry.name,
                    metadata = "Series",
                    testTag = cardTag("center", entry.channelNumber ?: 0),
                )
            },
        )
        var openedId: String? = null
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val journey = remember { BrowseJourneyState() }
                val stateHolder = rememberSaveableStateHolder()
                var showingDetails by remember { mutableStateOf(false) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(density = 1f, fontScale = fontScale),
                    LocalBrowseJourneyState provides journey,
                ) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(420.dp).testTag("center-viewport")) {
                        if (!showingDetails) {
                            stateHolder.SaveableStateProvider(routeKey) {
                                CompositionLocalProvider(LocalBrowseJourneyRouteKey provides routeKey) {
                                    TvBrowseRenderer(
                                        routeKey = routeKey,
                                        resetKey = routeKey,
                                        shelves = listOf(shelf),
                                        previewCoordinator = null,
                                        onItemClick = {
                                            openedId = it.entry.id
                                            showingDetails = true
                                        },
                                    )
                                }
                            }
                        } else {
                            BackHandler {
                                journey.requestFocusRestore(routeKey)
                                showingDetails = false
                            }
                            val detailsFocus = remember { FocusRequester() }
                            Box(
                                Modifier.fillMaxSize().focusRequester(detailsFocus)
                                    .focusable().testTag("center-details"),
                            )
                            LaunchedEffect(Unit) { detailsFocus.requestFocus() }
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag(cardTag("center", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitForSettledCard(cardTag("center", 0))
        val viewport = compose.onNodeWithTag("center-viewport").fetchSemanticsNode().boundsInRoot
        val firstBounds = compose.onNodeWithTag(cardTag("center", 0)).fetchSemanticsNode().boundsInRoot
        fun assertPlaced(index: Int) {
            compose.waitForIdle()
            val bounds = compose.onNodeWithTag(cardTag("center", index))
                .assertIsDisplayed().assertIsFocused().fetchSemanticsNode().boundsInRoot
            val edgePadding = tvFocusCarouselGeometry(960.dp, fontScale).horizontalPadding.value
            val horizontalDistance = abs(bounds.left - viewport.left - edgePadding)
            assertTrue("Card $index must stay at the leading feature position: $bounds in $viewport",
                horizontalDistance <= 2f)
            assertTrue("Focus must retain card width", abs(bounds.width - firstBounds.width) <= 1f)
            assertTrue("Focus must retain card height", abs(bounds.height - firstBounds.height) <= 1f)
            assertInside(bounds.focusedVisualBounds(), viewport)
            compose.onAllNodes(isFocused()).assertCountEquals(1)
        }
        assertPlaced(0)
        (1..entries.lastIndex).forEach { index ->
            compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            assertPlaced(index)
        }
        // The trailing content edge must not introduce a phantom focus target.
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        assertPlaced(entries.lastIndex)
        repeat(3) { compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose) }
        assertPlaced(3)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag("center-details").assertIsDisplayed().assertIsFocused()
        assertEquals(entries[3].id, openedId)
        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)
        compose.waitUntilFocused(cardTag("center", 3))
        compose.waitForSettledCard(cardTag("center", 3))
        assertPlaced(3)
    }

    @Test
    fun twoItemShelfVisitsBothRealItemsWithoutCreatingFakeTiles() {
        val entries = (0..1).map { media("pair", it) }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(density = 1f, fontScale = 1f),
                ) {
                    Box(Modifier.width(960.dp).height(420.dp).testTag("pair-viewport")) {
                        carousel("pair", entries)
                    }
                }
            }
        }
        compose.onNodeWithTag(cardTag("pair", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitForSettledCard(cardTag("pair", 1))

        compose.onNodeWithTag(cardTag("pair", 1)).assertIsDisplayed().assertIsFocused()
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(cardTag("pair", 1)).assertIsFocused()
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag(cardTag("pair", 0)).assertIsDisplayed().assertIsFocused()
        compose.onAllNodes(isFocused()).assertCountEquals(1)
    }

    @Test
    fun oneItemShelfFocusScaleStaysInsideTheViewportSafeInset() {
        val entry = media("single", 0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(density = 1f, fontScale = 1f),
                ) {
                    Box(Modifier.width(960.dp).height(420.dp).testTag("single-viewport")) {
                        carousel("single", listOf(entry))
                    }
                }
            }
        }
        val interaction = compose.onNodeWithTag(cardTag("single", 0))
        interaction.performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        val bounds = interaction.assertIsFocused().fetchSemanticsNode().boundsInRoot
        val scaledHalfWidth = bounds.width * TV_FOCUS_CAROUSEL_FOCUS_SCALE / 2f
        val scaledHalfHeight = bounds.height * TV_FOCUS_CAROUSEL_FOCUS_SCALE / 2f

        val viewport = compose.onNodeWithTag("single-viewport").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(bounds.left - viewport.left - tvFocusCarouselGeometry(960.dp).horizontalPadding.value) <= 2f)
        assertTrue(bounds.center.x - scaledHalfWidth >= viewport.left)
        assertTrue(bounds.center.x + scaledHalfWidth <= viewport.right)
        assertTrue(bounds.center.y - scaledHalfHeight >= viewport.top)
        assertTrue(bounds.center.y + scaledHalfHeight <= viewport.bottom)
    }

    @Test
    fun largeTextShelfTitleAndDominantContentStayInsideDerivedBounds() {
        val shelfActions = AtomicInteger()
        val entry = media("large", 0).copy(
            name = "A deliberately long two-line series title",
            durationMs = 100_000L,
            resumePositionMs = 40_000L,
        )
        val density = Density(density = 1f, fontScale = 1.75f)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides density,
                ) {
                    Box(Modifier.width(960.dp).height(420.dp)) {
                        TvFocusCarousel(
                            shelfKey = "large-text",
                            title = "Large text shelf",
                            items = listOf(entry, media("large", 1), media("large", 2)),
                            itemKey = MediaEntry::id,
                            mediaEntry = { it },
                            displayTitle = MediaEntry::name,
                            metadata = { "Two seasons available now" },
                            supportingText = { "Resume · 40% watched" },
                            progressTestTag = { "large-progress-${it.id}" },
                            shelfActionLabel = "View all",
                            onShelfAction = { shelfActions.incrementAndGet() },
                            onClick = {},
                            itemTestTag = { item -> cardTag("large", item.channelNumber ?: 0) },
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag(cardTag("large", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitForSettledCard(cardTag("large", 0))

        val titleRowBounds = compose.onNodeWithTag(TvFocusCarouselTestTags.titleRow("large-text"))
            .fetchSemanticsNode()
            .boundsInRoot
        val shelfTitleBounds = compose.onNodeWithTag(TvFocusCarouselTestTags.title("large-text"))
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val shelfActionBounds = compose.onNodeWithTag(TvFocusCarouselTestTags.action("large-text"))
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val cardBounds = compose.onNodeWithTag(cardTag("large", 0))
            .assertIsFocused()
            .fetchSemanticsNode()
            .boundsInRoot
        val itemTitleBounds = compose.onNodeWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val supportBounds = compose.onNodeWithText("Two seasons available now · Resume · 40% watched", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("large-progress-${entry.id}", useUnmergedTree = true).assertIsDisplayed()

        assertInside(shelfTitleBounds, titleRowBounds)
        assertInside(shelfActionBounds, titleRowBounds)
        val cardVisualBounds = cardBounds.focusedVisualBounds()
        val descriptionBounds = compose.onNodeWithTag(TvFocusCarouselTestTags.DominantMetadata, useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertTrue(descriptionBounds.top >= cardVisualBounds.bottom)
        assertInside(itemTitleBounds, descriptionBounds)
        assertInside(supportBounds, descriptionBounds)
        assertTrue(supportBounds.top >= itemTitleBounds.bottom)
        assertTrue(cardBounds.height >= with(density) { 150.dp.toPx() })
        compose.onNodeWithTag(TvFocusCarouselTestTags.action("large-text")).performClick()
        assertEquals(1, shelfActions.get())
    }

    @Test
    fun largeTextLibraryChromeKeepsCategoriesAndControlsInsideOneCompactRow() {
        val density = Density(density = 1f, fontScale = 1.75f)
        val category = Category(
            providerId = 1,
            remoteId = "drama",
            name = "Drama",
            type = ContentType.SERIES,
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides density,
                ) {
                    Box(Modifier.width(960.dp).height(160.dp)) {
                        TvLibraryBrowseChrome(
                            type = ContentType.SERIES,
                            itemCount = 42,
                            loading = false,
                            hasMore = false,
                            sortMode = SortMode.PROVIDER_ORDER,
                            categories = listOf(category),
                            selectedCategoryRemoteId = null,
                            selectedCategoryProviderId = null,
                            onSortChange = {},
                            onSelectCategory = {},
                        )
                    }
                }
            }
        }

        val chromeBounds = compose.onNodeWithTag(TvLibraryBrowseTestTags.Chrome)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        compose.onNodeWithTag(TvLibraryBrowseTestTags.ChromeStatus).assertDoesNotExist()
        val categoryBounds = compose.onNodeWithTag(LibraryCategoryRowTestTags.All)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val sortBounds = compose.onNodeWithTag(SortSelectorTestTags.Row)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

        assertInside(categoryBounds, chromeBounds)
        assertInside(sortBounds, chromeBounds)
        compose.onAllNodesWithTag(SearchTestTags.LibraryQuery).assertCountEquals(0)
        assertTrue(chromeBounds.height >= with(density) { 88.dp.toPx() })
    }

    @Test
    fun libraryChromeCategoryArrivalDoesNotMoveTheContentBelowIt() {
        var categories by mutableStateOf(emptyList<Category>())
        val category = Category(
            providerId = 1,
            remoteId = "drama",
            name = "Drama",
            type = ContentType.SERIES,
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Column(Modifier.width(960.dp).height(180.dp)) {
                        TvLibraryBrowseChrome(
                            type = ContentType.SERIES,
                            itemCount = 42,
                            loading = false,
                            hasMore = false,
                            sortMode = SortMode.PROVIDER_ORDER,
                            categories = categories,
                            selectedCategoryRemoteId = null,
                            selectedCategoryProviderId = null,
                            onSortChange = {},
                            onSelectCategory = {},
                        )
                        Box(Modifier.fillMaxSize().testTag("library-first-content"))
                    }
                }
            }
        }

        val chromeBefore = compose.onNodeWithTag(TvLibraryBrowseTestTags.Chrome)
            .fetchSemanticsNode()
            .boundsInRoot
        val contentBefore = compose.onNodeWithTag("library-first-content")
            .fetchSemanticsNode()
            .boundsInRoot

        compose.runOnIdle { categories = listOf(category) }
        compose.waitForIdle()

        val chromeAfter = compose.onNodeWithTag(TvLibraryBrowseTestTags.Chrome)
            .fetchSemanticsNode()
            .boundsInRoot
        val contentAfter = compose.onNodeWithTag("library-first-content")
            .fetchSemanticsNode()
            .boundsInRoot
        val categoryBounds = compose.onNodeWithTag(LibraryCategoryRowTestTags.All)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

        assertSameBounds(chromeBefore, chromeAfter, tolerance = 1f)
        assertSameBounds(contentBefore, contentAfter, tolerance = 1f)
        assertInside(categoryBounds, chromeAfter)
        compose.onAllNodesWithTag(SearchTestTags.LibraryQuery).assertCountEquals(0)
    }

    @Test
    fun libraryNavigationDownTargetsItsFirstControlAndUpReturnsToTheActiveTab() {
        var contentFocusSignal by mutableIntStateOf(0)
        val navigationFocusRequester = FocusRequester()
        val category = Category(
            providerId = 1,
            remoteId = "drama",
            name = "Drama",
            type = ContentType.SERIES,
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides contentFocusSignal,
                    LocalTelevisionNavigationFocusRequester provides navigationFocusRequester,
                ) {
                    LaunchedEffect(Unit) { navigationFocusRequester.requestFocus() }
                    Column(Modifier.width(960.dp).height(180.dp)) {
                        Box(
                            Modifier
                                .width(120.dp)
                                .height(48.dp)
                                .focusRequester(navigationFocusRequester)
                                .focusable()
                                .testTag("active-series-tab"),
                        )
                        TvLibraryBrowseChrome(
                            type = ContentType.SERIES,
                            itemCount = 42,
                            loading = false,
                            hasMore = false,
                            sortMode = SortMode.PROVIDER_ORDER,
                            categories = listOf(category),
                            selectedCategoryRemoteId = null,
                            selectedCategoryProviderId = null,
                            onSortChange = {},
                            onSelectCategory = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag("active-series-tab").assertIsFocused()
        compose.runOnIdle { contentFocusSignal++ }
        compose.waitUntilFocused(LibraryCategoryRowTestTags.All)
        compose.onNodeWithTag(LibraryCategoryRowTestTags.All).assertIsFocused()

        compose.onNodeWithTag(LibraryCategoryRowTestTags.All)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag("active-series-tab").assertIsFocused()
    }

    @Test
    fun libraryNavigationDownSurvivesCategoriesArrivingWithTheFocusSignal() {
        var contentFocusSignal by mutableIntStateOf(0)
        var categories by mutableStateOf(emptyList<Category>())
        val navigationFocusRequester = FocusRequester()
        val category = Category(
            providerId = 1,
            remoteId = "drama",
            name = "Drama",
            type = ContentType.SERIES,
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides contentFocusSignal,
                    LocalTelevisionNavigationFocusRequester provides navigationFocusRequester,
                ) {
                    LaunchedEffect(Unit) { navigationFocusRequester.requestFocus() }
                    Column(Modifier.width(960.dp).height(180.dp)) {
                        Box(
                            Modifier
                                .width(120.dp)
                                .height(48.dp)
                                .focusRequester(navigationFocusRequester)
                                .focusable()
                                .testTag("dynamic-series-tab"),
                        )
                        TvLibraryBrowseChrome(
                            type = ContentType.SERIES,
                            itemCount = 42,
                            loading = true,
                            hasMore = false,
                            sortMode = SortMode.PROVIDER_ORDER,
                            categories = categories,
                            selectedCategoryRemoteId = null,
                            selectedCategoryProviderId = null,
                            onSortChange = {},
                            onSelectCategory = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag("dynamic-series-tab").assertIsFocused()
        compose.runOnIdle {
            contentFocusSignal++
            categories = listOf(category)
        }
        compose.waitUntilFocused(LibraryCategoryRowTestTags.All)
        compose.onNodeWithTag(LibraryCategoryRowTestTags.All).assertIsFocused()
    }

    @Test
    fun browseHeaderDownTargetsTheFirstRankedCardInsteadOfTheNearestCard() {
        val entries = (0..2).map { media("ranked", it) }
        val shelf = TvBrowseShelf(
            key = tvBrowseShelfKey("ranked-route", "results"),
            title = "Results",
            items = entries.map { entry ->
                TvBrowseItem(
                    key = tvBrowseItemKey("ranked-route", "results", entry.id),
                    entry = entry,
                    displayTitle = entry.name,
                    metadata = "Movie",
                    testTag = cardTag("ranked", entry.channelNumber ?: 0),
                )
            },
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        TvBrowseRenderer(
                            routeKey = "ranked-route",
                            resetKey = "ranked-route",
                            shelves = listOf(shelf),
                            previewCoordinator = null,
                            header = { _, firstCardFocusRequester ->
                                Box(
                                    Modifier
                                        .width(700.dp)
                                        .height(72.dp)
                                        .returnFocusToTelevisionNavigation(firstCardFocusRequester)
                                        .focusable()
                                        .testTag("ranked-header"),
                                )
                            },
                            onItemClick = {},
                            cardOwnsContentFocus = false,
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag("ranked-header")
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.onNodeWithTag("ranked-header").assertIsFocused()
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(cardTag("ranked", 0))
        compose.onNodeWithTag(cardTag("ranked", 0)).assertIsFocused()
    }

    @Test
    fun sharedRendererRemembersEachRowsSelectionAcrossVerticalNavigation() {
        val firstEntries = (0..7).map { media("shared-first", it) }
        val secondEntries = (0..3).map { media("shared-second", it) }
        fun shelf(source: String, entries: List<MediaEntry>) = TvBrowseShelf(
            key = tvBrowseShelfKey("shared-route", source),
            title = source,
            items = entries.map { entry ->
                TvBrowseItem(
                    key = tvBrowseItemKey("shared-route", source, entry.id),
                    entry = entry,
                    displayTitle = entry.name,
                    metadata = "Series",
                    testTag = cardTag(source, entry.channelNumber ?: 0),
                )
            },
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(density = 1f, fontScale = 1f),
                ) {
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        TvBrowseRenderer(
                            routeKey = "shared-route",
                            resetKey = "shared-route",
                            shelves = listOf(
                                shelf("shared-first", firstEntries),
                                shelf("shared-second", secondEntries),
                            ),
                            previewCoordinator = null,
                            header = { item, _ ->
                                TvBrowseChrome(item, "Browse", "12 items")
                            },
                            onItemClick = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(cardTag("shared-first", 0))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        repeat(7) {
            compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        }
        compose.waitUntil(timeoutMillis = 3_000L) {
            compose.onAllNodesWithTag(TvFocusCarouselTestTags.DominantTitle, useUnmergedTree = true)
                .fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.Text)
                ?.joinToString { it.text } == "shared-first 7"
        }
        compose.onNodeWithTag(cardTag("shared-first", 7)).assertIsFocused()
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(cardTag("shared-second", 0))
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(cardTag("shared-second", 1)).assertIsFocused()
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.waitUntilFocused(cardTag("shared-first", 7))
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(cardTag("shared-second", 1))
    }

    @Test
    fun repeatedUpTraversesBrowseShelvesBeforeReachingNavigation() {
        val navigationFocusRequester = FocusRequester()
        fun shelf(source: String) = TvBrowseShelf(
            key = tvBrowseShelfKey("held-up-route", source),
            title = source,
            items = listOf(media(source, 0)).map { entry ->
                TvBrowseItem(
                    key = tvBrowseItemKey("held-up-route", source, entry.id),
                    entry = entry,
                    displayTitle = entry.name,
                    metadata = "Series",
                    testTag = cardTag(source, 0),
                )
            },
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalTelevisionNavigationFocusRequester provides navigationFocusRequester,
                    LocalDensity provides Density(density = 1f, fontScale = 1f),
                ) {
                    Column(Modifier.width(960.dp).height(540.dp)) {
                        Box(
                            Modifier
                                .width(120.dp)
                                .height(48.dp)
                                .focusRequester(navigationFocusRequester)
                                .focusable()
                                .testTag("held-up-navigation"),
                        )
                        Box(Modifier.width(960.dp).height(492.dp)) {
                            TvBrowseRenderer(
                                routeKey = "held-up-route",
                                resetKey = "held-up-route",
                                shelves = (1..5).map { index -> shelf("held-up-$index") },
                                previewCoordinator = null,
                                onItemClick = {},
                            )
                        }
                    }
                }
            }
        }

        compose.onNodeWithTag(TvBrowseRendererTestTags.List).performScrollToIndex(4)
        val focusedCard = compose.onNodeWithTag(cardTag("held-up-5", 0))
        focusedCard
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
            .assertIsFocused()

        (0..3).forEach { repeatCount ->
            compose.onRoot().performKeyPress(
                KeyEvent(
                    NativeKeyEvent(
                        0L,
                        0L,
                        NativeKeyEvent.ACTION_DOWN,
                        NativeKeyEvent.KEYCODE_DPAD_UP,
                        repeatCount,
                    ),
                ),
            )
            compose.waitUntilFocused(cardTag("held-up-${4 - repeatCount}", 0))
            compose.onNodeWithTag(cardTag("held-up-${4 - repeatCount}", 0)).assertIsFocused()
            compose.onNodeWithTag("held-up-navigation").assertIsNotFocused()
        }

        compose.onRoot().performKeyPress(
            KeyEvent(
                NativeKeyEvent(
                    0L,
                    0L,
                    NativeKeyEvent.ACTION_DOWN,
                    NativeKeyEvent.KEYCODE_DPAD_UP,
                    4,
                ),
            ),
        )

        compose.waitUntilFocused("held-up-navigation")
        compose.onNodeWithTag("held-up-navigation").assertIsFocused()
        compose.onAllNodes(isFocused()).assertCountEquals(1)
    }

    @Test
    fun sharedRendererContentSignalFocusesItsExactFirstCardRequester() {
        val focusSignal = mutableIntStateOf(0)
        val entry = media("content-signal", 0)
        val shelf = TvBrowseShelf(
            key = tvBrowseShelfKey("content-signal-route", "first"),
            title = "First shelf",
            items = listOf(
                TvBrowseItem(
                    key = tvBrowseItemKey("content-signal-route", "first", entry.id),
                    entry = entry,
                    displayTitle = entry.name,
                    metadata = "Series",
                    testTag = cardTag("content-signal", 0),
                ),
            ),
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides focusSignal.intValue,
                ) {
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        TvBrowseRenderer(
                            routeKey = "content-signal-route",
                            resetKey = "content-signal-route",
                            shelves = listOf(shelf),
                            previewCoordinator = null,
                            onItemClick = {},
                        )
                    }
                }
            }
        }

        compose.runOnIdle { focusSignal.intValue++ }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(isFocused()).fetchSemanticsNodes().singleOrNull()
                ?.config?.getOrNull(SemanticsProperties.TestTag) == cardTag("content-signal", 0)
        }

        compose.onNodeWithTag(cardTag("content-signal", 0)).assertIsFocused()
        compose.onAllNodes(isFocused()).assertCountEquals(1)
    }

    @Test
    fun sharedChromeRefreshStatusNeverMovesShelvesAndKeepsRetryFocusable() {
        val retries = AtomicInteger()
        val entries = (0..2).map { media("status", it) }
        val sourceShelfKey = "status-shelf"
        val shelf = TvBrowseShelf(
            key = tvBrowseShelfKey("status-route", sourceShelfKey),
            title = "Status shelf",
            items = entries.map { entry ->
                TvBrowseItem(
                    key = tvBrowseItemKey("status-route", sourceShelfKey, entry.id),
                    entry = entry,
                    displayTitle = entry.name,
                    metadata = "Series",
                    testTag = cardTag("status", entry.channelNumber ?: 0),
                )
            },
        )
        var status by mutableStateOf<TvBrowseStatus?>(null)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(density = 1f, fontScale = 1f),
                ) {
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        TvBrowseRenderer(
                            routeKey = "status-route",
                            resetKey = "status-route",
                            shelves = listOf(shelf),
                            previewCoordinator = null,
                            header = { item, _ ->
                                TvBrowseChrome(
                                    item = item,
                                    emptyTitle = "Browse",
                                    emptySubtitle = "3 items",
                                    status = status,
                                )
                            },
                            onItemClick = {},
                        )
                    }
                }
            }
        }

        val card = compose.onNodeWithTag(cardTag("status", 0))
        card.performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        card.assertIsFocused()
        val settledBounds = card.fetchSemanticsNode().boundsInRoot

        compose.runOnIdle {
            status = TvBrowseStatus(TvBrowseStatusKind.LOADING, "Refreshing…")
        }
        compose.waitForIdle()
        compose.onNodeWithTag(RefreshStatusTestTags.Loading).assertIsDisplayed()
        card.assertIsFocused()
        assertSameBounds(settledBounds, card.fetchSemanticsNode().boundsInRoot, tolerance = 1f)

        compose.runOnIdle {
            status = TvBrowseStatus(
                TvBrowseStatusKind.ERROR,
                "Provider timed out",
                onRetry = { retries.incrementAndGet() },
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag(RefreshStatusTestTags.Error).assertIsDisplayed()
        compose.onNodeWithText("Provider timed out").assertIsDisplayed()
        card.assertIsFocused()
        assertSameBounds(settledBounds, card.fetchSemanticsNode().boundsInRoot, tolerance = 1f)

        compose.onNodeWithTag(RefreshStatusTestTags.Retry)
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
            .assertIsFocused()
            .performClick()
        assertEquals(1, retries.get())
    }

    @Test
    fun liveLibraryChromeKeepsMultiviewAsAnAdapterControl() {
        val opens = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(140.dp)) {
                        TvLibraryBrowseChrome(
                            type = ContentType.LIVE,
                            itemCount = 12,
                            loading = false,
                            hasMore = false,
                            sortMode = SortMode.PROVIDER_ORDER,
                            categories = emptyList(),
                            selectedCategoryRemoteId = null,
                            selectedCategoryProviderId = null,
                            onSortChange = {},
                            onSelectCategory = {},
                            onOpenMultiView = { opens.incrementAndGet() },
                        )
                    }
                }
            }
        }

        // Multiview is a rarely used action, so it lives behind the single More button.
        compose.onNodeWithText("Multiview").assertDoesNotExist()
        compose.onNodeWithTag(TvLibraryBrowseTestTags.More).assertIsDisplayed().performClick()
        compose.onNodeWithTag(TvLibraryBrowseTestTags.Multiview).assertIsDisplayed().performClick()
        assertEquals(1, opens.get())
    }

    @Test
    fun liveLibraryCategorySelectorAppearsOnlyWhenCategoriesExistWithoutAddingARow() {
        var categories by mutableStateOf(emptyList<Category>())
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Column(Modifier.width(960.dp).height(220.dp)) {
                        TvLibraryBrowseChrome(
                            type = ContentType.LIVE,
                            itemCount = 24,
                            loading = false,
                            hasMore = false,
                            sortMode = SortMode.PROVIDER_ORDER,
                            categories = categories,
                            selectedCategoryRemoteId = null,
                            selectedCategoryProviderId = null,
                            onSortChange = {},
                            onSelectCategory = {},
                        )
                        Box(Modifier.fillMaxSize().testTag("live-first-content"))
                    }
                }
            }
        }

        // No categories: nothing to choose, and channels start right under the controls.
        compose.onNodeWithTag(TvLibraryBrowseTestTags.CategorySelector).assertDoesNotExist()
        val chromeBefore = compose.onNodeWithTag(TvLibraryBrowseTestTags.Chrome)
            .fetchSemanticsNode().boundsInRoot
        val contentBefore = compose.onNodeWithTag("live-first-content")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(abs(contentBefore.top - chromeBefore.bottom) <= 1f)
        compose.runOnIdle {
            categories = listOf(
                Category(providerId = 1, remoteId = "news", name = "News", type = ContentType.LIVE),
                Category(providerId = 1, remoteId = "sports", name = "Sports", type = ContentType.LIVE),
            )
        }
        compose.waitForIdle()

        val chrome = compose.onNodeWithTag(TvLibraryBrowseTestTags.Chrome)
            .fetchSemanticsNode().boundsInRoot
        val selector = compose.onNodeWithTag(TvLibraryBrowseTestTags.CategorySelector)
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val contentAfter = compose.onNodeWithTag("live-first-content")
            .fetchSemanticsNode().boundsInRoot

        // The selector shares the single control row: categories add no second header row.
        assertInside(selector, chrome)
        compose.onNodeWithTag(LibraryCategoryRowTestTags.Row).assertDoesNotExist()
        assertTrue(abs(chrome.height - chromeBefore.height) <= 1f)
        assertTrue(abs(contentAfter.top - chrome.bottom) <= 1f)
    }

    @androidx.compose.runtime.Composable
    private fun carousel(key: String, entries: List<MediaEntry>, showFocusedDetails: Boolean = true) {
        TvFocusCarousel(
            shelfKey = key,
            title = key.replaceFirstChar(Char::uppercase),
            items = entries,
            itemKey = MediaEntry::id,
            mediaEntry = { it },
            displayTitle = MediaEntry::name,
            metadata = { "Series" },
            supportingText = { null },
            showFocusedDetails = showFocusedDetails,
            onClick = {},
            itemTestTag = { entry -> cardTag(key, entry.channelNumber ?: 0) },
        )
    }

    private fun media(shelf: String, index: Int) = MediaEntry(
        id = "$shelf:$index",
        providerId = 1,
        remoteId = "$shelf-$index",
        type = ContentType.SERIES,
        name = "$shelf $index",
        channelNumber = index,
    )

    private fun cardTag(shelf: String, index: Int) = "carousel-$shelf-$index"

    private fun nearestVisibleCardTags(fromTag: String, targetShelf: String, indexes: IntRange): Set<String> {
        val sourceCenter = compose.onNodeWithTag(fromTag).fetchSemanticsNode().boundsInRoot.center.x
        val distances = indexes.mapNotNull { index ->
            val tag = cardTag(targetShelf, index)
            runCatching {
                val bounds = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                tag to abs(bounds.center.x - sourceCenter)
            }.getOrNull()
        }
        val nearest = distances.minOf { it.second }
        return distances.filter { it.second <= nearest + 2f }.map { it.first }.toSet()
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.focusedTag(): String =
        onAllNodes(isFocused()).fetchSemanticsNodes().single()
            .config.getOrNull(SemanticsProperties.TestTag)
            .orEmpty()

    private fun androidx.compose.ui.geometry.Rect.focusedVisualBounds(): androidx.compose.ui.geometry.Rect {
        val halfWidth = width * TV_FOCUS_CAROUSEL_FOCUS_SCALE / 2f
        val halfHeight = height * TV_FOCUS_CAROUSEL_FOCUS_SCALE / 2f
        return androidx.compose.ui.geometry.Rect(
            left = center.x - halfWidth,
            top = center.y - halfHeight,
            right = center.x + halfWidth,
            bottom = center.y + halfHeight,
        )
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.waitForSettledCard(focusedTag: String) {
        mainClock.advanceTimeBy(TV_FOCUS_CAROUSEL_DOMINANT_DWELL_MILLIS + 64L)
        waitUntil(timeoutMillis = 5_000L) {
            val focusedBounds = onNodeWithTag(focusedTag).fetchSemanticsNode().boundsInRoot
            onAllNodesWithTag(
                TvFocusCarouselTestTags.DominantMetadata,
                useUnmergedTree = true,
            ).fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.center?.let { center ->
                center.y >= focusedBounds.bottom
            } == true
        }
        waitForIdle()
    }

    private fun assertInside(
        inner: androidx.compose.ui.geometry.Rect,
        outer: androidx.compose.ui.geometry.Rect,
    ) {
        assertTrue("Expected $inner inside $outer (left)", inner.left >= outer.left)
        assertTrue("Expected $inner inside $outer (top)", inner.top >= outer.top)
        assertTrue("Expected $inner inside $outer (right)", inner.right <= outer.right)
        assertTrue("Expected $inner inside $outer (bottom)", inner.bottom <= outer.bottom)
    }

    private fun assertSameBounds(
        first: androidx.compose.ui.geometry.Rect,
        second: androidx.compose.ui.geometry.Rect,
        tolerance: Float = 2f,
    ) {
        assertTrue("Expected $first to match $second (left)", abs(first.left - second.left) <= tolerance)
        assertTrue("Expected $first to match $second (top)", abs(first.top - second.top) <= tolerance)
        assertTrue("Expected $first to match $second (right)", abs(first.right - second.right) <= tolerance)
        assertTrue("Expected $first to match $second (bottom)", abs(first.bottom - second.bottom) <= tolerance)
    }
}
