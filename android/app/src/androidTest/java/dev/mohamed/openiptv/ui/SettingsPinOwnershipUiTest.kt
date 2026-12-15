package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.OpenIptvApplication
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsPinOwnershipUiTest {
    @get:Rule val compose = createComposeRule()
    private val backend = HeldPinOperations()
    private val state = mutableStateOf(AppUiState())

    @Test fun validChangeVerifiesAndSavesOnlyTheConfirmedNewPin() {
        show()
        openChange()
        submit("1234")
        complete { backend.verifications.single()(true) }
        compose.onNodeWithText("New parental PIN").assertIsDisplayed()
        submit("5678")
        compose.onNodeWithText("Confirm new PIN").assertIsDisplayed()
        submit("5670")
        compose.onNodeWithText("PINs do not match").assertIsDisplayed()
        assertEquals(0, backend.saves.size)
        submit("5678")
        assertEquals(listOf("1234" to "5678"), backend.savedPins)
        complete { backend.hasPin = true; backend.saves.single()(true) }
        compose.onNodeWithTag(PinDialogTestTags.Input).assertDoesNotExist()
        compose.onNodeWithTag(SettingsTestTags.ChangePinAction).assertTextContains("Change PIN")
    }

    @Test fun validRemovalClosesTheDialogAndOffersPinSetup() {
        show()
        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).performScrollTo().performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinConfirm).performClick()
        submit("1234")
        assertEquals(listOf("1234"), backend.removedPins)
        complete { backend.hasPin = false; backend.removals.single()(true) }
        compose.onNodeWithTag(PinDialogTestTags.Input).assertDoesNotExist()
        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).assertDoesNotExist()
        compose.onNodeWithTag(SettingsTestTags.ChangePinAction).assertTextContains("Set PIN")
    }

    @Test fun dismissedVerificationCannotReopenItsDialog() {
        show()
        openChange()
        submit("1234")
        dismissPending()
        complete { backend.verifications.single()(true) }
        compose.onNodeWithTag(PinDialogTestTags.Input).assertDoesNotExist()
        compose.onNodeWithTag(SettingsTestTags.ChangePinAction).assertIsDisplayed()
    }

    @Test fun anEarlierDialogCannotCompleteTheReopenedVerification() {
        show()
        openChange()
        submit("1234")
        dismissPending()
        openChange()
        submit("5678")
        complete { backend.verifications.first()(true) }
        assertVerificationPending()
        complete { backend.verifications.last()(false) }
        compose.waitUntilFocused(PinDialogTestTags.Input)
        compose.onNodeWithText("Incorrect current PIN").assertIsDisplayed()
    }

    @Test fun repeatedCompletionCannotFinishANewerRetry() {
        show()
        openChange()
        submit("1234")
        complete { backend.verifications.first()(false) }
        compose.waitUntilFocused(PinDialogTestTags.Input)
        submit("5678")
        complete { backend.verifications.first()(true) }
        assertVerificationPending()
        complete { backend.verifications.last()(true) }
        compose.onNodeWithText("New parental PIN").assertIsDisplayed()
        compose.waitUntilFocused(PinDialogTestTags.Input)
    }

    @Test fun aDismissedSaveCannotResetTheDraftInAnotherPinFlow() {
        backend.hasPin = false
        show()
        openChange()
        submit("1234")
        submit("1234")
        assertEquals(1, backend.saves.size)
        dismissPending()
        openChange()
        compose.onNodeWithTag(PinDialogTestTags.Input).performTextReplacement("5678")
        complete { backend.hasPin = true; backend.saves.single()(true) }
        compose.onNodeWithText("Set parental PIN").assertIsDisplayed()
        // A delayed completion may refresh the settings label, but cannot replace this dialog.
        compose.onNodeWithTag(PinDialogTestTags.Input).performImeAction()
        compose.waitForIdle()
        compose.onNodeWithText("Confirm new PIN").assertIsDisplayed()
        submit("5678")
        assertEquals(2, backend.saves.size)
    }

    @Test fun aDismissedRemovalCannotCloseAnotherVerification() {
        show()
        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).performScrollTo().performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinConfirm).performClick()
        submit("1234")
        dismissPending()
        openChange()
        submit("5678")
        complete { backend.hasPin = false; backend.removals.single()(true) }
        assertVerificationPending()
        complete { backend.verifications.single()(false) }
        compose.waitUntilFocused(PinDialogTestTags.Input)
        compose.onNodeWithText("Incorrect current PIN").assertIsDisplayed()
    }

    @Test fun accountBoundaryDiscardsTheOldPinDialogAndItsCompletion() {
        show()
        openChange()
        submit("1234")
        complete { state.value = state.value.copy(accountBoundaryEpoch = 1) }
        compose.onNodeWithTag(PinDialogTestTags.Input).assertDoesNotExist()
        openChange()
        submit("5678")
        complete { backend.verifications.first()(true) }
        assertVerificationPending()
        complete { backend.verifications.last()(true) }
        compose.onNodeWithText("New parental PIN").assertIsDisplayed()
    }

    @Test fun accountBoundaryDismissesTheEarlierRemovalConfirmation() {
        show()
        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).performScrollTo().performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).assertIsDisplayed()
        complete { state.value = state.value.copy(accountBoundaryEpoch = 1) }
        compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).assertDoesNotExist()
        compose.onNodeWithTag(PinDialogTestTags.Input).assertDoesNotExist()
        assertEquals(0, backend.removals.size)
        // The replacement account needs its own explicit removal action and confirmation.
        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).performScrollTo().performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinConfirm).performClick()
        compose.waitUntilFocused(PinDialogTestTags.Input)
    }

    private fun assertVerificationPending() {
        compose.onNodeWithText("Verify current PIN").assertIsDisplayed()
        compose.onNodeWithTag(PinDialogTestTags.Input).assertIsNotEnabled()
        compose.onNodeWithTag(PinDialogTestTags.Confirm).assertIsNotEnabled()
    }

    private fun openChange() {
        compose.onNodeWithTag(SettingsTestTags.ChangePinAction).performScrollTo().performClick()
        compose.waitUntilFocused(PinDialogTestTags.Input)
    }

    private fun submit(pin: String) {
        compose.onNodeWithTag(PinDialogTestTags.Input).performTextReplacement(pin)
        compose.onNodeWithTag(PinDialogTestTags.Input).performImeAction()
        compose.waitForIdle()
    }

    private fun dismissPending() {
        DeviceRemote.create().pressKey(KeyEvent.KEYCODE_BACK, compose)
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithTag(PinDialogTestTags.Input).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag(PinDialogTestTags.Input).assertDoesNotExist()
    }

    private fun complete(action: () -> Unit) {
        compose.runOnIdle(action)
        compose.waitForIdle()
    }

    private fun show() {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val store = ViewModelStore().apply { put("pin-ownership", viewModel) }
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val mode = LocalInputModeManager.current
                LaunchedEffect(Unit) { mode.requestInputMode(InputMode.Keyboard) }
                DisposableEffect(viewModel) { onDispose { store.clear() } }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        SettingsScreen(state.value, viewModel, backend.operations)
                    }
                }
            }
        }
    }

    private class HeldPinOperations {
        var hasPin = true
        val verifications = mutableListOf<(Boolean) -> Unit>()
        val saves = mutableListOf<(Boolean) -> Unit>()
        val removals = mutableListOf<(Boolean) -> Unit>()
        val savedPins = mutableListOf<Pair<String?, String>>()
        val removedPins = mutableListOf<String>()
        val operations = SettingsPinOperations(
            hasPin = { hasPin },
            verify = { _, completion -> verifications += completion },
            save = { current, new, completion -> savedPins += current to new; saves += completion },
            remove = { current, completion -> removedPins += current; removals += completion },
        )
    }
}
