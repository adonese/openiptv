package dev.mohamed.openiptv.ui

import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.test.platform.app.InstrumentationRegistry
import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SeriesVersionsUiTest {
    @get:Rule val compose = createComposeRule()

    private val show = MediaEntry("series:lost", 1L, "lost", ContentType.SERIES, name = "Lost",
        plot = "A group of survivors find themselves on an unfamiliar island.")
    private val versions = listOf(
        show.copy(id = "series:lost:north", providerId = 2L, remoteId = "lost-north", name = "AR-SUBS - Lost",
            metadata = declaredMediaTechnicalMetadata(width = 1280, height = 720, source = "CATALOG_SERIES")),
        show.copy(id = "series:lost:south", providerId = 3L, remoteId = "lost-south", name = "FHD - Lost"),
    )
    private val labels = mapOf(1L to "Current library", 2L to "North library", 3L to "South library")
    private val pilot = episode(1)
    private val secondSeasonEpisode = episode(2)
    private val series = SeriesDetails(show, mapOf(1 to listOf(pilot), 2 to listOf(secondSeasonEpisode)))

    @Test
    fun tvVersionsOpenInASidePanelFromTheActionsAndBackReturnsToTheAction() {
        val opened = AtomicReference<MediaEntry>()
        compose.setContent { Fixture(AppDeviceClass.Television) {
            Content(series = SeriesDetails(show, mapOf(1 to listOf(pilot))), onOpen = opened::set)
        } }
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        // Nothing follows the episodes; other versions sit in More, beside Favorite.
        compose.onAllNodesWithTag(SeriesVersionsTestTags.Title).assertCountEquals(0)
        compose.onAllNodesWithTag(DetailsTestTags.OtherVersionsAction).assertCountEquals(0)
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(DetailsTestTags.FavoriteAction)
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(DetailsTestTags.SeriesMoreAction)
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        // The menu opens on its first entry, the other versions.
        compose.waitUntilFocused(DetailsTestTags.OtherVersionsAction)
        compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction).assert(hasContentDescription("Other versions, 2"))
        compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntilFocused(SeriesVersionsTestTags.row(versions.first().id))
        compose.onNodeWithTag(SeriesVersionsTestTags.Panel).assertIsDisplayed()
        compose.onNodeWithTag(SeriesVersionsTestTags.Title).assertIsDisplayed()
        captureUiUxScreen("series-versions-tv")
        // Back closes the panel and returns to More, which opened it.
        compose.onNodeWithTag(SeriesVersionsTestTags.row(versions.first().id))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_BACK, compose)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(SeriesVersionsTestTags.Panel).fetchSemanticsNodes().isEmpty()
        }
        compose.waitUntilFocused(DetailsTestTags.SeriesMoreAction)
        openOtherVersions()
        compose.waitUntilFocused(SeriesVersionsTestTags.row(versions.first().id))
        compose.onNodeWithTag(SeriesVersionsTestTags.row(versions.first().id))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(SeriesVersionsTestTags.row(versions.last().id))
        compose.onNodeWithTag(SeriesVersionsTestTags.row(versions.last().id))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.waitUntilFocused(SeriesVersionsTestTags.row(versions.first().id))
        compose.onNodeWithTag(SeriesVersionsTestTags.row(versions.first().id))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(versions.first().id, opened.get()?.id)
    }

    @Test
    fun delayedVersionsKeepTheSelectedSeasonAndEpisodeFocus() {
        val arrivingVersions = mutableStateOf(emptyList<MediaEntry>())
        val loading = mutableStateOf(true)
        compose.setContent { Fixture(AppDeviceClass.Television) {
            Content(versions = arrivingVersions.value, loading = loading.value)
        } }
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onAllNodesWithTag(DetailsTestTags.OtherVersionsAction).assertCountEquals(0)
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).performClick().assertIsSelected()
        compose.onNode(episodeMatcher(secondSeasonEpisode))
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(episodeMatcher(secondSeasonEpisode))
        compose.runOnIdle {
            arrivingVersions.value = versions
            loading.value = false
        }
        compose.onNode(episodeMatcher(secondSeasonEpisode)).assertIsFocused()
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).assertIsSelected()
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(2))
        compose.onRoot().pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(episodeMatcher(secondSeasonEpisode))
        // The arrived versions are offered in More.
        compose.onNodeWithTag(DetailsTestTags.SeriesMoreAction)
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntilFocused(DetailsTestTags.OtherVersionsAction)
        compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction).assertIsDisplayed()
    }

    @Test
    fun cachedVersionRefreshStatusKeepsTheFocusedRowPositionAndRemoteClick() {
        val loading = mutableStateOf(true)
        val error = mutableStateOf<String?>(null)
        val opened = AtomicReference<MediaEntry>()
        // A real compatible trailing offer keeps the original offset feasible when status goes.
        val stable = show.copy(id = "series:lost:stable", providerId = 4L, remoteId = "lost-stable")
        val cachedVersions = versions + stable
        compose.setContent { Fixture(AppDeviceClass.Television) {
            Content(versions = cachedVersions, loading = loading.value, error = error.value, onOpen = opened::set,
                providerLabels = labels + (stable.providerId to "Stable library"))
        } }
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        openOtherVersions()
        val target = SeriesVersionsTestTags.row(versions.first().id)
        compose.waitUntilFocused(target)
        compose.onNodeWithTag(SeriesVersionsTestTags.Loading).assertIsDisplayed()
        val before = compose.onNodeWithTag(target).fetchSemanticsNode().boundsInRoot
        observeCachedVersionStatus("beforeRefresh", target, before.toString())
        compose.runOnIdle { loading.value = false }
        compose.onNodeWithTag(target).assertIsDisplayed().assertIsFocused()
        val completed = compose.onNodeWithTag(target).fetchSemanticsNode().boundsInRoot
        observeCachedVersionStatus("afterRefresh", target, completed.toString())
        assertEquals("Finishing refresh keeps the cached offer position", before.top, completed.top, 2f)
        assertEquals(before.left, completed.left, 2f)
        compose.runOnIdle { error.value = "The catalog could not be reached." }
        compose.onNodeWithTag(target).assertIsDisplayed().assertIsFocused()
        val failed = compose.onNodeWithTag(target).fetchSemanticsNode().boundsInRoot
        observeCachedVersionStatus("afterError", target, failed.toString())
        assertEquals("Refresh error stays after the focused cached offer", before.top, failed.top, 2f)
        assertEquals(before.left, failed.left, 2f)
        compose.onNodeWithTag(SeriesVersionsTestTags.Error).assertIsDisplayed()
        compose.onNodeWithTag(target).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(versions.first().id, opened.get()?.id)
    }

    /** Other versions live in the series More menu: open it, then choose them. */
    private fun openOtherVersions() {
        compose.onNodeWithTag(DetailsTestTags.SeriesMoreAction)
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(DetailsTestTags.OtherVersionsAction).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction)
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(DetailsTestTags.OtherVersionsAction)
        compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
    }

    private fun observeCachedVersionStatus(phase: String, target: String, recordedRow: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cfg = context.resources.configuration
        Log.i("CachedVersionStatusGeometry", "$phase recordedRowPx=$recordedRow " +
            "orientation=${cfg.orientation} screenDp=${cfg.screenWidthDp}x${cfg.screenHeightDp} " +
            "density=${context.resources.displayMetrics.density} fontScale=${cfg.fontScale}")
        listOf(SeriesVersionsTestTags.Panel, target).forEach { tag ->
            val interaction = compose.onNodeWithTag(tag)
            val node = interaction.fetchSemanticsNode()
            val range = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
            Log.i("CachedVersionStatusGeometry", "$phase tag=$tag clippedPx=${node.boundsInRoot} " +
                "unclippedDp=${interaction.getUnclippedBoundsInRoot()} " +
                "layoutPx=${node.layoutInfo.width}x${node.layoutInfo.height} " +
                "focused=${node.config.getOrNull(SemanticsProperties.Focused)} " +
                "semanticScrollValue=${range?.value?.invoke()} semanticScrollMax=${range?.maxValue?.invoke()}")
        }
        listOf(SeriesVersionsTestTags.Loading, SeriesVersionsTestTags.Error).forEach { tag ->
            val nodes = compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
            Log.i("CachedVersionStatusGeometry", "$phase tag=$tag count=${nodes.size}")
            nodes.take(1).forEach { node ->
                Log.i("CachedVersionStatusGeometry", "$phase tag=$tag clippedPx=${node.boundsInRoot} " +
                    "layoutPx=${node.layoutInfo.width}x${node.layoutInfo.height}")
            }
        }
    }

    @Test
    fun openingAnotherVersionAndBackRestoresItsExactRowAndSeasonAfterReload() {
        val journey = BrowseJourneyState()
        val sourceVersions = mutableStateOf(versions)
        val sourceLoading = mutableStateOf(false)
        val current = mutableStateOf(show)
        val sourceKey = "details:${show.id}"
        compose.setContent { Fixture(AppDeviceClass.Television) {
            val stateHolder = rememberSaveableStateHolder()
            val entry = current.value
            val routeKey = "details:${entry.id}"
            BackHandler(enabled = entry.id != show.id) {
                journey.requestFocusRestore(sourceKey)
                current.value = show
            }
            CompositionLocalProvider(LocalBrowseJourneyState provides journey, LocalBrowseJourneyRouteKey provides routeKey) {
                stateHolder.SaveableStateProvider(routeKey) {
                    Content(entry = entry,
                        series = if (entry.id == show.id) series else SeriesDetails(entry, mapOf(1 to listOf(pilot))),
                        versions = if (entry.id == show.id) sourceVersions.value else emptyList(),
                        loading = entry.id == show.id && sourceLoading.value,
                        onOpen = { version ->
                            journey.requestFocusRestore(routeKey)
                            current.value = version
                        })
                }
            }
        } }
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).performClick()
        openOtherVersions()
        val target = SeriesVersionsTestTags.row(versions.last().id)
        compose.waitUntilFocused(SeriesVersionsTestTags.row(versions.first().id))
        // The panel is its own window: send the key to its focused row.
        compose.onNodeWithTag(SeriesVersionsTestTags.row(versions.first().id))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(target)
        compose.onNodeWithTag(target).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.runOnIdle { assertEquals(versions.last().id, current.value.id) }
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.runOnIdle {
            sourceVersions.value = emptyList()
            sourceLoading.value = true
        }
        compose.dispatchAndroidBack()
        compose.runOnIdle {
            assertEquals(show.id, current.value.id)
            assertEquals(seriesVersionFocusKey(versions.last().id), journey.pendingFocusRestore(sourceKey))
            sourceVersions.value = versions
            sourceLoading.value = false
        }
        // The panel returns with the exact row, over the season the viewer had chosen.
        compose.waitUntilFocused(target)
        compose.onNodeWithTag(target).assertIsDisplayed().assertIsFocused()
        captureUiUxScreen("series-versions-after-back-tv")
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).assertIsSelected()
    }

    @Test
    fun phoneVersionsUseCompactRowsWithHonestQualityAndSubtitleEvidence() {
        val opened = AtomicReference<MediaEntry>()
        compose.setContent { Fixture(AppDeviceClass.Phone) { Content(onOpen = opened::set) } }
        val firstTag = SeriesVersionsTestTags.row(versions.first().id)
        compose.onNodeWithTag(DetailsTestTags.ContentList).performScrollToNode(hasTestTag(firstTag))
        compose.onNodeWithTag(firstTag).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(hasText("North library") and hasAnyAncestor(hasTestTag(firstTag)), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        layouts.single().assertCompleteTextFits("North library")
        compose.onNode(hasText("HD · 1280 × 720") and hasAnyAncestor(hasTestTag(firstTag)), useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNode(hasText("Provider reported") and hasAnyAncestor(hasTestTag(firstTag)), useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNode(hasText("AR · Likely burned-in subtitles") and hasAnyAncestor(hasTestTag(firstTag)), useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithTag(firstTag).performClick()
        assertEquals(versions.first().id, opened.get()?.id)
        captureUiUxScreen("series-versions-phone")
        val secondTag = SeriesVersionsTestTags.row(versions.last().id)
        compose.onNodeWithTag(DetailsTestTags.ContentList).performScrollToNode(hasTestTag(secondTag))
        compose.onAllNodes(hasText("Not reported") and hasAnyAncestor(hasTestTag(secondTag)), useUnmergedTree = true)
            .assertCountEquals(0)
        compose.onAllNodes(hasText(VERSION_NO_FACTS_LABEL) and hasAnyAncestor(hasTestTag(secondTag)), useUnmergedTree = true)
            .assertCountEquals(1)
    }

    @Test
    fun failedVersionRefreshKeepsEpisodesAndCachedVersionsUsable() {
        val plays = AtomicInteger()
        val retries = AtomicInteger()
        val opened = AtomicReference<MediaEntry>()
        compose.setContent { Fixture(AppDeviceClass.Phone) {
            Content(error = "The catalog could not be reached.", onPlayEpisode = { plays.incrementAndGet() },
                onRetry = { retries.incrementAndGet() }, onOpen = opened::set)
        } }
        compose.onNode(episodeMatcher(pilot)).performScrollTo().performClick()
        assertEquals(1, plays.get())
        compose.onNodeWithTag(DetailsTestTags.ContentList).performScrollToNode(hasTestTag(SeriesVersionsTestTags.Retry))
        compose.onNodeWithTag(SeriesVersionsTestTags.Retry).assertIsDisplayed().performClick()
        assertEquals(1, retries.get())
        val target = SeriesVersionsTestTags.row(versions.first().id)
        compose.onNodeWithTag(DetailsTestTags.ContentList).performScrollToNode(hasTestTag(target))
        compose.onNodeWithTag(target).performClick()
        assertEquals(versions.first().id, opened.get()?.id)
    }

    @Test
    fun emptyVersionsAreExplainedAndTheSectionIsOnlyForSeries() {
        val entry = mutableStateOf(show)
        compose.setContent { Fixture(AppDeviceClass.Phone) { Content(entry = entry.value, series = null, versions = emptyList()) } }
        compose.onNodeWithTag(DetailsTestTags.ContentList).performScrollToNode(hasTestTag(SeriesVersionsTestTags.Empty))
        compose.onNodeWithTag(SeriesVersionsTestTags.Empty).assertIsDisplayed()
        compose.runOnIdle { entry.value = show.copy(id = "movie:lost", type = ContentType.MOVIE) }
        compose.onAllNodesWithTag(SeriesVersionsTestTags.Title).assertCountEquals(0)
        compose.onAllNodesWithTag(SeriesVersionsTestTags.Empty).assertCountEquals(0)
    }

    @Composable
    private fun Fixture(deviceClass: AppDeviceClass, content: @Composable () -> Unit) {
        OpenIptvTheme(darkTheme = true, dynamic = false) {
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(LocalAppDeviceClass provides deviceClass) {
                KeepScreenOnForTest()
                Surface(Modifier.width(if (deviceClass.isTelevision) 960.dp else 360.dp)
                    .height(if (deviceClass.isTelevision) 540.dp else 800.dp), color = MaterialTheme.colorScheme.background) {
                    content()
                }
            }
        }
    }

    @Composable
    private fun Content(
        entry: MediaEntry = show,
        series: SeriesDetails? = this.series,
        versions: List<MediaEntry> = this.versions,
        loading: Boolean = false,
        error: String? = null,
        onOpen: (MediaEntry) -> Unit = {},
        onRetry: () -> Unit = {},
        onPlayEpisode: (Episode) -> Unit = {},
        providerLabels: Map<Long, String> = labels,
    ) = DetailsContent(
        entry = entry, programs = emptyList(), series = series,
        onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
        onPlayEpisode = onPlayEpisode, onPlayProgram = {}, onRecordProgram = {}, onOpenDetails = {},
        requestInitialActionFocus = true, seriesVersions = versions, seriesVersionsLoading = loading,
        seriesVersionsError = error, seriesVersionProviderLabels = providerLabels,
        onOpenSeriesVersion = onOpen, onRetrySeriesVersions = onRetry,
    )

    private fun episode(season: Int) = Episode("episode:lost:$season:1", 1L, show.remoteId, season, 1,
        "Season $season opener", "https://example.invalid/lost-$season.mp4")

    private fun episodeMatcher(episode: Episode): SemanticsMatcher = hasTestTag(DetailsTestTags.EpisodeRow) and hasText(episode.rowTitle())
}
