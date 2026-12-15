package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import android.util.Log
import android.content.res.Configuration
import android.os.SystemClock
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.UiDevice
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaTechnicalScope
import dev.mohamed.openiptv.domain.MediaWatchHistory
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchEditionsUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun televisionShowsWatchedResumedAndUnplayedVersionsWithoutSharingTheirHistory() {
        val entries = (0 until 3).map(::edition)
        val resumed = watchHistory(entries[2]).getValue(entries[2].id)
        val watched = watchHistory(entries[1], episodeNumber = 3).getValue(entries[1].id).let { history ->
            history.copy(
                completed = true,
                positionMs = history.durationMs,
                playedAt = 500L,
            )
        }
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(density = 1.5f, fontScale = 1f),
                ) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(1280.dp).height(720.dp), color = MaterialTheme.colorScheme.background) {
                        SearchEditionsContent(
                            entries = entries,
                            providerLabels = providerLabels(entries),
                            watchHistory = mapOf(entries[1].id to watched, entries[2].id to resumed),
                            onEntryClick = {},
                            onBack = {},
                        )
                    }
                }
            }
        }

        // Focus opens on the copy watched last.
        val resumedTag = SearchEditionsTestTags.edition(entries[2].id)
        compose.waitUntilFocused(resumedTag)
        compose.onNodeWithTag(resumedTag)
            .assert(hasText("Resume S2 E4 · 36 min left"))
            .assert(hasText("Latest progress"))
        compose.onNodeWithTag(SearchEditionsTestTags.historyProgress(entries[2].id), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(resumedTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        val watchedTag = SearchEditionsTestTags.edition(entries[1].id)
        compose.waitUntilFocused(watchedTag)
        compose.onNodeWithTag(watchedTag).assert(hasText("Watched S2 E3"))
        compose.onAllNodesWithTag(SearchEditionsTestTags.historyProgress(entries[1].id), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag(SearchEditionsTestTags.latestHistory(entries[1].id), useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag(watchedTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.waitUntilFocused(SearchEditionsTestTags.edition(entries.first().id))
        compose.onAllNodesWithTag(SearchEditionsTestTags.history(entries.first().id), useUnmergedTree = true).assertCountEquals(0)
        entries.forEach { compose.onNodeWithTag(SearchEditionsTestTags.edition(it.id)).assertIsDisplayed() }
        capture("tv-history-comparison")
    }

    @Test
    fun televisionCanCompareAndSelectAnEditionBeyondTheFirstScreenWithTheRemote() {
        val entries = (0 until 12).map(::edition)
        var selected: MediaEntry? = null
        var backCount = 0
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(960.dp).height(540.dp), color = MaterialTheme.colorScheme.background) {
                        SearchEditionsContent(
                            entries = entries,
                            providerLabels = providerLabels(entries),
                            watchHistory = watchHistory(entries[1]),
                            onEntryClick = { selected = it },
                            onBack = { backCount++ },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SearchEditionsTestTags.Screen).assertIsDisplayed()
        // Focus opens on the copy watched last; Up reaches the first.
        val watchedTag = SearchEditionsTestTags.edition(entries[1].id)
        compose.waitUntilFocused(watchedTag)
        compose.onNodeWithTag(watchedTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        val firstTag = SearchEditionsTestTags.edition(entries.first().id)
        compose.waitUntilFocused(firstTag)
        compose.onNodeWithTag(firstTag)
            .assert(hasText("Cinema", substring = true))
            .assert(hasText("Up to 4K UHD", substring = true))
            .assert(hasText("Likely burned-in subtitles", substring = true))
        compose.onAllNodesWithTag(SearchEditionsTestTags.history(entries.first().id), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag(SearchEditionsTestTags.latestHistory(entries.first().id), useUnmergedTree = true).assertCountEquals(0)
        capture("tv")
        compose.onNodeWithTag(firstTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.waitUntilFocused(SearchEditionsTestTags.Back)
        compose.onNodeWithTag(SearchEditionsTestTags.Back)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(firstTag)

        entries.drop(1).forEachIndexed { index, entry ->
            compose.onNodeWithTag(SearchEditionsTestTags.edition(entries[index].id))
                .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
            compose.waitUntilFocused(SearchEditionsTestTags.edition(entry.id))
            if (index == 0) {
                compose.onNodeWithTag(SearchEditionsTestTags.edition(entry.id))
                    .assert(hasText("Resume S2 E4", substring = true))
                    .assert(hasText("Latest progress"))
                capture("tv-progress")
            }
        }
        val lastTag = SearchEditionsTestTags.edition(entries.last().id)
        compose.onNodeWithTag(lastTag).assertIsDisplayed().assertIsFocused()
        assertNull(selected)
        capture("scroll")
        compose.onNodeWithTag(lastTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.runOnIdle { assertEquals(entries.last(), selected) }

        compose.onNodeWithTag(SearchEditionsTestTags.Back).performClick()
        compose.runOnIdle { assertEquals(1, backCount) }
    }

    @Test
    fun televisionEnlargedTextKeepsSubtitleQualificationsVisibleWhileScrolling() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val rotateHost = instrumentation.targetContext.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        val mounted = mutableStateOf(true)
        var contentMounted = false
        try {
            prepareLandscapeHost(device)
            val entries = (0 until 4).map(::edition)
            compose.setContent {
                if (mounted.value) OpenIptvTheme(darkTheme = true, dynamic = false) {
                    val input = LocalInputModeManager.current
                    LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                    CompositionLocalProvider(
                        LocalAppDeviceClass provides AppDeviceClass.Television,
                        LocalDensity provides Density(density = 2f, fontScale = 1.5f),
                    ) {
                        KeepScreenOnForTest()
                        Surface(Modifier.width(960.dp).height(540.dp), color = MaterialTheme.colorScheme.background) {
                            SearchEditionsContent(
                                entries = entries,
                                providerLabels = providerLabels(entries),
                                watchHistory = watchHistory(entries[1]),
                                onEntryClick = {},
                                onBack = {},
                            )
                        }
                    }
                }
            }

            contentMounted = true
            val screen = compose.onNodeWithTag(SearchEditionsTestTags.Screen).getUnclippedBoundsInRoot()
            assertEquals("The TV fixture must render its intended 960dp width", 960f, (screen.right - screen.left).value, 1f)
            // Focus opens on the copy watched last.
            val secondTag = SearchEditionsTestTags.edition(entries[1].id)
            compose.waitUntilFocused(secondTag)
            try {
                compose.onNodeWithTag(secondTag)
                    .assertIsDisplayed()
                    .assert(hasText("Selectable subtitles observed in an episode", substring = true))
                    .assert(hasText("EN/AR", substring = true))
                val viewport = compose.onNodeWithTag(SearchEditionsTestTags.List).fetchSemanticsNode().boundsInRoot
                val row = compose.onNodeWithTag(secondTag).fetchSemanticsNode().boundsInRoot
                assertTrue("Selected version is clipped above the list: $row in $viewport", row.top >= viewport.top - 1f)
                assertTrue("Selected version is clipped below the list: $row in $viewport", row.bottom <= viewport.bottom + 1f)
                val fullViewport = compose.onNodeWithTag(SearchEditionsTestTags.List).getUnclippedBoundsInRoot()
                val fullRow = compose.onNodeWithTag(secondTag).getUnclippedBoundsInRoot()
                assertTrue("Selected version is clipped above the list: $fullRow in $fullViewport",
                    fullRow.top.value >= fullViewport.top.value - 1f)
                assertTrue("Selected version is clipped below the list: $fullRow in $fullViewport",
                    fullRow.bottom.value <= fullViewport.bottom.value + 1f)
                assertFullTextVisible(
                    compose.onNodeWithTag(SearchEditionsTestTags.history(entries[1].id), useUnmergedTree = true),
                    "TV progress",
                )
            } catch (failure: AssertionError) {
                runCatching { enlargedEditionFailureDiagnostic(entries[1].id) }.onFailure {
                    Log.i("EditionFixtureBounds", "diagnostic unavailable:" + it.javaClass.simpleName)
                }
                throw failure
            }
            capture("tv-large-text")
        } finally {
            // Dispose this composition before rotation can recreate its fixed test Activity.
            try {
                if (contentMounted) {
                    compose.runOnUiThread { mounted.value = false }
                    compose.waitForIdle()
                }
            } finally {
                if (rotateHost) {
                    device.setOrientationNatural()
                    device.waitForIdle()
                    device.unfreezeRotation()
                }
            }
        }
    }

    @Test
    fun phoneAtTwoHundredPercentFontScaleKeepsTheProviderVersionSelectable() {
        val entries = listOf(edition(0), edition(1))
        var selected: MediaEntry? = null
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Phone,
                    LocalDensity provides Density(density = 1f, fontScale = 2f),
                ) {
                    Surface(Modifier.width(360.dp).height(720.dp), color = MaterialTheme.colorScheme.background) {
                        SearchEditionsContent(
                            entries = entries,
                            providerLabels = providerLabels(entries),
                            watchHistory = watchHistory(entries[1]),
                            onEntryClick = { selected = it },
                            onBack = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SearchEditionsTestTags.List).performScrollToIndex(0)
        compose.onNodeWithTag(SearchEditionsTestTags.Screen).assertIsDisplayed()
        val ordinal = compose.onNode(
            hasText("01") and hasAnyAncestor(hasTestTag(SearchEditionsTestTags.edition(entries.first().id))),
            useUnmergedTree = true,
        )
        ordinal.assertIsDisplayed()
        val ordinalLayouts = mutableListOf<TextLayoutResult>()
        ordinal.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(ordinalLayouts) }
        val ordinalLayout = ordinalLayouts.single()
        val ordinalBounds = ordinal.fetchSemanticsNode().boundsInRoot
        assertEquals("A two-digit version number must stay on one line", 1, ordinalLayout.lineCount)
        assertTrue("The version number must not be ellipsized", !ordinalLayout.isLineEllipsized(0))
        assertEquals("Both digits of the version number must be visible", 2, ordinalLayout.getLineEnd(0, visibleEnd = true))
        assertTrue(
            "The version badge clips a digit horizontally: $ordinalBounds",
            ordinalBounds.width + 1f >= ordinalLayout.getLineRight(0) - ordinalLayout.getLineLeft(0),
        )
        assertTrue(
            "The version badge clips a digit vertically: $ordinalBounds",
            ordinalBounds.height + 1f >= ordinalLayout.getLineBottom(0) - ordinalLayout.getLineTop(0),
        )
        capture("phone")
        val secondTag = SearchEditionsTestTags.edition(entries[1].id)
        compose.onNodeWithTag(SearchEditionsTestTags.List).performScrollToIndex(1)
        val latest = compose.onNodeWithTag(SearchEditionsTestTags.latestHistory(entries[1].id), useUnmergedTree = true)
        latest.performScrollTo().assertIsDisplayed()
        assertFullTextVisible(latest, "Most recently watched provider")
        val progress = compose.onNodeWithTag(SearchEditionsTestTags.history(entries[1].id), useUnmergedTree = true)
        progress.performScrollTo().assertIsDisplayed().assert(hasText("Resume S2 E4", substring = true))
        assertFullTextVisible(progress, "Phone progress")
        capture("phone-progress")
        compose.onNodeWithTag(secondTag).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(entries[1], selected) }
        val bounds = compose.onNodeWithTag(secondTag).fetchSemanticsNode().boundsInRoot
        assertTrue("Version row exceeds the compact viewport: $bounds", bounds.width <= 360f)
        assertTrue("Version row is too small to select by touch: $bounds", bounds.height >= 48f)
    }

    @Test
    fun landscapePhoneAtTwoHundredPercentFontScaleCanReadEverySourceFact() {
        val entries = listOf(edition(0), edition(1))
        var selected: MediaEntry? = null
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Phone,
                    LocalDensity provides Density(density = 1f, fontScale = 2f),
                ) {
                    Surface(Modifier.width(720.dp).height(360.dp), color = MaterialTheme.colorScheme.background) {
                        SearchEditionsContent(
                            entries = entries,
                            providerLabels = providerLabels(entries),
                            watchHistory = watchHistory(entries[1]),
                            onEntryClick = { selected = it },
                            onBack = {},
                        )
                    }
                }
            }
        }

        val viewport = compose.onNodeWithTag(SearchEditionsTestTags.List).fetchSemanticsNode().boundsInRoot
        assertTrue("The landscape header leaves no usable comparison area: $viewport", viewport.height >= 120f)
        val selectedTag = SearchEditionsTestTags.edition(entries[1].id)
        compose.onNodeWithTag(SearchEditionsTestTags.List).performScrollToNode(hasTestTag(selectedTag))
        listOf(
            "Atlas Streams",
            "EN - The Sopranos (1999)",
            "Up to Full HD · 1920 × 1080 · 23.98 fps",
            "Selectable subtitles observed in an episode · EN/AR",
            "Latest progress",
            "Resume S2 E4 · 36 min left",
        ).forEach { fact ->
            val node = compose.onNode(hasText(fact) and hasAnyAncestor(hasTestTag(selectedTag)), useUnmergedTree = true)
            node.performScrollTo().assertIsDisplayed()
            if (fact == "Atlas Streams") capture("phone-landscape")
            assertFullTextVisible(node, fact)
            if (fact.startsWith("Selectable subtitles")) capture("phone-landscape")
            if (fact.startsWith("Resume")) capture("phone-landscape-progress")
        }
        compose.onNodeWithTag(selectedTag).performClick()
        compose.runOnIdle { assertEquals(entries[1], selected) }
    }

    private fun prepareLandscapeHost(device: UiDevice) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // A natural TV host is already landscape. Rotate a phone before mounting content.
        if (instrumentation.targetContext.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) {
            device.setOrientationLeft()
            device.waitForIdle()
        }
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            var resumedLandscape = false
            instrumentation.runOnMainSync {
                resumedLandscape = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).any { activity ->
                        !activity.isFinishing && !activity.isDestroyed &&
                            activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                    }
            }
            if (resumedLandscape) return
            SystemClock.sleep(20L)
        }
        throw AssertionError("The comparison fixture host must be resumed in landscape before content is mounted")
    }

    /** Observe the failed original placement without scrolling or requesting focus. */
    private fun enlargedEditionFailureDiagnostic(mediaId: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val configuration = instrumentation.targetContext.resources.configuration
        val metrics = instrumentation.targetContext.resources.displayMetrics
        Log.i("EditionFixtureBounds", "devicePx=" + device.displayWidth + "x" + device.displayHeight +
            ", rotation=" + device.displayRotation + ", orientation=" + configuration.orientation +
            ", screenDp=" + configuration.screenWidthDp + "x" + configuration.screenHeightDp +
            ", density=" + metrics.density + ", fontScale=" + configuration.fontScale)
        fun inspect(label: String, interactions: SemanticsNodeInteractionCollection, limit: Int = 2) {
            runCatching {
                val nodes = interactions.fetchSemanticsNodes()
                Log.i("EditionFixtureBounds", label + " count=" + nodes.size)
                nodes.take(limit).forEachIndexed { index, node ->
                    val unclipped = runCatching { interactions[index].getUnclippedBoundsInRoot().toString() }
                        .getOrElse { "unavailable:" + it.javaClass.simpleName }
                    val scroll = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                    Log.i("EditionFixtureBounds", label + "[" + index + "] id=" + node.id +
                        ", tag=" + node.config.getOrNull(SemanticsProperties.TestTag) +
                        ", layoutPx=" + node.layoutInfo.width + "x" + node.layoutInfo.height +
                        ", clippedRootPx=" + node.boundsInRoot + ", unclippedRootDp=" + unclipped +
                        ", focused=" + node.config.getOrNull(SemanticsProperties.Focused) +
                        ", scroll=" + scroll?.let { it.value().toString() + "/" + it.maxValue() })
                    if (label == "history") {
                        var parent = node.parent
                        repeat(6) {
                            val current = parent ?: return@repeat
                            Log.i("EditionFixtureBounds", "historyParent[" + it + "] id=" + current.id +
                                ", tag=" + current.config.getOrNull(SemanticsProperties.TestTag) +
                                ", layoutPx=" + current.layoutInfo.width + "x" + current.layoutInfo.height +
                                ", clippedRootPx=" + current.boundsInRoot)
                            parent = current.parent
                        }
                    }
                }
            }.onFailure { Log.i("EditionFixtureBounds", label + " unavailable:" + it.javaClass.simpleName) }
        }
        inspect("screen", compose.onAllNodesWithTag(SearchEditionsTestTags.Screen))
        inspect("list", compose.onAllNodesWithTag(SearchEditionsTestTags.List))
        inspect("edition", compose.onAllNodesWithTag(SearchEditionsTestTags.edition(mediaId)))
        inspect("history", compose.onAllNodesWithTag(SearchEditionsTestTags.history(mediaId), useUnmergedTree = true))
        inspect("latest", compose.onAllNodesWithTag(SearchEditionsTestTags.latestHistory(mediaId), useUnmergedTree = true))
        inspect("subtitles", compose.onAllNodes(
            hasText("Selectable subtitles observed in an episode", substring = true) and
                hasAnyAncestor(hasTestTag(SearchEditionsTestTags.edition(mediaId))), useUnmergedTree = true,
        ))
        inspect("focus", compose.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.Focused, true), useUnmergedTree = true,
        ), limit = 4)
    }

    private fun assertFullTextVisible(node: SemanticsNodeInteraction, description: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val diagnostics = buildString {
            append("fact=$description bounds=$bounds size=${layout.size} ")
            append("paragraph=${layout.multiParagraph.width}×${layout.multiParagraph.height} ")
            append("constraints=${layout.layoutInput.constraints} ")
            append("density=${layout.layoutInput.density.density} fontScale=${layout.layoutInput.density.fontScale} ")
            append("overflowWidth=${layout.didOverflowWidth} overflowHeight=${layout.didOverflowHeight} ")
            append("exceededMaxLines=${layout.multiParagraph.didExceedMaxLines} lines=${layout.lineCount} ")
            append("ellipsized=${(0 until layout.lineCount).any(layout::isLineEllipsized)} ")
            append("visibleEnd=${layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)}/${layout.layoutInput.text.length}")
        }
        // Plain String Text synthesizes its semantic paragraph using all available width,
        // even when its rendered node wraps its glyphs (168px of text in a 608px paragraph).
        // hasVisualOverflow therefore flags that empty paragraph space as clipped text.
        // Check real line extents and character coverage, retaining the viewport checks.
        assertTrue("The source fact exceeds its line limit: $diagnostics", !layout.multiParagraph.didExceedMaxLines)
        assertTrue("The source fact is ellipsized: $diagnostics", (0 until layout.lineCount).none(layout::isLineEllipsized))
        assertEquals(
            "The source fact omits characters: $diagnostics",
            layout.layoutInput.text.length,
            layout.getLineEnd(layout.lineCount - 1, visibleEnd = true),
        )
        val glyphWidth = (0 until layout.lineCount).maxOf { line -> layout.getLineRight(line) - layout.getLineLeft(line) }
        val glyphHeight = layout.getLineBottom(layout.lineCount - 1) - layout.getLineTop(0)
        assertTrue("The source fact is clipped horizontally: $diagnostics glyphWidth=$glyphWidth", bounds.width + 1f >= glyphWidth)
        assertTrue(
            "The source fact cannot be fully scrolled into view: $diagnostics glyphHeight=$glyphHeight",
            bounds.height + 1f >= maxOf(layout.size.height.toFloat(), glyphHeight),
        )
    }

    @Test
    fun aSingleSearchVersionStillOpensDirectly() {
        val entry = edition(0)
        var selected: MediaEntry? = null
        var openedEditions = false
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    SearchContent(
                        state = AppUiState(searchQuery = "Sopranos", searchResults = listOf(entry)),
                        onSearchQueryChange = {},
                        onEntryClick = { selected = it },
                        onOpenEditions = { openedEditions = true },
                    )
                }
            }
        }

        // Search prepares its card/action projection on Dispatchers.Default, outside
        // Compose's idle tracking. Wait for that rendered result before injecting input.
        compose.waitUntil(timeoutMillis = 10_000L) {
            compose.onAllNodesWithTag(TvDiscoveryTestTags.card(entry.id)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(TvDiscoveryTestTags.card(entry.id)).performClick()
        compose.runOnIdle {
            assertEquals(entry, selected)
            assertTrue(!openedEditions)
        }
        compose.onAllNodesWithTag(SearchEditionsTestTags.Screen).assertCountEquals(0)
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("editionsCapture") != "true") return
        // Semantics can settle before Android presents the frame carrying the new focus border.
        // Capture the Compose surface itself, after its focus/layout changes have drawn, rather
        // than sampling an earlier whole-window buffer through UiAutomation.takeScreenshot().
        repeat(2) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = compose.onNodeWithTag(SearchEditionsTestTags.Screen).captureToImage().asAndroidBitmap()
        val colors = buildSet {
            for (x in 1..16) for (y in 1..16) {
                add(bitmap.getPixel(x * (bitmap.width - 1) / 17, y * (bitmap.height - 1) / 17))
            }
        }
        assertTrue("The comparison screenshot captured a blank frame: $name", colors.size > 2)
        java.io.File(instrumentation.targetContext.filesDir, "search-editions-$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    private fun providerLabels(entries: List<MediaEntry>): Map<Long, String> = entries.associate { entry ->
        entry.providerId to when (entry.providerId) {
            1L -> "Cinema"
            2L -> "Atlas Streams"
            else -> "Provider ${entry.providerId}"
        }
    }

    private fun watchHistory(entry: MediaEntry, episodeNumber: Int = 4): Map<String, MediaWatchHistory> {
        val episode = Episode(
            id = "${entry.providerId}:episode:${entry.remoteId}-2-$episodeNumber",
            providerId = entry.providerId,
            seriesRemoteId = entry.remoteId,
            seasonNumber = 2,
            episodeNumber = episodeNumber,
            name = "Episode $episodeNumber",
            streamUrl = "",
        )
        return mapOf(entry.id to MediaWatchHistory(
            mediaId = episode.id,
            positionMs = 1_440_000L,
            durationMs = 3_600_000L,
            completed = false,
            playedAt = 1_000L,
            episode = episode,
        ))
    }

    private fun edition(index: Int): MediaEntry = MediaEntry(
        id = "${index + 1}:series:sopranos",
        providerId = index + 1L,
        remoteId = "sopranos-$index",
        type = ContentType.SERIES,
        name = if (index == 0) "AR-SUBS - The Sopranos (1999)" else "EN - The Sopranos (1999)",
        plot = "Tony Soprano balances family life with the demands of running a criminal organization in New Jersey.",
        year = 1999,
        genre = "Drama · Crime",
        metadata = when (index) {
            0 -> declaredMediaTechnicalMetadata(
                width = 3_840, height = 2_160, source = "XTREAM_SERIES_INFO",
                scope = MediaTechnicalScope.EPISODE_AGGREGATE,
            )
            1 -> declaredMediaTechnicalMetadata(
                width = 1_920, height = 1_080, frameRateFPS = 23.976, source = "XTREAM_SERIES_INFO",
                scope = MediaTechnicalScope.EPISODE_AGGREGATE,
            ) + mapOf(
                "subtitle:selectable" to "VERIFIED",
                "subtitle:languages" to "en|ar",
                "subtitle:verification_scope" to "OBSERVED_EPISODE",
            )
            else -> emptyMap()
        },
    )
}
