package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the production protected-content dialog without changing the saved parental PIN. */
@RunWith(AndroidJUnit4::class)
class ProtectedPinPromptUiTest {
    @get:Rule val compose = createComposeRule()
    private val state = mutableStateOf(AppUiState(parentalPromptVisible = true, parentalPromptRequestId = 4L))
    private val submissions = mutableListOf<String>()

    @Test fun failedUnlockShowsPersistentInlineFeedbackAndAllowsRemoteRetry() = checkRetry(1f)
    @Test fun enlargedUnlockFeedbackKeepsInputAndActionsFullyVisible() = checkRetry(2f)

    @Test fun accountReplacementClearsThePinDraftAndRejectsItsDelayedImeAction() {
        checkReplacement(accountChange = true)
    }

    @Test fun aReplacementPromptCannotReceiveTheEarlierPromptsDelayedImeAction() {
        checkReplacement(accountChange = false)
    }

    private fun checkRetry(fontScale: Float) {
        show(fontScale)
        compose.waitUntilFocused(PinDialogTestTags.Input)
        val input = compose.onNodeWithTag(PinDialogTestTags.Input)
        input.performTextReplacement("1234")
        input.performImeAction()
        assertEquals(listOf("1234"), submissions)
        input.assertIsNotEnabled()
        compose.onNodeWithTag(PinDialogTestTags.Confirm).assertIsNotEnabled()
        compose.runOnIdle {
            state.value = state.value.copy(parentalPromptSubmitting = false, parentalPromptError = "Incorrect PIN")
        }
        compose.waitUntilFocused(PinDialogTestTags.Input)
        compose.onNodeWithText("Incorrect PIN").assertIsDisplayed()
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "Incorrect PIN"))
        compose.mainClock.advanceTimeBy(10_000L)
        compose.onNodeWithText("Incorrect PIN").assertIsDisplayed()
        for (tag in listOf(PinDialogTestTags.Input, PinDialogTestTags.Confirm, PinDialogTestTags.Cancel)) {
            val node = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode()
            assertEquals("$tag must not be horizontally clipped", node.size.width.toFloat(), node.boundsInRoot.width, 1f)
            assertEquals("$tag must not be vertically clipped", node.size.height.toFloat(), node.boundsInRoot.height, 1f)
        }
        captureUiUxScreen("protected-pin-retry-$fontScale")
        input.performTextReplacement("5678")
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("5678")))
        compose.onNodeWithTag(PinDialogTestTags.Confirm)
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(PinDialogTestTags.Confirm)
        // The dialog is a separate native window. Await its exported clickable-container focus
        // before injecting a hardware key rather than relying on Compose idleness.
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val nativeReady = device.wait(Until.hasObject(By.focused(true).hasDescendant(By.text("Unlock"))), 5_000L)
        captureUiUxScreen("protected-pin-confirm-$fontScale")
        captureUiUxInputRouting("protected-pin-confirm-$fontScale")
        assertTrue("The native Unlock action must own focus", nativeReady == true)
        DeviceRemote.create().pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        try {
            compose.waitUntil(timeoutMillis = 5_000L) { state.value.parentalPromptSubmitting }
        } finally {
            captureUiUxScreen("protected-pin-after-confirm-$fontScale")
            captureUiUxInputRouting("protected-pin-after-confirm-$fontScale")
        }
        assertEquals(listOf("1234", "5678"), submissions)
    }

    private fun checkReplacement(accountChange: Boolean) {
        show()
        compose.waitUntilFocused(PinDialogTestTags.Input)
        val input = compose.onNodeWithTag(PinDialogTestTags.Input)
        input.performTextReplacement("1234")
        var delayedDone: () -> Unit = {}
        input.performSemanticsAction(SemanticsActions.OnImeAction) { action -> delayedDone = { action(); Unit } }
        compose.runOnIdle {
            state.value = if (accountChange) state.value.copy(accountBoundaryEpoch = 1L)
                else state.value.copy(parentalPromptRequestId = state.value.parentalPromptRequestId + 1L)
        }
        compose.waitUntilFocused(PinDialogTestTags.Input)
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.runOnIdle { delayedDone() }
        assertEquals(emptyList<String>(), submissions)
        input.performTextReplacement("5678")
        input.performImeAction()
        assertEquals(listOf("5678"), submissions)
    }

    private fun show(fontScale: Float = 1f) {
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val input = LocalInputModeManager.current
                val density = LocalDensity.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(density.density, fontScale)) {
                    KeepScreenOnForTest()
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        ParentalPinDialog(state.value, onConfirm = { pin ->
                            submissions += pin
                            state.value = state.value.copy(parentalPromptSubmitting = true, parentalPromptError = null)
                        }, onDismiss = {
                            state.value = state.value.copy(parentalPromptVisible = false,
                                parentalPromptSubmitting = false, parentalPromptError = null)
                        })
                    }
                }
            }
        }
    }
}
