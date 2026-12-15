package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.Recording
import dev.mohamed.openiptv.domain.RecordingStatus
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UtilityContentEntryUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun downFromNavigationRecomposesTheFirstProviderAfterScrolling() {
        val edits = AtomicInteger()
        val providers = (0..31).map { ProviderProfile(id = it.toLong() + 1, name = "Provider $it", type = ProviderType.M3U) }
        show {
            ProvidersContent(providers, onAddProvider = {}, onSyncProvider = {},
                onEditProvider = { edits.incrementAndGet() }, onDeleteProvider = {})
        }
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag(ProviderCardTestTags.Name)))
            .performScrollToIndex(24)
        compose.onNode(hasTestTag(ProviderCardTestTags.Name) and hasText("Provider 0"), true).assertDoesNotExist()
        requestContentEntry()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(ProviderCardTestTags.TypeChip).fetchSemanticsNodes().any {
                it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Focused) == true
            }
        }
        compose.onNode(hasTestTag(ProviderCardTestTags.Name) and hasText("Provider 0"), true).assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderCardTestTags.TypeChip)[0].assertIsFocused()
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(1, edits.get())
    }

    @Test fun downFromNavigationRestoresTheFirstScheduledRecordingAction() = checkRecordings(RecordingStatus.SCHEDULED)
    @Test fun downFromNavigationRestoresTheFirstCompletedRecordingCard() = checkRecordings(RecordingStatus.COMPLETED)

    private fun checkRecordings(status: RecordingStatus) {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val store = ViewModelStore().apply { put("utility-recordings", viewModel) }
        val recordings = (0..31).map { Recording(id = it.toLong() + 1, mediaId = "utility-recording-$it",
            title = "Recording $it", sourceUri = "", destinationUri = "file:///dev/null", status = status,
            startAt = 1_000_000L, endAt = 1_060_000L) }
        show {
            DisposableEffect(viewModel) { onDispose { store.clear() } }
            RecordingsScreen(recordings, viewModel)
        }
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag(RecordingCardTestTags.Title)), true)
            .performScrollToIndex(24)
        compose.onNodeWithText("Recording 0").assertDoesNotExist()
        requestContentEntry()
        if (status == RecordingStatus.SCHEDULED) {
            compose.waitUntilFocused(RecordingCardTestTags.CancelAction, 10_000)
            compose.onAllNodesWithTag(RecordingCardTestTags.CancelAction)[0].assertIsFocused().assertIsDisplayed()
        } else {
            compose.waitUntilFocused(hasText("Recording 0"), 10_000)
            compose.onNodeWithText("Recording 0").assertIsFocused().assertIsDisplayed()
        }
        compose.onNodeWithText("Recording 0").assertIsDisplayed()
        captureUiUxScreen("recordings-entry-$status")
    }

    private fun requestContentEntry() {
        compose.onNodeWithTag(Navigation).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(Navigation)
        compose.onNodeWithTag(Navigation).pressRemoteKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
    }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        val signal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val mode = LocalInputModeManager.current
                LaunchedEffect(Unit) { mode.requestInputMode(InputMode.Keyboard) }
                // A native high-density portrait phone cannot fit a 960dp TV layout. This
                // synthetic viewport stays 960px wide so desktop provider actions leave room
                // for the name instead of clipping its weighted slot to zero.
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(1f, 1f),
                    LocalContentFocusSignal provides signal.intValue) {
                    KeepScreenOnForTest()
                    Column(Modifier.width(960.dp).height(540.dp)) {
                        Box(Modifier.fillMaxWidth().height(48.dp).testTag(Navigation)
                            .focusRequester(androidx.compose.runtime.remember { FocusRequester() })
                            .onPreviewKeyEvent { event ->
                                if (event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                                    if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) signal.intValue++
                                    true
                                } else false
                            }.focusable()) { Text("Utility navigation") }
                        Box(Modifier.weight(1f)) { content() }
                    }
                }
            }
        }
    }

    private companion object { const val Navigation = "utility-test-navigation" }
}
