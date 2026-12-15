package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UtilityFailureReadingUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun longFailureKeepsRetryVisibleAndCompleteGuidanceReadableWithRemote() {
        checkTelevisionJourney(Layout.Bounded)
    }

    @Test
    fun longFailureInBoundedLazySlotKeepsRetryAndCompleteGuidanceReachable() {
        checkTelevisionJourney(Layout.BoundedLazySlot)
    }

    @Test
    fun longFailureInUnboundedLazySlotKeepsRetryAndCompleteGuidanceReachable() {
        checkTelevisionJourney(Layout.UnboundedLazySlot)
    }

    @Test
    fun phoneFailureKeepsItsRecoveryActionVisibleAtLargeText() {
        val retries = AtomicInteger()
        show(Layout.Bounded, AppDeviceClass.Phone, retries, width = 320, height = 540)

        assertRetryFullyVisible()
        captureUiUxScreen("utility-failure-phone-large-text")
        compose.onNodeWithTag(Retry).performClick()
        assertEquals(1, retries.get())
    }

    private fun checkTelevisionJourney(layout: Layout) {
        val retries = AtomicInteger()
        show(layout, AppDeviceClass.Television, retries)
        assertRetryFullyVisible()
        compose.waitUntilFocused(Retry)

        // UiDevice delivers a complete native remote press to the focused production button.
        val remote = DeviceRemote.create()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(1, retries.get())

        remote.pressKey(KeyEvent.KEYCODE_DPAD_UP, compose)
        compose.waitUntilFocused(messageFocusMatcher())
        captureUiUxScreen("utility-failure-$layout-large-text")
        val text = compose.onNodeWithText(FailureBody, useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val textLayout = layouts.single()
        textLayout.assertCompleteTextFits(FailureBody)

        val beforeScrollTop = text.fetchSemanticsNode().positionInRoot.y
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(messageFocusMatcher())
        assertTrue("Down must scroll the message before leaving the reading target",
            text.fetchSemanticsNode().positionInRoot.y < beforeScrollTop)

        var scrollPresses = 0
        while (!recoveryGuidanceIsFullyVisible(textLayout) && scrollPresses < 40) {
            remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
            compose.waitUntilFocused(messageFocusMatcher())
            assertRetryFullyVisible()
            scrollPresses++
        }
        assertTrue("The concluding recovery advice must be reachable with the remote",
            recoveryGuidanceIsFullyVisible(textLayout))
        assertRetryFullyVisible()
        captureUiUxScreen("utility-failure-$layout-recovery-guidance")

        // Finish reading; at the lower edge Down must return to the visible action.
        var exitPresses = 0
        while (!retryIsFocused() && exitPresses < 8) {
            remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
            exitPresses++
        }
        compose.onNodeWithTag(Retry).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(2, retries.get())
    }

    private fun messageFocusMatcher() =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.Focused) and hasText(FailureBody)

    private fun retryIsFocused() = compose.onNodeWithTag(Retry).fetchSemanticsNode()
        .config.getOrNull(SemanticsProperties.Focused) == true

    private fun recoveryGuidanceIsFullyVisible(layout: TextLayoutResult): Boolean {
        val text = compose.onNodeWithText(FailureBody, useUnmergedTree = true).fetchSemanticsNode()
        val viewport = compose.onNode(messageFocusMatcher()).fetchSemanticsNode().boundsInRoot
        val firstAdviceLine = layout.getLineForOffset(FailureBody.indexOf(RecoveryGuidance))
        val adviceTop = text.positionInRoot.y + layout.getLineTop(firstAdviceLine)
        val adviceBottom = text.positionInRoot.y + layout.getLineBottom(layout.lineCount - 1)
        return adviceTop >= viewport.top - 1f && adviceBottom <= viewport.bottom + 1f
    }

    private fun assertRetryFullyVisible() {
        val retry = compose.onNodeWithTag(Retry).assertIsDisplayed().fetchSemanticsNode()
        val viewport = compose.onNodeWithTag(Viewport).fetchSemanticsNode().boundsInRoot
        val bounds = retry.boundsInRoot
        assertTrue("Retry must remain inside the complete visible viewport",
            bounds.left >= viewport.left - 1f && bounds.right <= viewport.right + 1f &&
                bounds.top >= viewport.top - 1f && bounds.bottom <= viewport.bottom + 1f)
        assertEquals("Retry must not be horizontally clipped", retry.layoutInfo.width.toFloat(), bounds.width, 1f)
        assertEquals("Retry must not be vertically clipped", retry.layoutInfo.height.toFloat(), bounds.height, 1f)
        assertTrue("Retry must retain a usable minimum target", bounds.width >= 96f && bounds.height >= 96f)
    }

    private fun show(
        layout: Layout,
        deviceClass: AppDeviceClass,
        retries: AtomicInteger,
        width: Int = 640,
        height: Int = 360,
    ) {
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides deviceClass,
                    LocalDensity provides Density(2f, 2f),
                ) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(width.dp).height(height.dp), color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize().testTag(Viewport)) {
                            val failure: @androidx.compose.runtime.Composable (Modifier) -> Unit = { modifier ->
                                ContentFocusEmptyState("Library failed", FailureBody, modifier) { focusModifier ->
                                    FilledTonalButton(
                                        onClick = { retries.incrementAndGet() },
                                        modifier = focusModifier.testTag(Retry),
                                    ) { Text("Retry") }
                                }
                            }
                            when (layout) {
                                Layout.Bounded -> failure(Modifier.fillMaxSize())
                                Layout.BoundedLazySlot, Layout.UnboundedLazySlot -> {
                                    LazyColumn(Modifier.fillMaxSize()) {
                                        item {
                                            failure(if (layout == Layout.BoundedLazySlot) {
                                                Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 280.dp)
                                            } else Modifier.fillMaxWidth())
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private enum class Layout { Bounded, BoundedLazySlot, UnboundedLazySlot }

    private companion object {
        const val Viewport = "utility-failure-viewport"
        const val Retry = "utility-failure-retry"
        const val RecoveryGuidance = "Recovery: reconnect, then retry."
        val FailureBody = (1..12).joinToString("\n") {
            "Diagnostic $it: the local catalogue cannot be opened."
        } + "\n" + RecoveryGuidance
    }
}
