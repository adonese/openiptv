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
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvDetailsReadingUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun movieSynopsisAndCreditsAreReadInAboutThisMovie() {
        val plot = (1..12).joinToString("\n") { "Chapter $it brings an unexpected turn on the journey home." }
        val movie = entry(ContentType.MOVIE).copy(plot = plot, cast = "Alex River, Sam Hill", director = "Taylor Lake")
        show(movie)
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
        // The page keeps one synopsis; nothing below the actions repeats it or the credits.
        compose.onAllNodesWithTag("details-about-section").assertCountEquals(0)
        compose.onAllNodesWithTag(DetailsTestTags.MetadataCard).assertCountEquals(0)
        compose.onNodeWithTag(DetailsTestTags.PlayAction).pressRemoteKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(DetailsTestTags.PlayAction).assertIsFocused()
        openAboutThisMovie()
        compose.onNodeWithTag(DetailsTestTags.MovieAboutDialog).assertIsDisplayed()
        compose.onNodeWithText("Alex River, Sam Hill").assertIsDisplayed()
        compose.onNodeWithText("Taylor Lake").assertIsDisplayed()
        captureUiUxScreen("details-movie-about")
        val initialTextTop = compose.onNode(
            hasText(plot) and hasAnyAncestor(hasTestTag(DetailsTestTags.MovieAboutText)), true,
        ).fetchSemanticsNode().positionInRoot.y
        compose.onNodeWithTag(DetailsTestTags.MovieAboutText).pressRemoteKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(DetailsTestTags.MovieAboutText).assertIsFocused()
        val scrolledTextTop = compose.onNode(
            hasText(plot) and hasAnyAncestor(hasTestTag(DetailsTestTags.MovieAboutText)), true,
        ).fetchSemanticsNode().positionInRoot.y
        assertTrue("Down must scroll the full synopsis", scrolledTextTop < initialTextTop)
        // Back closes About and returns to More; Left walks the action row back to Play.
        compose.onNodeWithTag(DetailsTestTags.MovieAboutText).pressRemoteKey(KeyEvent.KEYCODE_BACK, compose)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(DetailsTestTags.MovieAboutDialog).fetchSemanticsNodes().isEmpty() }
        compose.waitUntilFocused(DetailsTestTags.MovieMoreAction)
        repeat(3) {
            if (!focused(DetailsTestTags.PlayAction)) compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        }
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
    }

    @Test
    fun aboutThisMovieShowsTheCompleteSynopsisAtLargeText() {
        val plot = "A family returns to the coast after many years. An unexpected visitor changes their plans, revealing a secret that makes them reconsider the meaning of home and their future together."
        assertTrue(plot.length <= 200)
        show(entry(ContentType.MOVIE).copy(plot = plot), fontScale = 2f, width = 640)
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
        openAboutThisMovie()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(hasText(plot) and hasAnyAncestor(hasTestTag(DetailsTestTags.MovieAboutText)), true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("The fixture must exceed the page's two-line limit at large text", layout.lineCount > 2)
        assertFalse("The complete synopsis must not be ellipsized", (0 until layout.lineCount).any(layout::isLineEllipsized))
        assertEquals(plot.length, layout.getLineEnd(layout.lineCount - 1))
        captureUiUxScreen("details-movie-about-large-text")
    }

    /** Right along the action row to More, then its last item, About this movie. */
    private fun openAboutThisMovie() {
        repeat(4) {
            if (!focused(DetailsTestTags.MovieMoreAction)) compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
        }
        compose.waitUntilFocused(DetailsTestTags.MovieMoreAction)
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        // Without a trailer or a catalog rating, About is More's only item and opens focused.
        compose.waitUntilFocused(DetailsTestTags.MovieAboutAction)
        compose.onNodeWithTag(DetailsTestTags.MovieAboutAction).pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntilFocused(DetailsTestTags.MovieAboutText)
    }

    @Test
    fun largeTextLiveActionsRemainReadableAndReachable() {
        val selected = AtomicInteger()
        show(entry(ContentType.LIVE).copy(resumePositionMs = 30_000), fontScale = 2f, width = 640,
            onMultiView = { selected.incrementAndGet() })
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
        for (tag in listOf(DetailsTestTags.StartOverAction, DetailsTestTags.FavoriteAction,
            DetailsTestTags.RecordAction, DetailsTestTags.MultiViewAction)) {
            compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
            compose.waitUntilFocused(tag)
            val node = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode()
            val action = node.boundsInRoot
            val row = compose.onNodeWithTag(DetailsTestTags.ActionsRow).fetchSemanticsNode().boundsInRoot
            assertTrue("Focused action must be fully in the row viewport", action.left >= row.left - 1 && action.right <= row.right + 1)
            assertEquals("The focused action must not be horizontally clipped", node.layoutInfo.width.toFloat(), action.width, 1f)
            assertEquals("The focused action must not be vertically clipped", node.layoutInfo.height.toFloat(), action.height, 1f)
            assertTrue("Focused action must remain a full target", action.width >= 96f && action.height >= 96f)
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Multiview", useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        captureUiUxScreen("details-live-actions-large-text")
        layouts.single().assertCompleteTextFits("Multiview")
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(1, selected.get())
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.waitUntilFocused(DetailsTestTags.RecordAction)
    }

    private fun focused(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
        .any { it.config.getOrNull(SemanticsProperties.Focused) == true }

    private fun entry(type: ContentType) = MediaEntry("details-reading", 1L, "reading", type, name = "The Journey Home")

    private fun show(entry: MediaEntry, fontScale: Float = 1f, width: Int = 960, onMultiView: () -> Unit = {}) {
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(2f, fontScale)) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(width.dp).height(540.dp), color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize()) {
                            DetailsContent(entry = entry, programs = emptyList(), series = null,
                                onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = onMultiView,
                                onPlayEpisode = {}, onPlayProgram = {}, onRecordProgram = {}, onOpenDetails = {},
                                requestInitialActionFocus = true)
                        }
                    }
                }
            }
        }
    }
}
