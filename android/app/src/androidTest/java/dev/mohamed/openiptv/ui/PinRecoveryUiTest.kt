package dev.mohamed.openiptv.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PinRecoveryUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun failedVerificationReturnsFocusToTheEditablePin() = checkRecovery(1f)
    @Test fun largeTextFailedVerificationKeepsActionsAndEditablePinReachable() = checkRecovery(2f)

    @Test fun aDelayedImeDoneCannotSubmitAgainWhileVerificationIsPending() {
        var submitting by mutableStateOf(false)
        val submissions = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                KeepScreenOnForTest()
                PinEntryDialog("Verify current PIN", "Current parental PIN", "Continue",
                    onConfirm = { submissions.incrementAndGet(); submitting = true }, onDismiss = {}, submitting = submitting)
            }
        }
        val input = compose.onNodeWithTag(PinDialogTestTags.Input)
        input.performTextReplacement("1234")
        var delayedDone: () -> Unit = {}
        input.performSemanticsAction(SemanticsActions.OnImeAction) { action -> delayedDone = { action(); Unit } }
        input.performImeAction()
        input.assertIsNotEnabled()
        compose.runOnIdle { delayedDone() }
        assertEquals("Pending verification must ignore a late IME action", 1, submissions.get())
    }

    private fun checkRecovery(fontScale: Float) {
        var submitting by mutableStateOf(false)
        var error by mutableStateOf<String?>(null)
        val submissions = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(2f, fontScale)) {
                    KeepScreenOnForTest()
                    PinEntryDialog(title = "Verify current PIN", label = "Current parental PIN", confirmText = "Continue",
                        onConfirm = { submissions.incrementAndGet(); submitting = true }, onDismiss = {},
                        submitting = submitting, errorMessage = error)
                }
            }
        }
        compose.waitUntilFocused(PinDialogTestTags.Input)
        compose.onNodeWithTag(PinDialogTestTags.Input).performTextReplacement("1234")
        compose.onNodeWithTag(PinDialogTestTags.Input).performImeAction()
        assertEquals(1, submissions.get())
        compose.onNodeWithTag(PinDialogTestTags.Input).assertIsNotEnabled()
        compose.onNodeWithTag(PinDialogTestTags.Confirm).assertIsNotEnabled()
        compose.runOnIdle { error = "Incorrect current PIN"; submitting = false }
        compose.waitUntilFocused(PinDialogTestTags.Input)
        compose.onNodeWithTag(PinDialogTestTags.Input)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "Incorrect current PIN"))
        captureUiUxScreen("pin-retry-$fontScale")
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(PinDialogTestTags.Input)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals("The PIN editor must render the requested text scale", fontScale,
            layouts.first().layoutInput.density.fontScale, .01f)
        for (tag in listOf(PinDialogTestTags.Confirm, PinDialogTestTags.Cancel)) {
            val node = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode()
            assertEquals("$tag must not be horizontally clipped", node.size.width.toFloat(), node.boundsInRoot.width, 1f)
            assertEquals("$tag must not be vertically clipped", node.size.height.toFloat(), node.boundsInRoot.height, 1f)
        }
        compose.onNodeWithTag(PinDialogTestTags.Input).performTextReplacement("5678")
        compose.onNodeWithTag(PinDialogTestTags.Input).performImeAction()
        assertEquals("The recovered field must accept a fresh verification", 2, submissions.get())
    }
}
