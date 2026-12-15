package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SeriesDetails
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvEpisodeNavigationUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun downAndUpTraverseVirtualizedEpisodesAndLeftReturnsToSeasonAndPlay() {
        show(seasonCount = 2)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEpisodeFocused(1, 1)
        for (number in 2..EPISODES_PER_SEASON) {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEpisodeFocused(1, number)
        }
        // The first row has left the lazy viewport before Up is exercised.
        compose.onAllNodesWithTag(DetailsTestTags.episodeRow(episodeId(1, 1)), useUnmergedTree = true).assertCountEquals(0)
        // Down at the end of the list stays there.
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEpisodeFocused(1, EPISODES_PER_SEASON)
        for (number in EPISODES_PER_SEASON - 1 downTo 1) {
            press(KeyEvent.KEYCODE_DPAD_UP)
            assertEpisodeFocused(1, number)
        }
        // Up from the first episode stays there; Refresh now lives in the series More menu.
        press(KeyEvent.KEYCODE_DPAD_UP)
        assertEpisodeFocused(1, 1)
        compose.onAllNodesWithTag(DetailsTestTags.RefreshEpisodes).assertCountEquals(0)
        // Left returns to the selected season, then Resume.
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(1)).assertIsDisplayed().assertIsSelected()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction).assertIsDisplayed()
        compose.onNodeWithTag(DetailsTestTags.HeroTitle).assertIsDisplayed()

        // Re-enter and change season; the list and its landing row follow the selection.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(2))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(2)).assertIsSelected()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEpisodeFocused(2, 1)
        repeat(8) { number ->
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEpisodeFocused(2, number + 2)
        }
        for (number in 8 downTo 1) {
            press(KeyEvent.KEYCODE_DPAD_UP)
            assertEpisodeFocused(2, number)
        }
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(2))
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.HeroTitle).assertIsDisplayed()
    }

    @Test
    fun leftFromTheListRestoresTheSelectedSeasonOutsideTheSeasonViewport() {
        show(seasonCount = 14, episodeError = "The cached episode list is still available.")
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        for (season in 2..14) {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntilFocused(DetailsTestTags.seasonOption(season))
            compose.onNodeWithTag(DetailsTestTags.seasonOption(season)).assertIsSelected()
        }
        compose.onAllNodesWithTag(DetailsTestTags.seasonOption(1)).assertCountEquals(0)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEpisodeFocused(14, 1)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(14))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(14)).assertIsDisplayed().assertIsSelected()
        // Season 1 is scrolled away, yet Back still returns to Resume and the next-up season.
        compose.dispatchAndroidBack()
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.onNodeWithTag(DetailsTestTags.HeroTitle).assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(DetailsTestTags.seasonOption(1))
        compose.onNodeWithTag(DetailsTestTags.seasonOption(1)).assertIsDisplayed().assertIsSelected()
    }

    @Test
    fun aNewMoveCancelsThePendingSectionFocus() {
        show(seasonCount = 2)
        compose.waitUntilFocused(DetailsTestTags.SeriesContinueAction)
        compose.mainClock.autoAdvance = false
        try {
            // The section move waits for a frame after composing its destination. A following
            // Down is a new user intent and must not be overwritten by that deferred focus.
            // Compose 1.11.3 pressKey advances event time by 50 ms, even with autoAdvance
            // disabled. Dispatch both intents at one timestamp while section focus is pending.
            compose.onRoot().performKeyInput {
                keyDown(Key.DirectionRight)
                keyUp(Key.DirectionRight)
                keyDown(Key.DirectionDown)
                keyUp(Key.DirectionDown)
            }
            compose.mainClock.advanceTimeBy(160L)
            compose.onNodeWithTag(DetailsTestTags.FavoriteAction).assertIsFocused().assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun assertEpisodeFocused(season: Int, number: Int) {
        val matcher = hasTestTag(DetailsTestTags.EpisodeRow) and
            hasText("E$number · Chapter $season.$number")
        compose.waitUntilFocused(matcher)
        compose.onNode(matcher).assertIsFocused().assertIsDisplayed()
    }

    private fun press(keyCode: Int) = compose.onRoot().pressRemoteKey(keyCode, compose)

    private fun show(seasonCount: Int, episodeError: String? = null) {
        val entry = MediaEntry("series:remote-scroll", 1L, "remote-scroll", ContentType.SERIES,
            name = "The long episode list")
        val seasons = (1..seasonCount).associateWith { season ->
            (1..EPISODES_PER_SEASON).map { number ->
                Episode(episodeId(season, number), entry.providerId, entry.remoteId, season, number,
                    "Chapter $season.$number", "https://example.invalid/$season/$number.mp4")
            }
        }
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(2f)) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(960.dp).height(540.dp), color = MaterialTheme.colorScheme.background) {
                        Box {
                            DetailsContent(entry = entry, programs = emptyList(), series = SeriesDetails(entry, seasons),
                                seriesError = episodeError,
                                onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
                                onPlayEpisode = {}, onPlayProgram = {}, onRecordProgram = {}, onOpenDetails = {},
                                requestInitialActionFocus = true)
                        }
                    }
                }
            }
        }
    }

    private fun episodeId(season: Int, number: Int) = "episode:remote-scroll:$season:$number"

    private companion object {
        // The longest season without range items: a single virtualized list that outgrows the viewport.
        const val EPISODES_PER_SEASON = SERIES_DETAILS_RANGE_SIZE
    }
}
