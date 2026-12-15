package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.data.ContentRating
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerRatingRowTest {
    @get:Rule val compose = createComposeRule()

    @Test fun directRemoteChoicesStayFocusedThroughSavingFailureRetryAndRemoval() {
        val state = mutableStateOf(PlayerRatingState(rating = ContentRating.LIKED_IT))
        val writes = mutableListOf<ContentRating?>()
        compose.setContent {
            CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                OpenIptvTheme(dynamic = false) {
                    val primary = remember { FocusRequester() }
                    val choices = remember { List(PLAYER_RATING_FOCUS_TARGETS) { FocusRequester() } }
                    LaunchedEffect(Unit) { withFrameNanos { }; primary.requestFocus() }
                    Column {
                        TextButton(onClick = {}, Modifier.focusRequester(primary)
                            .focusProperties { down = choices[ContentRating.LIKED_IT.ordinal] }.testTag("resume")) { Text("Resume") }
                        PlayerRatingRow(state.value, false, choices, primary, {}, {}, {
                            writes += it
                            state.value = state.value.copy(saving = true, error = false)
                        }, {})
                    }
                }
            }
        }
        compose.waitUntilFocused("resume")
        compose.onNodeWithTag("resume").pressRemoteKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag("player-rating-LIKED_IT").assertIsFocused().assertIsSelected()
        compose.onNodeWithTag("player-rating-status").assertTextContains("OK removes your rating")
        // Low to high: Not for me sits to the left of I like this.
        compose.onNodeWithTag("player-rating-LIKED_IT").pressRemoteKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag("player-rating-NOT_MY_THING").assertIsFocused()
        compose.onNodeWithTag("player-rating-status").assertTextContains("Not for me")
        compose.onNodeWithTag("player-rating-NOT_MY_THING").pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag("player-rating-NOT_MY_THING").assertIsFocused()
        compose.onNodeWithTag("player-rating-LIKED_IT").assertIsSelected()
        compose.onNodeWithTag("player-rating-NOT_MY_THING").pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(listOf(ContentRating.NOT_MY_THING), writes)
        compose.runOnIdle { state.value = state.value.copy(saving = false, error = true) }
        compose.onNodeWithTag("player-rating-status").assertTextContains("Couldn’t save")
        compose.onNodeWithTag("player-rating-NOT_MY_THING").assertIsFocused()
        compose.onNodeWithTag("player-rating-NOT_MY_THING").pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(2, writes.size)
        // Idle waits would run the result's timer out; hold the clock to read it.
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { state.value = state.value.copy(saving = false, error = false, rating = ContentRating.NOT_MY_THING) }
        compose.mainClock.advanceTimeBy(200L)
        compose.onNodeWithTag("player-rating-NOT_MY_THING").assertIsFocused().assertIsSelected()
        compose.onNodeWithTag("player-rating-status").assertTextContains("Hidden from your recommendations")
        compose.mainClock.autoAdvance = true
        // OK on the current rating removes it; there is no separate Clear.
        compose.onNodeWithTag("player-rating-NOT_MY_THING").pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(null, writes.last())
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { state.value = state.value.copy(saving = false, rating = null) }
        compose.mainClock.advanceTimeBy(200L)
        compose.onNodeWithTag("player-rating-status").assertTextContains("Rating removed")
        compose.mainClock.autoAdvance = true
        compose.onAllNodesWithTag("player-rating-clear").assertCountEquals(0)
        compose.onNodeWithTag("player-rating-NOT_MY_THING").pressRemoteKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag("player-rating-NOT_MY_THING").assertIsFocused()
        compose.onNodeWithTag("player-rating-NOT_MY_THING").pressRemoteKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag("player-rating-LIKED_IT").pressRemoteKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag("player-rating-LOVED_IT").assertIsFocused()
        compose.onNodeWithTag("player-rating-LOVED_IT").pressRemoteKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag("player-rating-LOVED_IT").assertIsFocused()
        assertEquals(3, writes.size)
        compose.onNodeWithTag("player-rating-LOVED_IT").pressRemoteKey(KeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag("resume").assertIsFocused()
    }

    @Test fun movieEndStartsNeutralAndDoesNotMoveFocusWhenSavedChoiceChanges() {
        val state = mutableStateOf(PlayerRatingState())
        var dismissed = 0
        var writes = 0
        compose.setContent {
            CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                OpenIptvTheme(dynamic = false) {
                    val primary = remember { FocusRequester() }
                    val choices = remember { List(PLAYER_RATING_FOCUS_TARGETS) { FocusRequester() } }
                    LaunchedEffect(Unit) { withFrameNanos { }; choices[PLAYER_RATING_DISMISS_INDEX].requestFocus() }
                    PlayerRatingRow(state.value, true, choices, primary, {}, {}, { writes++ }, { dismissed++ })
                }
            }
        }
        compose.waitUntilFocused("player-rating-dismiss")
        compose.onNodeWithTag("player-rating-dismiss").assertTextEquals("Not now")
        compose.onNodeWithTag("player-rating-dismiss").pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(1, dismissed)
        assertEquals(0, writes)
        compose.runOnIdle { state.value = state.value.copy(rating = ContentRating.LOVED_IT) }
        compose.onNodeWithTag("player-rating-dismiss").assertIsFocused().assertTextEquals("Done")
        compose.onNodeWithTag("player-rating-LOVED_IT").assertIsSelected()
        // Left from Not now reaches Love this first, the end of the low-to-high row.
        compose.onNodeWithTag("player-rating-dismiss").pressRemoteKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag("player-rating-LOVED_IT").assertIsFocused()
    }
}
