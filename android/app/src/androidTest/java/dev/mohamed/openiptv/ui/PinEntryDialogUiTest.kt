package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.ImeAction
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class PinEntryDialogUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun pinDialogFocusesNumericDoneFieldAndSubmitsFilteredPin() {
        val submittedPin = AtomicReference<String>()
        showPinDialog(onConfirm = submittedPin::set)

        compose.onNodeWithTag(PinDialogTestTags.Input)
            .assertIsFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Done))

        compose.onNodeWithTag(PinDialogTestTags.Confirm).assertIsNotEnabled()
        compose.onNodeWithTag(PinDialogTestTags.Input).performTextReplacement("12ab34")
        compose.onNodeWithTag(PinDialogTestTags.Confirm).assertIsEnabled()
        compose.onNodeWithTag(PinDialogTestTags.Input).performImeAction()
        compose.waitForIdle()

        assertEquals("1234", submittedPin.get())
    }

    @Test
    fun pinDialogConsumesModalHardwareKeysBeforeParentNavigation() {
        val bubbledKeyCount = AtomicInteger()
        val dismissCount = AtomicInteger()
        compose.setContent {
            var visible by remember { mutableStateOf(true) }
            OpenIptvTheme(dynamic = false) {
                Box(
                    Modifier.onKeyEvent {
                        if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN) {
                            bubbledKeyCount.incrementAndGet()
                        }
                        false
                    },
                ) {
                    if (visible) {
                        PinEntryDialog(
                            title = "Parental PIN",
                            label = "4-8 digits",
                            confirmText = "Save",
                            onConfirm = {},
                            onDismiss = {
                                dismissCount.incrementAndGet()
                                visible = false
                            },
                        )
                    }
                }
            }
        }

        listOf(
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
            NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
            NativeKeyEvent.KEYCODE_LAST_CHANNEL,
            NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            NativeKeyEvent.KEYCODE_SEARCH,
            NativeKeyEvent.KEYCODE_GUIDE,
            NativeKeyEvent.KEYCODE_TV,
            NativeKeyEvent.KEYCODE_MENU,
        ).forEach { keyCode ->
            compose.onNodeWithTag(PinDialogTestTags.Input)
                .performKeyPress(nativeKey(keyCode))
            compose.onNodeWithTag(PinDialogTestTags.Input).assertIsDisplayed()
        }

        assertEquals(0, bubbledKeyCount.get())
        assertEquals(0, dismissCount.get())

        compose.onNodeWithTag(PinDialogTestTags.Input)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.ACTION_DOWN))
        compose.waitForIdle()

        compose.onNodeWithTag(PinDialogTestTags.Input).assertIsDisplayed()
        assertEquals(0, bubbledKeyCount.get())
        assertEquals(0, dismissCount.get())

        compose.onNodeWithTag(PinDialogTestTags.Input)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.ACTION_UP))
        compose.waitForIdle()

        compose.onAllNodesWithTag(PinDialogTestTags.Input).assertCountEquals(0)
        assertEquals(0, bubbledKeyCount.get())
        assertEquals(1, dismissCount.get())
    }

    private fun showPinDialog(onConfirm: (String) -> Unit) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                PinEntryDialog(
                    title = "Parental PIN",
                    label = "4-8 digits",
                    confirmText = "Save",
                    onConfirm = onConfirm,
                    onDismiss = {},
                )
            }
        }
    }

    private fun nativeKey(keyCode: Int, action: Int = NativeKeyEvent.ACTION_DOWN): KeyEvent =
        KeyEvent(NativeKeyEvent(action, keyCode))
}
