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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgress
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** D2/D3 of the 2026-10-31 TV triage: discoverable episode options and full episode reading. */
@RunWith(AndroidJUnit4::class)
class DetailsEpisodeActionsUiTest {
    @get:Rule val compose = createComposeRule()

    private val played = CopyOnWriteArrayList<String>()
    private val markedWatched = CopyOnWriteArrayList<String>()
    private val markedUnwatched = CopyOnWriteArrayList<String>()

    @Test
    fun rightReachesOptionsOnWatchedAndUnwatchedRowsAndCancelOrBackStaysOnThatRow() {
        show()
        enterFirstEpisode()

        // A watched row keeps its options and offers the reversal in the same place.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(PILOT))
        compose.onNodeWithTag(DetailsTestTags.episodeOptions(PILOT)).assertIsDisplayed()
        captureUiUxScreen("after-episode-options-focused")
        pressOn(DetailsTestTags.episodeOptions(PILOT), KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntilFocused(DetailsTestTags.episodeActionsCancel(PILOT))
        compose.onNodeWithTag(DetailsTestTags.episodeMarkUnwatched(PILOT)).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.episodeAboutAction(PILOT)).assertIsDisplayed()
        compose.onAllNodesWithTag(DetailsTestTags.episodeMarkWatched(PILOT)).assertCountEquals(0)
        captureUiUxScreen("after-episode-menu-watched")
        pressOn(DetailsTestTags.episodeActionsCancel(PILOT), KeyEvent.KEYCODE_BACK)
        awaitGone(DetailsTestTags.episodeActionsMenu(PILOT))
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(PILOT))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertRowFocused(PILOT)

        // An unwatched row offers Mark watched; the visible Cancel also returns to the row.
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertRowFocused(LATIN)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(LATIN))
        pressOn(DetailsTestTags.episodeOptions(LATIN), KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntilFocused(DetailsTestTags.episodeActionsCancel(LATIN))
        compose.onNodeWithTag(DetailsTestTags.episodeMarkWatched(LATIN)).assertIsDisplayed()
        compose.onAllNodesWithTag(DetailsTestTags.episodeMarkUnwatched(LATIN)).assertCountEquals(0)
        captureUiUxScreen("after-episode-menu-unwatched")
        pressOn(DetailsTestTags.episodeActionsCancel(LATIN), KeyEvent.KEYCODE_DPAD_CENTER)
        awaitGone(DetailsTestTags.episodeActionsMenu(LATIN))
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(LATIN))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertRowFocused(LATIN)

        // A held OK remains a shortcut to the same menu, and Back returns to the row itself.
        compose.onNode(rowMatcher(LATIN)).performSemanticsAction(SemanticsActions.OnLongClick) { it() }
        compose.waitUntilFocused(DetailsTestTags.episodeActionsCancel(LATIN))
        pressOn(DetailsTestTags.episodeActionsCancel(LATIN), KeyEvent.KEYCODE_BACK)
        awaitGone(DetailsTestTags.episodeActionsMenu(LATIN))
        assertRowFocused(LATIN)

        assertTrue("Options and Cancel must never start playback", played.isEmpty())
        assertTrue(markedWatched.isEmpty() && markedUnwatched.isEmpty())
    }

    @Test
    fun markUnwatchedReversesTheWatchedRowFromItsOptions() {
        val episodes = mutableStateOf(episodes())
        show(episodes = episodes)
        enterFirstEpisode()
        compose.onNode(rowMatcher(PILOT)).assert(hasContentDescription("Watched"))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(PILOT))
        pressOn(DetailsTestTags.episodeOptions(PILOT), KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntilFocused(DetailsTestTags.episodeActionsCancel(PILOT))
        pressOn(DetailsTestTags.episodeActionsCancel(PILOT), KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(DetailsTestTags.episodeAboutAction(PILOT))
        pressOn(DetailsTestTags.episodeAboutAction(PILOT), KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(DetailsTestTags.episodeMarkUnwatched(PILOT))
        pressOn(DetailsTestTags.episodeMarkUnwatched(PILOT), KeyEvent.KEYCODE_DPAD_CENTER)
        awaitGone(DetailsTestTags.episodeActionsMenu(PILOT))

        assertEquals(listOf(PILOT), markedUnwatched.toList())
        // Publish what the view model publishes after the persisted reversal.
        compose.runOnIdle {
            val details = AppUiState(details = DetailsState(entry = SHOW,
                series = SeriesDetails(SHOW, mapOf(1 to episodes.value))))
            episodes.value = details.applyEpisodeUnwatched(PILOT, playedAt = 3_000L)
                .details.series!!.seasons.getValue(1)
        }
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(PILOT))
        compose.waitUntil(5_000L) {
            compose.onAllNodes(rowMatcher(PILOT) and hasContentDescription("Watched"))
                .fetchSemanticsNodes().isEmpty()
        }
        // Like a never-watched row: no watched badge, progress bar or progress label.
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and
            hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(PILOT))), useUnmergedTree = true)
            .assertCountEquals(0)
        compose.onAllNodes(hasTestTag(DetailsTestTags.EpisodeProgress) and
            hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(PILOT))), useUnmergedTree = true)
            .assertCountEquals(0)
        // The same place now offers Mark watched again.
        pressOn(DetailsTestTags.episodeOptions(PILOT), KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntilFocused(DetailsTestTags.episodeActionsCancel(PILOT))
        compose.onNodeWithTag(DetailsTestTags.episodeMarkWatched(PILOT)).assertIsDisplayed()
        compose.onAllNodesWithTag(DetailsTestTags.episodeMarkUnwatched(PILOT)).assertCountEquals(0)
        pressOn(DetailsTestTags.episodeActionsCancel(PILOT), KeyEvent.KEYCODE_BACK)
        awaitGone(DetailsTestTags.episodeActionsMenu(PILOT))
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(PILOT))
        assertTrue(played.isEmpty())
        assertTrue(markedWatched.isEmpty())
    }

    @Test
    fun aboutThisEpisodeShowsTheCompleteTitleAndPlotWithoutPlayingAndOkStillPlays() {
        show()
        enterFirstEpisode()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertRowFocused(LATIN)
        assertTrue("The fixture must exceed the row's one-line title",
            textLayout(hasTestTag(DetailsTestTags.EpisodeTitle) and
                hasAnyAncestor(hasTestTag(DetailsTestTags.episodeRow(LATIN)))).isLineEllipsized(0))
        captureUiUxScreen("after-episode-rows")

        openAbout(LATIN)
        captureUiUxScreen("after-episode-about-latin")
        val latin = episodes().single { it.id == LATIN }
        textLayout(hasText(latin.rowTitle(SERIES_TITLE)) and hasAnyAncestor(hasTestTag(DetailsTestTags.episodeAboutText(LATIN))))
            .assertComplete(latin.rowTitle(SERIES_TITLE))
        textLayout(hasText(LATIN_PLOT) and hasAnyAncestor(hasTestTag(DetailsTestTags.episodeAboutText(LATIN))))
            .assertComplete(LATIN_PLOT)
        // Its facts are labelled lines after the plot, not one run-on line.
        val inLatinAbout = hasAnyAncestor(hasTestTag(DetailsTestTags.episodeAboutText(LATIN)))
        compose.onNode(hasText("Runtime") and inLatinAbout, useUnmergedTree = true).assertExists()
        compose.onNode(hasText("44m") and inLatinAbout, useUnmergedTree = true).assertExists()
        repeat(12) {
            if (!focused(DetailsTestTags.episodeAboutClose(LATIN))) {
                pressOn(DetailsTestTags.episodeAboutText(LATIN), KeyEvent.KEYCODE_DPAD_DOWN)
            }
        }
        compose.waitUntilFocused(DetailsTestTags.episodeAboutClose(LATIN))
        pressOn(DetailsTestTags.episodeAboutClose(LATIN), KeyEvent.KEYCODE_DPAD_CENTER)
        awaitGone(DetailsTestTags.episodeAbout(LATIN))
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(LATIN))
        assertTrue("Reading an episode must not start playback", played.isEmpty())

        // OK on the row remains the one-press play path.
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertRowFocused(LATIN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000L) { played.isNotEmpty() }
        assertEquals(listOf(LATIN), played.toList())
        compose.onAllNodesWithTag(DetailsTestTags.episodeActionsMenu(LATIN)).assertCountEquals(0)
    }

    @Test
    fun arabicEpisodeTextStaysCompleteScrollsAndReturnsFocusAtLargeText() {
        show(fontScale = 2f, width = 640)
        captureUiUxScreen("after-details-large-text-entry")
        // Fixture setup: focus the Arabic row directly; traversal and the options journey below
        // use the remote.
        compose.onNodeWithTag(DetailsTestTags.EpisodeList, useUnmergedTree = true)
            .performScrollToNode(hasTestTag(DetailsTestTags.episodeRow(ARABIC)))
        compose.onNode(rowMatcher(ARABIC)).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        assertRowFocused(ARABIC)
        press(KeyEvent.KEYCODE_DPAD_UP)
        assertRowFocused(LATIN)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertRowFocused(ARABIC)

        openAbout(ARABIC)
        captureUiUxScreen("after-episode-about-arabic-large-text")
        val arabic = episodes().single { it.id == ARABIC }
        val inDialog = hasAnyAncestor(hasTestTag(DetailsTestTags.episodeAboutText(ARABIC)))
        val title = textLayout(hasText(arabic.rowTitle(SERIES_TITLE)) and inDialog)
        title.assertComplete(arabic.rowTitle(SERIES_TITLE))
        val plot = textLayout(hasText(ARABIC_PLOT) and inDialog)
        plot.assertComplete(ARABIC_PLOT)
        assertEquals(ResolvedTextDirection.Rtl, plot.getParagraphDirection(0))

        val plotNode = compose.onNode(hasText(ARABIC_PLOT) and inDialog, useUnmergedTree = true)
        val before = plotNode.fetchSemanticsNode().positionInRoot.y
        pressOn(DetailsTestTags.episodeAboutText(ARABIC), KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag(DetailsTestTags.episodeAboutText(ARABIC)).assertIsFocused()
        compose.waitUntil(5_000L) { plotNode.fetchSemanticsNode().positionInRoot.y < before }
        captureUiUxScreen("after-episode-about-arabic-scrolled")

        pressOn(DetailsTestTags.episodeAboutText(ARABIC), KeyEvent.KEYCODE_BACK)
        awaitGone(DetailsTestTags.episodeAbout(ARABIC))
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(ARABIC))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertRowFocused(ARABIC)
        // Row traversal is intact after the modal: Up and Down still move between episodes.
        press(KeyEvent.KEYCODE_DPAD_UP)
        assertRowFocused(LATIN)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertRowFocused(ARABIC)
        assertTrue(played.isEmpty())
    }

    private fun enterFirstEpisode() {
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        // TV split view: one short season has no season list, so Right reaches the list at the
        // next-up episode (E2, after the watched pilot); Up reaches the pilot.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertRowFocused(LATIN)
        press(KeyEvent.KEYCODE_DPAD_UP)
        assertRowFocused(PILOT)
    }

    private fun openAbout(id: String) {
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.episodeOptions(id))
        pressOn(DetailsTestTags.episodeOptions(id), KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntilFocused(DetailsTestTags.episodeActionsCancel(id))
        pressOn(DetailsTestTags.episodeActionsCancel(id), KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(DetailsTestTags.episodeAboutAction(id))
        pressOn(DetailsTestTags.episodeAboutAction(id), KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntilFocused(DetailsTestTags.episodeAboutText(id))
        compose.onNodeWithTag(DetailsTestTags.episodeAbout(id)).assertIsDisplayed()
        compose.onAllNodesWithTag(DetailsTestTags.episodeActionsMenu(id)).assertCountEquals(0)
    }

    /** Child tags merge away in the row's semantics; its full title text identifies it. */
    private fun rowMatcher(id: String): SemanticsMatcher = hasTestTag(DetailsTestTags.EpisodeRow) and
        hasText(episodes().single { it.id == id }.rowTitle(SERIES_TITLE))

    private fun assertRowFocused(id: String) {
        compose.waitUntilFocused(rowMatcher(id))
        compose.onNode(rowMatcher(id)).assertIsFocused().assertIsDisplayed()
    }

    private fun focused(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
        .any { it.config.getOrNull(SemanticsProperties.Focused) == true }

    private fun awaitGone(tag: String) = compose.waitUntil(5_000L) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
    }

    private fun textLayout(matcher: SemanticsMatcher): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(matcher, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private fun TextLayoutResult.assertComplete(expected: String) {
        assertEquals("The complete text must be laid out", expected.length, getLineEnd(lineCount - 1))
        assertFalse("The text must not be ellipsized", (0 until lineCount).any(::isLineEllipsized))
    }

    private fun press(keyCode: Int) = compose.onRoot().pressRemoteKey(keyCode, compose)

    private fun pressOn(tag: String, keyCode: Int) = compose.onNodeWithTag(tag).pressRemoteKey(keyCode, compose)

    private fun show(
        fontScale: Float = 1f,
        width: Int = 960,
        episodes: androidx.compose.runtime.State<List<Episode>> = mutableStateOf(episodes()),
    ) {
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(2f, fontScale)) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(width.dp).height(540.dp), color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize()) {
                            DetailsContent(entry = SHOW, programs = emptyList(),
                                series = SeriesDetails(SHOW, mapOf(1 to episodes.value)),
                                onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
                                onPlayEpisode = { played += it.id },
                                onMarkEpisodeWatched = { markedWatched += it.id },
                                onMarkEpisodeUnwatched = { markedUnwatched += it.id },
                                onPlayProgram = {}, onRecordProgram = {}, onOpenDetails = {},
                                requestInitialActionFocus = true)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        val SHOW = MediaEntry("series:episode-actions", 1L, "episode-actions", ContentType.SERIES,
            name = "The Long Road Home")
        const val SERIES_TITLE = "The Long Road Home"
        const val PILOT = "episode:episode-actions:1"
        const val LATIN = "episode:episode-actions:2"
        const val ARABIC = "episode:episode-actions:3"
        const val LATIN_TITLE = "The extraordinarily long night when every member of the family finally told " +
            "the truth about the inheritance and the house by the sea"
        const val LATIN_PLOT = "After the storm cuts the power, the siblings gather in the old kitchen. " +
            "Mara finds the letters their father hid under the stairs, and Jonah has to decide whether the " +
            "boat, the house and the debts are worth the promise he made twenty years ago. Meanwhile the " +
            "harbour master arrives with news that changes everything they believed about the night of the fire."
        const val ARABIC_TITLE = "الليلة الطويلة التي قرر فيها الجميع أخيراً قول الحقيقة عن الميراث والبيت القديم على البحر"
        const val ARABIC_PLOT = "بعد أن تقطع العاصفة الكهرباء، يجتمع الإخوة في المطبخ القديم. تجد مارا الرسائل التي " +
            "خبأها والدهم تحت الدرج، ويجب على يونس أن يقرر ما إذا كان القارب والبيت والديون تستحق الوعد الذي " +
            "قطعه قبل عشرين عاماً. وفي الأثناء يصل مدير الميناء بخبر يغير كل ما كانوا يعتقدونه عن ليلة الحريق."

        fun episodes() = listOf(
            Episode(PILOT, 1L, SHOW.remoteId, 1, 1, "Pilot", "https://example.invalid/1.mp4",
                plot = "Two siblings return to the coast.", durationMs = 2_640_000L, lastPlayedAt = 10L,
                watchProgress = WatchProgress(PILOT, 2_640_000L, 2_640_000L, true, 10L)),
            Episode(LATIN, 1L, SHOW.remoteId, 1, 2, LATIN_TITLE, "https://example.invalid/2.mp4",
                plot = LATIN_PLOT, durationMs = 2_640_000L),
            Episode(ARABIC, 1L, SHOW.remoteId, 1, 3, ARABIC_TITLE, "https://example.invalid/3.mp4",
                plot = ARABIC_PLOT, durationMs = 2_640_000L),
        )
    }
}
