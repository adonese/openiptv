package dev.mohamed.openiptv.ui

import android.os.SystemClock
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HiddenChannelUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun showHiddenTogglePublishesItsSelectedState() {
        val showHidden = mutableStateOf(false)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                HiddenChannelVisibilityToggle(
                    showHidden = showHidden.value,
                    onShowHiddenChange = { showHidden.value = it },
                )
            }
        }

        compose.onNodeWithTag(LibraryScreenTestTags.ShowHiddenChannels).performClick()
        compose.onNodeWithTag(LibraryScreenTestTags.ShowHiddenChannels).assertIsSelected()
        compose.runOnIdle { assertEquals(true, showHidden.value) }
    }

    @Test
    fun channelMenuSwitchesBetweenHideAndUnhide() {
        val entry = channel().copy(userHidden = true)
        var requested: Boolean? = null
        var dismissed = false
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                HiddenChannelActionsMenu(
                    entry = entry,
                    expanded = true,
                    onDismiss = { dismissed = true },
                    onHiddenChange = { requested = it },
                )
            }
        }

        compose.onNodeWithText("Unhide channel").performClick()
        compose.runOnIdle {
            assertEquals(false, requested)
            assertEquals(true, dismissed)
        }
    }

    @Test
    fun heldTvSelectCannotCarryIntoHideAndCancelHasSafeInitialFocus() {
        val entry = channel()
        val expanded = mutableStateOf(false)
        var requested: Boolean? = null
        compose.setContent {
            CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                OpenIptvTheme(dynamic = false) {
                    Box(Modifier.width(320.dp)) {
                        FocusSurface(
                            onClick = {},
                            onLongClick = { expanded.value = true },
                            modifier = Modifier.testTag(LongPressChannelCard),
                        ) {
                            Text(entry.name)
                        }
                        HiddenChannelActionsMenu(
                            entry = entry,
                            expanded = expanded.value,
                            onDismiss = { expanded.value = false },
                            onHiddenChange = { requested = it },
                            modifier = Modifier.testTag(LibraryScreenTestTags.hiddenChannelMenu(entry.id)),
                        )
                    }
                }
            }
        }

        val card = compose.onNodeWithTag(LongPressChannelCard)
        card.performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitUntilFocused(LongPressChannelCard)
        card.assertIsFocused()
        compose.mainClock.autoAdvance = false

        val downTime = SystemClock.uptimeMillis()
        card.performKeyPress(remoteKey(downTime, downTime, NativeKeyEvent.ACTION_DOWN))
        compose.mainClock.advanceTimeBy(1_000L)
        repeat(3) { compose.mainClock.advanceTimeByFrame() }

        val menu = compose.onNodeWithTag(LibraryScreenTestTags.hiddenChannelMenu(entry.id))
        val cancel = compose.onNodeWithTag(LibraryScreenTestTags.hiddenChannelCancel(entry.id))
        menu.assertIsDisplayed()
        cancel.assertIsFocused()

        menu.performKeyPress(
            remoteKey(
                downTime = downTime,
                eventTime = downTime + 600L,
                action = NativeKeyEvent.ACTION_DOWN,
                repeatCount = 2,
            ),
        )
        menu.performKeyPress(
            remoteKey(
                downTime = downTime,
                eventTime = downTime + 650L,
                action = NativeKeyEvent.ACTION_UP,
            ),
        )

        menu.assertIsDisplayed()
        cancel.assertIsFocused()
        assertEquals(null, requested)

        val freshDownTime = downTime + 1_000L
        cancel.performKeyPress(remoteKey(freshDownTime, freshDownTime, NativeKeyEvent.ACTION_DOWN))
        cancel.performKeyPress(remoteKey(freshDownTime, freshDownTime + 50L, NativeKeyEvent.ACTION_UP))
        compose.mainClock.advanceTimeByFrame()

        compose.onNodeWithTag(LibraryScreenTestTags.hiddenChannelMenu(entry.id)).assertDoesNotExist()
        assertEquals(null, requested)
    }

    private fun remoteKey(
        downTime: Long,
        eventTime: Long,
        action: Int,
        repeatCount: Int = 0,
        keyCode: Int = NativeKeyEvent.KEYCODE_DPAD_CENTER,
    ): KeyEvent = KeyEvent(NativeKeyEvent(downTime, eventTime, action, keyCode, repeatCount))

    private fun channel() = MediaEntry(
        id = "7:live:news",
        providerId = 7L,
        remoteId = "news",
        type = ContentType.LIVE,
        name = "News",
    )

    private companion object {
        const val LongPressChannelCard = "long-press-channel-card"
    }
}
