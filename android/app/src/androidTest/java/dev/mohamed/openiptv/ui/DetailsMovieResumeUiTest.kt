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
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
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
import dev.mohamed.openiptv.domain.MediaEntry
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * D4 of the 2026-10-31 TV triage, as reworked on 2026-11-05: Resume names the action once and a
 * bar under the action row says how much is left, as the series next-episode line does.
 */
@RunWith(AndroidJUnit4::class)
class DetailsMovieResumeUiTest {
    @get:Rule val compose = createComposeRule()

    private val plays = CopyOnWriteArrayList<String>()

    @Test
    fun partlyWatchedMovieResumeShowsKnownProgressBesideASeparateStartOver() {
        val movie = MediaEntry("movie:resume-context", 1L, "resume-context", ContentType.MOVIE,
            name = "The Harbour", durationMs = 6_000_000L, resumePositionMs = 2_530_000L)
        val entry = mutableStateOf(movie)
        showMovie(entry)
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
        compose.onNodeWithTag(DetailsTestTags.PlayAction).assertTextEquals("Resume")
        compose.onNode(hasText("57 min left") and hasAnyAncestor(hasTestTag(DetailsTestTags.MovieProgress)),
            useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.StartOverAction).assertTextEquals("Start over")
        captureUiUxScreen("after-movie-resume")
        // Start over, My list and More share Resume's line.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.StartOverAction)
        // The line under the row names the focused action in words; More is only a glyph.
        compose.onNodeWithTag(DETAILS_ACTION_CAPTION_TAG).assertTextEquals("Start over")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.FavoriteAction)
        compose.onNodeWithTag(DETAILS_ACTION_CAPTION_TAG).assertTextEquals("Add to My list")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.MovieMoreAction)
        compose.onNodeWithTag(DETAILS_ACTION_CAPTION_TAG).assertTextEquals("More options")
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_LEFT) }
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
        compose.onNodeWithTag(DETAILS_ACTION_CAPTION_TAG).assertTextEquals("")

        // A checkpoint without a known duration resumes without inventing progress.
        compose.runOnIdle { entry.value = movie.copy(durationMs = null) }
        compose.onNodeWithTag(DetailsTestTags.PlayAction).assertTextEquals("Resume")
        compose.onNodeWithTag(DetailsTestTags.StartOverAction).assertTextEquals("Start over")
        compose.onAllNodesWithTag(DetailsTestTags.MovieProgress).assertCountEquals(0)
        compose.runOnIdle { entry.value = movie.copy(resumePositionMs = 0L) }
        compose.onNodeWithTag(DetailsTestTags.PlayAction).assertTextEquals("Play")
        compose.onAllNodesWithTag(DetailsTestTags.StartOverAction).assertCountEquals(0)
        compose.onAllNodesWithTag(DetailsTestTags.MovieProgress).assertCountEquals(0)
    }

    @Test
    fun aMoviePastItsEndOffersReplayFromTheBeginningAlone() {
        // 95 of 100 minutes: past the 92% mark the film counts as watched, as an episode does.
        val movie = MediaEntry("movie:replay", 1L, "replay", ContentType.MOVIE,
            name = "The Harbour", durationMs = 6_000_000L, resumePositionMs = 5_700_000L)
        showMovie(mutableStateOf(movie))
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
        compose.onNodeWithTag(DetailsTestTags.PlayAction).assertTextEquals("Replay")
        compose.onAllNodesWithTag(DetailsTestTags.StartOverAction).assertCountEquals(0)
        compose.onAllNodesWithTag(DetailsTestTags.MovieProgress).assertCountEquals(0)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000L) { plays.isNotEmpty() }
        assertEquals(listOf("from start"), plays.toList())
    }

    private fun press(keyCode: Int) = compose.onRoot().pressRemoteKey(keyCode, compose)

    private fun showMovie(entry: androidx.compose.runtime.State<MediaEntry>) {
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(2f)) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(960.dp).height(540.dp), color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize()) {
                            DetailsContent(entry = entry.value, programs = emptyList(), series = null,
                                onPlay = { plays += "resume" }, onPlayFromStart = { plays += "from start" },
                                onToggleFavorite = {}, onRecordNow = {},
                                onOpenMultiView = {}, onPlayEpisode = {}, onPlayProgram = {},
                                onRecordProgram = {}, onOpenDetails = {}, requestInitialActionFocus = true)
                        }
                    }
                }
            }
        }
    }
}
