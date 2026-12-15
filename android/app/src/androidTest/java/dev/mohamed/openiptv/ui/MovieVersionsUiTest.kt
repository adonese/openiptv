package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_BURNED_IN
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_LANGUAGES
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MeasuredAudioTrack
import dev.mohamed.openiptv.domain.MeasuredSubtitleTrack
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 2026-11-06: some copies of a film carry subtitles burned into the picture (every GR, AL, IS and
 * AR-SUBS copy sampled). Movie Details › More › Other versions lists the other copies best first
 * and names burned-in text, and picking one opens that copy's Details.
 */
@RunWith(AndroidJUnit4::class)
class MovieVersionsUiTest {
    @get:Rule val compose = createComposeRule()

    private val movie = MediaEntry("movie:sil-gr", 1L, "sil-gr", ContentType.MOVIE, name = "GR - Son-In-Law (2026)",
        year = 2026, durationMs = 6_000_000L, resumePositionMs = 456_000L,
        plot = "A young man meets his girlfriend's family over one long weekend.",
        metadata = mapOf(MEDIA_SUBTITLE_BURNED_IN to "LIKELY", MEDIA_SUBTITLE_LANGUAGES to "el"))
    private val versions = listOf(
        movie.copy(id = "movie:sil-4k", remoteId = "sil-4k", name = "4K-NF - Son-in-Law (2026)",
            metadata = declaredMediaTechnicalMetadata(width = 3840, height = 2160, source = "XTREAM_VOD_INFO")),
        movie.copy(id = "movie:sil-nf", remoteId = "sil-nf", name = "NF - Son-in-Law (2026)",
            metadata = declaredMediaTechnicalMetadata(width = 1920, height = 1080, source = "XTREAM_VOD_INFO")),
        movie.copy(id = "movie:sil-al", remoteId = "sil-al", name = "AL - Son-In-Law (2026)",
            metadata = mapOf(MEDIA_SUBTITLE_BURNED_IN to "LIKELY", MEDIA_SUBTITLE_LANGUAGES to "sq")),
    )

    @Test
    fun moreOffersOtherVersionsAndPickingACopyOpensIt() {
        val opened = AtomicReference<MediaEntry>()
        val shown = mutableStateOf(versions)
        showMovie(shown, onOpen = opened::set)
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
        // Play/Resume stays the one primary action; the copies sit behind More.
        compose.onAllNodesWithTag(SeriesVersionsTestTags.Panel).assertCountEquals(0)
        openMore()
        compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction)
            .assert(hasText("Other versions · 3"))
            .assert(hasContentDescription("Other versions, 3"))
        captureUiUxScreen("movie-more-other-versions")
        compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction).pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntilFocused(SeriesVersionsTestTags.row(versions.first().id))
        compose.onNodeWithTag(SeriesVersionsTestTags.Panel).assertIsDisplayed()
        compose.onNode(hasText("Other copies of this movie, best first.") and
            hasAnyAncestor(hasTestTag(SeriesVersionsTestTags.Panel)), useUnmergedTree = true).assertIsDisplayed()
        // The catalog's best-first order is kept, and burned-in text is named on its copy.
        compose.onNode(hasText("Likely Albanian subtitles burned in") and
            hasAnyAncestor(hasTestTag(SeriesVersionsTestTags.row(versions.last().id))), useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNode(hasText("4K", substring = true) and
            hasAnyAncestor(hasTestTag(SeriesVersionsTestTags.row(versions.first().id))), useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onAllNodes(hasText("burned in", substring = true) and
            hasAnyAncestor(hasTestTag(SeriesVersionsTestTags.row(versions.first().id))), useUnmergedTree = true)
            .assertCountEquals(0)
        captureUiUxScreen("movie-other-versions-panel")
        // Back closes the panel and returns to More.
        compose.onNodeWithTag(SeriesVersionsTestTags.row(versions.first().id)).pressRemoteKey(KeyEvent.KEYCODE_BACK, compose)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(SeriesVersionsTestTags.Panel).fetchSemanticsNodes().isEmpty() }
        compose.waitUntilFocused(DetailsTestTags.MovieMoreAction)
        // Picking a copy hands it to the caller, which opens that copy's Details. The menu and
        // the panel are their own windows, so keys go to the focused node rather than a root.
        compose.onNodeWithTag(DetailsTestTags.MovieMoreAction).pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntilFocused(DetailsTestTags.OtherVersionsAction)
        compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction).pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntilFocused(SeriesVersionsTestTags.row(versions.first().id))
        compose.onNodeWithTag(SeriesVersionsTestTags.row(versions.first().id)).pressRemoteKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(SeriesVersionsTestTags.row(versions[1].id))
        compose.onNodeWithTag(SeriesVersionsTestTags.row(versions[1].id)).pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntil(5_000) { opened.get() != null }
        assertEquals(versions[1].id, opened.get()?.id)
    }

    @Test
    fun withoutOtherCopiesMoreHasNoVersionsEntry() {
        val shown = mutableStateOf(emptyList<MediaEntry>())
        showMovie(shown)
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
        openMore()
        compose.onAllNodesWithTag(DetailsTestTags.OtherVersionsAction).assertCountEquals(0)
        compose.onNodeWithTag(DetailsTestTags.MovieAboutAction).assertIsDisplayed()
            .pressRemoteKey(KeyEvent.KEYCODE_BACK, compose)
        compose.waitUntilFocused(DetailsTestTags.MovieMoreAction)
        // Copies that arrive later join More.
        compose.runOnIdle { shown.value = versions.take(1) }
        compose.onNodeWithTag(DetailsTestTags.MovieMoreAction).pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(DetailsTestTags.OtherVersionsAction).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction).assert(hasText("Other versions · 1"))
    }

    private fun openMore() {
        // Resume, Start over, My list, then More on one line.
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        compose.waitUntilFocused(DetailsTestTags.MovieMoreAction)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(DetailsTestTags.MovieMoreMenu).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun press(keyCode: Int) = compose.onRoot().pressRemoteKey(keyCode, compose)

    @Test
    fun measuredTracksArriveOnTheirRowsWhileTheListIsOpen() {
        val visible = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val hidden = java.util.concurrent.atomic.AtomicInteger()
        val facts = mutableStateOf(emptyMap<String, MeasuredTracks>())
        showMovie(mutableStateOf(versions), facts = facts, onVisible = { visible += it }, onHidden = { hidden.incrementAndGet() })
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
        assertTrue("Nothing is read before the list opens", visible.isEmpty())
        openMore()
        compose.onNodeWithTag(DetailsTestTags.OtherVersionsAction).pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntilFocused(SeriesVersionsTestTags.row(versions.first().id))
        // Opening the list asks for the listed copies, in the catalog's order.
        compose.waitUntil(5_000) { visible.isNotEmpty() }
        assertEquals(versions.map(MediaEntry::id), visible.last())
        // A read that lands fills its row without moving any row.
        compose.runOnIdle {
            facts.value = mapOf(versions[1].id to MeasuredTracks(3840, 1600,
                listOf(MeasuredAudioTrack("de"), MeasuredAudioTrack("en", default = true)),
                listOf(MeasuredSubtitleTrack("ar", default = true), MeasuredSubtitleTrack("en"))))
        }
        val nf = SeriesVersionsTestTags.row(versions[1].id)
        compose.onNode(hasText("4K · Subtitles EN, AR · Audio EN, DE") and hasAnyAncestor(hasTestTag(nf)),
            useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(SeriesVersionsTestTags.row(versions.first().id)).assertIsFocused()
        captureUiUxScreen("movie-other-versions-measured")
        // Closing the list stops the reads.
        val hiddenBefore = hidden.get()
        compose.onNodeWithTag(SeriesVersionsTestTags.row(versions.first().id)).pressRemoteKey(KeyEvent.KEYCODE_BACK, compose)
        compose.waitUntil(5_000) { hidden.get() > hiddenBefore }
    }

    private fun showMovie(
        shown: androidx.compose.runtime.State<List<MediaEntry>>,
        onOpen: (MediaEntry) -> Unit = {},
        facts: androidx.compose.runtime.State<Map<String, MeasuredTracks>> = mutableStateOf(emptyMap()),
        onVisible: (List<String>) -> Unit = {},
        onHidden: () -> Unit = {},
    ) {
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(2f)) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(960.dp).height(540.dp), color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize()) {
                            DetailsContent(entry = movie, programs = emptyList(), series = null,
                                onPlay = {}, onPlayFromStart = {}, onToggleFavorite = {}, onRecordNow = {},
                                onOpenMultiView = {}, onPlayEpisode = {}, onPlayProgram = {},
                                onRecordProgram = {}, onOpenDetails = {}, requestInitialActionFocus = true,
                                seriesVersions = shown.value, seriesVersionProviderLabels = mapOf(1L to "Home catalog"),
                                onOpenSeriesVersion = onOpen, versionTrackFacts = facts.value, subtitleLanguage = "en",
                                onVersionsVisible = onVisible, onVersionsHidden = onHidden)
                        }
                    }
                }
            }
        }
    }
}
